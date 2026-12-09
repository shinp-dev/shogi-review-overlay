package com.shinpstudio.shogireviewoverlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF

data class BoardRecognition(
    val sfen: String?,
    val message: String,
    val recognized: Int,
    val board: List<Piece?>? = null,
    val offsetX: Int = 0,
    val offsetY: Int = 0,
    val uncertainSquares: List<Int> = emptyList(),
    val diagnosticBoard: List<Piece?>? = board,
    val handCrops: List<HandCropBox> = emptyList()
)

/** 81-square offline grayscale CNN; hand recognition and legal/inventory checks remain separate. */
class ShogiScreenRecognizer(private val context: Context) : AutoCloseable {
    private val cnnAsset = context.assets.open("shogi_cnn_v1.txt")
        .bufferedReader().use { it.readText() }
    private val cnn = CnnPieceModel(cnnAsset)
    private val cache = BoardAlignment.CnnCache()
    private var pixelsBuffer = IntArray(0)
    private var cacheGeometry = ""
    fun clearCache() { cache.clear(); cacheGeometry = ""; v8?.second?.resetBoardCache() }

    private val questHands: QuestHandRecognizer = QuestHandRecognizer(
        context.assets.open("shogi_quest_hand_icons_v1.txt")
            .bufferedReader().use { it.readText() },
        context.assets.open("shogi_quest_hand_digits_v1.txt")
            .bufferedReader().use { it.readText() }
    )

    private val warsHands = WarsHandRecognizer(
        context.assets.open("shogi_wars_hand_icons_v1.txt")
            .bufferedReader().use { it.readText() },
        context.assets.open("shogi_wars_hand_digits_v1.txt")
            .bufferedReader().use { it.readText() }
    )

    private var v8: Pair<ReviewTarget, V8Recognition>? = null

    private fun v8For(target: ReviewTarget): V8Recognition {
        val current = v8
        if (current?.first == target) return current.second
        v8 = null
        current?.second?.close()
        return V8Recognition(context, target, questHands).also { v8 = target to it }
    }

    fun recognize(frame: Bitmap, geometry: BoardRect, turn: Side, diagnostic: Boolean = false,
                  handFrames: Pair<BoardRect,BoardRect>? = null): BoardRecognition {
        if (OverlaySettings.useV8(context) && !diagnostic) {
            val frames = handFrames ?: return BoardRecognition(null,"上下の持ち駒枠を調整してください",0)
            return try {
                val model = v8For(OverlaySettings.target(context))
                model.recognize(frame, geometry, frames.first, frames.second, turn)
            } catch (error: Exception) {
                BoardRecognition(null,"DNN v8 初期化失敗: ${error.message}（設定で従来方式に戻せます）",0)
            }
        }
        if (diagnostic) java.io.File(context.cacheDir, "shogi-cnn-probe.txt").delete()
        val r = geometry.pixels(frame.width, frame.height)
        if (r.left < 0 || r.top < 0 || r.right > frame.width || r.bottom > frame.height ||
            r.width() < 300 || r.height() < 300)
            return BoardRecognition(null, "盤面位置を調整してください", 0)

        // Read the frame once. All 81*1024 grayscale pixel samples use this array;
        // no per-square Bitmap allocation, OCR call or external dependency.
        val inset = OverlaySettings.preferences(context).getInt("crop_margin_pct", 8).coerceIn(6, 12) / 100f
        val key = "${OverlaySettings.target(context)}:${frame.width}:${frame.height}:$r:$inset"
        if (key != cacheGeometry) {
            cache.clear()
            cacheGeometry = key
        }
        if (pixelsBuffer.size != frame.width * frame.height)
            pixelsBuffer = IntArray(frame.width * frame.height)
        val pixels = pixelsBuffer
        frame.getPixels(pixels, 0, frame.width, 0, 0, frame.width, frame.height)

        val corrected = BoardAlignment.findCnn(
            pixels, frame.width, frame.height, r, inset, cnn, cache
        )
        if (diagnostic) {
            // Manual debug scans only. Store exactly the sampled board cells
            // of the chosen offset; never capture the rest of the display.
            // Failure to write a diagnostic must not break recognition.
            try {
                CnnInputProbe.write(context.cacheDir, cnnAsset, cnn, pixels,
                    frame.width, frame.height, r, inset, corrected)
            } catch (error: Exception) {
                android.util.Log.w("ShogiOverlay", "CNN probe write failed", error)
            }
        }
        val board = corrected.board
        val occupied = corrected.occupied
        val trace = HandCropTrace()
        val target = OverlaySettings.target(context)
        val hands = if (target == ReviewTarget.SHOGI_WARS) warsHands.recognize(
            pixels, frame.width, frame.height,
            r.left + corrected.dx, r.top + corrected.dy, r.width(), r.height(), board, trace
        ) else questHands.recognize(
            pixels, frame.width, frame.height,
            r.left + corrected.dx, r.top + corrected.dy, r.width(), r.height(), board, trace
        )
        if (!corrected.reliable) return BoardRecognition(
            null,
            "CNN認識未確定: " + occupied + "枚、不確実" +
                corrected.uncertain + "マス、王将" +
                (if (corrected.kings) "OK" else "NG") +
                "（補正: " + corrected.dx + "," + corrected.dy + "px）",
            occupied,
            offsetX = corrected.dx,
            offsetY = corrected.dy,
            uncertainSquares = corrected.uncertainSquares,
            diagnosticBoard = board,
            handCrops = trace.boxes.toList()
        )
        // The Wars tray has a different style and no fixed piece order.
        // Use a restricted set of verified real-image hand glyphs and validate
        // the entire inventory before using a midgame SFEN.
        if (target == ReviewTarget.SHOGI_WARS) {
            if (hands != null) {
                val position = ShogiPosition(board, turn, hands, 1)
                return BoardRecognition(
                    ReviewStateTracker.format(position),
                    "ウォーズ：盤上${occupied}枚＋持ち駒${40 - occupied}枚を照合（手番はボタン指定）",
                    occupied, board, corrected.dx, corrected.dy, handCrops = trace.boxes.toList()
                )
            }
        }
        // A Quest review can start at any move if both holding trays are
        // visible and their red counts, together with the board, pass
        // the standard 40-piece inventory. Unknown numbers fail closed.
        if (target == ReviewTarget.SHOGI_QUEST) {
            if (hands != null) {
                val position = ShogiPosition(board, turn, hands, 1)
                return BoardRecognition(
                    ReviewStateTracker.format(position),
                    "盤上${occupied}枚＋持ち駒${40 - occupied}枚を確認（直接SFEN生成、手番はボタン指定）",
                    occupied, board, corrected.dx, corrected.dy, handCrops = trace.boxes.toList()
                )
            }
        }
        if (occupied != 40) return BoardRecognition(
            null,
            "盤上" + occupied + "枚を認識。持ち駒は直前局面から復元します" +
                "（補正: " + corrected.dx + "," + corrected.dy + "px）",
            occupied,
            board,
            corrected.dx,
            corrected.dy,
            handCrops = trace.boxes.toList()
        )
        val position = ShogiPosition(
            board = board,
            turn = turn,
            hands = mapOf(Side.BLACK to emptyMap(), Side.WHITE to emptyMap()),
            ply = 1
        )
        if (!ReviewStateTracker.inventoryIsValid(position))
            return BoardRecognition(null, "駒種ごとの枚数が不整合です", occupied, offsetX = corrected.dx, offsetY = corrected.dy, diagnosticBoard = board, handCrops = trace.boxes.toList())
        val sfen = ReviewStateTracker.format(position)
        return BoardRecognition(
            sfen,
            "40枚認識・位置補正（" + corrected.dx + "," + corrected.dy +
                "px、最低一致度 %.2f）".format(corrected.lowestScore),
            occupied, board, corrected.dx, corrected.dy, handCrops = trace.boxes.toList()
        )
    }

    override fun close() { v8?.second?.close(); v8 = null; clearCache(); pixelsBuffer = IntArray(0) }
}
