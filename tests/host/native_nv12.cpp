// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../gpu/media/nv12.h"
#include <cassert>
#include <array>
#include <cstdio>
using namespace idroid::media;
int main(){
    uint8_t y[24]={0,0,0,0,0,0,0,0,0,0,0,0,0,0,1,2,0,0,0,0,3,4,0,0};
    uint8_t uv[12]={0,0,0,0,0,0,0,0,5,6,0,0};
    Plane p[3]={{y,sizeof y,6,1},{uv,sizeof uv,6,2},{uv+1,sizeof uv-1,6,2}};
    std::array<uint8_t,6> out{};
    assert(copy_nv12(p,2,2,2,2,out.data(),out.size()));
    assert((out==std::array<uint8_t,6>{1,2,3,4,5,6}));
    auto before=out;
    assert(!copy_nv12(p,2,2,2,2,out.data(),5));
    assert(!copy_nv12(p,1,2,2,2,out.data(),6));
    assert(!copy_nv12(p,4,4,2,2,out.data(),6));
    p[2].length=8;
    assert(!copy_nv12(p,2,2,2,2,out.data(),6));
    assert(out==before);
    size_t bytes=0;assert(frame_bytes(1920,1080,bytes)&&bytes==3110400);
    assert(!frame_bytes(0,1080,bytes)&&!frame_bytes(1921,1080,bytes));
    std::array<uint8_t,24> guest;guest.fill(0xa5);
    assert(land_nv12(out.data(),out.size(),2,2,guest.data(),guest.size(),{1,5},{16,6}));
    for(size_t i=0;i<guest.size();++i) {
        uint8_t v=i==1?1:i==2?2:i==6?3:i==7?4:i==16?5:i==17?6:0xa5;
        assert(guest[i]==v);
    }
    auto saved=guest;
    assert(!land_nv12(out.data(),out.size(),2,2,guest.data(),guest.size(),{1,5},{6,6}));
    assert(!land_nv12(out.data(),out.size(),2,2,guest.data(),guest.size(),{1,5},{23,6}));
    assert(guest==saved);
    puts("native NV12 crop, stride, bounds and guest landing PASS");
}
