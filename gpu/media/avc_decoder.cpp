// SPDX-License-Identifier: GPL-3.0-or-later
#include "avc_decoder.h"
#include "nv12.h"
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <media/NdkImageReader.h>
#include <media/NdkImage.h>
#include <cstring>
#include <limits>
#include <memory>
#include <new>
#include <vector>

struct IdroidAvc {
    AMediaCodec* codec=nullptr;
    AImageReader* reader=nullptr;
    bool started=false, input_eos=false, output_eos=false, fatal=false;
    // An acquired frame is kept until the caller has enough room.
    AImage* pending=nullptr;
    size_t rendered=0;
    ~IdroidAvc() {
        if(pending) AImage_delete(pending);
        if(codec) {if(started) AMediaCodec_stop(codec);AMediaCodec_delete(codec);}
        if(reader) AImageReader_delete(reader);
    }
};
static bool annexb(const uint8_t* p,size_t n,unsigned type) {
    if(!p||n<4||n>65536||p[0]||p[1])return false;
    size_t k=p[2]==1?3:(n>=5&&p[2]==0&&p[3]==1?4:0);
    return k&&k<n&&(p[k]&31)==type;
}
extern "C" int idroid_avc_open(uint32_t w,uint32_t h,const uint8_t* sps,size_t sn,
                              const uint8_t* pps,size_t pn,IdroidAvc** out) {
    if(!out)return IDROID_MEDIA_BAD_ARGUMENT;
    *out=nullptr;size_t bytes=0;
    if(!idroid::media::frame_bytes(w,h,bytes)||!annexb(sps,sn,7)||!annexb(pps,pn,8))
        return IDROID_MEDIA_BAD_ARGUMENT;
    auto d=std::unique_ptr<IdroidAvc>(new(std::nothrow) IdroidAvc);
    if(!d)return IDROID_MEDIA_CODEC_ERROR;
    if(AImageReader_new(w,h,AIMAGE_FORMAT_YUV_420_888,4,&d->reader)!=AMEDIA_OK)
        return IDROID_MEDIA_UNSUPPORTED;
    ANativeWindow* window=nullptr;
    if(AImageReader_getWindow(d->reader,&window)!=AMEDIA_OK||!window)return IDROID_MEDIA_CODEC_ERROR;
    d->codec=AMediaCodec_createDecoderByType("video/avc");
    if(!d->codec)return IDROID_MEDIA_UNSUPPORTED;
    AMediaFormat* f=AMediaFormat_new();
    if(!f)return IDROID_MEDIA_CODEC_ERROR;
    AMediaFormat_setString(f,AMEDIAFORMAT_KEY_MIME,"video/avc");
    AMediaFormat_setInt32(f,AMEDIAFORMAT_KEY_WIDTH,w);
    AMediaFormat_setInt32(f,AMEDIAFORMAT_KEY_HEIGHT,h);
    AMediaFormat_setBuffer(f,"csd-0",sps,sn);
    AMediaFormat_setBuffer(f,"csd-1",pps,pn);
    media_status_t status=AMediaCodec_configure(d->codec,f,window,nullptr,0);
    AMediaFormat_delete(f);
    if(status!=AMEDIA_OK)return IDROID_MEDIA_UNSUPPORTED;
    if(AMediaCodec_start(d->codec)!=AMEDIA_OK)return IDROID_MEDIA_CODEC_ERROR;
    d->started=true;*out=d.release();return IDROID_MEDIA_OK;
}
static int submit(IdroidAvc* d,const uint8_t* data,size_t n,int64_t pts,bool eos) {
    if(!d||d->fatal||d->input_eos||pts<0||pts>std::numeric_limits<int64_t>::max()/1000||(!eos&&(!data||!n||n>16u*1024*1024)))
        return IDROID_MEDIA_BAD_ARGUMENT;
    ssize_t i=AMediaCodec_dequeueInputBuffer(d->codec,0);
    if(i==AMEDIACODEC_INFO_TRY_AGAIN_LATER)return IDROID_MEDIA_AGAIN;
    if(i<0){d->fatal=true;return IDROID_MEDIA_CODEC_ERROR;}
    size_t cap=0;uint8_t* dst=AMediaCodec_getInputBuffer(d->codec,i,&cap);
    if(!dst||n>cap){d->fatal=true;return IDROID_MEDIA_CODEC_ERROR;}
    if(n)std::memcpy(dst,data,n);
    if(AMediaCodec_queueInputBuffer(d->codec,i,0,n,pts,eos?AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM:0)!=AMEDIA_OK) {
        d->fatal=true;return IDROID_MEDIA_CODEC_ERROR;
    }
    d->input_eos=eos;return IDROID_MEDIA_OK;
}
extern "C" int idroid_avc_submit(IdroidAvc* d,const uint8_t* p,size_t n,int64_t pts) {
    return submit(d,p,n,pts,false);
}
extern "C" int idroid_avc_end(IdroidAvc* d){return submit(d,nullptr,0,0,true);}
static int acquire(IdroidAvc* d) {
    if(d->pending)return IDROID_MEDIA_OK;
    if(d->rendered) {
        media_status_t s=AImageReader_acquireNextImage(d->reader,&d->pending);
        if(s==AMEDIA_OK&&d->pending){--d->rendered;return IDROID_MEDIA_OK;}
        if(s!=AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE){d->fatal=true;return IDROID_MEDIA_CODEC_ERROR;}
    }
    if(!d->output_eos&&d->rendered<2) {
        AMediaCodecBufferInfo info{};
        ssize_t i=AMediaCodec_dequeueOutputBuffer(d->codec,&info,0);
        if(i>=0) {
            bool eos=(info.flags&AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM)!=0;
            bool render=!(info.flags&AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG)&&(!eos||info.size>0);
            // Keep presentation time separate from decode order. The surface
            // supplies nanoseconds; AMediaCodec's timestamp is microseconds.
            if(render&&(info.presentationTimeUs<0||info.presentationTimeUs>std::numeric_limits<int64_t>::max()/1000)) {
                d->fatal=true;
                AMediaCodec_releaseOutputBuffer(d->codec,i,false);
                return IDROID_MEDIA_CODEC_ERROR;
            }
            media_status_t s=render?AMediaCodec_releaseOutputBufferAtTime(d->codec,i,info.presentationTimeUs*1000):
                                    AMediaCodec_releaseOutputBuffer(d->codec,i,false);
            if(s!=AMEDIA_OK){d->fatal=true;return IDROID_MEDIA_CODEC_ERROR;}
            if(render)++d->rendered;
            d->output_eos=eos;
        } else if(i!=AMEDIACODEC_INFO_TRY_AGAIN_LATER&&i!=AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED&&
                  i!=AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) {
            d->fatal=true;return IDROID_MEDIA_CODEC_ERROR;
        }
    }
    return d->output_eos&&!d->rendered?IDROID_MEDIA_EOS:IDROID_MEDIA_AGAIN;
}
extern "C" int idroid_avc_receive(IdroidAvc* d,uint8_t* dst,size_t cap,IdroidFrame* out) {
    if(!d||!out||d->fatal)return IDROID_MEDIA_BAD_ARGUMENT;
    *out={};
    int result=acquire(d);
    if(result!=IDROID_MEDIA_OK)return result;
    AImage* image=d->pending;AImageCropRect crop{};int32_t format=0,nplanes=0;
    int64_t ns=0;
    if(AImage_getCropRect(image,&crop)!=AMEDIA_OK||AImage_getFormat(image,&format)!=AMEDIA_OK||
       AImage_getNumberOfPlanes(image,&nplanes)!=AMEDIA_OK||AImage_getTimestamp(image,&ns)!=AMEDIA_OK||
       format!=AIMAGE_FORMAT_YUV_420_888||nplanes!=3||crop.left<0||crop.top<0||
       crop.right<=crop.left||crop.bottom<=crop.top) {
        d->fatal=true;return IDROID_MEDIA_UNSUPPORTED;
    }
    uint32_t w=crop.right-crop.left,h=crop.bottom-crop.top;size_t bytes=0;
    if(!idroid::media::frame_bytes(w,h,bytes)){d->fatal=true;return IDROID_MEDIA_UNSUPPORTED;}
    *out={w,h,ns/1000,bytes};
    if(!dst||cap<bytes)return IDROID_MEDIA_OUTPUT_SMALL;
    idroid::media::Plane p[3]{};
    for(int k=0;k<3;++k) {
        uint8_t* data=nullptr;int len=0;int32_t row=0,pixel=0;
        if(AImage_getPlaneData(image,k,&data,&len)!=AMEDIA_OK||
           AImage_getPlaneRowStride(image,k,&row)!=AMEDIA_OK||
           AImage_getPlanePixelStride(image,k,&pixel)!=AMEDIA_OK||
           len<=0||row<=0||pixel<=0){d->fatal=true;return IDROID_MEDIA_UNSUPPORTED;}
        p[k]={data,size_t(len),size_t(row),size_t(pixel)};
    }
    bool ok=idroid::media::copy_nv12(p,crop.left,crop.top,w,h,dst,cap);
    AImage_delete(d->pending);d->pending=nullptr;
    if(!ok){d->fatal=true;return IDROID_MEDIA_UNSUPPORTED;}
    return IDROID_MEDIA_OK;
}
extern "C" void idroid_avc_close(IdroidAvc* d){delete d;}
