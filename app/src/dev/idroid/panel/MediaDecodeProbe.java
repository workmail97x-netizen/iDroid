// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.util.Base64;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** Android-side decode validation. Not yet wired to the guest VideoToolbox transport. */
final class MediaDecodeProbe {
    private static final AtomicBoolean running = new AtomicBoolean();
    private static final String AVC = "video/avc";
    // Original 32x32 solid-red, one-frame Constrained Baseline AVC fixture.
    // Generated using libx264, yuv420p, with SEI stripped. No external media or network.
    private static byte[] bytes(String s) { return Base64.decode(s, Base64.DEFAULT); }
    private static final byte[] SPS = bytes("AAAAAWdCwArclsBEAAADAAQAAAMACjxIng==");
    private static final byte[] PPS = bytes("AAAAAWjODyyA");
    private static final byte[] IDR = bytes("AAAAAWWIhAS8RigACovHAAEo2OAAL60nXXg=");

    static void start(Context context, File home) {
        if (!running.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            try {
                // Let guest boot and the display settle before using the decoder.
                SystemClock.sleep(10000);
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                StringBuilder out = new StringBuilder();
                out.append("Android MediaCodec self-test; not guest playback\n");
                out.append("Time: ").append(System.currentTimeMillis()).append('\n');
                try {
                    List<MediaCodecInfo> candidates = new ArrayList<>();
                    for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                        if (i.isEncoder()) continue;
                        for (String type : i.getSupportedTypes()) {
                            if (AVC.equalsIgnoreCase(type)) {
                                candidates.add(i);
                                out.append("AVC decoder: ").append(i.getName()).append(" hardware=")
                                    .append(android.os.Build.VERSION.SDK_INT >= 29 && i.isHardwareAccelerated()).append('\n');
                                break;
                            }
                        }
                    }
                    if (android.os.Build.VERSION.SDK_INT >= 29)
                        candidates.sort((a,b) -> Boolean.compare(b.isHardwareAccelerated(), a.isHardwareAccelerated()));
                    boolean passed = false;
                    int tried = 0;
                    for (MediaCodecInfo i : candidates) {
                        if (tried++ >= 3) break;
                        try {
                            passed = test(i.getName(), out);
                            if (passed) break;
                        } catch (Exception e) {
                            out.append("Decoder error: ").append(e).append('\n');
                        }
                    }
                    out.append("SELF_TEST=").append(passed ? "PASS" : "FAIL").append('\n');
                } catch (Exception e) {
                    out.append("SELF_TEST=FAIL ").append(e).append('\n');
                }
                try (FileOutputStream f = new FileOutputStream(new File(home, "media-codec.log"))) {
                    f.write(out.toString().getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                android.util.Log.w("MediaDecodeProbe", "probe failed", e);
            } finally { running.set(false); }
        }, "media-codec-test");
        t.setDaemon(true);
        t.start();
    }

    private static boolean test(String name, StringBuilder out) throws Exception {
        out.append("Testing ").append(name).append('\n');
        MediaCodec codec = MediaCodec.createByCodecName(name);
        boolean started = false;
        try {
            MediaFormat format = MediaFormat.createVideoFormat(AVC, 32, 32);
            format.setByteBuffer("csd-0", ByteBuffer.wrap(SPS));
            format.setByteBuffer("csd-1", ByteBuffer.wrap(PPS));
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            codec.configure(format, null, null, 0);
            codec.start();
            started = true;
            long deadline = SystemClock.elapsedRealtime() + 4000;
            int stage = 0;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (SystemClock.elapsedRealtime() < deadline) {
                if (stage < 2) {
                    int input = codec.dequeueInputBuffer(10000);
                    if (input >= 0) {
                        ByteBuffer b = codec.getInputBuffer(input);
                        if (b == null) throw new IllegalStateException("null input");
                        b.clear();
                        if (stage == 0) {
                            b.put(IDR);
                            codec.queueInputBuffer(input, 0, IDR.length, 0, 0);
                        } else {
                            codec.queueInputBuffer(input, 0, 0, 1000000, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        }
                        stage++;
                    }
                }
                int index = codec.dequeueOutputBuffer(info, 10000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    out.append("Output format: ").append(codec.getOutputFormat()).append('\n');
                } else if (index >= 0) {
                    try {
                        Image image = codec.getOutputImage(index);
                        if (image != null) {
                            try {
                                if (image.getFormat() != ImageFormat.YUV_420_888 || image.getPlanes().length != 3)
                                    throw new IllegalStateException("unsupported output layout " + image.getFormat());
                                Rect crop = image.getCropRect();
                                if (crop.width() != 32 || crop.height() != 32)
                                    throw new IllegalStateException("unexpected crop " + crop);
                                int y = sample(image.getPlanes()[0], crop.left + 16, crop.top + 16);
                                int u = sample(image.getPlanes()[1], crop.left / 2 + 8, crop.top / 2 + 8);
                                int v = sample(image.getPlanes()[2], crop.left / 2 + 8, crop.top / 2 + 8);
                                boolean good = Math.abs(y - 81) <= 20 && Math.abs(u - 90) <= 20 && Math.abs(v - 240) <= 20;
                                out.append("Decoded YUV=").append(y).append(',').append(u).append(',').append(v)
                                    .append(" fixtureMatch=").append(good).append('\n');
                                return good;
                            } finally { image.close(); }
                        }
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                    } finally { codec.releaseOutputBuffer(index, false); }
                }
            }
            out.append("No verifiable decoded image before deadline\n");
            return false;
        } finally {
            try { if (started) codec.stop(); } finally { codec.release(); }
        }
    }

    private static int sample(Image.Plane p, int x, int y) {
        ByteBuffer b = p.getBuffer();
        long offset = (long)b.position() + (long)y * p.getRowStride() + (long)x * p.getPixelStride();
        if (offset < b.position() || offset >= b.limit()) throw new IllegalArgumentException("plane bounds");
        return b.get((int)offset) & 255;
    }
}
