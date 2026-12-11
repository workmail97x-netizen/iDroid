// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <cstdint>
#include <cstddef>
#include <cstring>
#include <limits>
namespace idroid::media {
struct Plane { const uint8_t* data; size_t length, row_stride, pixel_stride; };
inline bool frame_bytes(uint32_t w,uint32_t h,size_t& bytes) {
    if (!w || !h || (w|h)&1u || w>8192 || h>8192) return false;
    size_t y=static_cast<size_t>(w)*h; bytes=y+y/2; return true;
}
inline bool plane_fits(const Plane& p,uint32_t x,uint32_t y,uint32_t w,uint32_t h) {
    if (!p.data || !p.row_stride || !p.pixel_stride || !w || !h) return false;
    const uint64_t last_x=uint64_t(x)+w-1,last_y=uint64_t(y)+h-1;
    if(last_x>std::numeric_limits<size_t>::max()/p.pixel_stride ||
       last_y>std::numeric_limits<size_t>::max()/p.row_stride) return false;
    const size_t col=size_t(last_x)*p.pixel_stride,row=size_t(last_y)*p.row_stride;
    return col<p.row_stride && row<p.length && col<p.length-row;
}
// Validate all source ranges before touching destination; handle planar and
// semiplanar U/V, padded strides, non-zero even crops and independent lengths.
inline bool copy_nv12(const Plane (&p)[3],uint32_t x,uint32_t y,uint32_t w,uint32_t h,
                      uint8_t* dst,size_t capacity) {
    size_t bytes=0;
    if(!frame_bytes(w,h,bytes)||!dst||capacity<bytes||(x|y)&1u) return false;
    if(!plane_fits(p[0],x,y,w,h)||!plane_fits(p[1],x/2,y/2,w/2,h/2)||
       !plane_fits(p[2],x/2,y/2,w/2,h/2)) return false;
    size_t at=0;
    for(uint32_t r=0;r<h;++r) {
        const auto* src=p[0].data+(size_t(y)+r)*p[0].row_stride+size_t(x)*p[0].pixel_stride;
        if(p[0].pixel_stride==1) {std::memcpy(dst+at,src,w);at+=w;}
        else for(uint32_t c=0;c<w;++c) dst[at++]=src[size_t(c)*p[0].pixel_stride];
    }
    for(uint32_t r=0;r<h/2;++r) {
        for(uint32_t c=0;c<w/2;++c) {
            for(unsigned k=1;k<=2;++k)
                dst[at++]=p[k].data[(size_t(y/2)+r)*p[k].row_stride+(size_t(x/2)+c)*p[k].pixel_stride];
        }
    }
    return true;
}
// Copy compact NV12 into an already mapped guest surface. Never assumes that
// the chroma plane immediately follows luma or that either pitch equals width.
// Caller must own the guest surface for the duration of this call.
struct GuestPlane { size_t offset, pitch; };
inline bool land_nv12(const uint8_t* src,size_t source_size,uint32_t w,uint32_t h,
                      uint8_t* guest,size_t guest_size,GuestPlane y,GuestPlane uv) {
    size_t bytes=0;
    if(!src||!guest||!frame_bytes(w,h,bytes)||source_size<bytes) return false;
    auto extent=[&](GuestPlane p,uint32_t rows,size_t& end) {
        if(p.pitch<w||p.offset>guest_size||w>guest_size-p.offset) return false;
        if(rows-1>(guest_size-p.offset-w)/p.pitch) return false;
        end=p.offset+size_t(rows-1)*p.pitch+w;
        return true;
    };
    size_t ye=0,uve=0;
    if(!extent(y,h,ye)||!extent(uv,h/2,uve)||
       (y.offset<uve&&uv.offset<ye)) return false;
    // The decoder's compact frame is a different allocation from guest RAM.
    for(uint32_t row=0;row<h;++row)
        std::memcpy(guest+y.offset+size_t(row)*y.pitch,src+size_t(row)*w,w);
    src+=size_t(w)*h;
    for(uint32_t row=0;row<h/2;++row)
        std::memcpy(guest+uv.offset+size_t(row)*uv.pitch,src+size_t(row)*w,w);
    return true;
}

}
