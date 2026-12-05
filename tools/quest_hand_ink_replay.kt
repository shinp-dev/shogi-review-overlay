package com.shinpstudio.shogireviewoverlay

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.awt.image.BufferedImage
import java.io.File
import java.nio.FloatBuffer
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow

/** Desktop replay of the Android crop, exact ONNX classifiers and count assignment. */
private val board = QuestHandInk.Box(13,430,1068,1582)
private val trays = listOf(QuestHandInk.Box(238,277,1065,419),QuestHandInk.Box(11,1588,829,1729))
private fun QuestHandInk.Box.shift(x: Int,y: Int) = QuestHandInk.Box(l+x,t+y,r+x,b+y)
private fun BufferedImage.region(b: QuestHandInk.Box) =
    V8ImageInput.Rgb(b.w,b.h,getRGB(b.l,b.t,b.w,b.h,null,0,b.w))
private fun hands(s: String): Map<Char,Int> = Regex("(\\d*)([RBGSNLPrbgsnlp])").findAll(s)
    .associate { it.groupValues[2][0] to (it.groupValues[1].toIntOrNull() ?: 1) }

private data class D(val k: Int,val x: Float,val y: Float,val w: Float,val h: Float)
private fun run(env: OrtEnvironment,net: OrtSession,data: FloatArray,shape: LongArray): List<FloatArray> =
    OnnxTensor.createTensor(env,FloatBuffer.wrap(data),shape).use { t ->
        net.run(mapOf("image" to t)).use { z ->
            listOf("logits","boxes").mapNotNull { name ->
                (z.get(name).orElse(null) as? OnnxTensor)?.floatBuffer?.let { b ->
                    FloatArray(b.remaining()).also { b.get(it) }
                }
            }
        }
    }
private fun decode(a: FloatArray,b: FloatArray,side: Int): List<D> {
    val w=160
    val h=24
    val n=w*h
    val scores=FloatArray(n)
    val classes=IntArray(n)
    for (i in 0 until n) {
        var best=0
        for (c in 1..9) if (a[(side*10+c)*n+i]>a[(side*10+best)*n+i]) best=c
        classes[i]=best
        scores[i]=1f/(1f+exp(-a[(side*10+best)*n+i]))
    }
    return buildList {
        for (y in 0 until h) for (x in 0 until w) {
            val j=y*w+x
            if (scores[j]<.15f) continue
            if ((maxOf(0,y-1)..minOf(h-1,y+1)).any { yy ->
                (maxOf(0,x-1)..minOf(w-1,x+1)).any { xx -> scores[yy*w+xx]>scores[j] }
            }) continue
            fun f(i: Int)=b[(side*4+i)*n+j]
            add(D(classes[j],(x+f(0).coerceIn(0f,1f))/w,(y+f(1).coerceIn(0f,1f))/h,
                exp(f(2).coerceIn(-2f,5f))/w,exp(f(3).coerceIn(-2f,5f))/h))
        }
    }
}
private fun assign(p: List<D>,d: List<D>,upper: Boolean): Map<Char,Int>? {
    val matched=List(p.size){mutableListOf<D>()}
    for (dg in d) {
        val match=p.mapIndexedNotNull { i,q ->
            val dx=max(0f,abs(dg.x-q.x)-q.w/2)/q.w
            val dy=max(0f,abs(dg.y-q.y)-q.h/2)/q.h
            if(dx<=.65f && dy<=.65f) i to (((dg.x-q.x)/q.w).pow(2)+((dg.y-q.y)/q.h).pow(2)) else null
        }.sortedBy{ it.second }
        if (match.isEmpty() || (match.size>1 && match[1].second-match[0].second<.10f)) return null
        matched[match[0].first].add(dg)
    }
    val result=mutableMapOf<Char,Int>()
    for ((i,kind) in p.withIndex()) {
        val k=QuestHandInk.KINDS[kind.k].let { if (upper) it.lowercaseChar() else it }
        if (k in result || matched[i].size>1) return null
        val qty=matched[i].singleOrNull()?.k ?: 1
        if (qty !in 1..9) return null
        result[k]=qty
    }
    return result
}

private class Replay(env: OrtEnvironment,private val dir: File) : AutoCloseable {
    private val e=env
    private val opt=OrtSession.SessionOptions().apply { setIntraOpNumThreads(1);setInterOpNumThreads(1) }
    private fun model(n: String)=e.createSession(File(dir,"$n.onnx").absolutePath,opt)
    private val hand=model("hand-ink")
    private val di=model("digit-jitter")
    private val oldDi=model("digit")
    fun go(im: BufferedImage,brd: QuestHandInk.Box,tr: List<QuestHandInk.Box>): Pair<List<Char>, List<Map<Char,Int>>> {
        val px=tr.map(im::region)
        val pp=List(2){i -> QuestHandInk.plates(px[i],tr[i],brd,i==0)}
        val p=pp.flatten()
        val scores=if(p.isEmpty()) FloatArray(0) else run(e,hand,QuestHandInk.tensor(p),longArrayOf(p.size.toLong(),2,32,32))[0]
        var at=0
        val ds=pp.mapIndexed { j,list ->
            val c=tr[j]
            list.map { sample ->
                val k=(0..6).maxBy { scores[at+it] }
                at+=7
                val b=sample.bounds
                D(k,((b.l+b.r)*.5f-c.l)/c.w,((b.t+b.b)*.5f-c.t)/c.h,b.w.toFloat()/c.w,b.h.toFloat()/c.h)
            }
        }
        val kinds=ds.flatMapIndexed { i,items -> items.map {
            QuestHandInk.KINDS[it.k].let { k -> if(i==0)k.lowercaseChar() else k }
        } }.sorted()
        val digits=V8ImageInput.hands(px.map(V8ImageInput::fitHand),640,96)
        val decoded=listOf(di,oldDi).mapNotNull { m ->
            val (a,b)=run(e,m,digits,longArrayOf(2,3,96,640))
            val u=assign(ds[0],decode(a,b,0),true) ?: return@mapNotNull null
            val v=assign(ds[1],decode(a,b,1),false) ?: return@mapNotNull null
            u+v
        }.distinct()
        return kinds to decoded
    }
    override fun close() { oldDi.close();di.close();hand.close();opt.close() }
}
fun main(args: Array<String>) {
    val dir=File(args[0]);val root=File(args[1]);val e=OrtEnvironment.getEnvironment()
    val names=File(root,"evaluation-independent.csv").readLines()
    val keys=names.first().removePrefix("\uFEFF").split(',')
    val index=keys.indexOf("image");val sfen=keys.indexOf("sfen")
    val rows=names.drop(1).filter { it.isNotBlank() }.map { it.split(',') }
    Replay(e,dir).use { r ->
        val shifts=listOf(0 to 0,10 to 8,-12 to -7,3 to -3)
        val count=IntArray(shifts.size)
        val kind=IntArray(shifts.size)
        for (row in rows) {
            val img=ImageIO.read(File(root,row[index]))
            val want=hands(row[sfen].split(' ')[2])
            for ((ix,shift) in shifts.withIndex()) {
                val (x,y)=shift
                val frames=trays.map { it.shift(x,y) }.map {
                    QuestHandInk.Box(it.l.coerceAtLeast(0),it.t.coerceAtLeast(0),
                        it.r.coerceAtMost(img.width),it.b.coerceAtMost(img.height))
                }
                val (k,d)=r.go(img,board.shift(x,y),frames)
                if(k==want.keys.sorted())kind[ix]++
                if(want in d)count[ix]++
            }
        }
        println("shifts=$shifts; pieceKind=${kind.toList()}; wholeHands=${count.toList()}; n=${rows.size}")
        if(args.size>=3) {
            val real=File(args[2])
            val nums=(3695..3698)
            val qr=QuestHandInk.Box(10,366,913,1348)
            for(n in nums) {
                val file=File(real,"100000$n.png")
                if(!file.exists())continue
                val img=ImageIO.read(file)
                val tt=listOf(QuestHandInk.Box(218,243,914,349),QuestHandInk.Box(19,1361,701,1473))
                val (k,d)=r.go(img,qr,tt)
                println("case ${n-3694}: kinds=$k counts=$d")
            }
        }
    }
}
