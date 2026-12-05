package com.shinpstudio.shogireviewoverlay

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import javax.imageio.ImageIO

private val kinds=listOf(".","K","R","B","G","S","N","L","P","+R","+B","+S","+N","+L","+P")
private val codes=kinds+kinds.drop(1).map { it.lowercase() }
fun cells(sfen:String): IntArray {
    val s=sfen.substringBefore(' ').replace("/","")
    return Regex("\\+?[A-Za-z]|[1-9]").findAll(s).flatMap { m ->
        val x=m.value
        if (x.first().isDigit()) List(x.toInt()){0}.asSequence() else sequenceOf(codes.indexOf(x).also { require(it>0) })
    }.toList().toIntArray()
}
fun main(args:Array<String>) {
    val a=File(args[0]); val dir=File(args[1]);val env=OrtEnvironment.getEnvironment()
    val offsets=arrayOf(intArrayOf(0,0),intArrayOf(7,7),intArrayOf(-9,5),intArrayOf(3,-3),intArrayOf(-3,2))
    val rows=File(dir,"evaluation-independent.csv").readLines(Charsets.UTF_8)
    val cols=rows.first().removePrefix("\uFEFF").split(',')
    val path=cols.indexOf("image");val truth=cols.indexOf("sfen");val ply=cols.indexOf("ply")
    val opts=OrtSession.SessionOptions().apply { setIntraOpNumThreads(1);setInterOpNumThreads(1) }
    env.createSession(File(a,"board-cascade-structure.onnx").absolutePath,opts).use { s ->
    env.createSession(File(a,"board-cascade-glyph.onnx").absolutePath,opts).use { g ->
    fun run(m:OrtSession,c:Long)=QuestCascadeBoard.Classifier { x,n ->
        OnnxTensor.createTensor(env,FloatBuffer.wrap(x),longArrayOf(n.toLong(),c,32,32)).use { t ->
            m.run(mapOf("image" to t)).use { res ->
                val fb=(res.get("logits").get() as OnnxTensor).floatBuffer
                FloatArray(fb.remaining()).also { fb.get(it) }
            }
        }
    }
    val structure=run(s,3);val glyph=run(g,2)
    val engines=List(4){QuestCascadeBoard()}
    val full=List(4){QuestCascadeBoard()}
    val timings=Array(4){mutableListOf<Double>()}
    val exact=IntArray(4);val cachedDifference=IntArray(4);val scanned=IntArray(4)
    val rows0=rows.drop(1).filter{it.isNotBlank()}.map { it.split(',') }.sortedBy{it[ply].toInt()}
    for ((idx,row) in rows0.withIndex()) {
        val im=ImageIO.read(File(dir,row[path]))
        val y=cells(row[truth])
        for (i in engines.indices) {
            val (dx,dy)=offsets[if(i<3)i else 3+idx%2]
            val w=1055;val h=1152
            val pix=V8ImageInput.Rgb(w,h,im.getRGB(13+dx,430+dy,w,h,null,0,w))
            val t=System.nanoTime()
            val f=engines[i].read(pix,{ data,n -> scanned[i]+=n; structure.logits(data,n) },glyph)
            timings[i]+=(System.nanoTime()-t)/1e6
            full[i].reset()
            val all=full[i].read(pix,structure,glyph)
            if (!f.contentEquals(all)) cachedDifference[i]++
            if (f.contentEquals(y)) exact[i]++ else
                println("error sweep=$i ply=${row[ply]} "+f.indices.filter{f[it]!=y[it]}.joinToString{ "$it:${codes[y[it]]}>${codes[f[it]]}" })
        }
    }
    for (i in engines.indices) println("case=$i exact=${exact[i]}/${rows0.size} cacheMismatch=${cachedDifference[i]} reads=${scanned[i]} medianMs=${"%.2f".format(timings[i].drop(1).sorted()[rows0.size/2])}")
    } }
    opts.close();env.close()
}
