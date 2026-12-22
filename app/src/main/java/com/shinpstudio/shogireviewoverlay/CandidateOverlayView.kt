package com.shinpstudio.shogireviewoverlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import android.view.WindowManager
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

data class OverlayCandidate(val move: ShogiMove, val label: String, val score: Int, val observed: Boolean = false)

class CandidateOverlayView(context: Context) : View(context) {
    private var candidates: List<OverlayCandidate> = emptyList()
    private var uncertainSquares = intArrayOf()
    private var uncertainDx = 0
    private var uncertainDy = 0

    fun setUncertainSquares(squares: IntArray, dx: Int, dy: Int) {
        uncertainSquares = squares.filter { it in 0..80 }.distinct().toIntArray()
        uncertainDx = dx
        uncertainDy = dy
        invalidate()
    }
    private var handCrops: List<HandCropBox> = emptyList()
    fun setHandCrops(boxes: List<HandCropBox>) {
        handCrops = boxes
        invalidate()
    }

    private fun drawHandCrops(canvas: Canvas) {
        if (handCrops.isEmpty()) return
        val location = IntArray(2)
        getLocationOnScreen(location)
        // Capture pixels use full-display origin. Subtract the view's screen
        // origin rather than adding the board's correction a second time.
        canvas.save()
        canvas.translate(-location[0].toFloat(), -location[1].toFloat())
        for (box in handCrops.sortedBy { when (it.kind) { "tray" -> 0; "slot" -> 1; "piece", "counted-piece" -> 2; "badge" -> 3; else -> 4 } }) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(if (box.kind == "tray") 2f else if (box.kind == "digit") 1.7f else 1f)
            paint.color = when (box.kind) {
                "badge", "digit" -> 0xFFFFD740.toInt()
                "slot" -> 0xB040E080.toInt()
                else -> 0xFF40E080.toInt()
            }
            canvas.drawRect(box.left.toFloat(), box.top.toFloat(), box.right.toFloat(), box.bottom.toFloat(), paint)
        }
        for (box in handCrops) {
            if (box.label.isEmpty()) continue
            paint.style = Paint.Style.FILL
            paint.typeface = Typeface.DEFAULT_BOLD
            paint.textSize = dp(9f)
            if (box.kind == "counted-piece") {
                val padding = dp(2f)
                val badgeWidth = paint.measureText(box.label) + padding * 2
                val metrics = paint.fontMetrics
                val badgeHeight = metrics.descent - metrics.ascent + padding
                val left = (box.right - badgeWidth - dp(1f)).coerceAtLeast(location[0].toFloat())
                var bottom = box.bottom - dp(1f)
                // If the original red number occupies this corner, put the summary
                // just above it, still aligned with the right edge of the piece.
                val digit = handCrops.filter {
                    it.kind == "digit" && it.left < left + badgeWidth && it.right > left &&
                        it.top < bottom && it.bottom > bottom - badgeHeight
                }.minByOrNull { it.top }
                if (digit != null) bottom = digit.top - dp(1f)
                bottom = bottom.coerceAtLeast(location[1] + badgeHeight)
                paint.color = 0xF0FFFFFF.toInt()
                canvas.drawRoundRect(left, bottom - badgeHeight, left + badgeWidth, bottom,
                    dp(3f), dp(3f), paint)
                paint.color = 0xFF18212B.toInt()
                canvas.drawText(box.label, left + padding, bottom - padding / 2 - metrics.descent, paint)
                continue
            }
            val countLabel = box.kind == "badge" || box.kind == "digit"
            val w = paint.measureText(box.label) + dp(2f)
            val x = if (!countLabel) box.left.toFloat()
                    else if (box.right + dp(3f) + w <= location[0] + width) box.right + dp(3f)
                    else (box.left - dp(3f) - w).coerceAtLeast(location[0].toFloat())
            val y = if (countLabel) maxOf(box.top + paint.textSize, location[1] + paint.textSize)
                    else box.bottom.toFloat()
            paint.color = 0xE51F2630.toInt()
            canvas.drawRect(x, y - paint.textSize, x + w, y + dp(2f), paint)
            paint.color = if (countLabel) 0xFFFFD740.toInt() else Color.WHITE
            canvas.drawText(box.label, x + dp(1f), y, paint)
        }
        canvas.restore()
        paint.style = Paint.Style.FILL
    }

    private var recognizedPieces: List<String> = emptyList()
    private var recognizedDx = 0
    private var recognizedDy = 0
    fun setRecognizedPieces(labels: List<String>, dx: Int, dy: Int) {
        recognizedPieces = labels.take(81)
        recognizedDx = dx
        recognizedDy = dy
        invalidate()
    }

    private fun drawRecognizedPieces(canvas: Canvas) {
        val board = OverlaySettings.board(context).pixels(width, height).apply {
            offset(recognizedDx.toFloat(), recognizedDy.toFloat())
        }
        val cw = board.width() / 9f
        val ch = board.height() / 9f
        paint.style = Paint.Style.FILL
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = min(dp(10f), min(cw, ch) * .24f)
        for ((index, glyph) in recognizedPieces.withIndex()) {
            if (glyph.isEmpty()) continue
            val x = board.left + (index % 9) * cw + dp(2f)
            val y = board.top + (index / 9 + 1) * ch - dp(2f)
            paint.color = 0xE51F2630.toInt()
            canvas.drawRoundRect(x, y - paint.textSize - dp(2f), x + paint.measureText(glyph) + dp(3f), y + dp(1f), dp(2f), dp(2f), paint)
            paint.color = if (glyph.startsWith("↑")) Color.WHITE else 0xFFFFD080.toInt()
            canvas.drawText(glyph, x + dp(1f), y - dp(1f), paint)
        }
    }

    private var diagnostic = false
    private var capturingFrame = false
    private var overlayVisible = true
    private var probeBitmap: Bitmap? = null
    private val probeBounds = Rect()
    private var probeDirty = true

    /** Hide every annotation without changing the window or its capture geometry. */
    internal fun setOverlayVisible(visible: Boolean) {
        if (overlayVisible == visible) return
        overlayVisible = visible
        invalidate()
    }

    fun setCapturingFrame(active: Boolean) {
        if (capturingFrame == active) return
        capturingFrame = active
        invalidate()
    }

    fun setDiagnostic(enabled: Boolean) {
        diagnostic = enabled
        invalidate()
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val colors = intArrayOf(
        Color.rgb(45, 198, 86),
        Color.rgb(39, 125, 230),
        Color.rgb(255, 153, 43)
    )
    private val density = resources.displayMetrics.density

    private var labPresentation: LabPresentation? = null
    private var labDrawValid: (() -> Boolean)? = null
    internal fun setCandidates(newCandidates: List<OverlayCandidate>,
                               presentation: LabPresentation? = null,
                               drawValid: (() -> Boolean)? = null) {
        candidates = newCandidates.take(3)
        labPresentation = presentation
        labDrawValid = drawValid
        probeDirty = true
        invalidate()
    }

    private fun dp(value: Float): Float = density * value

    private fun point(rect: RectF, index: Int): PointF =
        PointF(
            rect.left + (index % 9 + 0.5f) * rect.width() / 9f,
            rect.top + (index / 9 + 0.5f) * rect.height() / 9f
        )

    private fun drawCandidate(canvas: Canvas, board: RectF, index: Int, entry: OverlayCandidate) {
        val color = if (entry.observed) 0xFFFF9F43.toInt() else colors[if (candidates.firstOrNull()?.observed == true) index - 1 else index]
        val to = point(board, entry.move.to)
        val cw = board.width() / 9f
        val ch = board.height() / 9f
        val inset = dp(2f)
        val rect = RectF(
            to.x - cw / 2 + inset, to.y - ch / 2 + inset,
            to.x + cw / 2 - inset, to.y + ch / 2 - inset
        )
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(52, Color.red(color), Color.green(color), Color.blue(color))
        canvas.drawRoundRect(rect, dp(3f), dp(3f), paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(2.5f)
        paint.color = color
        canvas.drawRoundRect(rect, dp(3f), dp(3f), paint)
        paint.style = Paint.Style.FILL

        if (entry.observed || OverlaySettings.showArrows(context)) {
            val from = entry.move.from?.let { point(board, it) }
            if (from != null) {
                val dx = to.x - from.x
                val dy = to.y - from.y
                val len = kotlin.math.hypot(dx, dy)
                if (len > dp(4f)) {
                    val ux = dx / len
                    val uy = dy / len
                    val ex = to.x - ux * min(cw, ch) * 0.25f
                    val ey = to.y - uy * min(cw, ch) * 0.25f
                    paint.style = Paint.Style.STROKE
                    paint.strokeCap = Paint.Cap.ROUND
                    paint.strokeWidth = dp(5f)
                    paint.color = 0xB0000000.toInt()
                    canvas.drawLine(from.x, from.y, ex, ey, paint)
                    paint.strokeWidth = dp(3f)
                    paint.color = color
                    canvas.drawLine(from.x, from.y, ex, ey, paint)
                    paint.style = Paint.Style.FILL
                    val angle = atan2(uy, ux)
                    val size = dp(10f)
                    val path = Path().apply {
                        moveTo(to.x, to.y)
                        lineTo(
                            ex - size * cos(angle - 0.7f),
                            ey - size * sin(angle - 0.7f)
                        )
                        lineTo(
                            ex - size * cos(angle + 0.7f),
                            ey - size * sin(angle + 0.7f)
                        )
                        close()
                    }
                    canvas.drawPath(path, paint)
                }
            } else {
                // Drops have no origin square on the board: highlight target only.
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = dp(3f)
                paint.color = color
                canvas.drawCircle(to.x, to.y, min(cw, ch) * 0.33f, paint)
                paint.style = Paint.Style.FILL
            }
        }
    }

    private fun drawPanel(canvas: Canvas, board: RectF): Boolean {
        if (!OverlaySettings.showPanel(context)) return false
        val sp = OverlaySettings.fontSp(context)
        val lineHeight = dp(29f)
        val panelHeight = lineHeight * candidates.size + dp(10f)
        val panelWidth = min(board.width() * 0.76f, dp(360f))
        val left = (board.right - panelWidth).coerceAtLeast(0f)
        val upperTray = OverlaySettings.handFrame(context, true).pixels(width, height)
        val lowerTray = OverlaySettings.handFrame(context, false).pixels(width, height)
        val below = maxOf(board.bottom, lowerTray.bottom) + dp(9f)
        val above = minOf(board.top, upperTray.top) - dp(9f) - panelHeight
        // Never fall back to drawing move text over the board or either hand.
        val top = when {
            below + panelHeight <= height - dp(8f) -> below
            above >= dp(8f) -> above
            else -> return false
        }

        paint.style = Paint.Style.FILL
        paint.color = 0xE5212731.toInt()
        canvas.drawRoundRect(
            left, top, left + panelWidth, top + panelHeight, dp(12f), dp(12f), paint
        )
        val fontSize = sp * resources.displayMetrics.scaledDensity
        candidates.forEachIndexed { i, item ->
            val rowY = top + dp(10f) + i * lineHeight + lineHeight * 0.6f
            paint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
            paint.textSize = fontSize
            val rowColor = if (item.observed) 0xFFFF9F43.toInt()
                else colors[if (candidates.firstOrNull()?.observed == true) i - 1 else i]
            paint.color = rowColor
            canvas.drawText(if (item.observed) "●" else (i + 1).toString(), left + dp(10f), rowY, paint)
            paint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            paint.color = Color.WHITE
            canvas.drawText(item.label, left + dp(31f), rowY, paint)

            if (item.observed) return@forEachIndexed
            val value = formatEngineScore(item.score)
            paint.color = rowColor
            val valueWidth = paint.measureText(value)
            canvas.drawText(value, left + panelWidth - valueWidth - dp(12f), rowY, paint)
        }
        return RectF(canvas.clipBounds).contains(left, top, left + panelWidth, top + panelHeight)
    }

    private fun drawBoardFrame(canvas: Canvas, board: RectF) {
        // Keep the outline on the board perimeter. Recognition samples the
        // interior of each square and the holding trays outside the board.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(2.2f)
        paint.color = 0xFF40E080.toInt()
        canvas.drawRect(board, paint)
        paint.style = Paint.Style.FILL
    }

    private fun drawUncertainSquares(canvas: Canvas) {
        if (uncertainSquares.isEmpty()) return
        // Use the rejected scan's offset, not the last accepted alignment.
        // Keep the saved calibration and green outline unchanged.
        val board = OverlaySettings.board(context).pixels(width, height).apply {
            offset(uncertainDx.toFloat(), uncertainDy.toFloat())
        }
        val cw = board.width() / 9f
        val ch = board.height() / 9f
        val inset = dp(2f).coerceAtMost(min(cw, ch) / 4f)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(3f)
        paint.color = Color.RED
        for (index in uncertainSquares) {
            val center = point(board, index)
            canvas.drawRect(center.x - cw / 2 + inset, center.y - ch / 2 + inset,
                center.x + cw / 2 - inset, center.y + ch / 2 - inset, paint)
        }
        paint.style = Paint.Style.FILL
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        probeDirty = true
        if (!drawOverlay(canvas) || !isShown || windowVisibility != VISIBLE) return
        val rendered = labPresentation ?: return
        if (labDrawValid?.invoke() != true) return
        val count = candidates.size
        rendered.run.markDrawn(rendered.stage, count, android.os.SystemClock.elapsedRealtime())?.let {
            android.util.Log.i("ShogiLabAB", "event=overlay_draw stage=${rendered.stage.name.lowercase()}" +
                " source=${rendered.run.source.name.lowercase()} run_id=${rendered.run.generation}" +
                " budget_ms=${rendered.run.budgetMs} accepted_to_draw_ms=$it count=$count")
        }
    }

    // Draw into a transparent board-sized bitmap so the probe can account for
    // annotations at exactly the same coordinates as the visible overlay.
    internal fun probeOverlay(boardOnScreen: RectF): ((Int, Int) -> Int)? {
        if (!overlayVisible || capturingFrame) return null
        val location = IntArray(2)
        getLocationOnScreen(location)
        val area = Rect()
        boardOnScreen.roundOut(area)
        area.offset(-location[0], -location[1])
        if (!area.intersect(0, 0, width, height)) return null
        val bitmap = probeBitmap?.takeIf { it.width == area.width() && it.height == area.height() }
            ?: Bitmap.createBitmap(area.width(), area.height(), Bitmap.Config.ARGB_8888).also {
                probeBitmap?.recycle()
                probeBitmap = it
                probeDirty = true
            }
        if (labPresentation != null && labDrawValid?.invoke() != true) probeDirty = true
        if (probeDirty || area != probeBounds) {
            bitmap.eraseColor(Color.TRANSPARENT)
            val canvas = Canvas(bitmap)
            canvas.translate(-area.left.toFloat(), -area.top.toFloat())
            drawOverlay(canvas)
            probeBounds.set(area)
            probeDirty = false
        }
        val left = location[0] + area.left
        val top = location[1] + area.top
        val windowAlpha = (layoutParams as? WindowManager.LayoutParams)?.alpha ?: 1f
        return { x, y ->
            val px = x - left
            val py = y - top
            if (px in 0 until bitmap.width && py in 0 until bitmap.height) {
                val pixel = bitmap.getPixel(px, py)
                val alpha = ((pixel ushr 24) * windowAlpha).roundToInt()
                (alpha shl 24) or (pixel and 0x00FFFFFF)
            } else 0
        }
    }

    override fun onDetachedFromWindow() {
        probeBitmap?.recycle()
        probeBitmap = null
        super.onDetachedFromWindow()
    }

    private fun drawOverlay(canvas: Canvas): Boolean {
        if (!overlayVisible || width <= 0 || height <= 0) return false
        val board = OverlaySettings.displayBoard(context, width, height)
        val canDraw = !capturingFrame && candidates.isNotEmpty() &&
            (labPresentation == null || labDrawValid?.invoke() == true) &&
            board.width() > 0 && board.height() > 0 && RectF.intersects(board, RectF(canvas.clipBounds))
        var allActuallyDrawn = false
        if (canDraw) {
            val clip = RectF(canvas.clipBounds)
            candidates.withIndex().reversed().forEach { (i, entry) -> drawCandidate(canvas, board, i, entry) }
            val completePanel = drawPanel(canvas, board)
            // Overlapping target highlights alone do not demonstrate three visibly distinct results.
            val allTargets = candidates.map { it.move.to }.distinct().let { squares ->
                squares.size == candidates.size && squares.all { idx ->
                    val center = point(board, idx)
                    clip.contains(center.x, center.y)
                }
            }
            allActuallyDrawn = completePanel || allTargets
            if (labPresentation?.stage == LabStage.PREVIEW) {
                val y = (board.top + dp(4f)).coerceIn(0f, (height - dp(28f)).coerceAtLeast(0f))
                val x = (board.left + dp(4f)).coerceIn(0f, (width - dp(54f)).coerceAtLeast(0f))
                paint.style = Paint.Style.FILL
                paint.color = 0xEE735011.toInt()
                canvas.drawRoundRect(x, y, x + dp(46f), y + dp(23f), dp(5f), dp(5f), paint)
                paint.color = Color.WHITE
                paint.typeface = Typeface.DEFAULT_BOLD
                paint.textSize = dp(12f)
                canvas.drawText("暫定", x + dp(10f), y + dp(16f), paint)
            }
        }
        // DNN uses the full pixels, including tray boundaries: hide all ink during capture.
        if (!capturingFrame || !OverlaySettings.useV8(context)) drawBoardFrame(canvas, board)
        if (!capturingFrame && OverlaySettings.useV8(context)) {
            drawBoardFrame(canvas, OverlaySettings.handFrame(context, true).pixels(width,height))
            drawBoardFrame(canvas, OverlaySettings.handFrame(context, false).pixels(width,height))
        }
        // Never let diagnostic ink contaminate the next captured frame.
        if (!capturingFrame) {
            drawUncertainSquares(canvas)
            drawRecognizedPieces(canvas)
            drawHandCrops(canvas)
        }
        if (diagnostic && !capturingFrame) {
            // Diagnostic mode separates WindowManager visibility from board
            // recognition. This banner must appear even with zero moves.
            val top = (board.top - dp(36f)).coerceAtLeast(dp(2f))
            val left = board.left.coerceAtLeast(dp(2f))
            paint.style = Paint.Style.FILL
            paint.color = 0xE5212731.toInt()
            canvas.drawRoundRect(left, top, left + dp(190f),
                top + dp(30f), dp(7f), dp(7f), paint)
            paint.color = Color.WHITE
            paint.typeface = Typeface.DEFAULT_BOLD
            paint.textSize = dp(13f)
            canvas.drawText("枠表示テスト：起動中", left + dp(8f),
                top + dp(21f), paint)
        }
        return allActuallyDrawn
    }
}
