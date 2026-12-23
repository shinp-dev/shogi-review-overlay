package com.shinpstudio.shogireviewoverlay;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Random;
import org.junit.Test;

public class QuestRgbDigestTest {
    private static class Screen implements QuestRgbDigest.Pixels {
        final int stride;
        final int[] data;
        int calls;

        Screen(int width, int height) {
            stride = width;
            data = new Random(441L).ints(width * height).toArray();
        }

        @Override public void read(int[] dst, int offset, int pitch, int x, int y, int width, int height) {
            calls++;
            for (int row = 0; row < height; row++)
                System.arraycopy(data, (y + row) * stride + x, dst, offset + row * pitch, width);
        }

        String hash(int[]... regions) {
            var hash = new QuestRgbDigest(stride);
            for (var r : regions) hash.append(this, r[0], r[1], r[2], r[3]);
            return hash.finish();
        }

        // Original per-row RGB semantics, independent of the batching implementation.
        String reference(int[]... regions) throws Exception {
            var digest = MessageDigest.getInstance("SHA-256");
            var row = ByteBuffer.allocate(stride * 4);
            for (var r : regions) {
                for (int y = r[1]; y < r[1] + r[3]; y++) {
                    row.clear();
                    for (int x = r[0]; x < r[0] + r[2]; x++) row.putInt(data[y * stride + x] & 0xffffff);
                    digest.update(row.array(), 0, row.position());
                }
            }
            var result = new StringBuilder();
            for (byte b : digest.digest()) result.append(String.format("%02x", b & 255));
            return result.toString();
        }
    }

    @Test public void boardAndTraysNeedOnlyOneReadPerBlock() throws Exception {
        var screen = new Screen(1080, 2400);
        int[][] crops = {{10, 440, 1058, 1180}, {260, 300, 810, 119}, {25, 1640, 792, 128}};
        if (!screen.hash(crops).equals(screen.reference(crops))) throw new AssertionError();
        if (screen.calls != 45) throw new AssertionError(screen.calls);
    }

    @Test public void identicalToOriginalForUnevenStridesWidthsAndLastBlocks() throws Exception {
        var screen = new Screen(257, 256);
        var random = new Random(881);
        for (int i = 0; i < 200; i++) {
            int[][] crops = new int[3][4];
            for (var r : crops) {
                r[0] = random.nextInt(73);
                r[1] = random.nextInt(60);
                r[2] = 1 + random.nextInt(257 - r[0]);
                r[3] = 1 + random.nextInt(256 - r[1]);
            }
            if (!screen.hash(crops).equals(screen.reference(crops))) throw new AssertionError(i);
        }
    }

    @Test public void alphaAndOutsidePixelsIgnoredButSingleTrayPixelAndOrderMatter() {
        var screen = new Screen(23, 128);
        int[] board = {2, 1, 19, 65}, tray = {3, 68, 8, 33};
        String original = screen.hash(board, tray);
        screen.data[0] ^= 0xffffff;
        screen.data[23 * 100 + 10] ^= 0xff000000;
        if (!original.equals(screen.hash(board, tray))) throw new AssertionError();
        if (original.equals(screen.hash(tray, board))) throw new AssertionError();
        screen.data[23 * 100 + 10] ^= 1;
        if (original.equals(screen.hash(board, tray))) throw new AssertionError();
    }
}
