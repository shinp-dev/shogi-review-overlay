package com.shinpstudio.shogireviewoverlay;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * One frame at a time, owned by the serial recognition worker. Only detached
 * tray pixels and the tray models go to the helper. Never share a Bitmap or
 * return control to the next frame while either inference is still running.
 */
final class QuestFrameReader implements AutoCloseable {
    private final ExecutorService trays = Executors.newSingleThreadExecutor(r ->
        new Thread(r, "quest-trays"));

    static final class Reading<B, H> {
        final B board;
        final H hands;

        Reading(B board, H hands) {
            this.board = board;
            this.hands = hands;
        }
    }

    <B, H> Reading<B, H> read(Supplier<B> board, Supplier<H> hands) {
        CompletableFuture<H> task = CompletableFuture.supplyAsync(hands, trays);
        B cells;
        try {
            cells = board.get();
        } catch (RuntimeException | Error primary) {
            // Cancellation alone cannot stop a native model. Join before cleanup.
            try { task.join(); }
            catch (CompletionException secondary) { primary.addSuppressed(secondary); }
            throw primary;
        }
        return new Reading<>(cells, task.join());
    }

    @Override public void close() {
        trays.shutdown();
    }
}
