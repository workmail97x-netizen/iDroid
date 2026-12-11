// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;
import java.nio.ByteBuffer;
import java.util.Arrays;

public final class MediaPlanesTest {
    public static void main(String[] args) {
        byte[] y = {0,0,0,0,0,0, 0,0,0,0,0,0, 0,0,1,2,0,0, 0,0,3,4,0,0};
        byte[] uv = {0,0,0,0,0,0, 0,0,5,6,0,0};
        ByteBuffer u = ByteBuffer.wrap(uv);
        ByteBuffer v = ByteBuffer.wrap(uv); v.position(1);
        ByteBuffer[] p = {ByteBuffer.wrap(y),u,v};
        int[] rows = {6,6,6}, pixels = {1,2,2};
        byte[] actual=MediaPlanes.nv12(2,2,2,2,p,rows,pixels);
        if (!Arrays.equals(actual,new byte[]{1,2,3,4,5,6})) throw new AssertionError(Arrays.toString(actual));
        try {
            MediaPlanes.nv12(2,2,4,4,p,rows,pixels);
            throw new AssertionError("invalid crop accepted");
        } catch (IllegalArgumentException expected) {}
        System.out.println("NV12 stride/crop regression PASS");
    }
}
