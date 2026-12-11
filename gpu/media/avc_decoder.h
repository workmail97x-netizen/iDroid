// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <stdint.h>
#include <stddef.h>
#ifdef __cplusplus
extern "C" {
#endif
// One caller/thread per session. All pointers remain owned by the caller.
// Output is compact NV12; dimensions are the visible crop, PTS in microseconds.
typedef struct IdroidAvc IdroidAvc;
enum IdroidMediaResult {
  IDROID_MEDIA_OK=0, IDROID_MEDIA_AGAIN=1, IDROID_MEDIA_EOS=2,
  IDROID_MEDIA_BAD_ARGUMENT=-1, IDROID_MEDIA_CODEC_ERROR=-2,
  IDROID_MEDIA_OUTPUT_SMALL=-3, IDROID_MEDIA_UNSUPPORTED=-4
};
typedef struct IdroidFrame {
  uint32_t width, height;
  int64_t pts_us;
  size_t bytes;
} IdroidFrame;
int idroid_avc_open(uint32_t width, uint32_t height,
                   const uint8_t* sps, size_t sps_size,
                   const uint8_t* pps, size_t pps_size, IdroidAvc** out);
// Submit one complete Annex-B access unit. AGAIN leaves it unconsumed.
int idroid_avc_submit(IdroidAvc*, const uint8_t*, size_t, int64_t pts_us);
int idroid_avc_end(IdroidAvc*);
// Receive in display order. AGAIN does not imply a skipped picture.
// OUTPUT_SMALL retains the frame until caller supplies a large enough buffer.
int idroid_avc_receive(IdroidAvc*, uint8_t*, size_t, IdroidFrame*);
void idroid_avc_close(IdroidAvc*);
#ifdef __cplusplus
}
#endif
