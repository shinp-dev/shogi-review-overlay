package com.shinpstudio.shogireviewoverlay;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class CaptureLeaseTest {
    @Test public void stopDuringCopyDefersReleaseInImageThenReaderOrder() {
        var events = new ArrayList<String>();
        var reader = CaptureLease.<AutoCloseable>own(() -> events.add("reader"));
        var image = reader.<AutoCloseable>child(() -> events.add("image"));
        var copy = image.retain();
        var source = reader.get();
        if (!reader.owns(source)) throw new AssertionError();
        image.close();
        reader.close();
        if (reader.owns(source) || !events.isEmpty() || copy.get() == null) throw new AssertionError();
        copy.close();
        copy.close();
        if (!events.equals(List.of("image", "reader"))) throw new AssertionError(events);
    }

    @Test public void finishingCopyPreservesTheLatestFrameAndItsIdentity() {
        var released = new AtomicInteger();
        var reader = CaptureLease.<AutoCloseable>own(released::incrementAndGet);
        var first = reader.<AutoCloseable>child(released::incrementAndGet);
        try (var copy = first.retain()) {
            if (!first.owns(copy.get())) throw new AssertionError();
        }
        if (released.get() != 0) throw new AssertionError();
        var next = reader.<AutoCloseable>child(released::incrementAndGet);
        first.close();
        if (released.get() != 1 || next.get() == null) throw new AssertionError();
        next.close();
        reader.close();
        if (released.get() != 3) throw new AssertionError();
    }

    @Test public void copyFailureAndDuplicateCloseCannotLeakOrResurrectAFrame() {
        var released = new AtomicInteger();
        var reader = CaptureLease.<AutoCloseable>own(released::incrementAndGet);
        var image = reader.<AutoCloseable>child(released::incrementAndGet);
        try (var copy = image.retain()) {
            image.close();
            reader.close();
            throw new IllegalArgumentException("simulated copy failure");
        } catch (IllegalArgumentException expected) { /* normal error path */ }
        image.close();
        if (released.get() != 2) throw new AssertionError();
        try { image.retain(); throw new AssertionError(); }
        catch (IllegalStateException expected) { /* cannot be reacquired */ }
    }

    @Test public void concurrentReleaseClosesBothResourcesExactlyOnce() throws Exception {
        for (int i = 0; i < 100; i++) {
            var count = new AtomicInteger();
            var reader = CaptureLease.<AutoCloseable>own(count::incrementAndGet);
            var image = reader.<AutoCloseable>child(count::incrementAndGet);
            var copy = image.retain();
            var go = new CountDownLatch(1);
            var worker = new Thread(() -> {
                try { go.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
                copy.close();
            });
            worker.start();
            go.countDown();
            image.close();
            reader.close();
            worker.join();
            if (count.get() != 2) throw new AssertionError();
        }
    }
}
