package com.shinpstudio.shogireviewoverlay;

import org.junit.Test;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class QuestFrameReaderTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static void await(CountDownLatch latch) {
        try {
            check(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    @Test public void bothInputsAreInFlightTogetherAndStayWithTheirFrame() {
        Thread owner = Thread.currentThread();
        AtomicReference<Thread> helper = new AtomicReference<>();
        try (var reader = new QuestFrameReader()) {
            for (int i = 0; i < 200; ++i) {
                int frame = i;
                var board = new CountDownLatch(1);
                var trays = new CountDownLatch(1);
                var pair = reader.read(() -> {
                    check(Thread.currentThread() == owner);
                    board.countDown();
                    await(trays);
                    return "board" + frame;
                }, () -> {
                    check(Thread.currentThread() != owner);
                    helper.compareAndSet(null, Thread.currentThread());
                    check(helper.get() == Thread.currentThread());
                    trays.countDown();
                    await(board);
                    return frame;
                });
                check(pair.board.equals("board" + i) && pair.hands == i);
            }
        }
    }

    @Test public void failedBoardWaitsForTrayCleanupBeforeNextFrame() {
        try (var reader = new QuestFrameReader()) {
            var started = new CountDownLatch(1);
            var exiting = new CountDownLatch(1);
            var finished = new CountDownLatch(1);
            var failure = new IllegalStateException("board");
            try {
                reader.read(() -> {
                    await(started);
                    exiting.countDown();
                    throw failure;
                }, () -> {
                    started.countDown();
                    await(exiting);
                    finished.countDown();
                    throw new IllegalStateException("tray");
                });
                throw new AssertionError();
            } catch (IllegalStateException e) {
                check(e == failure && e.getSuppressed().length == 1 && finished.getCount() == 0);
            }
            check(reader.read(() -> 1, () -> 2).hands == 2);
        }
    }

    @Test public void failedTrayCannotSupplyAnOldResultOrBlockRetry() {
        try (var reader = new QuestFrameReader()) {
            check(reader.read(() -> 1, () -> 2).hands == 2);
            try {
                reader.read(() -> 3, () -> { throw new IllegalStateException("tray"); });
                throw new AssertionError();
            } catch (CompletionException e) {
                check("tray".equals(e.getCause().getMessage()));
            }
            var next = reader.read(() -> 5, () -> 6);
            check(next.board == 5 && next.hands == 6);
        }
    }
}
