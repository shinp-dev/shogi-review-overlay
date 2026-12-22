package com.shinpstudio.shogireviewoverlay;

/**
 * Main looper only, shared by preflight and verification across button presses.
 * AOSP rejects same-window requests at intervals <= 333 ms. The service only
 * checks one focused Quest window, so a single uptime clock covers all calls.
 */
final class QuestScreenshotPacer {
    private static final long INTERVAL_MS = 340;
    private long next;

    // A delayed attempt does not reserve a slot. Recheck the turn before retrying.
    long acquireOrDelay(long uptimeMs) {
        if (uptimeMs < next) return next - uptimeMs;
        next = uptimeMs + INTERVAL_MS;
        return 0;
    }
}
