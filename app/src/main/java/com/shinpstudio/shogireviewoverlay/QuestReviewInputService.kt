package com.shinpstudio.shogireviewoverlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** Callback transfers exclusive ownership of the software bitmap to its receiver. */
internal class QuestWindowShot(val bitmap: Bitmap, val stamp: String, val token: Long)

/** For explicitly armed post-game review. Quest focus is not proof of review mode. */
class QuestReviewInputService : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())
    private val pacer = QuestScreenshotPacer()

    internal data class Witness(val id: Int, val bounds: Rect)
    internal data class Ticket(val owner: QuestReviewInputService, val window: Witness,
                               val board: Rect, val regions: List<Rect>, val at: Long)

    companion object {
        @Volatile private var service: QuestReviewInputService? = null
        internal fun connected(): Boolean = service != null
        // Shared across reconnects so even a late hardware-buffer callback can run and close it.
        private val copies = Executors.newSingleThreadExecutor { task -> Thread(task, "quest-window-copy") }
        private const val QUEST = "fm.wars.shogiquest"

        internal fun begin(frame: Bitmap, geometry: BoardRect, hands: Pair<BoardRect, BoardRect>?): Ticket? {
            if (Build.VERSION.SDK_INT < 34 || hands == null) return null
            val owner = service ?: return null
            val window = owner.reviewWindow() ?: return null
            // MediaProjection app-window shares full display coordinates only in this case.
            if (window.bounds != Rect(0, 0, frame.width, frame.height)) return null
            fun region(r: BoardRect): Rect = r.pixels(frame.width, frame.height).let {
                Rect(it.left.roundToInt(), it.top.roundToInt(), it.right.roundToInt(), it.bottom.roundToInt())
            }
            val board = region(geometry)
            val regions = listOf(board, region(hands.first), region(hands.second))
            return Ticket(owner, window, board, regions, SystemClock.elapsedRealtime())
        }
    }

    override fun onServiceConnected() { service = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit
    override fun onDestroy() {
        if (service === this) service = null
        super.onDestroy()
    }

    private fun reviewWindow(): Witness? {
        val root = rootInActiveWindow ?: return null
        if (root.packageName?.toString() != QUEST) return null
        val window = windows.firstOrNull { it.isActive && it.isFocused && it.id == root.windowId &&
            it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION &&
            it.displayId == Display.DEFAULT_DISPLAY } ?: return null
        // The user explicitly arms one analysis on the post-game review board.
        // Verify the focused Quest app and unchanged window/board, not rendered text.
        val bounds = Rect().also(window::getBoundsInScreen)
        if (bounds.left != 0 || bounds.top != 0 || bounds.width() <= 0 || bounds.height() <= bounds.width()) return null
        return Witness(window.id, bounds)
    }

    private fun stillFocused(ticket: Ticket): Boolean = Build.VERSION.SDK_INT >= 34 &&
        service === this && ticket.owner === this &&
        runCatching { reviewWindow() == ticket.window }.getOrDefault(false)

    /** One delivery per request, including synchronous errors and buffer-copy failures. */
    internal fun snapshot(ticket: Ticket, current: () -> Boolean, result: (QuestWindowShot?) -> Unit) {
        if (Build.VERSION.SDK_INT < 34 || !current() || !stillFocused(ticket)) {
            result(null)
            return
        }
        val delay = pacer.acquireOrDelay(SystemClock.uptimeMillis())
        if (delay > 0) {
            // The existing preflight and sample deadlines include this delay.
            main.postDelayed({ snapshot(ticket, current, result) }, delay)
            return
        }
        var delivered = false
        fun deliver(shot: QuestWindowShot?) {
            if (delivered) { shot?.bitmap?.recycle(); return }
            delivered = true
            if (shot == null || !stillFocused(ticket)) {
                shot?.bitmap?.recycle()
                result(null)
            } else result(shot)
        }
        try {
            takeScreenshotOfWindow(ticket.window.id, copies, object : TakeScreenshotCallback {
                override fun onFailure(errorCode: Int) {
                    android.util.Log.w("ShogiReviewOneMove", "window capture failed code=$errorCode")
                    mainExecutor.execute { deliver(null) }
                }

                override fun onSuccess(screenshot: ScreenshotResult) {
                    // No window or view access here. Focus is rechecked on delivery.
                    val shot = try {
                        val copy = screenshot.hardwareBuffer.use { buffer ->
                            Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)?.let { hw ->
                                try { hw.copy(Bitmap.Config.ARGB_8888, false) } finally { hw.recycle() }
                            }
                        }
                        copy?.let { stampCopy(it, ticket, screenshot.timestamp) }
                    } catch (error: Exception) {
                        android.util.Log.w("ShogiReviewOneMove", "window copy failed", error)
                        null
                    }
                    mainExecutor.execute { deliver(shot) }
                }
            })
        } catch (error: Exception) {
            android.util.Log.w("ShogiReviewOneMove", "window request failed", error)
            deliver(null)
        }
    }

    private fun stampCopy(copy: Bitmap, ticket: Ticket, token: Long): QuestWindowShot? {
        var transferred = false
        try {
            if (copy.width != ticket.window.bounds.width() || copy.height != ticket.window.bounds.height()) return null
            val stamp = QuestCaptureFingerprint.bitmap(copy, ticket.regions) ?: return null
            return QuestWindowShot(copy, stamp, token).also { transferred = true }
        } finally {
            if (!transferred) copy.recycle()
        }
    }

    internal fun tryMove(
        ticket: Ticket, originalStamp: String, suggestion: ReviewAnalysis.Suggestion,
        stillCurrent: () -> Boolean, claimGesture: () -> Boolean, report: (String) -> Unit,
        complete: (Boolean) -> Unit,
    ) {
        fun fail(reason: String) {
            try { if (stillCurrent()) report(reason) } finally { complete(false) }
        }
        if (SystemClock.elapsedRealtime() - ticket.at !in 0..8000 || !stillCurrent() || !stillFocused(ticket)) {
            fail("検討画面が切り替わりました")
            return
        }
        val (position, move, handCrops, expected, legal) = suggestion
        if (move !in legal || expected.isEmpty() || move.from == move.to) { complete(false); return }
        val source = move.from
        val drop = if (source == null) {
            val tray = ticket.regions[if (position.turn == Side.WHITE) 1 else 2]
            QuestReviewInputPlan.dropBox(position, move, handCrops,
                HandCropBox(tray.left, tray.top, tray.right, tray.bottom, "tray"))
                ?: run { fail("持ち駒の位置が確定できません"); return }
        } else null
        val screenshotRequested = SystemClock.elapsedRealtime()
        snapshot(ticket, stillCurrent) { shot ->
            if (shot == null) { fail("入力直前の画面を取得できません"); return@snapshot }
            // No retry or tolerance before dispatch. The main looper owns the last focus/time checks.
            shot.bitmap.recycle()
            val same = shot.stamp == originalStamp
            if (!same) { fail("解析時と入力直前の盤面が一致しません"); return@snapshot }
            if (!stillFocused(ticket) || SystemClock.elapsedRealtime() - screenshotRequested !in 0..420 ||
                !stillCurrent() || !claimGesture()) { complete(false); return@snapshot }
            fun squareCenter(square: Int): Pair<Float,Float> =
                (ticket.board.left + (square % 9 + .5f) * ticket.board.width() / 9) to
                (ticket.board.top + (square / 9 + .5f) * ticket.board.height() / 9)
            fun tap(point: Pair<Float,Float>, start: Long): GestureDescription.StrokeDescription =
                GestureDescription.StrokeDescription(Path().apply { moveTo(point.first, point.second) }, start, 38)
            val sourcePoint = if (source != null) squareCenter(source) else
                requireNotNull(drop).let { (it.left + it.right) / 2f to (it.top + it.bottom) / 2f }
            val started = try {
                dispatchGesture(GestureDescription.Builder().addStroke(tap(sourcePoint, 0))
                    .addStroke(tap(squareCenter(move.to), 105)).build(), object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) = complete(true)
                    override fun onCancelled(gestureDescription: GestureDescription?) = complete(false)
                }, null)
            } catch (_: Exception) { false }
            if (!started) fail("端末が入力を受け付けませんでした")
        }
    }
}
