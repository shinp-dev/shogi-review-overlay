package com.shinpstudio.shogireviewoverlay;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Streams exact RGB in crop order. Scratch space belongs to one fingerprint only. */
final class QuestRgbDigest {
    interface Pixels {
        void read(int[] pixels, int offset, int stride, int left, int top, int width, int height);
    }

    private static final int ROWS = 32;
    private final MessageDigest digest;
    private final int[] rgb;
    private final byte[] bytes;
    private final IntBuffer packed;

    QuestRgbDigest(int maxWidth) {
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        rgb = new int[maxWidth * ROWS];
        bytes = new byte[rgb.length * Integer.BYTES];
        packed = ByteBuffer.wrap(bytes).asIntBuffer();
    }

    void append(Pixels source, int left, int top, int width, int height) {
        for (int y = 0; y < height; y += ROWS) {
            int rows = Math.min(ROWS, height - y);
            int count = rows * width;
            source.read(rgb, 0, width, left, top + y, width, rows);
            for (int i = 0; i < count; i++) rgb[i] &= 0xffffff;
            packed.clear();
            packed.put(rgb, 0, count);
            digest.update(bytes, 0, count * Integer.BYTES);
        }
    }

    String finish() {
        String hex = "0123456789abcdef";
        StringBuilder result = new StringBuilder(64);
        for (byte value : digest.digest()) {
            result.append(hex.charAt((value & 255) >>> 4)).append(hex.charAt(value & 15));
        }
        return result.toString();
    }
}
