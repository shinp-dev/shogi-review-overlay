package com.shinpstudio.shogireviewoverlay

/**
 * Explicit review input owns automatic observation and generation until settlement ends.
 * The scan worker reserves the input before it releases the scan busy flag; the
 * main thread must not invalidate or claim an automatic frame during that reservation.
 */
internal class QuestReviewTurnGate<T : Any> {
    @Volatile var pending: T? = null
        private set

    @Synchronized
    fun reserve(attempt: T, current: () -> Boolean): Boolean {
        if (pending != null || !current()) return false
        pending = attempt
        return true
    }

    @Synchronized
    fun release(attempt: T): Boolean {
        if (pending !== attempt) return false
        pending = null
        return true
    }

    @Synchronized
    fun clear() { pending = null }

    @Synchronized
    fun automatic(action: () -> Unit): Boolean {
        if (pending != null) return false
        action()
        return true
    }
}
