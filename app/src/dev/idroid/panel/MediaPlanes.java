// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.nio.ByteBuffer;

/** Stride-aware copy of Android's flexible YUV420 output into compact NV12.
 * Used by the native decode test, and suitable for a future guest surface transport.
 * No assumption that Android's U and V planes are physically separate.
 */
final class MediaPlanes {
    static byte[] nv12(int width, int height, int left, int top,
                       ByteBuffer[] planes, int[] rows, int[] pixels) {
        if (width <= 0 || height <= 0 || left < 0 || top < 0 ||
            ((width | height | left | top) & 1) != 0 ||
            (long)left + width > Integer.MAX_VALUE || (long)top + height > Integer.MAX_VALUE ||
            planes.length != 3 || rows.length != 3 || pixels.length != 3)
            throw new IllegalArgumentException("YUV420 geometry");
        long luma = (long) width * height;
        if (luma > 64L * 1024 * 1024)
            throw new IllegalArgumentException("frame too large");
        for (int p=0; p<3; p++) {
            if (rows[p] <= 0 || pixels[p] <= 0) throw new IllegalArgumentException("plane stride");
            int div = p == 0 ? 1 : 2;
            long endX = ((long)left + width)/div - 1;
            long endY = ((long)top + height)/div - 1;
            long rowEnd = endX * pixels[p];
            if (rowEnd >= rows[p]) throw new IllegalArgumentException("plane row");
            long limit = planes[p].position() + endY * rows[p] + rowEnd;
            if (limit >= planes[p].limit()) throw new IllegalArgumentException("plane bounds");
        }
        byte[] result = new byte[(int)(luma + luma/2)];
        int pos = 0;
        for (int y=0;y<height;y++) for(int x=0;x<width;x++)
            result[pos++] = get(planes[0],rows[0],pixels[0],left+x,top+y);
        for (int y=0;y<height/2;y++) for(int x=0;x<width/2;x++) {
            result[pos++] = get(planes[1],rows[1],pixels[1],left/2+x,top/2+y);
            result[pos++] = get(planes[2],rows[2],pixels[2],left/2+x,top/2+y);
        }
        return result;
    }
    private static byte get(ByteBuffer b, int row, int pixel, int x, int y) {
        return b.get((int)(b.position() + (long)y*row + (long)x*pixel));
    }
}
