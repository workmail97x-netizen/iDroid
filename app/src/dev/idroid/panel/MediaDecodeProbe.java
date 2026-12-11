// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.ImageReader;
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
    // Original 320x240 solid-red, one-frame Constrained Baseline AVC fixture.
    // Generated using libx264, yuv420p, with SEI stripped. No external media or network.
    private static byte[] bytes(String s) { return Base64.decode(s, Base64.DEFAULT); }
    private static final int WIDTH = 320, HEIGHT = 240;
    private static final byte[] SPS = bytes("AAAAAWdCwA3cFB+wEQAAAwABAAADADwPFCuA");
    private static final byte[] PPS = bytes("AAAAAWjODyyA");
    private static final byte[] IDR = bytes("AAAAAWWIhAS8RigACovHAAEo2OAAL60nJycnJycnJycnJycnJycnJycnXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXgA==");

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
                    int passedModes = 0;
                    for (MediaCodecInfo i : candidates) {
                        for (boolean surface : new boolean[]{false, true}) {
                            try {
                                boolean ok = test(i.getName(), out, surface);
                                passed |= ok;
                                if (ok) passedModes++;
                            } catch (Exception e) {
                                out.append("Decoder error: ").append(e).append('\n');
                                android.util.Log.w("MediaDecodeProbe", i.getName() + " surface=" + surface, e);
                            }
                        }
                    }
                    out.append("Verified modes: ").append(passedModes).append('\n');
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

    private static boolean test(String name, StringBuilder out, boolean surface) throws Exception {
        out.append("Testing ").append(name).append(" mode=").append(surface ? "YUV surface" : "flexible buffer").append('\n');
        MediaCodec codec = MediaCodec.createByCodecName(name);
        ImageReader reader = null;
        boolean started = false;
        String phase = "configure";
        try {
            MediaFormat format = MediaFormat.createVideoFormat(AVC, WIDTH, HEIGHT);
            format.setByteBuffer("csd-0", ByteBuffer.wrap(SPS));
            format.setByteBuffer("csd-1", ByteBuffer.wrap(PPS));
            if (surface) reader = ImageReader.newInstance(WIDTH, HEIGHT, ImageFormat.YUV_420_888, 3);
            else format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            codec.configure(format, reader == null ? null : reader.getSurface(), null, 0);
            phase = "start";
            codec.start();
            started = true;
            phase = "decode";
            long deadline = SystemClock.elapsedRealtime() + 4000;
            int stage = 0;
            boolean eos = false;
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
                if (!eos) {
                    int index = codec.dequeueOutputBuffer(info, 10000);
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        out.append("Output format: ").append(codec.getOutputFormat()).append('\n');
                    } else if (index >= 0) {
                        eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        if (surface) codec.releaseOutputBuffer(index, info.size > 0);
                        else {
                            try {
                                if (info.size > 0) {
                                    try (Image image = codec.getOutputImage(index)) {
                                        if (image != null) return verify(image, out);
                                    }
                                }
                            } finally { codec.releaseOutputBuffer(index, false); }
                        }
                    }
                }
                if (reader != null) {
                    try (Image image = reader.acquireNextImage()) {
                        if (image != null) return verify(image, out);
                    }
                    if (eos) SystemClock.sleep(10);
                } else if (eos) break;
            }
            out.append("No verifiable decoded image before deadline\n");
            return false;
        } catch (Exception e) {
            out.append("Failed phase: ").append(phase).append('\n');
            if (e instanceof MediaCodec.CodecException)
                out.append("Codec diagnostic: ").append(((MediaCodec.CodecException)e).getDiagnosticInfo()).append('\n');
            throw e;
        } finally {
            try { if (started) codec.stop(); }
            finally { try { codec.release(); } finally { if (reader != null) reader.close(); } }
        }
    }

    private static boolean verify(Image image, StringBuilder out) {
        if (image.getFormat() != ImageFormat.YUV_420_888 || image.getPlanes().length != 3)
            throw new IllegalStateException("unsupported output layout " + image.getFormat());
        Rect crop = image.getCropRect();
        if (crop.width() != WIDTH || crop.height() != HEIGHT)
            throw new IllegalStateException("unexpected crop " + crop);
        Image.Plane[] planes = image.getPlanes();
        ByteBuffer[] buffers = new ByteBuffer[3];
        int[] rows = new int[3], pixels = new int[3];
        for (int i = 0; i < 3; i++) {
            buffers[i] = planes[i].getBuffer();
            rows[i] = planes[i].getRowStride();
            pixels[i] = planes[i].getPixelStride();
        }
        byte[] frame = MediaPlanes.nv12(WIDTH, HEIGHT, crop.left, crop.top, buffers, rows, pixels);
        int y = frame[(HEIGHT/2)*WIDTH + WIDTH/2] & 255;
        int chroma = WIDTH*HEIGHT + (HEIGHT/4)*WIDTH + (WIDTH/4)*2;
        int u = frame[chroma] & 255, v = frame[chroma+1] & 255;
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(frame);
        out.append("NV12 bytes=").append(frame.length).append(" crc32=").append(Long.toHexString(crc.getValue())).append('\n');
        boolean good = Math.abs(y-81)<=20 && Math.abs(u-90)<=20 && Math.abs(v-240)<=20;
        out.append("Decoded YUV=").append(y).append(',').append(u).append(',').append(v)
            .append(" fixtureMatch=").append(good).append('\n');
        return good;
    }

}
