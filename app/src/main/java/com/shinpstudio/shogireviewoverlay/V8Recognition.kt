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
internal class V8Recognition(context: Context, target: ReviewTarget) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val models = mutableListOf<OrtSession>()
    private val quest = target == ReviewTarget.SHOGI_QUEST
    private val boardCropWidth = if (quest) 160 else null
    private val modelDirectory = when (target) {
        ReviewTarget.SHOGI_QUEST -> "shogi_v8/quest"
        ReviewTarget.SHOGI_WARS -> "shogi_v8"
    }
    private fun model(name: String): OrtSession {
        val bytes = contextAssets.open("$modelDirectory/$name.onnx").use { it.readBytes() }
        return OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(1)
            options.setInterOpNumThreads(1)
            env.createSession(bytes, options).also { models += it }
        }
    }
    private val contextAssets = context.assets
    private val boardNet: OrtSession
    private val handNet: OrtSession
    private val digitNet: OrtSession
    private val questDigit by lazy(LazyThreadSafetyMode.NONE) { model("digit-jitter") }
    private val questBoard by lazy(LazyThreadSafetyMode.NONE) { model("board-stroke-jitter") }
    private val cascadeStructure by lazy(LazyThreadSafetyMode.NONE) { model("board-cascade-structure") }
    private val cascadeGlyph by lazy(LazyThreadSafetyMode.NONE) { model("board-cascade-glyph") }
    private val cascade = QuestCascadeBoard()
    private var cascadeFrame: Triple<Int, Int, Crop>? = null
    fun resetBoardCache() {
        cascade.reset()
        cascadeFrame = null
    }
    init {
        try { boardNet = model("board"); handNet = model("hand"); digitNet = model("digit") }
        catch (e: Exception) { close(); throw e }
    }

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
    private data class D(val k:Int,val x:Float,val y:Float,val w:Float,val h:Float,val score:Float)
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
    private fun decode(logits:FloatArray,reg:FloatArray,i:Int,c:Int,w:Int,h:Int):List<D> {
        val ww=w/4;val hh=h/4;val n=ww*hh;val cls=IntArray(n);val score=FloatArray(n)
        for(j in 0 until n){var k=0;for(q in 1 until c)if(logits[(i*c+q)*n+j]>logits[(i*c+k)*n+j])k=q;cls[j]=k;score[j]=sigmoid(logits[(i*c+k)*n+j])}
        val out=mutableListOf<D>()
        for(y in 0 until hh)for(x in 0 until ww){val j=y*ww+x;val s=score[j];if(s<.15f)continue
            var peak=true;for(yy in max(0,y-1)..min(hh-1,y+1))for(xx in max(0,x-1)..min(ww-1,x+1))if(score[yy*ww+xx]>s)peak=false
            if(!peak)continue
            fun p(k:Int)=reg[(i*4+k)*n+j]
            out+=D(cls[j],(x+p(0).coerceIn(0f,1f))*4/w,(y+p(1).coerceIn(0f,1f))*4/h,exp(p(2).coerceIn(-2f,5f))*4/w,exp(p(3).coerceIn(-2f,5f))*4/h,s)
        };return out.sortedBy{it.x}
    }
    private fun detectionBox(c:Crop, d:D,kind:String,label:String):HandCropBox? {
        val l=(c.l+(d.x-d.w/2)*c.w).roundToInt().coerceIn(c.l,c.r);val r=(c.l+(d.x+d.w/2)*c.w).roundToInt().coerceIn(c.l,c.r)
        val t=(c.t+(d.y-d.h/2)*c.h).roundToInt().coerceIn(c.t,c.b);val b=(c.t+(d.y+d.h/2)*c.h).roundToInt().coerceIn(c.t,c.b)
        return if(l<r && t<b)HandCropBox(l,t,r,b,kind,label)else null
    }
    private fun assign(pieces:List<D>,digits:List<D>):Map<PieceType,Int> {
        val assigned=List(pieces.size){mutableListOf<D>()}
        for(d in digits){val matches=pieces.mapIndexedNotNull{idx,p ->
            val dx=max(0f,abs(d.x-p.x)-p.w/2)/p.w;val dy=max(0f,abs(d.y-p.y)-p.h/2)/p.h
            if(dx<=.65f && dy<=.65f)idx to (((d.x-p.x)/p.w).pow(2)+((d.y-p.y)/p.h).pow(2)) else null
        }.sortedBy{it.second};require(matches.isNotEmpty() && (matches.size==1 || matches[1].second-matches[0].second>=.10f)){"数字の対応先が不明です"};assigned[matches[0].first]+=d}
        val result=mutableMapOf<PieceType,Int>()
        for((i,p)in pieces.withIndex()){val ch=handKinds[p.k];val type=PieceType.fromSfen(ch);require(type !in result){"持ち駒の駒種が重複"};val raw=assigned[i].sortedBy{it.x}.joinToString(""){it.k.toString()};val n=if(raw.isEmpty())1 else raw.toIntOrNull()?:0;require(!raw.startsWith("0") && n in 1..caps.getValue(ch)){"持ち駒枚数が不正"};result[type]=n}
        return result
    }
    private fun digitNeighbors(piece: D, digits: List<D>): Boolean = digits.any { digit ->
        abs(piece.x - digit.x) <= .90f * piece.w + digit.w / 2 &&
            abs(piece.y - digit.y) <= .90f * piece.h + digit.h / 2
    }

    /**
     * Reclassify only affected trays, only after the unmodified reading fails.
     * Do not silently change a piece separated from all actual red badges.
     */
    private fun retryHandsWithoutBadges(
        regions: List<V8ImageInput.Rgb>, strips: List<V8ImageInput.Rgb>,
        pieces: List<List<D>>, digits: List<List<D>>
    ): List<List<D>>? {
        val changed = List(2) { i ->
            val tray = pieces[i]
            val badges = digits[i]
            val duplicates = tray.groupBy { it.k }.values.filter { it.size > 1 }.flatten()
            if (duplicates.none { digitNeighbors(it,badges) }) null else {
                val rgb = regions[i]
                QuestHandBadgeMask.erase(rgb) { x,y ->
                    badges.any { d ->
                        abs((x + .5f) / rgb.width - d.x) <= d.w * .8f + .006f &&
                            abs((y + .5f) / rgb.height - d.y) <= d.h * .8f + .006f
                    }
                }?.let { V8ImageInput.fitHand(it) }
            }
        }
        if (changed.all { it == null }) return null
        val read = execute(handNet,V8ImageInput.hands(List(2) { changed[it] ?: strips[it] },320,48),
            longArrayOf(2,3,48,320))
        return List(2) { i ->
            if (changed[i] == null) pieces[i] else {
                val original = pieces[i]
                val patched = decode(read[0],read[1],i,7,320,48)
                if (patched.isEmpty() || patched.size != patched.distinctBy { it.k }.size) return null
                fun same(a: D,b: D): Boolean = a.k == b.k &&
                    abs(a.x-b.x) <= max(.014f,.30f*a.w) && abs(a.y-b.y) <= max(.06f,.35f*a.h)
                if (original.any { old -> !digitNeighbors(old,digits[i]) && patched.none { same(old,it) } } ||
                    patched.any { new -> !digitNeighbors(new,digits[i]) && original.none { same(new,it) } }) return null
                patched
            }
        }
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

    /** A failed alternative must not replace the diagnostics of the main reading. */
    private fun candidate(
        board: List<Piece?>, crops: List<Crop>, pieces: List<List<D>>, digits: List<List<D>>,
        turn: Side, start: Long, suffix: String = "",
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
            val pos = ShogiPosition(board, turn, hands, 1)
            require(Side.entries.all { side -> board.count { it?.type == PieceType.KING && it.side == side } == 1 }) { "王の枚数が不正" }
            require(ReviewStateTracker.inventoryIsValid(pos)) { "駒種別の総枚数が不整合" }
            val ms = (System.nanoTime() - start) / 1_000_000
            return BoardRecognition(ReviewStateTracker.format(pos), "DNN v8$suffix: 盤上${occupied}枚・持ち駒${40-occupied}枚・${ms}ms", occupied, board, handCrops = trace)
        } catch (e: Exception) {
            return BoardRecognition(null, "DNN v8 認識未確定: ${e.message}", occupied, diagnosticBoard = board, handCrops = trace)
        }
    }

    fun recognize(frame:Bitmap, geometry:BoardRect, top:BoardRect,bottom:BoardRect,turn:Side):BoardRecognition {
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
            val primary = if (quest) {
                val key = Triple(w,h,bc)
                if (key != cascadeFrame) { resetBoardCache(); cascadeFrame = key }
                runCatching {
                    val classes = cascade.read(boardPixels,
                        { image, n -> execute(cascadeStructure,image,longArrayOf(n.toLong(),3,32,32),boardOnly=true)[0] },
                        { image, n -> execute(cascadeGlyph,image,longArrayOf(n.toLong(),2,32,32),boardOnly=true)[0] })
                    classes.map(::boardPiece)
                }.getOrElse { resetBoardCache(); null }
            } else null
            val initial = primary ?: readBoard(boardNet,boardTensor,3)
            diagnostic = initial
            val handPixels = original.map { readRegion(frame,it) }
            val strips = handPixels.map { V8ImageInput.fitHand(it) }
            val ph = execute(handNet,V8ImageInput.hands(strips,320,48),longArrayOf(2,3,48,320))
            val pieces = List(2) { decode(ph[0],ph[1],it,7,320,48) }
            val digitTensor = V8ImageInput.hands(strips,640,96)
            fun digits(net: OrtSession): List<List<D>> {
                val z = execute(net,digitTensor,longArrayOf(2,3,96,640))
                return List(2) { decode(z[0],z[1],it,10,640,96) }
            }
            val newer = if (quest) runCatching { digits(questDigit) }.getOrNull() else null
            val older by lazy(LazyThreadSafetyMode.NONE) { digits(digitNet) }
            val firstDigits = newer ?: older
            val main = candidate(initial,original,pieces,firstDigits,turn,start,
                if (primary != null) "・盤面CNN" else "")
            if (!quest || main.sfen != null) return main
            val previousDigits = if (newer != null) runCatching { older }.getOrNull() else null
            if (previousDigits != null) {
                val previous = candidate(initial,original,pieces,previousDigits,turn,start,
                    if (primary != null) "・盤面CNN・枚数再読込" else "・枚数再読込")
                if (previous.sfen != null) return previous
            }
            // A rejected new reading must not poison the next frame's cache.
            // Keep the original board backstop and reuse the exact same hand detections.
            val board = if (primary != null) {
                resetBoardCache()
                readBoard(boardNet,boardTensor,3)
            } else initial
            if (primary != null) {
                for (counts in listOfNotNull(firstDigits, previousDigits).distinct()) {
                    val previous = candidate(board,original,pieces,counts,turn,start,"・盤面従来方式")
                    if (previous.sfen != null) return previous
                }
            }
            val trials by lazy(LazyThreadSafetyMode.NONE) {
                listOfNotNull(firstDigits,previousDigits).distinct().mapNotNull { counts ->
                    runCatching { retryHandsWithoutBadges(handPixels,strips,pieces,counts) }.getOrNull()
                        ?.let { it to counts }
                }
            }

            val handsAndDigits = listOfNotNull(firstDigits, previousDigits).mapNotNull { digits ->
                val hands = runCatching {
                    mapOf(Side.WHITE to assign(pieces[0], digits[0]), Side.BLACK to assign(pieces[1], digits[1]))
                }.getOrNull() ?: return@mapNotNull null
                hands to digits
            }.distinctBy { it.first }
            // Do not change the board to compensate for conflicting hand readings.
            if (handsAndDigits.size == 1) {
                val (hands,resolvedDigits) = handsAndDigits.single()
                val plan = QuestCellRecovery.plan(ShogiPosition(board,turn,hands,1))
                if (plan != null) {
                    val readings = runCatching {
                        val input = QuestStrokeInput.build(boardPixels,boardTensor,plan.squares)
                        plan.squares.zip(readBoard(questBoard,input,5,plan.squares.size)).toMap()
                    }.getOrNull()
                    val repair = readings?.let { QuestCellRecovery.unique(listOf(plan),it) }
                    if (repair != null) {
                        val retry = candidate(repair.position.board,original,pieces,resolvedDigits,turn,start,
                            "・${Squares.japanese(repair.square)}再読込")
                        if (retry.sfen != null) return retry
                    }
                }
            }
            val candidateBoards = listOfNotNull(primary,board).distinct()
            val repairedHands = trials.flatMap { (retry,counts) ->
                candidateBoards.map { proposed ->
                    val suffix = if (proposed == primary) "・盤面CNN・持ち駒再読込" else "・持ち駒再読込"
                    candidate(proposed,original,retry,counts,turn,start,suffix)
                }
            }.filter { it.sfen != null }.distinctBy { it.sfen }
            return repairedHands.singleOrNull() ?: main
        } catch (e: Exception) {
            resetBoardCache()
            return BoardRecognition(null,"DNN v8 認識未確定: ${e.message}",diagnostic?.count { it != null } ?: 0,diagnosticBoard=diagnostic)
        }
    }
    override fun close(){models.asReversed().forEach{it.close()};models.clear()}
}
