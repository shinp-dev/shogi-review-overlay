package com.shinpstudio.shogireviewoverlay;

import java.util.function.Consumer;

/**
 * One explicit press, confined to the main looper. The worker only posts events.
 * A turn is never reused. No transition from observation can request another gesture.
 */
public final class QuestReviewTurn {
    interface Timer {
        long now();
        void post(Runnable task, long delayMs);
        void remove(Runnable task);
    }

    enum End { ANALYZED, CONFIRMED, CANCELLED, FRAME_TIMEOUT, SCAN_TIMEOUT, INPUT_FAILED, UNCONFIRMED }
    private enum Phase { START, FRAME, SCAN, PRECHECK, GESTURE, WAIT, SNAPSHOT, VERIFY, DONE }

    private static final long FRAME_MS = 950;
    private static final long FIRST_SAMPLE_MS = 200;
    private static final long STABLE_MS = 300;
    private static final long SNAPSHOT_MS = 850;
    private final Timer timer;
    private final boolean oneMove;
    private final Consumer<End> onEnd;
    private Phase phase = Phase.START;
    private long deadline;
    private long settleMs;
    private Consumer<Sample> requestSnapshot;
    private int sequence;
    // Identity of the latest eligible first observation. Never shared between turns.
    private Sample candidate;
    private long snapshotDeadline;
    private long frameDeadline;
    private final Runnable frameTimeout = () -> finish(End.FRAME_TIMEOUT);
    private final Runnable expire = this::expire;
    private final Runnable poll = this::poll;
    private final Runnable missing = () -> sampled(new Sample(sequence), null, 0);
    private Stability evidence;

    QuestReviewTurn(Timer timer, boolean oneMove, Consumer<End> onEnd) {
        this.timer = timer;
        this.oneMove = oneMove;
        this.onEnd = onEnd;
        // The frame timeout stops when the bitmap is copied. Bound the whole worker too.
        limit(oneMove ? 10_000 : 40_000);
    }

    private void limit(long ms) {
        timer.remove(expire);
        deadline = timer.now() + ms;
        timer.post(expire, ms);
    }

    private void expire() {
        if (phase == Phase.START || phase == Phase.FRAME || phase == Phase.SCAN) finish(End.SCAN_TIMEOUT);
        else if (phase == Phase.PRECHECK || phase == Phase.GESTURE) finish(End.INPUT_FAILED);
        else finish(End.UNCONFIRMED);
    }

    // Handler timers can run late. Check elapsed time also at each async boundary.
    private boolean in(Phase expected) {
        if (phase != expected) return false;
        if (timer.now() < deadline) return true;
        expire();
        return false;
    }

    private void finish(End result) {
        if (phase == Phase.DONE) return;
        phase = Phase.DONE;
        timer.remove(frameTimeout);
        timer.remove(expire);
        timer.remove(poll);
        timer.remove(missing);
        requestSnapshot = null;
        candidate = null;
        onEnd.accept(result);
    }

    void cancel() { finish(End.CANCELLED); }

    boolean beginFrame() {
        if (!in(Phase.START)) return false;
        phase = Phase.FRAME;
        frameDeadline = timer.now() + FRAME_MS;
        timer.post(frameTimeout, FRAME_MS);
        return true;
    }

    boolean awaitingFrame() {
        if (!in(Phase.FRAME)) return false;
        if (timer.now() < frameDeadline) return true;
        finish(End.FRAME_TIMEOUT);
        return false;
    }

    boolean acceptFrame() {
        if (!awaitingFrame()) return false;
        timer.remove(frameTimeout);
        phase = Phase.SCAN;
        return true;
    }

    // Exactly one worker result may offer the optional handoff to input.
    void analysisReady(Runnable handle) {
        if (!in(Phase.SCAN)) return;
        try {
            handle.run();
        } finally {
            if (in(Phase.SCAN)) finish(End.ANALYZED);
        }
    }

    boolean beginInput(String before, boolean promotion, Consumer<Sample> snapshot) {
        if (!oneMove || !in(Phase.SCAN)) return false;
        phase = Phase.PRECHECK;
        evidence = new Stability(before);
        requestSnapshot = snapshot;
        settleMs = promotion ? 12_000 : 4_500;
        limit(2_000);
        return true;
    }

    boolean claimGesture() {
        if (!in(Phase.PRECHECK)) return false;
        phase = Phase.GESTURE;
        return true;
    }

    void inputCompleted(boolean dispatched) {
        if (!dispatched && (phase == Phase.PRECHECK || phase == Phase.GESTURE)) {
            finish(End.INPUT_FAILED);
        } else if (dispatched && in(Phase.GESTURE)) {
            limit(settleMs);
            again();
        }
    }

    private void again() {
        phase = Phase.WAIT;
        timer.post(poll, sequence == 0 ? FIRST_SAMPLE_MS : STABLE_MS);
    }

    private void poll() {
        if (!in(Phase.WAIT)) return;
        phase = Phase.SNAPSHOT;
        ++sequence;
        snapshotDeadline = timer.now() + SNAPSHOT_MS;
        // Arm before requesting the screenshot: failure can be synchronous or silent.
        timer.post(missing, SNAPSHOT_MS);
        requestSnapshot.accept(new Sample(sequence));
    }

    // Read-only port for the verifier. No gesture, analysis or new input APIs.
    public final class Sample {
        final int id;
        private Sample predecessor;
        private Sample(int id) { this.id = id; }
        boolean awaiting() { return QuestReviewTurn.this.awaiting(id); }
        boolean sampled(String stamp, long token) { return QuestReviewTurn.this.sampled(this, stamp, token); }
        boolean mayPrepare() { return candidate == this && phase == Phase.WAIT; }
        boolean confirms(Sample prior) { return prior != null && predecessor == prior; }
        void verified(boolean matches) { QuestReviewTurn.this.verified(id, matches); }
        void cancel() { if (id == sequence) QuestReviewTurn.this.cancel(); }
    }

    private boolean awaiting(int id) {
        return id == sequence && in(Phase.SNAPSHOT);
    }

    // Only a stable pair may enter VERIFY. Speculation never advances the turn.
    private boolean sampled(Sample sample, String stamp, long token) {
        if (!awaiting(sample.id)) return false;
        timer.remove(missing);
        Sample prior = candidate;
        candidate = null;
        long now = timer.now();
        if (now >= snapshotDeadline || stamp == null) {
            evidence.reject();
        } else if (evidence.observe(stamp, now, token)) {
            // A duplicate or failed request between the observations loses the fast path.
            sample.predecessor = prior;
            phase = Phase.VERIFY;
            return true;
        } else if (evidence.isFirst(now, token)) {
            candidate = sample;
        }
        again();
        return false;
    }

    private void verified(int id, boolean matches) {
        if (id != sequence || !in(Phase.VERIFY)) return;
        if (matches) finish(End.CONFIRMED);
        else {
            evidence.reject();
            again();
        }
    }

    /** Two distinct, ordered screenshots of the changed window, at least 300 ms apart. */
    static final class Stability {
        private final String before;
        private String prior;
        private long firstAt;
        private long lastAt = Long.MIN_VALUE;
        private long lastToken = Long.MIN_VALUE;

        Stability(String before) { this.before = before; }

        void reject() { prior = null; }
        boolean isFirst(long now, long token) {
            return prior != null && firstAt == now && lastAt == now && lastToken == token;
        }

        boolean observe(String stamp, long at, long token) {
            if (at <= lastAt || token <= lastToken) return false;
            lastAt = at;
            lastToken = token;
            if (stamp == null || stamp.equals(before)) {
                reject();
                return false;
            }
            if (!stamp.equals(prior)) {
                prior = stamp;
                firstAt = at;
                return false;
            }
            return at - firstAt >= STABLE_MS;
        }
    }
}
