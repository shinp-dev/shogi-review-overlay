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
    private enum Phase { START, FRAME, SCAN, PRECHECK, GESTURE, WAIT, RECHECK, SNAPSHOT, VERIFY, DONE }

    private static final long FRAME_MS = 950;
    private static final long PROBE_MS = 50;
    private static final long FIRST_SAMPLE_MS = 200;
    private static final long STABLE_MS = 300;
    // A slow surface change must not consume the normal window retry budget.
    private static final long RECHECK_MS = 90;
    private static final long SNAPSHOT_MS = 850;
    // Shared by turns in one capture service, main looper only. A device
    // that cannot refresh a static board should not pay a timeout per press.
    static final class RefreshPolicy {
        private long retryAt;
        boolean available(long now) { return now >= retryAt; }
        void defer(long now) { retryAt = now + 5_000; }
    }

    private final RefreshPolicy refreshPolicy;
    private final Timer timer;
    private final boolean oneMove;
    private final Consumer<End> onEnd;
    private Phase phase = Phase.START;
    private long deadline;
    private boolean promotion;
    private long beforeDispatch;
    private Runnable probe;
    private Projection projected;
    private Consumer<Sample> requestSnapshot;
    private int sequence;
    // Identity of the latest eligible first observation. Never shared between turns.
    private Sample candidate;
    private long snapshotDeadline;
    private long frameDeadline;
    private final Runnable frameTimeout = () -> finish(End.FRAME_TIMEOUT);
    private final Runnable expire = this::expire;
    private final Runnable poll = this::poll;
    private final Runnable windowFallback = () -> {
        if (in(Phase.RECHECK)) pollWindow();
    };
    private final Runnable missing = () -> sampled(new Sample(sequence), null, 0);
    private Stability evidence;

    QuestReviewTurn(Timer timer, boolean oneMove, Consumer<End> onEnd) {
        this(timer, oneMove, new RefreshPolicy(), onEnd);
    }

    QuestReviewTurn(Timer timer, boolean oneMove, RefreshPolicy refreshPolicy, Consumer<End> onEnd) {
        this.refreshPolicy = refreshPolicy;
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
        timer.remove(windowFallback);
        timer.remove(missing);
        if (probe != null) timer.remove(probe);
        probe = null;
        projected = null;
        requestSnapshot = null;
        candidate = null;
        onEnd.accept(result);
    }

    int snapshotCount() { return sequence; }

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
        this.promotion = promotion;
        limit(2_000);
        return true;
    }

    boolean claimGesture() { return claimGesture(0); }

    // The selected app can redraw before the completion callback. The last
    // frame before sending the gesture is the only safe lower bound we need.
    boolean claimGesture(long projectionTime) {
        if (!in(Phase.PRECHECK)) return false;
        beforeDispatch = projectionTime;
        phase = Phase.GESTURE;
        return true;
    }

    void inputCompleted(boolean dispatched) {
        inputCompleted(dispatched, 0, null);
    }

    void inputCompleted(boolean dispatched, long preflightToken, Consumer<Projection> read) {
        if (!dispatched && (phase == Phase.PRECHECK || phase == Phase.GESTURE)) {
            finish(End.INPUT_FAILED);
        } else if (dispatched && in(Phase.GESTURE)) {
            limit(promotion ? 12_000 : 4_500);
            if (preflightToken > 0) evidence.lastToken = preflightToken;
            long firstPoll = timer.now() + FIRST_SAMPLE_MS;
            // The normal poll is already armed even if the optional read never replies.
            again();
            if (promotion || beforeDispatch <= 0 || preflightToken <= 0 || read == null) return;
            probe = () -> {
                probe = null;
                if (sequence == 0 && in(Phase.WAIT) && timer.now() < firstPoll)
                    read.accept(new Projection(firstPoll));
            };
            timer.post(probe, PROBE_MS);
        }
    }

    // A direct, expected reading can provide the first observation. Compare
    // timestamps only within one source, never across the two capture APIs.
    public final class Projection {
        private final long observedAt = timer.now();
        private final long firstPoll;
        private String stamp;
        private long frameNanos;
        private Consumer<Recheck> refresh;

        private Projection(long firstPoll) {
            this.firstPoll = firstPoll;
        }

        boolean canRead(long frameTime) {
            return frameTime > beforeDispatch && sequence == 0 && projected == null &&
                in(Phase.WAIT) && timer.now() < firstPoll;
        }

        boolean offer(String key, long frameTime) {
            return offer(key, frameTime, null);
        }

        boolean offer(String key, long frameTime, Consumer<Recheck> refresh) {
            if (key == null || key.equals(evidence.before) || !canRead(frameTime)) return false;
            stamp = key;
            frameNanos = frameTime;
            this.refresh = refresh;
            projected = this;
            timer.remove(poll);
            timer.post(poll, Math.max(0, observedAt + STABLE_MS - timer.now()));
            return true;
        }

        private boolean confirms(String key, long at, long token) {
            return token > evidence.lastToken && at - observedAt >= STABLE_MS && stamp.equals(key);
        }
    }

    private void again() {
        phase = Phase.WAIT;
        timer.post(poll, sequence == 0 ? FIRST_SAMPLE_MS : STABLE_MS);
    }

    private void poll() {
        if (!in(Phase.WAIT)) return;
        if (projected == null || projected.refresh == null || !refreshPolicy.available(timer.now())) {
            pollWindow();
            return;
        }
        phase = Phase.RECHECK;
        Recheck check = new Recheck(projected);
        timer.post(windowFallback, RECHECK_MS);
        try {
            projected.refresh.accept(check);
        } catch (RuntimeException error) {
            check.unavailable();
        }
    }

    // One new reader attachment, one result, no reference to an input action.
    // A timed-out callback cannot enter the independent window path a second time.
    public final class Recheck {
        private final Projection first;
        private final long until = timer.now() + RECHECK_MS;

        private Recheck(Projection first) { this.first = first; }

        boolean awaiting() {
            if (!in(Phase.RECHECK)) return false;
            if (timer.now() < until) return true;
            unavailable();
            return false;
        }

        void unavailable() {
            if (!in(Phase.RECHECK)) return;
            timer.remove(windowFallback);
            pollWindow();
        }

        void complete(String key, long frameNanos, Runnable onMatch) {
            if (!awaiting()) return;
            if (key == null || !first.stamp.equals(key)) {
                // A changed image breaks continuity. Require two new window samples.
                projected = null;
                unavailable();
                return;
            }
            if (frameNanos <= first.frameNanos || timer.now() - first.observedAt < STABLE_MS ||
                    frameNanos - first.frameNanos < STABLE_MS * 1_000_000L) {
                unavailable();
                return;
            }
            timer.remove(windowFallback);
            onMatch.run();
            finish(End.CONFIRMED);
        }
    }

    private void pollWindow() {
        if (phase == Phase.RECHECK) refreshPolicy.defer(timer.now());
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
        private boolean fromProjection;
        boolean confirmsProjection() { return fromProjection; }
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
        Projection early = projected;
        projected = null;
        long now = timer.now();
        if (now >= snapshotDeadline || stamp == null) {
            evidence.reject();
        } else if (early != null && early.confirms(stamp, now, token)) {
            evidence.lastToken = token;
            sample.fromProjection = true;
            phase = Phase.VERIFY;
            return true;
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
