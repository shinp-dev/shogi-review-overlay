package com.shinpstudio.shogireviewoverlay;

import org.junit.Test;
import static com.shinpstudio.shogireviewoverlay.QuestReviewTurn.End.*;

public class ReviewTimingTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    @Test public void inactiveTimeIncludesPreflightGestureAndSettlementExactlyOnce() {
        var timing = new ReviewTiming(100);
        timing.next("認識", 145);
        timing.next("解析", 246);
        timing.source("先読み（相手2位）");
        timing.next("入力準備", 546);
        timing.next("タップ", 576);
        timing.next("確認", 690);
        var result = timing.finish(1040, CONFIRMED, 1);
        check(result.contains("940ms") && result.contains("着手確認済"));
        check(result.contains("取得 45・認識 101・解析 300・入力準備 30・タップ 114・確認 350"));
        check(result.contains("撮影要求1回"));
        check(result.contains("先読み（相手2位）"));
    }

    @Test public void timeoutCannotBeOverwrittenByLateRecognition() {
        var timing = new ReviewTiming(300);
        timing.next("認識", 350);
        var timeout = timing.finish(10300, SCAN_TIMEOUT, 0);
        timing.next("解析", 10301);
        check(timeout.contains("時間切れ") && timeout.contains("認識 9950"));
        check(timeout.equals(timing.finish(10500, CONFIRMED, 1)));
    }

    @Test public void analysisOnlyHasNoFictitiousGesture() {
        var timing = new ReviewTiming(0);
        timing.next("認識", 50);
        timing.next("解析", 150);
        var text = timing.finish(450, ANALYZED, 0);
        check(text.contains("解析のみ") && text.contains("解析 300") &&
            !text.contains("タップ") && !text.contains("撮影要求"));
    }

    @Test public void reportsProjectionAndTheWaitInsidePreflightWithoutDoubleCounting() {
        var timing = new ReviewTiming(0);
        timing.next("入力準備", 80);
        timing.preflightWait(240);
        timing.next("タップ", 340);
        var report = timing.finish(824, CONFIRMED, 0);
        check(report.contains("824ms") && report.contains("入力準備 260"));
        check(report.contains("撮影待ち 240") && report.contains("画面共有で確認"));
        check(!report.contains("撮影要求"));
        check(!new ReviewTiming(0).finish(100, UNCONFIRMED, 0).contains("画面共有で確認"));
    }
}
