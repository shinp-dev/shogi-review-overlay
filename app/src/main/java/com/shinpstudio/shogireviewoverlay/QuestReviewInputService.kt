package com.shinpstudio.shogireviewoverlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.roundToInt

/** Optional, explicitly OS-enabled. Never handles input on a playing board. */
class QuestReviewInputService : AccessibilityService() {
    internal data class Witness(val id: Int, val bounds: Rect)
    internal data class Ticket(val owner: QuestReviewInputService, val window: Witness,
                               val board: Rect, val regions: List<Rect>, val stamp: String, val at: Long)

    companion object {
        @Volatile private var service: QuestReviewInputService? = null
        internal fun connected(): Boolean = service != null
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
            val stamp = fingerprint(frame, regions) ?: return null
            return Ticket(owner, window, board, regions, stamp, SystemClock.elapsedRealtime())
        }

        internal fun fingerprint(bitmap: Bitmap, areas: List<Rect>): String? {
            if (areas.any { it.isEmpty || !Rect(0, 0, bitmap.width, bitmap.height).contains(it) }) return null
            val dig = MessageDigest.getInstance("SHA-256")
            val row = IntArray(areas.maxOf { it.width() })
            val bytes = ByteBuffer.allocate(row.size * 4)
            for (area in areas) for (y in area.top until area.bottom) {
                bitmap.getPixels(row, 0, area.width(), area.left, y, area.width(), 1)
                bytes.clear()
                for (x in 0 until area.width()) bytes.putInt(row[x] and 0xffffff)
                dig.update(bytes.array(), 0, bytes.position())
            }
            return dig.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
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
    internal fun snapshot(ticket: Ticket, result: (Bitmap?, Long) -> Unit) {
        if (Build.VERSION.SDK_INT < 34 || service !== this || reviewWindow() != ticket.window) {
            result(null, 0L); return
        }
        runCatching {
            takeScreenshotOfWindow(ticket.window.id, mainExecutor, object : TakeScreenshotCallback {
                override fun onFailure(errorCode: Int) = result(null, 0L)
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val handle = screenshot.hardwareBuffer
                    val copy = try {
                        Bitmap.wrapHardwareBuffer(handle, screenshot.colorSpace)?.let { hw ->
                            try { hw.copy(Bitmap.Config.ARGB_8888, false) } finally { hw.recycle() }
                        }
                    } finally { handle.close() }
                    if (reviewWindow() != ticket.window) { copy?.recycle(); result(null, 0L) }
                    else result(copy, screenshot.timestamp)
                }
            })
        }.onFailure { result(null, 0L) }
    }

    internal fun tryMove(ticket: Ticket, position: ShogiPosition, move: ShogiMove, handCrops: List<HandCropBox>, stillCurrent: () -> Boolean, report: (String) -> Unit, complete: (Boolean) -> Unit) {
        fun fail(reason: String) { report(reason); complete(false) }
        if (Build.VERSION.SDK_INT < 34 || service !== this || ticket.owner !== this) { complete(false); return }
        if (SystemClock.elapsedRealtime() - ticket.at !in 0..8000 || !stillCurrent() || reviewWindow() != ticket.window) { fail("検討画面が切り替わりました"); return }
        val legal = ShogiRules.legalMoves(position)
        if (move !in legal || move.from == move.to) { complete(false); return }
        val source = move.from
        val drop = if (source == null) {
            val tray = ticket.regions[if (position.turn == Side.WHITE) 1 else 2]
            QuestReviewInputPlan.dropBox(position, move, handCrops,
                HandCropBox(tray.left, tray.top, tray.right, tray.bottom, "tray"))
                ?: run { fail("持ち駒の位置が確定できません"); return }
        } else null
        val screenshotRequested = SystemClock.elapsedRealtime()
        runCatching {
            takeScreenshotOfWindow(ticket.window.id, mainExecutor, object : TakeScreenshotCallback {
                override fun onFailure(errorCode: Int) = fail("入力直前の画面を取得できません（$errorCode）")
                override fun onSuccess(result: ScreenshotResult) {
                    val handle = result.hardwareBuffer
                    val copy = try {
                        Bitmap.wrapHardwareBuffer(handle, result.colorSpace)?.let { hw ->
                            try { hw.copy(Bitmap.Config.ARGB_8888, false) } finally { hw.recycle() }
                        }
                    } finally { handle.close() } ?: run { complete(false); return }
                    val same = try {
                        copy.width == ticket.window.bounds.width() &&
                        copy.height == ticket.window.bounds.height() &&
                        fingerprint(copy, ticket.regions) == ticket.stamp
                    } finally { copy.recycle() }
                    if (!same) { fail("解析時と入力直前の盤面が一致しません"); return }; if (service !== this@QuestReviewInputService || !stillCurrent() ||
                        SystemClock.elapsedRealtime() - screenshotRequested !in 0..420 ||
                        reviewWindow() != ticket.window) { complete(false); return }
                    fun squareCenter(square: Int): Pair<Float,Float> =
                        (ticket.board.left + (square % 9 + .5f) * ticket.board.width() / 9) to
                            (ticket.board.top + (square / 9 + .5f) * ticket.board.height() / 9)
                    fun tap(point: Pair<Float,Float>, start: Long): GestureDescription.StrokeDescription {
                        return GestureDescription.StrokeDescription(Path().apply { moveTo(point.first, point.second) }, start, 38)
                    }
                    val sourcePoint = if (source != null) squareCenter(source) else
                        requireNotNull(drop).let { (it.left + it.right) / 2f to (it.top + it.bottom) / 2f }
                    // Input is one atomic gesture request, with no retries or background follow-up.
                    val started = dispatchGesture(GestureDescription.Builder().addStroke(tap(sourcePoint, 0))
                        .addStroke(tap(squareCenter(move.to), 105)).build(), object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) = complete(true)
                        override fun onCancelled(gestureDescription: GestureDescription?) = complete(false)
                    }, null); if (!started) fail("端末が入力を受け付けませんでした")
                }
            })
        }.onFailure { complete(false) }
    }
}
