package com.shinpstudio.shogireviewoverlay;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

import org.junit.Test;
import static com.shinpstudio.shogireviewoverlay.QuestReviewTurn.End.*;

/** Virtual time, no sleeps or Android mocks. The real controller owns every scheduled event. */
public class QuestReviewTurnTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static final class Clock implements QuestReviewTurn.Timer {
        private record Event(long at, Runnable task) {}
        private final PriorityQueue<Event> queue = new PriorityQueue<>(Comparator.comparingLong(Event::at));
        long time;
        public long now() { return time; }
        public void post(Runnable task, long delay) { queue.add(new Event(time + delay, task)); }
        public void remove(Runnable task) { queue.removeIf(event -> event.task == task); }
        void advance(long ms) {
            long until = time + ms;
            while (!queue.isEmpty() && queue.peek().at <= until) {
                Event e = queue.remove();
                time = e.at;
                e.task.run();
            }
            time = until;
        }
    }

    private final Clock clock = new Clock();
    private final List<QuestReviewTurn.End> ends = new ArrayList<>();
    private final List<QuestReviewTurn.Sample> snapshots = new ArrayList<>();
    private QuestReviewTurn turn = new QuestReviewTurn(clock, true, ends::add);

    private void frame() {
        check(!turn.acceptFrame()); // a retained image before attachment
        check(turn.beginFrame());
        check(!turn.beginFrame());
        check(turn.acceptFrame());
        check(!turn.acceptFrame()); // a queued duplicate during analysis
    }

    private void moved(boolean promotion) {
        frame();
        turn.analysisReady(() -> check(turn.beginInput("before", promotion, snapshots::add)));
        turn.analysisReady(() -> { throw new AssertionError("duplicate handoff"); });
        check(turn.claimGesture());
        check(!turn.claimGesture());
        turn.inputCompleted(true);
        check(!turn.beginInput("before", promotion, snapshots::add));
        check(ends.isEmpty());
    }

    private boolean take(String stamp, long token) {
        int count = snapshots.size();
        clock.advance(360);
        check(snapshots.size() == count + 1);
        return snapshots.get(count).sampled(stamp, token);
    }

    private void ended(QuestReviewTurn.End result) {
        check(ends.equals(List.of(result)));
        check(clock.queue.isEmpty());
        check(!turn.claimGesture());
        turn.cancel();
        turn.analysisReady(() -> {});
        turn.inputCompleted(true);
        clock.advance(60_000);
        check(ends.size() == 1 && clock.queue.isEmpty());
    }

    @Test public void animationThenTwoIndependentFrames() {
        moved(false);
        check(!take("effect", 1));
        check(!take("after", 2));
        check(take("after", 3));
        snapshots.get(2).verified(true);
        ended(CONFIRMED);
    }

    @Test public void lostCallbackDoesNotStopFurtherPollsOrAcceptLateEvidence() {
        moved(false);
        check(!take("effect", 1));
        clock.advance(360); // request 2: no callback
        clock.advance(850 + 360);
        check(snapshots.size() == 3 && snapshots.get(2).id == 3);
        check(!snapshots.get(1).sampled("after", 99)); // would poison later timestamps
        check(!snapshots.get(2).sampled("after", 3));
        check(!snapshots.get(2).sampled("after", 4));
        check(take("after", 4));
        snapshots.get(3).verified(true);
        ended(CONFIRMED);
    }

    @Test public void acquisitionFailureBreaksContinuityAndRetries() {
        moved(false);
        check(!take("after", 1));
        check(!take(null, 0));
        check(!take("after", 2));
        check(take("after", 3));
        snapshots.get(3).verified(true);
        ended(CONFIRMED);
    }

    @Test public void silentSnapshotsStopAtNormalDeadline() {
        moved(false);
        clock.advance(4499);
        check(ends.isEmpty() && snapshots.size() >= 3);
        clock.advance(1);
        ended(UNCONFIRMED);
    }

    @Test public void continuousEffectNeverConfirms() {
        moved(false);
        for (int i = 1; i <= 12; i++) check(!take("effect" + i, i));
        clock.advance(180);
        ended(UNCONFIRMED);
    }

    @Test public void retainedOrOutOfOrderFrameIsNotNewEvidence() {
        moved(false);
        check(!take("before", 1));
        check(!take("after", 3));
        check(!take("after", 3));
        check(!take("after", 2));
        check(take("after", 4));
        snapshots.get(4).verified(true);
        ended(CONFIRMED);
    }

    @Test public void mismatchOrRecognitionErrorNeedsTwoNewScreenshots() {
        moved(false);
        check(!take("after", 1));
        check(take("after", 2));
        snapshots.get(1).verified(false);
        check(!take("after", 3));
        check(take("after", 4));
        snapshots.get(1).verified(true);
        check(ends.isEmpty());
        snapshots.get(3).verified(true);
        ended(CONFIRMED);
    }

    @Test public void lateVerificationCannotBeatADelayedHandler() {
        moved(false);
        check(!take("after", 1));
        check(take("after", 2));
        clock.time = 4500; // deadline runnable has not run
        snapshots.get(1).verified(true);
        ended(UNCONFIRMED);
    }

    @Test public void stalledVerificationHasAnIndependentDeadline() {
        moved(false);
        check(!take("after", 1));
        check(take("after", 2));
        clock.advance(4500);
        snapshots.get(1).verified(true);
        ended(UNCONFIRMED);
    }

    @Test public void manualPromotionGetsTwelveSecondsWithoutAdditionalGesture() {
        moved(true);
        clock.advance(11999);
        check(!turn.claimGesture() && ends.isEmpty());
        clock.advance(1);
        ended(UNCONFIRMED);
    }

    @Test public void preflightSilenceCannotDispatchLater() {
        frame();
        check(turn.beginInput("before", false, snapshots::add));
        clock.advance(2000);
        check(snapshots.isEmpty());
        ended(INPUT_FAILED);
    }

    @Test public void lostGestureCompletionIsNeverReplayed() {
        frame();
        check(turn.beginInput("before", false, snapshots::add));
        check(turn.claimGesture());
        clock.advance(2000);
        turn.inputCompleted(true);
        check(snapshots.isEmpty());
        ended(INPUT_FAILED);
    }

    @Test public void failedGestureDoesNotStartVerification() {
        frame();
        check(turn.beginInput("before", false, snapshots::add));
        check(turn.claimGesture());
        turn.inputCompleted(false);
        ended(INPUT_FAILED);
        check(snapshots.isEmpty());
    }

    @Test public void uncheckedAnalysisCannotReserveInput() {
        turn.cancel();
        ends.clear();
        turn = new QuestReviewTurn(clock, false, ends::add);
        frame();
        check(!turn.beginInput("before", false, snapshots::add));
        turn.analysisReady(() -> {});
        ended(ANALYZED);
    }

    @Test public void engineExceptionBeforeInputReleasesOnWorkerFinally() {
        frame();
        try {
            turn.analysisReady(() -> { throw new IllegalStateException("engine"); });
            throw new AssertionError();
        } catch (IllegalStateException expected) {
            check("engine".equals(expected.getMessage()));
        }
        ended(ANALYZED);
    }

    @Test public void scanTimeoutIgnoresLateEngineResult() {
        frame();
        clock.advance(10_000);
        check(!turn.beginInput("before", false, snapshots::add));
        ended(SCAN_TIMEOUT);
    }

    @Test public void revisionChangeCannotReleaseNextTurn() {
        moved(false);
        clock.advance(360);
        QuestReviewTurn stale = turn;
        var old = snapshots.get(0);
        stale.cancel();
        check(ends.equals(List.of(CANCELLED)));
        ends.clear();
        snapshots.clear();
        turn = new QuestReviewTurn(clock, true, ends::add);
        moved(false);
        clock.advance(360);
        check(!old.sampled("after", 1));
        old.verified(true);
        stale.analysisReady(() -> { throw new AssertionError(); });
        check(ends.isEmpty() && snapshots.get(0).awaiting());
        check(!snapshots.get(0).sampled("after", 2));
        check(take("after", 3));
        snapshots.get(1).verified(true);
        ended(CONFIRMED);
    }

    @Test public void cancelDuringAnalysisRejectsALateReservation() {
        frame();
        turn.cancel();
        check(!turn.beginInput("before", false, snapshots::add));
        ended(CANCELLED);
    }

    @Test public void missingNewFrameTimesOutAndCannotUseRetainedImage() {
        check(!turn.acceptFrame());
        check(turn.beginFrame());
        clock.advance(950);
        check(!turn.acceptFrame());
        turn.analysisReady(() -> { throw new AssertionError(); });
        ended(FRAME_TIMEOUT);
    }

    @Test public void rapidSuccessiveRequestsEachNeedTheirOwnFrameAndPermit() {
        for (int press = 0; press < 200; press++) {
            if (press > 0) turn = new QuestReviewTurn(clock, true, ends::add);
            moved(false);
            check(!take("after", 1));
            check(take("after", 2));
            snapshots.get(1).verified(true);
            check(ends.equals(List.of(CONFIRMED)));
            check(!turn.claimGesture() && clock.queue.isEmpty());
            snapshots.clear();
            ends.clear();
        }
    }

    @Test public void uncheckedWorkerAlsoHasABound() {
        turn.cancel();
        ends.clear();
        turn = new QuestReviewTurn(clock, false, ends::add);
        frame();
        clock.advance(40_000);
        ended(SCAN_TIMEOUT);
    }

    @Test public void callbacksOutOfOrderCannotQueueASecondGesture() {
        var random = new java.util.Random(0x441);
        for (int round = 0; round < 2000; round++) {
            if (round > 0) turn = new QuestReviewTurn(clock, true, ends::add);
            moved(random.nextBoolean());
            for (int event = 0; event < 40 && ends.isEmpty(); event++) {
                clock.advance(random.nextInt(650));
                check(!turn.claimGesture());
                check(!turn.beginInput("before", false, snapshots::add));
                if (snapshots.isEmpty()) continue;
                var sample = snapshots.get(random.nextInt(snapshots.size()));
                switch (random.nextInt(8)) {
                    case 0 -> sample.sampled(null, 0);
                    case 1 -> sample.sampled("effect-" + event, event);
                    case 2 -> sample.sampled("after", 1);
                    case 3 -> sample.verified(false);
                    case 4 -> turn.inputCompleted(true);
                    case 5 -> { if (random.nextInt(10) == 0) turn.cancel(); }
                    default -> {
                        if (sample.sampled("after", event)) sample.verified(random.nextBoolean());
                        else sample.sampled("after", event);
                    }
                }
            }
            clock.advance(12_000);
            check(ends.size() == 1 && clock.queue.isEmpty());
            check(!turn.claimGesture());
            snapshots.clear();
            ends.clear();
        }
    }
}
