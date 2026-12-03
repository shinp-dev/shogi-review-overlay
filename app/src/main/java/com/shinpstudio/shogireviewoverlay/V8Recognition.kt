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
    private data class Rgb(val w:Int,val h:Int,val px:IntArray) {
        fun cut(c: Crop): Rgb {
            val p=IntArray(c.w*c.h)
            for(y in 0 until c.h) px.copyInto(p,y*c.w,(c.t+y)*w+c.l,(c.t+y)*w+c.r)
            return Rgb(c.w,c.h,p)
        }
    }
    private data class D(val k:Int,val x:Float,val y:Float,val w:Float,val h:Float,val score:Float)
    private fun crop(r:RectF, w:Int,h:Int): Crop {
        require(r.left>=0 && r.top>=0 && r.right<=w && r.bottom<=h) { "枠が画面外です" }
        val c=Crop(r.left.roundToInt(),r.top.roundToInt(),r.right.roundToInt(),r.bottom.roundToInt())
        require(c.w>=8 && c.h>=8) { "枠が小さすぎます" }; return c
    }
    /** PIL-compatible separable triangle filter for resize (antialias on downsampling). */
    private fun resize(src:Rgb,w:Int,h:Int):Rgb {
        fun axis(srcN:Int,dstN:Int):List<Pair<IntArray,FloatArray>> = List(dstN) { i ->
            val scale=srcN.toDouble()/dstN;val radius=max(1.0,scale);val center=(i+.5)*scale-.5
            val lo=max(0,ceil(center-radius).toInt());val hi=min(srcN-1,floor(center+radius).toInt())
            val indices=IntArray(hi-lo+1){lo+it};val weights=FloatArray(indices.size){max(0.0,1-abs(indices[it]-center)/radius).toFloat()};val sum=weights.sum();for(j in weights.indices) weights[j]/=sum
            indices to weights
        }
        fun blend(indices:IntArray,weights:FloatArray,read:(Int)->Int):Int {
            var r=0f;var g=0f;var b=0f
            for(j in indices.indices){val p=read(indices[j]);val a=weights[j];r+=((p shr 16)and 255)*a;g+=((p shr 8)and 255)*a;b+=(p and 255)*a}
            return (r.roundToInt().coerceIn(0,255) shl 16) or (g.roundToInt().coerceIn(0,255) shl 8) or b.roundToInt().coerceIn(0,255)
        }
        if(src.w==w && src.h==h)return src
        val ax=axis(src.w,w);val ay=axis(src.h,h);val tmp=IntArray(w*src.h);val out=IntArray(w*h)
        for(y in 0 until src.h)for(x in 0 until w){val (idx,wt)=ax[x];tmp[y*w+x]=blend(idx,wt){src.px[y*src.w+it]}}
        for(y in 0 until h)for(x in 0 until w){val (idx,wt)=ay[y];out[y*w+x]=blend(idx,wt){tmp[it*w+x]}}
        return Rgb(w,h,out)
    }
    private fun paste(canvas:Rgb, src:Rgb,tile:Crop):Crop {
        val scale=min(tile.w.toDouble()/src.w,tile.h.toDouble()/src.h)
        val w=(src.w*scale).roundToInt().coerceIn(1,tile.w);val h=(src.h*scale).roundToInt().coerceIn(1,tile.h)
        val l=tile.l+(tile.w-w)/2;val t=tile.t+(tile.h-h)/2
        val rgb=resize(src,w,h)
        for(y in 0 until h)rgb.px.copyInto(canvas.px,(t+y)*canvas.w+l,y*w,(y+1)*w)
        return Crop(l,t,l+w,t+h)
    }
    private fun channel(p:Int,c:Int)=((p shr (16-8*c)) and 255)/255f
    private fun boardInput(src:Rgb, box:Crop):FloatArray {
        val im=resize(src,320,320);val out=FloatArray(81*3*24*24)
        // Exact align_corners=false grid_sample geometry from v7; all 81 cells one batch.
        for(i in 0 until 81)for(y in 0 until 24)for(x in 0 until 24){
            val sx=(box.l+(i%9*24+x+.5f)*box.w/216f)/3f-.5f
            val sy=(box.t+(i/9*24+y+.5f)*box.h/216f)/3f-.5f
            val x0=floor(sx).toInt();val y0=floor(sy).toInt();val fx=sx-x0;val fy=sy-y0
            fun at(xx:Int,yy:Int,c:Int):Float=if(xx in 0 until 320 && yy in 0 until 320)channel(im.px[yy*320+xx],c)else 0f
            for(c in 0..2) out[((i*3+c)*24+y)*24+x]=(at(x0,y0,c)*(1-fx)+at(x0+1,y0,c)*fx)*(1-fy)+(at(x0,y0+1,c)*(1-fx)+at(x0+1,y0+1,c)*fx)*fy
        }
        return out
    }
    private fun stripInput(canvas:Rgb, boxes:List<Crop>, w:Int,h:Int):FloatArray {
        val out=FloatArray(2*3*w*h)
        for(i in 0..1){val src=resize(canvas.cut(boxes[i]),w,h);for(c in 0..2)for(j in src.px.indices)out[(i*3+c)*w*h+j]=channel(src.px[j],c)}
        return out
    }
    private fun execute(net:OrtSession,data:FloatArray,shape:LongArray):List<FloatArray> {
        return OnnxTensor.createTensor(env,FloatBuffer.wrap(data),shape).use { tensor ->
            net.run(mapOf("image" to tensor)).use { result ->
                val names=if(net===boardNet)listOf("logits")else listOf("logits","boxes")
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
    fun recognize(frame:Bitmap, geometry:BoardRect, top:BoardRect,bottom:BoardRect,turn:Side):BoardRecognition {
        val start=System.nanoTime();val trace=mutableListOf<HandCropBox>();var board:List<Piece?>?=null;var occupied=0
        try {
            val w=frame.width;val h=frame.height;val bc=crop(geometry.pixels(w,h),w,h);require(bc.w>=180 && bc.h>=180){"盤面枠が小さすぎます"}
            val original=listOf(crop(top.pixels(w,h),w,h),crop(bottom.pixels(w,h),w,h));require(original[0].b<=bc.t && original[1].t>=bc.b){"上下の持ち駒枠と盤面枠を重ねないでください"}
            val px=IntArray(w*h);frame.getPixels(px,0,w,0,0,w,h);val src=Rgb(w,h,px);val canvas=Rgb(960,960,IntArray(960*960){0x727272})
            val br=paste(canvas,src.cut(bc),Crop(160,160,800,800));val strips=listOf(paste(canvas,src.cut(original[0]),Crop(8,8,952,152)),paste(canvas,src.cut(original[1]),Crop(8,808,952,952)))
            val logits=execute(boardNet,boardInput(canvas,br),longArrayOf(81,3,24,24))[0]
            val recognizedBoard=List(81){i->var k=0;for(j in 1..28)if(logits[i*29+j]>logits[i*29+k])k=j;if(k==0)null else{val token=boardKinds[(k-1)%14];Piece(PieceType.fromSfen(token.last()),if(k<=14)Side.BLACK else Side.WHITE,token.startsWith("+"))}}
            board=recognizedBoard; occupied=recognizedBoard.count{it!=null}
            val ph=execute(handNet,stripInput(canvas,strips,320,48),longArrayOf(2,3,48,320));val pd=execute(digitNet,stripInput(canvas,strips,640,96),longArrayOf(2,3,96,640))
            val pieces=List(2){decode(ph[0],ph[1],it,7,320,48)};val digits=List(2){decode(pd[0],pd[1],it,10,640,96)}
            for(i in 0..1){val c=original[i];trace+=HandCropBox(c.l,c.t,c.r,c.b,"tray");pieces[i].mapNotNullTo(trace){detectionBox(c,it,"piece",PieceType.fromSfen(handKinds[it.k]).kanji)};digits[i].mapNotNullTo(trace){detectionBox(c,it,"digit",it.k.toString())}}
            val hands=mapOf(Side.WHITE to assign(pieces[0],digits[0]),Side.BLACK to assign(pieces[1],digits[1]))
            val pos=ShogiPosition(recognizedBoard,turn,hands,1)
            require(Side.entries.all { side -> recognizedBoard.count { it?.type==PieceType.KING && it.side==side }==1 }) { "王の枚数が不正" }
            require(ReviewStateTracker.inventoryIsValid(pos)){"駒種別の総枚数が不整合"}
            val ms=(System.nanoTime()-start)/1_000_000
            return BoardRecognition(ReviewStateTracker.format(pos),"DNN v8: 盤上${occupied}枚・持ち駒${40-occupied}枚・${ms}ms",occupied,recognizedBoard,handCrops=trace)
        } catch(e:Exception){return BoardRecognition(null,"DNN v8 認識未確定: ${e.message}",occupied,diagnosticBoard=board,handCrops=trace)}
    }
    override fun close(){models.asReversed().forEach{it.close()};models.clear()}
}
