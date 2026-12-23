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
    private final QuestReviewTurn.RefreshPolicy policy = new QuestReviewTurn.RefreshPolicy();
    private QuestReviewTurn turn = new QuestReviewTurn(clock, true, policy, ends::add);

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
        clock.advance(count == 0 ? 200 : 300);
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
        clock.advance(300); // request 2: no callback
        clock.advance(850 + 300);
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
        for (int i = 1; i <= 15; i++) check(!take("effect" + i, i));
        clock.advance(100);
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
        clock.advance(200);
        QuestReviewTurn stale = turn;
        var old = snapshots.get(0);
        stale.cancel();
        check(ends.equals(List.of(CANCELLED)));
        ends.clear();
        snapshots.clear();
        turn = new QuestReviewTurn(clock, true, ends::add);
        moved(false);
        clock.advance(200);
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

    @Test public void controllerWaits200Then300BeforeImageVerification() {
        moved(false);
        clock.advance(199);
        check(snapshots.isEmpty());
        clock.advance(1);
        var first = snapshots.get(0);
        check(!first.sampled("after", 1000) && first.mayPrepare());
        first.verified(true);
        clock.advance(299);
        check(snapshots.size() == 1 && ends.isEmpty());
        clock.advance(1);
        var second = snapshots.get(1);
        check(second.sampled("after", 1300) && second.confirms(first));
        check(clock.time == 500 && ends.isEmpty() && !second.mayPrepare());
        second.verified(true);
        ended(CONFIRMED);
    }

    @Test public void changedEffectRejectsThePreparedBoard() {
        moved(false);
        check(!take("effect", 1));
        var effect = snapshots.get(0);
        check(effect.mayPrepare());
        check(!take("after", 2));
        var after = snapshots.get(1);
        check(after.mayPrepare() && !after.confirms(effect));
        check(take("after", 3));
        var stable = snapshots.get(2);
        check(!stable.confirms(effect) && stable.confirms(after));
        effect.verified(true);
        check(ends.isEmpty());
        stable.verified(true);
        ended(CONFIRMED);
    }

    @Test public void duplicateAndPreMoveFramesCannotSupplyPreparedEvidence() {
        moved(false);
        check(!take("before", 1));
        check(!snapshots.get(0).mayPrepare());
        check(!take("after", 2));
        var first = snapshots.get(1);
        check(!take("after", 2));
        check(!snapshots.get(2).mayPrepare());
        check(take("after", 3));
        var stable = snapshots.get(3);
        check(!stable.confirms(first) && !stable.confirms(snapshots.get(2)));
        stable.verified(true);
        ended(CONFIRMED);
    }

    @Test public void slowFirstReplyDoesNotShortenStabilityWindow() {
        moved(false);
        clock.advance(200 + 170);
        check(!snapshots.get(0).sampled("after", 5));
        clock.advance(299);
        check(snapshots.size() == 1);
        clock.advance(1);
        check(snapshots.get(1).sampled("after", 6));
        snapshots.get(1).verified(true);
        ended(CONFIRMED);
    }

    @Test public void missingSnapshotDiscardsSpeculationAndLateReply() {
        moved(false);
        check(!take("after", 1));
        var old = snapshots.get(0);
        clock.advance(300 + 850);
        check(!snapshots.get(1).sampled("after", 2));
        check(!take("after", 3));
        check(take("after", 4));
        var stable = snapshots.get(3);
        check(!stable.confirms(old) && stable.confirms(snapshots.get(2)));
        stable.verified(true);
        ended(CONFIRMED);
    }

    @Test public void fastRepliesRespectAndroidWindowIntervalAndNextPress() {
        var pacer = new QuestScreenshotPacer();
        // Preflight followed by the 143 ms drop gesture, then a zero-latency pair.
        check(pacer.acquireOrDelay(0) == 0);
        clock.advance(143);
        moved(false);
        clock.advance(200);
        check(pacer.acquireOrDelay(clock.now()) == 0);
        var first = snapshots.get(0);
        check(!first.sampled("after", clock.now()));
        clock.advance(300);
        long delay = pacer.acquireOrDelay(clock.now());
        check(delay == 40);
        clock.advance(delay);
        check(pacer.acquireOrDelay(clock.now()) == 0);
        var second = snapshots.get(1);
        check(second.sampled("after", clock.now()) && second.confirms(first));
        check(clock.now() - 143 == 540);
        second.verified(true);
        check(pacer.acquireOrDelay(clock.now() + 333) == 7);
        check(pacer.acquireOrDelay(clock.now() + 340) == 0);
        ended(CONFIRMED);
    }

    @Test public void captureWorkOverlapsTheMinimumRequestInterval() {
        var pacer = new QuestScreenshotPacer();
        moved(false);
        clock.advance(200);
        check(pacer.acquireOrDelay(clock.now()) == 0);
        clock.advance(63);
        check(!snapshots.get(0).sampled("after", 200));
        clock.advance(300);
        check(pacer.acquireOrDelay(clock.now()) == 0);
        check(snapshots.get(1).sampled("after", 563));
        snapshots.get(1).verified(true);
        ended(CONFIRMED);
    }

    @Test public void rejectedPairAndNewTurnCannotReusePreparedObservation() {
        moved(false);
        check(!take("after", 1));
        var old = snapshots.get(0);
        check(take("after", 2));
        snapshots.get(1).verified(false);
        check(!take("after", 3));
        check(take("after", 4));
        check(!snapshots.get(3).confirms(old));
        snapshots.get(3).verified(true);
        ended(CONFIRMED);
        snapshots.clear();
        ends.clear();
        turn = new QuestReviewTurn(clock, true, ends::add);
        moved(false);
        check(!take("after", 1));
        check(take("after", 2));
        check(!snapshots.get(1).confirms(old));
        snapshots.get(1).verified(true);
        ended(CONFIRMED);
    }
    private final List<QuestReviewTurn.Projection> probes = new ArrayList<>();

    private void withProbe(boolean promotion, long token) {
        frame();
        turn.analysisReady(() -> check(turn.beginInput("before", promotion, snapshots::add)));
        check(turn.claimGesture(100));
        turn.inputCompleted(true, token, probes::add);
        check(!turn.claimGesture());
    }

    private QuestReviewTurn.Projection early() {
        withProbe(false, 77);
        clock.advance(49);
        check(probes.isEmpty());
        clock.advance(1);
        return probes.get(0);
    }

    @Test public void earlyPositionStillNeedsAnIndependentWindowAndFinalCheck() {
        var pacer = new QuestScreenshotPacer();
        check(pacer.acquireOrDelay(0) == 0);
        clock.advance(114);
        var probe = early();
        clock.advance(70); // copy and direct recognition overlap the stability interval
        check(probe.offer("after", 101));
        check(!probe.offer("after", 102));
        clock.advance(229);
        check(snapshots.isEmpty() && ends.isEmpty());
        clock.advance(1);
        check(clock.now() - 114 == 350 && pacer.acquireOrDelay(clock.now()) == 0);
        var window = snapshots.get(0);
        check(window.sampled("after", 78) && window.confirmsProjection());
        check(!turn.claimGesture() && ends.isEmpty());
        window.verified(true);
        check(pacer.acquireOrDelay(clock.now() + 339) == 1);
        ended(CONFIRMED);
    }

    @Test public void staleProjectionOrSlowReadKeepsOriginalWindowSchedule() {
        var probe = early();
        check(!probe.canRead(99));
        check(!probe.canRead(100));
        check(!probe.offer("after", 100));
        check(!probe.offer("after", 99));
        check(!probe.offer("before", 101));
        clock.advance(150);
        check(!probe.offer("after", 102));
        check(!snapshots.get(0).sampled("after", 78));
        check(take("after", 79) && !snapshots.get(1).confirmsProjection());
        snapshots.get(1).verified(true);
        ended(CONFIRMED);
    }

    @Test public void effectAfterProjectionNeedsAnotherWindow() {
        check(early().offer("effect", 101));
        clock.advance(300);
        check(!snapshots.get(0).sampled("after", 78));
        check(take("after", 79));
        check(!snapshots.get(1).confirmsProjection() && snapshots.get(1).confirms(snapshots.get(0)));
        snapshots.get(1).verified(true);
        ended(CONFIRMED);
    }

    @Test public void duplicatedPreflightCannotValidateProjection() {
        check(early().offer("after", 101));
        clock.advance(300);
        check(!snapshots.get(0).sampled("after", 77));
        check(!take("after", 76));
        check(!take("after", 78));
        check(take("after", 79));
        snapshots.get(3).verified(true);
        ended(CONFIRMED);
    }

    @Test public void lostFirstWindowDiscardsEarlyPosition() {
        check(early().offer("after", 101));
        clock.advance(300 + 850);
        check(!snapshots.get(0).sampled("after", 100));
        check(!take("after", 78));
        check(take("after", 79) && !snapshots.get(2).confirmsProjection());
        snapshots.get(2).verified(true);
        ended(CONFIRMED);
    }

    @Test public void finalProjectionChangedRequiresTwoNewObservations() {
        check(early().offer("after", 101));
        clock.advance(300);
        check(snapshots.get(0).sampled("after", 78));
        snapshots.get(0).verified(false);
        check(!take("after", 78));
        check(!take("after", 79));
        check(take("after", 80) && !snapshots.get(3).confirmsProjection());
        snapshots.get(3).verified(true);
        ended(CONFIRMED);
    }

    @Test public void cancellationInvalidatesPendingProjection() {
        var probe = early();
        turn.cancel();
        check(!probe.offer("after", 101));
        ended(CANCELLED);
    }

    @Test public void cancellationRemovesUnstartedProbe() {
        withProbe(false, 77);
        turn.cancel();
        ended(CANCELLED);
        check(probes.isEmpty());
    }

    @Test public void promotionRetainsOriginalDeadlineAndSkipsProjection() {
        withProbe(true, 77);
        clock.advance(11999);
        check(probes.isEmpty() && ends.isEmpty() && !snapshots.isEmpty());
        clock.advance(1);
        ended(UNCONFIRMED);
    }

    @Test public void missingPreflightTimestampDisablesEarlyPath() {
        withProbe(false, 0);
        check(!take("after", 1) && probes.isEmpty());
        check(take("after", 2));
        snapshots.get(1).verified(true);
        ended(CONFIRMED);
    }

    @Test public void redrawDuringGestureIsEligibleButCannotConfirmAlone() {
        frame();
        turn.analysisReady(() -> check(turn.beginInput("before", false, snapshots::add)));
        check(turn.claimGesture(100));
        clock.advance(76);
        long redraw = 101; // destination tap causes the one and only change
        clock.advance(38);
        check(!turn.claimGesture(redraw)); // duplicate may not overwrite the lower bound
        turn.inputCompleted(true, 9000, probes::add);
        clock.advance(50);
        var projection = probes.get(0);
        check(projection.canRead(redraw));
        check(projection.offer("after", redraw));
        clock.advance(299);
        check(ends.isEmpty() && snapshots.isEmpty());
        clock.advance(1);
        var window = snapshots.get(0);
        check(window.sampled("after", 9001) && window.confirmsProjection());
        check(ends.isEmpty());
        window.verified(true);
        ended(CONFIRMED);
    }

    @Test public void noDispatchBaselineUsesTwoWindowCaptures() {
        frame();
        turn.analysisReady(() -> check(turn.beginInput("before", false, snapshots::add)));
        check(turn.claimGesture(0));
        turn.inputCompleted(true, 9, probes::add);
        check(!take("after", 10) && probes.isEmpty());
        check(take("after", 11) && !snapshots.get(1).confirmsProjection());
        snapshots.get(1).verified(true);
        ended(CONFIRMED);
    }

    private static final long FIRST_FRAME = 1_000_000_000L;
    private static final long NEXT_FRAME = FIRST_FRAME + 300_000_000L;
    private final List<QuestReviewTurn.Recheck> refreshes = new ArrayList<>();
    private int matched;
    private QuestReviewTurn.Recheck refresh() {
        var probe = early();
        clock.advance(70); // recognition runs in parallel with the 300 ms stability interval
        check(probe.offer("after", FIRST_FRAME, refreshes::add));
        clock.advance(229);
        check(refreshes.isEmpty() && snapshots.isEmpty());
        clock.advance(1);
        check(refreshes.size() == 1 && snapshots.isEmpty() && !turn.claimGesture());
        return refreshes.get(0);
    }

    @Test public void newProjectionConfirmsOnlyOnceWithoutSpendingTheNextWindowSlot() {
        var pacer = new QuestScreenshotPacer();
        check(pacer.acquireOrDelay(clock.now()) == 0); // preflight
        clock.advance(20 + 114); // preflight copy and gesture
        var checkFrame = refresh();
        clock.advance(20);
        check(checkFrame.awaiting());
        checkFrame.complete("after", NEXT_FRAME, () -> matched++);
        checkFrame.complete("after", NEXT_FRAME + 1, () -> matched++);
        checkFrame.unavailable();
        check(matched == 1 && turn.snapshotCount() == 0 && snapshots.isEmpty());
        check(pacer.acquireOrDelay(clock.now() + 80) == 0);
        ended(CONFIRMED);
    }

    @Test public void repeatedBackwardsOrTooEarlyProjectionStillNeedsAnIndependentWindow() {
        for (long id : new long[]{FIRST_FRAME, FIRST_FRAME - 1, NEXT_FRAME - 1, 0, Long.MIN_VALUE}) {
            var trial = new QuestReviewTurnTest();
            var checkFrame = trial.refresh();
            checkFrame.complete("after", id, () -> { throw new AssertionError(); });
            check(trial.snapshots.size() == 1 && !checkFrame.awaiting());
            var window = trial.snapshots.get(0);
            check(window.sampled("after", 78) && window.confirmsProjection());
            window.verified(true);
            trial.ended(CONFIRMED);
        }
    }

    @Test public void animationOrUntrustedFinalImageRequiresTwoNewWindowSamples() {
        for (String key : new String[]{"effect", "before", null}) {
            var trial = new QuestReviewTurnTest();
            trial.refresh().complete(key, NEXT_FRAME, () -> { throw new AssertionError(); });
            check(!trial.snapshots.get(0).sampled("after", 78));
            check(trial.take("after", 79));
            trial.snapshots.get(1).verified(true);
            trial.ended(CONFIRMED);
        }
    }

    @Test public void silentRefreshArmsWindowWithItsOwnTimeoutAndRejectsLateFrames() {
        var checkFrame = refresh();
        clock.advance(89);
        check(snapshots.isEmpty());
        clock.advance(1);
        check(snapshots.size() == 1 && !checkFrame.awaiting());
        checkFrame.complete("after", NEXT_FRAME, () -> matched++);
        checkFrame.unavailable();
        check(matched == 0 && snapshots.size() == 1);
        clock.advance(850 + 300);
        check(!snapshots.get(0).sampled("after", 78));
        check(!snapshots.get(1).sampled("after", 79));
        check(take("after", 80));
        snapshots.get(2).verified(true);
        ended(CONFIRMED);
    }

    @Test public void lateCallbackCannotBeatDelayedTimeoutHandler() {
        var checkFrame = refresh();
        clock.time += 90;
        checkFrame.complete("after", NEXT_FRAME, () -> matched++);
        check(matched == 0 && snapshots.size() == 1);
        turn.cancel();
        ended(CANCELLED);
    }

    @Test public void failedReaderSwitchFallsBackImmediately() {
        check(early().offer("after", FIRST_FRAME, check -> { throw new IllegalStateException(); }));
        clock.advance(300);
        check(snapshots.size() == 1 && snapshots.get(0).sampled("after", 78));
        snapshots.get(0).verified(true);
        ended(CONFIRMED);
    }

    @Test public void changedGenerationInvalidatesRefreshAndBothTimers() {
        var checkFrame = refresh();
        turn.cancel();
        checkFrame.complete("after", NEXT_FRAME, () -> matched++);
        checkFrame.unavailable();
        check(matched == 0 && snapshots.isEmpty());
        ended(CANCELLED);
    }

    @Test public void silentRefreshAndSilentWindowsDoNotExtendTheGestureDeadline() {
        refresh();
        clock.advance(4_500 - 350 - 1);
        check(ends.isEmpty() && snapshots.size() > 1);
        clock.advance(1);
        ended(UNCONFIRMED);
    }

    @Test public void failedRefreshSkipsOnlyNewSurfaceRequestsDuringCooldown() {
        var checkFrame = refresh();
        checkFrame.unavailable();
        var failedAt = clock.now();
        check(!policy.available(failedAt + 4999) && policy.available(failedAt + 5000));
        var first = snapshots.get(0);
        check(first.sampled("after", 78));
        first.verified(true);
        check(ends.equals(List.of(CONFIRMED)) && clock.queue.isEmpty());

        probes.clear();
        snapshots.clear();
        ends.clear();
        turn = new QuestReviewTurn(clock, true, policy, ends::add);
        check(early().offer("after", FIRST_FRAME, c -> { throw new AssertionError(); }));
        clock.advance(300);
        var second = snapshots.get(0);
        check(second.sampled("after", 79) && second.confirmsProjection());
        second.verified(true);
        check(policy.available(failedAt + 5000));
        ended(CONFIRMED);
    }
}
