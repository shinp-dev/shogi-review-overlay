package com.shinpstudio.shogireviewoverlay

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log

/** Serial worker only. A preview or a fallback can be shown, but cannot initiate a gesture. */
internal class ReviewAnalysis(
    private val context: Context,
    private val recognizer: ShogiScreenRecognizer,
    private val engine: UsiEngine,
) {
    data class Suggestion(val position: ShogiPosition, val move: ShogiMove,
                          val handCrops: List<HandCropBox>, val expected: List<ShogiPosition>,
                          val legal: List<ShogiMove>, val decidedAt: Long)

    private data class TraceFrame(val revision: Long, val box: BoardRect, val frame: ShogiPosition, val at: Long)
    private data class TraceExpected(val revision: Long, val frame: ShogiPosition, val candidate: Candidate)

    private var activeTarget: ReviewTarget? = null
    private var stateRevision = -1L
    private var lastState: ShogiPosition? = null
    private var traceBefore: TraceFrame? = null
    private var traceExpected: TraceExpected? = null

    data class Query(
        val revision: Long, val generation: Long, val turn: Side, val motionOnly: Boolean,
        val oneMove: Boolean, val geometry: BoardRect, val hands: Pair<BoardRect, BoardRect>?,
        val skipReason: String, val lastSquare: Int?, val timing: ReviewTiming,
        val ready: ReviewForecast.Ready?, val verifiedTiles: Boolean,
    )

    fun analyze(
        bitmap: Bitmap, query: Query, current: () -> Boolean,
        publish: (Intent, LabPresentation?) -> Unit, onStatus: (String) -> Unit, onSkip: (String) -> Unit,
    ): Suggestion? {
        val (revision, generation, selectedTurn, motionOnly, oneMove, geometry, handFrames,
            skipReason, reviewLastSquare) = query
        fun sendResult(intent: Intent) {
            if (current()) publish(intent, null)
        }

        if (!current()) return null
        val selected = OverlaySettings.target(context)
        val sameCapture = activeTarget == selected && stateRevision == revision
        if (!sameCapture) {
            val targetChanged = activeTarget != selected
            activeTarget = selected
            stateRevision = revision
            this.lastState = null
            if (targetChanged) sendResult(Intent(context, OverlayService::class.java).apply {
                action = OverlayService.ACTION_CLEAR
            })
        }
        val prefs = OverlaySettings.preferences(context)
        fun status(text: String) {
            if (current()) onStatus(text)
        }
        // Every manual frame goes through recognition. Do not infer trays across
        // a gesture (including an unconfirmed or user-selected promotion).
        // The V8 cascade resamples all 81 tiles from this new frame. Only
        // byte-identical classifier inputs at unchanged geometry can skip inference.
        if (oneMove && sameCapture && query.verifiedTiles && skipReason.isEmpty())
            recognizer.clearCache(keepExactTiles = true)
        else recognizer.clearCache()
        if (oneMove) this.lastState = null
        val count = if (oneMove) 1 else OverlaySettings.count(context)
        val millis = LabEngines.thinkMillis(context)
        fun show(values: List<Candidate>, stage: LabStage, run: LabRun) {
            if (!current()) return
            val intent = Intent(context, OverlayService::class.java).apply {
                action = OverlayService.ACTION_UPDATE
                putStringArrayListExtra("moves", ArrayList(values.map { it.move.usi() }))
                putStringArrayListExtra("labels", ArrayList(values.map { it.label }))
                putExtra("scores", values.map { it.score }.toIntArray())
            }
            if (current()) publish(intent, LabPresentation(run, stage))
        }
        val recognitionStarted = SystemClock.elapsedRealtime()
        query.timing.next("認識", recognitionStarted)
        val state = try {
            recognizer.recognize(bitmap, geometry, selectedTurn, handFrames = handFrames)
        } catch (error: Exception) {
            BoardRecognition(null, "画像認識に失敗: " + error.message, 0)
        }
        val recognizedAt = SystemClock.elapsedRealtime()
        query.timing.next("解析", recognizedAt)
        Log.i("ShogiPerf", "turn=$generation recognition_ms=${recognizedAt - recognitionStarted}")
        if (state.board == null && state.sfen == null) {
            Log.d("ShogiOverlay", state.message + " " +
                geometry.pixels(bitmap.width, bitmap.height))
        }
        if (!current()) return null
        if (!oneMove) status(state.message)
        val lastState = this.lastState
        val direct = state.sfen?.let { Sfen.parse(it) }
        val inferred = if (direct == null && state.board != null && lastState != null)
            ReviewStateTracker.resolve(lastState, state.board) else null
        if (motionOnly) {
            if (direct == null) {
                status("実測：盤面を認識できません。枠と持ち駒を確認してください")
                return null
            }
            val old = traceBefore
            if (old == null || old.revision != revision || old.box != geometry ||
                SystemClock.elapsedRealtime() - old.at !in 0..120000) {
                traceBefore = TraceFrame(revision, geometry, direct, SystemClock.elapsedRealtime())
                status("実測：開始盤面を記録。1手だけ動かし、もう一度「実測」を押してください")
                return null
            }
            if (old.frame.board == direct.board) {
                status("実測：盤面は変わっていません")
                return null
            }
            traceBefore = null
            val found = ObservedBoardMove.between(old.frame, direct)
            if (found == null) {
                status("実測：1手の移動を確定できません。実測ボタンで撮り直してください")
                return null
            }
            val expected = traceExpected?.takeIf { it.revision == revision &&
                it.frame.board == old.frame.board && it.frame.hands == old.frame.hands }?.candidate
            val label = ObservedBoardMove.label(found)
            sendResult(Intent(context, OverlayService::class.java).apply {
                action = OverlayService.ACTION_UPDATE
                putStringArrayListExtra("moves", arrayListOf(found.move.usi()).apply { expected?.let { add(it.move.usi()) } })
                putStringArrayListExtra("labels", arrayListOf(label).apply { expected?.let { add("解析 " + it.label) } })
                putExtra("scores", intArrayOf(UNKNOWN_ENGINE_SCORE, expected?.score ?: UNKNOWN_ENGINE_SCORE))
                putExtra("observed_first", true)
            })
            status(label)
            return null
        }
        val turn = selectedTurn
        val position = (direct ?: inferred?.takeIf { it.turn == turn || lastState?.board == state.board })?.copy(turn = turn)
        // Build the diagnostic overlay for analysis and rejected input only.
        fun diagnostics() = Intent(context, OverlayService::class.java).apply {
            action = OverlayService.ACTION_CLEAR
            putExtra("uncertain_squares", state.uncertainSquares.toIntArray())
            putExtra("uncertain_dx", state.offsetX)
            putExtra("uncertain_dy", state.offsetY)
            putStringArrayListExtra("hand_crops", ArrayList(state.handCrops.map { it.encode() }))
            putStringArrayListExtra("recognized_pieces", ArrayList(state.diagnosticBoard.orEmpty().map { it?.let { p -> recognitionLabel(p) } ?: "" }))
        }
        if (!oneMove) sendResult(diagnostics())
        fun reject(message: String): Suggestion? {
            if (oneMove) sendResult(diagnostics())
            status(message)
            return null
        }
        if (position == null) return reject(state.message + "。手番・持ち駒を確定できません")
        // A selected mover cannot legally leave the other king in check.
        if (ShogiRules.isInCheck(position, turn.opposite)) {
            return reject("手番が逆です。反対側の解析ボタンを選んでください")
        }
        // Terminal review positions have no candidate arrows by definition.
        val legalMoves = ShogiRules.legalMoves(position)
        if (legalMoves.isEmpty()) {
            if (!oneMove) this.lastState = position
            val reason = if (ShogiRules.isInCheck(position, turn)) "詰み" else "終局"
            return reject("合法手なし（$reason）")
        }
        val sfen = ReviewStateTracker.format(position)
        if (!current()) return null
        val run = LabRun(generation, LabSource.CAPTURE, SystemClock.elapsedRealtime(),
            millis, minOf(count, legalMoves.size))
        try {
            var finalStage = LabStage.FINAL
            // Always recognize and validate the new image first. A prediction
            // supplies only the candidate, never locations, permissions or a move event.
            val hit = if (oneMove && direct != null && skipReason.isEmpty()) {
                query.ready?.takeIf { it.scope.profile == LabEngines.forecastProfile(context) }
                    ?.answer(position, legalMoves)
            } else null
            val values = if (hit != null) listOf(hit.candidate) else engine.analyze(
                sfen, position, count, run.budgetMs,
                // In one-move mode no provisional move is actionable. Do not build
                // candidates for each interim PV or enqueue their overlay redraws.
                onProgress = if (oneMove) null else { preview -> show(preview, LabStage.PREVIEW, run) },
                legalMoves = legalMoves, isCurrent = { current() },
                onFinalKind = { finalStage = it }, runId = run.generation,
                onFallback = { if (!oneMove) sendResult(diagnostics()) }
            )
            val decidedAt = SystemClock.elapsedRealtime()
            if (!current()) return null
            val source = when {
                hit != null -> "先読み（相手${hit.rank}位）"
                finalStage == LabStage.BOOK -> "定跡"
                finalStage == LabStage.FALLBACK -> "代替探索"
                else -> "通常探索"
            }
            query.timing.source(source)
            Log.i("ShogiPerf", "turn=$generation source=$source")
            OverlaySettings.saveAlignment(context, state.offsetX, state.offsetY)
            prefs.edit().putString("last_auto_sfen", sfen).apply()
            traceExpected = values.firstOrNull()?.let { TraceExpected(revision, position, it) }
            if (!oneMove) {
                this.lastState = position
                show(values, finalStage, run)
                status("認識・探索成功: " + values.joinToString { it.label })
                return null
            }
            val reason = when {
                skipReason.isNotEmpty() -> skipReason
                direct == null || (state.gridOrCellRepair && !state.confirmedKindRepair) ||
                    state.offsetX != 0 || state.offsetY != 0 -> "盤面枠がずれています。枠を調整してください"
                reviewLastSquare != null && QuestAutoReview.nextTurn(position.board, reviewLastSquare)?.let { it != selectedTurn } == true ->
                    "検討盤と解析ボタンの手番が一致しません"
                finalStage == LabStage.FALLBACK -> "エンジンの確定結果ではありません"
                values.isEmpty() -> "候補手がありません"
                else -> ""
            }
            if (reason.isNotEmpty()) {
                // No arrow in armed mode, including a refused or fallback move.
                sendResult(diagnostics())
                onSkip(reason)
                return null
            }
            val move = values.first().move
            val expected = QuestReviewInputPlan.outcomes(position, move, legalMoves)
            query.timing.next("入力準備", decidedAt)
            return Suggestion(position, move, state.handCrops, expected, legalMoves, decidedAt)
        } catch (error: Exception) {
            if (!current()) return null
            sendResult(diagnostics())
            status("エンジン解析失敗: " + error.message)
            return null
        }
    }

    private fun recognitionLabel(piece: Piece): String {
        val glyph = if (!piece.promoted) piece.type.kanji else when (piece.type) {
            PieceType.PAWN -> "と"
            PieceType.LANCE -> "杏"
            PieceType.KNIGHT -> "圭"
            PieceType.SILVER -> "全"
            PieceType.BISHOP -> "馬"
            PieceType.ROOK -> "龍"
            else -> piece.type.kanji
        }
        return (if (piece.side == Side.BLACK) "↑" else "↓") + glyph
    }
}
