package com.shinpstudio.shogireviewoverlay;

/** Per-press elapsed times only. No images, positions or moves. Never controls dispatch. */
final class ReviewTiming {
    private final long start;
    private long boundary;
    private String phase = "取得";
    private final StringBuilder durations = new StringBuilder();
    private String report;
    private String source = "";

    private long preflightMs = -1;

    synchronized void preflightWait(long ms) {
        if (report == null) preflightMs = Math.max(0, ms);
    }

    synchronized void source(String name) {
        if (report == null) source = "　" + name;
    }

    ReviewTiming(long startedAt) {
        start = boundary = startedAt;
    }

    synchronized void next(String name, long at) {
        if (report != null || at < boundary) return;
        if (durations.length() > 0) durations.append("・");
        durations.append(phase).append(' ').append(at - boundary);
        phase = name;
        boundary = at;
    }

    synchronized String finish(long at, QuestReviewTurn.End result, int observations) {
        if (report != null) return report;
        long end = Math.max(at, boundary);
        next("", end);
        String outcome = switch (result) {
            case ANALYZED -> "解析のみ";
            case CONFIRMED -> "着手確認済";
            case UNCONFIRMED -> "着手未確認";
            case FRAME_TIMEOUT, SCAN_TIMEOUT -> "時間切れ";
            case INPUT_FAILED -> "入力失敗";
            case CANCELLED -> "中止";
        };
        String count = observations > 0 ? "（撮影要求" + observations + "回）" :
            result == QuestReviewTurn.End.CONFIRMED ? "（画面共有で確認）" : "";
        if (preflightMs >= 0) count += "　入力準備のうち撮影待ち " + preflightMs;
        report = "直前の操作　" + (end - start) + "ms　" + outcome + source + "\n" + durations + count + "　単位 ms";
        return report;
    }
}
