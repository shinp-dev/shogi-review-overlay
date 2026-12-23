package com.shinpstudio.shogireviewoverlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import kotlin.math.*

/** v8 experimental models; screen-up is BLACK, matching the existing overlay. */
internal class V8Recognition(
    context: Context,
    private val questHands: QuestHandRecognizer,
) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val models = mutableListOf<OrtSession>()
    // Quest is the only supported capture target; preserve the Quest pipeline.
    private val quest = true
    private val boardCropWidth = 160
    private val modelDirectory = "shogi_v8/quest"
    // Only initialization and registration are shared. Board and tray inference
    // use disjoint sessions, with one caller per model.
    @Synchronized private fun model(name: String): OrtSession {
        val bytes = contextAssets.open("$modelDirectory/$name.onnx").use { it.readBytes() }
        return OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(1)
            options.setInterOpNumThreads(1)
            env.createSession(bytes, options).also { models += it }
        }
    }
    private val contextAssets = context.assets
    private val boardNet by lazy { model("board") }
    private val handNet by lazy { model("hand") }
    private val digitNet by lazy { model("digit") }
    private val questHandInk by lazy(LazyThreadSafetyMode.NONE) { model("hand-ink") }
    private val questDigit by lazy(LazyThreadSafetyMode.NONE) { model("digit-jitter") }
    private val questBoard by lazy(LazyThreadSafetyMode.NONE) { model("board-stroke-jitter") }
    private val cascadeStructure by lazy(LazyThreadSafetyMode.NONE) { model("board-cascade-structure") }
    private val cascadeGlyph by lazy(LazyThreadSafetyMode.NONE) { model("board-cascade-glyph") }
    private val questBoardTemplates by lazy(LazyThreadSafetyMode.NONE) {
        PieceTemplateModel.create(listOf(
            "shogi_quest_templates_v1.txt", "shogi_quest_variants_v1.txt", "shogi_quest_promoted_v1.txt"
        ).joinToString("\n") { name -> contextAssets.open(name).bufferedReader().use { it.readText() } })
    }
    private val cascade = QuestCascadeBoard(exactTiles = true)
    private var cascadeFrame: Triple<Int, Int, Crop>? = null
    // Load only the primary Quest models. No synthetic position or inference.
    fun prepare() {
        cascadeStructure
        cascadeGlyph
        questDigit
        questHandInk
    }

    fun resetBoardCache() {
        cascade.reset()
        cascadeFrame = null
    }
    private val frameReader = QuestFrameReader()

    private val boardKinds = listOf("K","R","B","G","S","N","L","P","+R","+B","+S","+N","+L","+P")
    private val handKinds = "RBGSNLP"
    private val caps = mapOf('K' to 2,'R' to 2,'B' to 2,'G' to 4,'S' to 4,'N' to 4,'L' to 4,'P' to 18)
    private data class Crop(val l:Int,val t:Int,val r:Int,val b:Int) {
        val w get() = r-l; val h get() = b-t
        fun rect() = RectF(l.toFloat(),t.toFloat(),r.toFloat(),b.toFloat())
    }
    private fun readRegion(frame: Bitmap, crop: Crop): V8ImageInput.Rgb {
        val pixels = IntArray(crop.w * crop.h)
        frame.getPixels(pixels, 0, crop.w, crop.l, crop.t, crop.w, crop.h)
        return V8ImageInput.Rgb(crop.w, crop.h, pixels)
    }
    private data class D(val k:Int,val x:Float,val y:Float,val w:Float,val h:Float,val score:Float,
                         val alternatives: List<Int> = emptyList(), val fixedKind: Int? = null)
    private fun crop(r:RectF, w:Int,h:Int): Crop {
        require(r.left>=0 && r.top>=0 && r.right<=w && r.bottom<=h) { "枠が画面外です" }
        val c=Crop(r.left.roundToInt(),r.top.roundToInt(),r.right.roundToInt(),r.bottom.roundToInt())
        require(c.w>=8 && c.h>=8) { "枠が小さすぎます" }; return c
    }
    private fun execute(net:OrtSession,data:FloatArray,shape:LongArray,boardOnly:Boolean=false):List<FloatArray> {
        return OnnxTensor.createTensor(env,FloatBuffer.wrap(data),shape).use { tensor ->
            net.run(mapOf("image" to tensor)).use { result ->
                val names=if(boardOnly)listOf("logits")else listOf("logits","boxes")
                names.map { name -> val buf=(result.get(name).get() as OnnxTensor).floatBuffer;FloatArray(buf.remaining()).also { buf.get(it) } }
            }
        }
    }
    private fun sigmoid(x:Float)=1f/(1f+exp(-x))
    private fun decode(logits:FloatArray,reg:FloatArray,i:Int,c:Int,w:Int,h:Int,
                       keepAlternatives:Boolean=false):List<D> {
        val ww=w/4;val hh=h/4;val n=ww*hh;val cls=IntArray(n);val score=FloatArray(n)
        for(j in 0 until n){var k=0;for(q in 1 until c)if(logits[(i*c+q)*n+j]>logits[(i*c+k)*n+j])k=q;cls[j]=k;score[j]=sigmoid(logits[(i*c+k)*n+j])}
        val out=mutableListOf<D>()
        for(y in 0 until hh)for(x in 0 until ww){val j=y*ww+x;val s=score[j];if(s<.15f)continue
            var peak=true;for(yy in max(0,y-1)..min(hh-1,y+1))for(xx in max(0,x-1)..min(ww-1,x+1))if(score[yy*ww+xx]>s)peak=false
            if(!peak)continue
            fun p(k:Int)=reg[(i*4+k)*n+j]
            val alternatives = if (keepAlternatives) (0 until c).filter { it != cls[j] }
                .sortedByDescending { logits[(i*c+it)*n+j] }.take(2) else emptyList()
            out+=D(cls[j],(x+p(0).coerceIn(0f,1f))*4/w,(y+p(1).coerceIn(0f,1f))*4/h,exp(p(2).coerceIn(-2f,5f))*4/w,exp(p(3).coerceIn(-2f,5f))*4/h,s,alternatives)
        };return out.sortedBy{it.x}
    }
    private fun detectionBox(c:Crop, d:D,kind:String,label:String):HandCropBox? {
        val l=(c.l+(d.x-d.w/2)*c.w).roundToInt().coerceIn(c.l,c.r);val r=(c.l+(d.x+d.w/2)*c.w).roundToInt().coerceIn(c.l,c.r)
        val t=(c.t+(d.y-d.h/2)*c.h).roundToInt().coerceIn(c.t,c.b);val b=(c.t+(d.y+d.h/2)*c.h).roundToInt().coerceIn(c.t,c.b)
        return if(l<r && t<b)HandCropBox(l,t,r,b,kind,label)else null
    }
    private fun deduplicateQuestHand(pieces: List<List<D>>): List<List<D>> =
        pieces.map { side ->
            QuestHandPieceDeduplication.suppress(side) { d ->
                QuestHandPieceDeduplication.Box(d.k, d.x, d.y, d.w, d.h, d.score)
            }
        }

    private fun readCounts(pieces:List<D>,digits:List<D>):List<Int> {
        val assigned=List(pieces.size){mutableListOf<D>()}
        for(d in digits){val matches=pieces.mapIndexedNotNull{idx,p ->
            val dx=max(0f,abs(d.x-p.x)-p.w/2)/p.w;val dy=max(0f,abs(d.y-p.y)-p.h/2)/p.h
            if(dx<=.65f && dy<=.65f)idx to (((d.x-p.x)/p.w).pow(2)+((d.y-p.y)/p.h).pow(2)) else null
        }.sortedBy{it.second};require(matches.isNotEmpty() && (matches.size==1 || matches[1].second-matches[0].second>=.10f)){"数字の対応先が不明です"};assigned[matches[0].first]+=d}
        return assigned.map { group ->
            val raw = group.sortedBy { it.x }.joinToString("") { it.k.toString() }
            val n = if (raw.isEmpty()) 1 else raw.toIntOrNull() ?: 0
            require(!raw.startsWith("0") && n in 1..18) { "持ち駒枚数が不正" }
            n
        }
    }
    private fun assign(pieces:List<D>,digits:List<D>):Map<PieceType,Int> {
        val counts = readCounts(pieces,digits)
        val result = mutableMapOf<PieceType,Int>()
        for ((i,p) in pieces.withIndex()) {
            val ch = handKinds[p.k]
            val type = PieceType.fromSfen(ch)
            require(type !in result) { "持ち駒の駒種が重複" }
            require(counts[i] in 1..caps.getValue(ch)) { "持ち駒枚数が不正" }
            result[type] = counts[i]
        }
        return result
    }
    private fun correctHandKinds(board:List<Piece?>,pieces:List<List<D>>,digits:List<List<D>>,
                                 turn:Side):List<List<D>>? {
        val slots = pieces.mapIndexed { i, list ->
            val counts = readCounts(list,digits[i])
            list.mapIndexed { j, d ->
                QuestHandKindRecovery.Slot(PieceType.fromSfen(handKinds[d.k]),counts[j],
                    d.alternatives.map { PieceType.fromSfen(handKinds[it]) })
            }
        }
        val repaired = QuestHandKindRecovery.unique(board,turn,slots) ?: return null
        return pieces.mapIndexed { i, list -> list.mapIndexed { j, d ->
            if (i == repaired.sideIndex && j == repaired.slotIndex)
                d.copy(k=handKinds.indexOf(repaired.type.sfen))
            else d
        } }
    }
    private fun readBoard(net: OrtSession, input: FloatArray, channels: Long, count: Int = 81): List<Piece?> {
        val z = execute(net,input,longArrayOf(count.toLong(),channels,24,24),boardOnly=true)[0]
        return List(count) { i ->
            var k = 0
            for (j in 1..28) if (z[i * 29 + j] > z[i * 29 + k]) k = j
            boardPiece(k)
        }
    }

    private fun boardPiece(k: Int): Piece? {
        if (k == 0) return null
        val token = boardKinds[(k - 1) % 14]
        return Piece(PieceType.fromSfen(token.last()), if (k <= 14) Side.BLACK else Side.WHITE, token.startsWith("+"))
    }

    private fun readQuestHandInk(
        pixels: List<V8ImageInput.Rgb>, crops: List<Crop>, board: Crop,
        shiftX: Double = 0.0, shiftY: Double = 0.0,
    ): List<List<D>> {
        fun box(c: Crop) = QuestHandInk.Box(c.l,c.t,c.r,c.b)
        val sides = List(2) { i -> QuestHandInk.plates(pixels[i], box(crops[i]), box(board), i == 0, shiftX, shiftY) }
        val plates = sides.flatten()
        if (plates.isEmpty()) return listOf(emptyList(),emptyList())
        val scores = execute(questHandInk,QuestHandInk.tensor(plates),
            longArrayOf(plates.size.toLong(),2,32,32),boardOnly=true)[0]
        require(scores.size==plates.size*QuestHandInk.KINDS.length)
        var row = 0
        return sides.mapIndexed { i,list ->
            val c = crops[i]
            list.map { p ->
                val j = row++ * QuestHandInk.KINDS.length
                var k = 0
                for (v in 1 until QuestHandInk.KINDS.length) if (scores[j+v]>scores[j+k]) k = v
                val b = p.bounds
                D(handKinds.indexOf(QuestHandInk.KINDS[k]),
                    ((b.l+b.r)*.5f-c.l)/c.w,((b.t+b.b)*.5f-c.t)/c.h,
                    b.w.toFloat()/c.w,b.h.toFloat()/c.h,1f,
                    (QuestHandInk.KINDS.indices).filter { it != k }
                        .sortedByDescending { scores[j+it] }.take(2)
                        .map { handKinds.indexOf(QuestHandInk.KINDS[it]) },
                    QuestHandInk.KINDS.getOrNull(p.slotIndex)?.let { handKinds.indexOf(it) })
            }
        }
    }

    /** A failed alternative must not replace the diagnostics of the main reading. */
    private fun candidate(
        board: List<Piece?>, crops: List<Crop>, pieces: List<List<D>>, digits: List<List<D>>,
        turn: Side, start: Long, suffix: String = "", maxHandCount: Int = 18,
    ): BoardRecognition {
        val trace = mutableListOf<HandCropBox>()
        val occupied = board.count { it != null }
        try {
            val pieceTrace = List(2) { i ->
                val c = crops[i]
                trace += HandCropBox(c.l, c.t, c.r, c.b, "tray")
                val indices = pieces[i].mapNotNull { piece ->
                    val type = PieceType.fromSfen(handKinds[piece.k])
                    detectionBox(c, piece, "piece", type.kanji)?.let { box ->
                        val index = trace.size
                        trace += box
                        index to type
                    }
                }
                digits[i].mapNotNullTo(trace) { detectionBox(c, it, "digit", "") }
                indices
            }
            fun readHand(i: Int): Map<PieceType, Int> {
                val counts = assign(pieces[i], digits[i])
                for ((index, type) in pieceTrace[i]) {
                    trace[index] = trace[index].copy(kind = "counted-piece", label = type.kanji + counts.getValue(type))
                }
                return counts
            }
            val hands = mapOf(Side.WHITE to readHand(0), Side.BLACK to readHand(1))
            require(hands.values.all { h -> h.values.all { it <= maxHandCount } }) { "2桁の枚数は従来方式で確認" }
            return confirmedCandidate(board, hands, turn, start, suffix, trace)
        } catch (e: Exception) {
            return BoardRecognition(null, "DNN v8 認識未確定: ${e.message}", occupied, diagnosticBoard = board, handCrops = trace)
        }
    }

    private fun confirmedCandidate(
        board: List<Piece?>, hands: Map<Side, Map<PieceType, Int>>,
        turn: Side, start: Long, suffix: String, trace: List<HandCropBox>,
    ): BoardRecognition {
        require(Side.entries.all { side -> board.count { it?.type == PieceType.KING && it.side == side } == 1 }) { "王の枚数が不正" }
        val position = ShogiPosition(board, turn, hands, 1)
        require(ReviewStateTracker.inventoryIsValid(position)) { "駒種別の総枚数が不整合" }
        val occupied = board.count { it != null }
        val ms = (System.nanoTime() - start) / 1_000_000
        return BoardRecognition(ReviewStateTracker.format(position),
            "DNN v8$suffix: 盤上${occupied}枚・持ち駒${40-occupied}枚・${ms}ms",
            occupied, board, handCrops = trace)
    }

    private fun questBadgeCandidate(
        boards: List<List<Piece?>>, boardCrop: Crop, crops: List<Crop>,
        images: List<V8ImageInput.Rgb>, pieces: List<List<D>>, boardImage: V8ImageInput.Rgb,
        turn: Side, start: Long, coverageRetry: Boolean = false,
    ): BoardRecognition? {
        val observed = mutableMapOf<Side, Map<PieceType, Int?>>()
        val plateBoxes = mutableListOf<Triple<Side, PieceType, HandCropBox>>()
        for ((i, side) in listOf(Side.WHITE, Side.BLACK).withIndex()) {
            val crop = crops[i]
            val counts = mutableMapOf<PieceType, Int?>()
            for (piece in pieces[i]) {
                val type = PieceType.fromSfen(handKinds[piece.k])
                if (type in counts) return null
                val box = detectionBox(crop, piece, "counted-piece", "") ?: return null
                counts[type] = questHands.readPlateBadge(images[i],
                    box.left - crop.l, box.top - crop.t, box.right - crop.l, box.bottom - crop.t,
                    side, boardCrop.w / 9f, boardCrop.h / 9f)
                    ?: if (coverageRetry) questHands.readPlateBadgeCoverage(images[i],
                        box.left - crop.l, box.top - crop.t, box.right - crop.l, box.bottom - crop.t,
                        side, boardCrop.w / 9f, boardCrop.h / 9f) else null
                plateBoxes += Triple(side, type, box)
            }
            observed[side] = counts
        }
        // The color/shape reader counts one badge beside each plate instead of
        // forwarding competing detector boxes (e.g. two classes for one glyph).
        fun finish(board: List<Piece?>, hands: Map<Side, Map<PieceType, Int>>, note: String): BoardRecognition? {
            val trace = crops.map { HandCropBox(it.l, it.t, it.r, it.b, "tray") } +
                plateBoxes.map { (side, kind, box) ->
                    box.copy(label = kind.kanji + hands.getValue(side).getValue(kind))
                }
            return runCatching { confirmedCandidate(board, hands, turn, start, note, trace) }.getOrNull()
        }
        for (board in boards) {
            val hands = questHands.reconcileCounts(board, observed) ?: continue
            finish(board, hands, "・持ち駒CNN・赤字再読込")?.let { return it }
        }
        // One mixed error can remain after recovering the red counts. The two
        // board classifiers must disagree on +N/+S, and an independent piece
        // template must strongly agree before changing any occupied square.
        if (boards.size != 2 || observed.values.none { hand -> hand.values.any { it != null && it >= 2 } }) return null
        val primary = boards[0]
        val comparison = boards[1]
        val recovery = QuestCellRecovery.uniquePromotedKnightSilver(
            primary, comparison,
            corroborate = { square ->
                QuestCellRecovery.stableTemplateMatch(
                    min(boardImage.width, boardImage.height) / 9f
                ) { dx, dy ->
                    val tile = PieceTemplateModel.sample(boardImage.pixels, boardImage.width, boardImage.height,
                        dx.toFloat(), dy.toFloat(), boardImage.width.toFloat(), boardImage.height.toFloat(), square)
                    val match = questBoardTemplates.match(tile)
                    match.code?.takeIf { !match.unknown && match.score >= .86 && match.margin >= .10 }
                        ?.let(PieceTemplateModel::pieceForCode)
                }
            },
            reconcile = { questHands.reconcileCounts(it, observed) },
            turn = turn
        ) ?: return null
        return finish(recovery.position.board, recovery.position.hands,
            "・持ち駒CNN・赤字再読込・${Squares.japanese(recovery.square)}再読込")
    }

    private fun recoverQuestPromotedLance(
        boardPixels: V8ImageInput.Rgb, board: List<Piece?>, crops: List<Crop>,
        pieces: List<List<D>>, digits: List<List<D>>, turn: Side, start: Long,
    ): BoardRecognition? {
        if (pieces.flatten().any { it.fixedKind != it.k }) return null
        val hands = mapOf(Side.WHITE to assign(pieces[0], digits[0]), Side.BLACK to assign(pieces[1], digits[1]))
        val position = ShogiPosition(board, turn, hands, 1)
        val recovery = QuestCellRecovery.uniquePromotedLance(position) { square ->
            val old = board[square] ?: return@uniquePromotedLance null
            val expected = Piece(PieceType.LANCE, old.side, true)
            // Lower than the existing +N/+S guard only for this exact inventory
            // error and only with two adjacent crop readings and no strong contradictory crop.
            fun read(dx: Int, dy: Int): Piece? {
                val match = questBoardTemplates.match(PieceTemplateModel.sample(
                    boardPixels.pixels, boardPixels.width, boardPixels.height,
                    dx.toFloat(), dy.toFloat(), boardPixels.width.toFloat(), boardPixels.height.toFloat(), square))
                return match.code?.takeIf { !match.unknown && match.score >= .81 && match.margin >= .08 }
                    ?.let(PieceTemplateModel::pieceForCode)
            }
            expected.takeIf { QuestCellRecovery.confirmPromotedLanceCrop(
                min(boardPixels.width, boardPixels.height) / 9f, expected, ::read) }
        } ?: return null
        return candidate(recovery.position.board, crops, pieces, digits, turn, start,
            " +L template recovery").takeIf { it.sfen != null }?.copy(gridOrCellRepair = true, confirmedKindRepair = true)
    }

    private fun recoverQuestBoardFromFixedHands(
        frame: Bitmap, boardCrop: Crop, boardPixels: V8ImageInput.Rgb, board: List<Piece?>,
        crops: List<Crop>, pieces: List<List<D>>, digits: List<List<D>>, turn: Side, start: Long,
    ): BoardRecognition? {
        if (pieces.flatten().any { it.fixedKind != it.k }) return null
        val hands = mapOf(Side.WHITE to assign(pieces[0], digits[0]), Side.BLACK to assign(pieces[1], digits[1]))
        val plan = QuestCellRecovery.plan(ShogiPosition(board, turn, hands, 1)) ?: return null
        val cells = plan.squares.filter { square ->
            val p = requireNotNull(board[square])
            p.promoted && ((p.type == PieceType.KNIGHT && plan.missing == PieceType.SILVER) ||
                (p.type == PieceType.SILVER && plan.missing == PieceType.KNIGHT))
        }
        if (cells.isEmpty()) return null

        // The older classifier takes an 81-tile tensor. Only disputed cells can
        // contribute evidence, and the model is never run on the normal path.
        val offset = (.018f * boardCrop.h / 9f).roundToInt().coerceAtLeast(1)
        val votes = listOf(0, -offset, offset).map { dy ->
            val sample = boardCrop.copy(t = boardCrop.t + dy, b = boardCrop.b + dy)
            if (sample.t < 0 || sample.b > frame.height) List(cells.size) { null }
            else {
                val pixels = if (dy == 0) boardPixels else readRegion(frame, sample)
                val input = V8ImageInput.board(pixels, boardCropWidth, cells).copyOf(81 * 3 * 24 * 24)
                readBoard(boardNet, input, 3).take(cells.size)
            }
        }
        val comparison = board.toMutableList()
        cells.forEachIndexed { i, square ->
            comparison[square] = QuestCellRecovery.cropConsensus(votes.map { it[i] })
        }
        val repair = QuestCellRecovery.uniquePromotedKnightSilver(
            board, comparison, turn, corroborate = { comparison[it] }, reconcile = { hands }
        ) ?: return null
        return candidate(repair.position.board, crops, pieces, digits, turn, start,
            "・盤面CNN・持ち駒固定枠・${Squares.japanese(repair.square)}再読")
            .takeIf { it.sfen != null }?.copy(gridOrCellRepair = true)
    }

    private fun handCandidate(board:List<Piece?>,crops:List<Crop>,pieces:List<List<D>>,
                              digits:List<List<D>>,turn:Side,start:Long,suffix:String="",maxHandCount:Int=18,
                              onFixedSlotConflict: (() -> Unit)? = null):BoardRecognition {
        val original = candidate(board,crops,pieces,digits,turn,start,suffix,maxHandCount)
        if (!quest || original.sfen != null) return original
        val corrected = runCatching { correctHandKinds(board,pieces,digits,turn) }.getOrNull()
            ?: return original
        if (pieces.indices.any { i -> pieces[i].indices.any { j ->
                val before = pieces[i][j]
                val after = corrected[i][j]
                before.k != after.k && before.fixedKind != null && before.fixedKind != after.k
            } }) {
            onFixedSlotConflict?.invoke()
            return original
        }
        val retry = candidate(board,crops,corrected,digits,turn,start,"$suffix・持ち駒駒種補正",maxHandCount)
        return if (retry.sfen != null) retry else original
    }

    fun recognize(frame: Bitmap, geometry: BoardRect, top: BoardRect, bottom: BoardRect, turn: Side): BoardRecognition {
        val original = recognizeOnce(frame, geometry, top, bottom, turn)
        if (original.sfen != null || !quest || original.diagnosticBoard == null) return original
        // Use grid evidence only to recover an inconclusive result. Two independently
        // sampled, inventory-valid reads must agree; the saved preset never changes.
        return runCatching {
            val w = frame.width
            val h = frame.height
            val base = crop(geometry.pixels(w, h), w, h)
            val image = readRegion(frame, base)
            val grid = QuestGridAlignment.find(image.width, image.height, image.pixels)
                ?: return@runCatching original
            val aligned = Crop(base.l + grid.left, base.t + grid.top, base.l + grid.right, base.t + grid.bottom)
            val unit = ((aligned.h / 9f) * .008f).roundToInt().coerceAtLeast(1)
            val second = Crop(aligned.l + unit, aligned.t + unit, aligned.r, aligned.b + 3 * unit)
            fun verify(c: Crop): BoardRecognition {
                val normalized = BoardRect(c.l.toFloat() / w, c.t.toFloat() / h,
                    c.w.toFloat() / w, c.h.toFloat() / h)
                return recognizeOnce(frame, normalized, top, bottom, turn)
            }
            try {
                val first = verify(aligned)
                if (first.sfen != null && first.sfen == verify(second).sfen)
                    first.copy(message = first.message + "・罫線補正", gridOrCellRepair = true, confirmedKindRepair = false) else original
            } finally {
                resetBoardCache()
            }
        }.getOrDefault(original)
    }

    private data class Trays(
        val strips: List<V8ImageInput.Rgb>, val tensor: FloatArray,
        val digits: List<List<D>>?, val ink: List<List<D>>?,
    )

    private fun digits(net: OrtSession, digitTensor: FloatArray): List<List<D>> {
        val z = execute(net,digitTensor,longArrayOf(2,3,96,640))
        return List(2) { side ->
            val detected = decode(z[0],z[1],side,10,640,96)
            if (!quest) detected else QuestDigitDeduplication.suppress(detected) { d ->
                QuestDigitDeduplication.Detection(d.k,d.x,d.y,d.w,d.h,d.score)
            }
        }
    }

    private fun readTrays(handPixels: List<V8ImageInput.Rgb>, original: List<Crop>, bc: Crop): Trays {
        val strips = handPixels.map(V8ImageInput::fitHand)
        val digitTensor = V8ImageInput.hands(strips,640,96)
        val newer = if (quest) runCatching { digits(questDigit, digitTensor) }.getOrNull() else null
        val handInk = if (quest) {
            runCatching { deduplicateQuestHand(readQuestHandInk(handPixels,original,bc)) }.getOrNull()
        } else null
        return Trays(strips, digitTensor, newer, handInk)
    }

    private fun readPrimary(boardPixels: V8ImageInput.Rgb, w: Int, h: Int, bc: Crop): List<Piece?>? {
        return if (quest) {
            val key = Triple(w,h,bc)
            if (key != cascadeFrame) { resetBoardCache(); cascadeFrame = key }
            runCatching {
                val classes = cascade.read(boardPixels,
                    { image, n -> execute(cascadeStructure,image,longArrayOf(n.toLong(),3,32,32),boardOnly=true)[0] },
                    { image, n -> execute(cascadeGlyph,image,longArrayOf(n.toLong(),2,32,32),boardOnly=true)[0] })
                classes.map(::boardPiece)
            }.getOrElse { resetBoardCache(); null }
        } else null
    }

    private fun recognizeOnce(frame:Bitmap, geometry:BoardRect, top:BoardRect,bottom:BoardRect,turn:Side):BoardRecognition {
        val start = System.nanoTime()
        var diagnostic: List<Piece?>? = null
        try {
            val w = frame.width
            val h = frame.height
            val bc = crop(geometry.pixels(w,h),w,h)
            require(bc.w >= 180 && bc.h >= 180) { "盤面枠が小さすぎます" }
            val original = listOf(crop(top.pixels(w,h),w,h),crop(bottom.pixels(w,h),w,h))
            require(original[0].b <= bc.t && original[1].t >= bc.b) { "上下の持ち駒枠と盤面枠を重ねないでください" }

            val boardPixels = readRegion(frame,bc)
            val boardTensor by lazy(LazyThreadSafetyMode.NONE) { V8ImageInput.board(boardPixels,boardCropWidth) }
            val handPixels = original.map { readRegion(frame,it) }
            val reading = frameReader.read(
                { readPrimary(boardPixels, w, h, bc) },
                { readTrays(handPixels, original, bc) },
            )
            val primary = reading.board
            val initial = primary ?: readBoard(boardNet,boardTensor,3)
            diagnostic = initial
            val (strips, digitTensor, newer, handInk) = reading.hands
            val older by lazy(LazyThreadSafetyMode.NONE) { digits(digitNet, digitTensor) }
            val firstDigits = newer ?: older
            if (handInk != null) {
                val tag = if (primary != null) "・盤面CNN・持ち駒CNN" else "・持ち駒CNN"
                val conflictingDigits = mutableListOf<List<List<D>>>()
                val trial = handCandidate(initial,original,handInk,firstDigits,turn,start,tag,maxHandCount=9,
                    onFixedSlotConflict = { conflictingDigits += firstDigits })
                if (trial.sfen != null) return trial
                val previous = if (newer != null) runCatching { older }.getOrNull() else null
                if (previous != null && previous != firstDigits) {
                    val retry = handCandidate(initial,original,handInk,previous,turn,start,
                        "$tag・枚数再読込",maxHandCount=9, onFixedSlotConflict = { conflictingDigits += previous })
                    if (retry.sfen != null) return retry
                }
                val lanceRecovery = listOfNotNull(firstDigits, previous).distinct().mapNotNull { d ->
                    runCatching { recoverQuestPromotedLance(boardPixels, initial, original, handInk, d, turn, start) }.getOrNull()
                }.distinctBy { it.sfen }.singleOrNull()
                if (lanceRecovery != null) {
                    resetBoardCache()
                    return lanceRecovery
                }
                if (conflictingDigits.isNotEmpty()) {
                    val recovered = conflictingDigits.mapNotNull { counts ->
                        runCatching {
                            recoverQuestBoardFromFixedHands(frame, bc, boardPixels, initial, original,
                                handInk, counts, turn, start)
                        }.getOrNull()
                    }.distinctBy { it.sfen }.singleOrNull()
                    // Do not fall back to a detector that can accept the conflicting hand rewrite.
                    resetBoardCache()
                    return recovered ?: trial
                }
            }

            val ph = execute(handNet,V8ImageInput.hands(strips,320,48),longArrayOf(2,3,48,320))
            val decodedPieces = List(2) { decode(ph[0],ph[1],it,7,320,48,keepAlternatives=quest) }
            val pieces = if (quest) deduplicateQuestHand(decodedPieces) else decodedPieces
            val main = handCandidate(initial,original,pieces,firstDigits,turn,start,
                if (primary != null) "・盤面CNN" else "")
            if (!quest || main.sfen != null) return main
            val previousDigits = if (newer != null) runCatching { older }.getOrNull() else null
            if (previousDigits != null) {
                val previous = handCandidate(initial,original,pieces,previousDigits,turn,start,
                    if (primary != null) "・盤面CNN・枚数再読込" else "・枚数再読込")
                if (previous.sfen != null) return previous
            }
            // A rejected new reading must not poison the next frame's cache.
            // Keep the original board backstop and reuse the exact same hand detections.
            val board = if (primary != null) {
                resetBoardCache()
                readBoard(boardNet,boardTensor,3)
            } else initial
            val digitReadings = listOfNotNull(firstDigits, previousDigits).distinct()
            if (primary != null) {
                for (counts in digitReadings) {
                    // A board glyph error can reject otherwise correct, one-per-slot hand readings.
                    // Keep those readings available when the independent board model retries.
                    if (handInk != null) {
                        val ink = handCandidate(board, original, handInk, counts, turn, start,
                            "・盤面従来方式・持ち駒CNN", maxHandCount = 9)
                        if (ink.sfen != null) return ink
                    }
                    val previous = handCandidate(board,original,pieces,counts,turn,start,"・盤面従来方式")
                    if (previous.sfen != null) return previous
                }
            }
            if (handInk != null) {
                val badges = runCatching { questBadgeCandidate(listOf(initial, board).distinct(), bc, original,
                    handPixels, handInk, boardPixels, turn, start) }.getOrNull()
                if (badges != null) return badges
                val refined = runCatching { questBadgeCandidate(listOf(initial, board).distinct(), bc, original,
                    handPixels, handInk, boardPixels, turn, start, coverageRetry = true) }.getOrNull()
                if (refined != null) return refined
            }
            // Retry pixel evidence inside the saved tray only after the ordinary readers fail.
            // Never manufacture a missing kind from the inventory. Both shifted samplings
            // must independently recognize the same legal position.
            val shiftedHands = runCatching {
                val boards = listOf(initial, board).distinct()
                fun reread(dx: Double, dy: Double): BoardRecognition? {
                    val shifted = deduplicateQuestHand(readQuestHandInk(handPixels, original, bc, dx, dy))
                    return questBadgeCandidate(boards, bc, original, handPixels, shifted,
                        boardPixels, turn, start, coverageRetry = true)
                }
                val a = reread(-.06, -.04)
                val b = if (a?.sfen != null) reread(.06, .04) else null
                if (a?.sfen != null && a.sfen == b?.sfen)
                    a.copy(message = a.message + "・持ち駒枠再読込") else null
            }.getOrNull()
            if (shiftedHands != null) return shiftedHands
            val handsAndDigits = digitReadings.mapNotNull { digits ->
                val hands = runCatching {
                    mapOf(Side.WHITE to assign(pieces[0], digits[0]), Side.BLACK to assign(pieces[1], digits[1]))
                }.getOrNull() ?: return@mapNotNull null
                hands to digits
            }.distinctBy { it.first }
            // Do not change the board to compensate for conflicting hand readings.
            val (hands, resolvedDigits) = handsAndDigits.singleOrNull() ?: return main
            val plan = QuestCellRecovery.plan(ShogiPosition(board, turn, hands, 1)) ?: return main
            val readings = runCatching {
                val input = QuestStrokeInput.build(boardPixels, boardTensor, plan.squares)
                plan.squares.zip(readBoard(questBoard, input, 5, plan.squares.size)).toMap()
            }.getOrNull() ?: return main
            val repair = QuestCellRecovery.unique(listOf(plan), readings) ?: return main
            val retry = candidate(repair.position.board,original,pieces,resolvedDigits,turn,start,
                "・${Squares.japanese(repair.square)}再読込")
            if (retry.sfen != null) return retry
            return main
        } catch (e: Exception) {
            resetBoardCache()
            return BoardRecognition(null,"DNN v8 認識未確定: ${e.message}",diagnostic?.count { it != null } ?: 0,diagnosticBoard=diagnostic)
        }
    }
    override fun close() {
        frameReader.close()
        models.asReversed().forEach { it.close() }
        models.clear()
    }
}

/** Suppress boxes centered on the same physical piece, even if their labels differ. */
internal object QuestHandPieceDeduplication {
    data class Box(val kind: Int, val x: Float, val y: Float, val w: Float, val h: Float, val score: Float)

    fun <T> suppress(pieces: List<T>, box: (T) -> Box): List<T> {
        val boxes = pieces.map(box)
        val kept = mutableListOf<Int>()
        for (i in boxes.indices.sortedByDescending { boxes[it].score }) {
            if (kept.none { duplicate(boxes[it], boxes[i]) }) kept += i
        }
        return kept.sorted().map { pieces[it] }
    }

    private fun duplicate(a: Box, b: Box): Boolean {
        if (a.w <= 0f || a.h <= 0f || b.w <= 0f || b.h <= 0f) return false
        if (abs(a.x - b.x) > min(a.w, b.w) * .22f ||
            abs(a.y - b.y) > min(a.h, b.h) * .42f) return false
        val width = min(a.x + a.w / 2, b.x + b.w / 2) - max(a.x - a.w / 2, b.x - b.w / 2)
        val height = min(a.y + a.h / 2, b.y + b.h / 2) - max(a.y - a.h / 2, b.y - b.h / 2)
        return width > 0f && height > 0f && width * height >= .72f * min(a.w * a.h, b.w * b.h)
    }
}
