// SPDX-License-Identifier: GPL-3.0-or-later
//! Android host arm for the existing reims VideoToolbox transport.
//! Intentionally opt-in: the current synchronous GuestDecoder contract cannot
//! hold multiple lent outputs while a MediaCodec decoder reorders pictures.
//! This initial arm accepts only 8-bit 4:2:0 Baseline AVC, and never returns
//! a frame to the wrong request. General asynchronous playback requires a
//! different session contract in the guest transport.
use std::{ffi::c_void, ptr::NonNull, sync::Arc, time::{Duration, Instant}};
use reims_vgpu_graphics::wire::{
    RGFX_VIDEO_CODEC_H264, RGFX_VIDEO_DECODE, RGFX_VIDEO_FORMAT_NV12,
    RGFX_VIDEO_H264_BASELINE, RgfxVideoCodecCaps,
};
use reims_vgpu_video::{
    codec::encode::nal::split_annex_b,
    core::{backend::BackendError as Error, fourcc::FourCc},
    paravirt::{Decoded, LandedBy, OutputAlignment, Stream},
};
use reims_vgpu_vulkan::core::platform::Platform;
use super::decode::{GraphicsVideo, GraphicsVideoSession, GuestDecoder, GuestOutput};

#[repr(C)]
#[derive(Default)]
struct Frame {
    width: u32,
    height: u32,
    pts_us: i64,
    bytes: usize,
}

#[link(name = "idroid_avc")]
unsafe extern "C" {
    fn idroid_avc_open(w: u32, h: u32, sps: *const u8, sn: usize,
        pps: *const u8, pn: usize, out: *mut *mut c_void) -> i32;
    fn idroid_avc_submit(d: *mut c_void, p: *const u8, n: usize, pts: i64) -> i32;
    fn idroid_avc_receive(d: *mut c_void, dst: *mut u8, cap: usize, out: *mut Frame) -> i32;
    fn idroid_avc_close(d: *mut c_void);
}

struct Session(NonNull<c_void>);
// The NDK session is moved between workers, never accessed concurrently.
// GuestDecoder's contract calls one method at a time.
unsafe impl Send for Session {}
impl Drop for Session {
    fn drop(&mut self) { unsafe { idroid_avc_close(self.0.as_ptr()) } }
}

fn unsupported(why: &str) -> Error { Error::Unsupported(why.to_owned()) }
fn failed(why: &str, code: i32) -> Error { Error::Malfunction(format!("Android AVC {why}: {code}")) }

fn parameter_sets(data: &[u8]) -> Result<(Vec<u8>, Vec<u8>), Error> {
    let mut sps = None;
    let mut pps = None;
    for unit in split_annex_b(data) {
        let Some(first) = unit.first() else { continue };
        let target = match first & 31 { 7 => &mut sps, 8 => &mut pps, _ => continue };
        if target.is_some() || unit.len() > 65532 {
            return Err(unsupported("multiple or oversized AVC parameter sets"));
        }
        if first & 31 == 7 && unit.get(1) != Some(&66) {
            return Err(unsupported("only Baseline AVC is wired to synchronous Android decoding"));
        }
        let mut bytes = vec![0,0,0,1];
        bytes.extend_from_slice(unit);
        *target = Some(bytes);
    }
    match (sps, pps) {
        (Some(s), Some(p)) => Ok((s,p)),
        _ => Err(Error::BadData("missing AVC SPS/PPS".to_owned())),
    }
}

struct AndroidVideo;
pub(super) fn open<P: Platform>() -> Option<Arc<dyn GraphicsVideo<P>>> {
    if std::env::var("IDROID_ENABLE_BASELINE_VT").as_deref() != Ok("1") { return None; }
    Some(Arc::new(AndroidVideo))
}
impl<P: Platform> GraphicsVideo<P> for AndroidVideo {
    fn caps(&self) -> Vec<RgfxVideoCodecCaps> {
        vec![RgfxVideoCodecCaps {
            codec: RGFX_VIDEO_CODEC_H264, direction: RGFX_VIDEO_DECODE,
            profiles: RGFX_VIDEO_H264_BASELINE, formats: RGFX_VIDEO_FORMAT_NV12,
            max_level: 40, min_size: [128,128], max_size: [1920,1088],
            bitstream_alignment: 1, ..Default::default()
        }]
    }
    fn session(&self, _: u32, _: u32) -> Option<Arc<dyn GraphicsVideoSession<P>>> { None }
    fn guest_decoder(&self, codec: u32) -> Option<Box<dyn GuestDecoder<P>>> {
        (codec == RGFX_VIDEO_CODEC_H264).then(|| Box::new(AndroidDecoder::default()) as Box<dyn GuestDecoder<P>>)
    }
    fn guest_decodes(&self) -> bool { true }
    fn guest_declines(&self, codec: u32, s: &Stream) -> Option<String> {
        (codec != RGFX_VIDEO_CODEC_H264 || s.profile != 66 || s.chroma_format_idc != 1 ||
         s.luma_bits != 8 || s.chroma_bits != 8 || s.width < 128 || s.height < 128 ||
         s.width > 1920 || s.height > 1088 || (s.width | s.height) & 1 != 0)
            .then(|| "Android synchronous arm supports only bounded 8-bit Baseline AVC".to_owned())
    }
    fn guest_output_alignment(&self, _: u32, _: u32, _: u32) -> OutputAlignment {
        OutputAlignment::PICTURES_OWN
    }
}

#[derive(Default)]
struct AndroidDecoder {
    session: Option<Session>,
    sets: Vec<u8>,
    dimensions: (u32,u32),
    sequence: i64,
    frame: Vec<u8>,
}

impl AndroidDecoder {
    fn decode_one<P: Platform>(&mut self, sets: &[u8], au: &[u8], output: &GuestOutput<'_,P>)
        -> Result<Decoded,Error> {
        let layout = &output.layout;
        let (w,h) = (layout.width,layout.height);
        if layout.pixel_format != FourCc::new(*b"420v") || layout.planes.len()!=2 ||
            w<128 || h<128 || w>1920 || h>1088 || (w|h)&1!=0 {
            return Err(unsupported("requires an even-sized video-range NV12 surface"));
        }
        let idr = split_annex_b(au).iter().any(|n| n.first().is_some_and(|b| b&31==5));
        if !sets.is_empty() && sets != self.sets {
            self.session = None;
            self.sets = sets.to_vec();
        }
        if self.dimensions != (w,h) { self.session=None; self.dimensions=(w,h); }
        if self.session.is_none() {
            if !idr { return Ok(Decoded::ReferenceMissing); }
            let (sps,pps)=parameter_sets(&self.sets)?;
            let mut p=std::ptr::null_mut();
            let status=unsafe { idroid_avc_open(w,h,sps.as_ptr(),sps.len(),pps.as_ptr(),pps.len(),&mut p) };
            if status!=0 { return Err(failed("open",status)); }
            self.session=Some(Session(NonNull::new(p).ok_or_else(||failed("null session",-2))?));
        }
        let session=self.session.as_ref().ok_or_else(||failed("session",-2))?.0.as_ptr();
        self.sequence=self.sequence.checked_add(1).ok_or_else(||failed("sequence overflow",-2))?;
        let pts=self.sequence.checked_mul(1000).ok_or_else(||failed("timestamp overflow",-2))?;
        let y=w as usize*h as usize;
        self.frame.resize(y+y/2,0);
        let deadline=Instant::now()+Duration::from_millis(500);
        let mut submitted=false;
        loop {
            if !submitted {
                match unsafe { idroid_avc_submit(session,au.as_ptr(),au.len(),pts) } {
                    0=>submitted=true,1=>{},code=>return Err(failed("submit",code)),
                }
            }
            let mut frame=Frame::default();
            match unsafe { idroid_avc_receive(session,self.frame.as_mut_ptr(),self.frame.len(),&mut frame) } {
                0=>{
                    if !submitted || frame.pts_us!=pts || frame.width!=w || frame.height!=h ||
                        frame.bytes!=self.frame.len() {
                        return Err(unsupported("delayed, reordered or resized picture; asynchronous bridge required"));
                    }
                    land(&self.frame,output)?;
                    return Ok(Decoded::Landed(LandedBy::Cpu));
                }
                1=>{},
                code=>return Err(failed("receive",code)),
            }
            if Instant::now()>=deadline {
                return Err(unsupported("decoder buffered this picture; asynchronous bridge required"));
            }
            std::thread::sleep(Duration::from_millis(1));
        }
    }
}
impl<P:Platform> GuestDecoder<P> for AndroidDecoder {
    fn decode(&mut self, sets:&[u8], au:&[u8], output:&GuestOutput<'_,P>)->Result<Decoded,Error>{
        let result=self.decode_one(sets,au,output);
        // A refused frame may still be queued; never reuse that session and
        // accidentally land it in a later request's surface.
        if result.is_err(){self.session=None;}
        result
    }
}

fn plane_end(offset:usize,pitch:usize,w:usize,h:usize,length:usize)->Option<usize>{
    if h==0 || pitch<w {return None;}
    let end=offset.checked_add((h-1).checked_mul(pitch)?)?.checked_add(w)?;
    (end<=length).then_some(end)
}
fn land<P:Platform>(frame:&[u8],output:&GuestOutput<'_,P>)->Result<(),Error>{
    let w=output.layout.width as usize;
    let h=output.layout.height as usize;
    let y=&output.layout.planes[0];
    let uv=&output.layout.planes[1];
    let length=output.memory.length();
    if y.width as usize!=w || y.height as usize!=h || uv.width as usize!=w/2 ||
        uv.height as usize!=h/2 || frame.len()!=w*h*3/2 {
        return Err(unsupported("unexpected guest plane geometry"));
    }
    let ye=plane_end(y.offset,y.bytes_per_row,w,h,length).ok_or_else(||unsupported("luma bounds"))?;
    let ue=plane_end(uv.offset,uv.bytes_per_row,w,h/2,length).ok_or_else(||unsupported("chroma bounds"))?;
    if y.offset<ue && uv.offset<ye {return Err(unsupported("overlapping planes"));}
    let view=output.memory.host_view().map_err(|e| Error::Malfunction(e.to_string()))?;
    if view.offset.checked_add(length).is_none_or(|n|n>view.size) {
        return Err(unsupported("short host mapping"));
    }
    // SAFETY: the guest session owns the lent surface until decode returns;
    // the host mapping is held by view and every row range is checked above.
    for (plane,from,rows) in [(y,0,h),(uv,w*h,h/2)]{
        for row in 0..rows {
            unsafe {std::ptr::copy_nonoverlapping(
                frame.as_ptr().add(from+row*w),
                view.first.as_ptr().add(view.offset+plane.offset+row*plane.bytes_per_row),w);}
        }
    }
    Ok(())
}
