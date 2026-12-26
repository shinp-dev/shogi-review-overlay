package com.shinpstudio.shogireviewoverlay

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import android.os.Handler
import java.util.concurrent.Executors

/** Owns a serial analysis queue. Scheduling and completion run on the main looper. */
internal class ReviewWorker(private val context: Context, private val main: Handler) {
    private val executor = Executors.newSingleThreadExecutor()
    private val model = lazy { ShogiScreenRecognizer(context) }
    private val usi = lazy { UsiEngine(context, keepAlive = true) }
    val recognizer by model
    val analysis by lazy { ReviewAnalysis(context, recognizer, usi.value) }
    @Volatile private var retired = false
    private var warmRequested = false
    private var recognitionRequested = false

    // Use the same serial executor as recognition and teardown. No scan or gesture
    // is scheduled by preparation. A failed lazy model can retry on first use.
    fun prepareRecognition() {
        if (recognitionRequested || retired) return
        recognitionRequested = true
        executor.execute {
            if (!retired) {
                try { recognizer.prepare() }
                catch (error: Exception) { android.util.Log.w("ShogiPerf", "Model preparation skipped", error) }
            }
        }
    }

    // Stage the bundled book before the first search, independently of image
    // recognition. Neither the file install nor the handshake starts a search.
    fun warmUp() {
        if (warmRequested || retired) return
        warmRequested = true
        val engine = usi.value
        Thread({
            if (retired) return@Thread
            try { ReviewOpeningBook.prepare(context) }
            catch (error: Exception) { android.util.Log.w("ShogiPerf", "Book preparation skipped", error) }
            try { engine.warmUp { !retired } }
            catch (error: Exception) { android.util.Log.w("ShogiPerf", "Engine warm-up skipped", error) }
        }, "shogi-review-start").start()
    }

    // Main looper only. A confirmation can authorize exact classifier input
    // reuse on the next press on this worker, never reuse of a position.
    var verifiedFor: ReviewInputSession.Permit? = null
    fun takeVerifiedTiles(permit: ReviewInputSession.Permit?): Boolean {
        val previous = verifiedFor
        verifiedFor = null
        return previous != null && previous === permit
    }

    // Count on main. A final comparison may queue behind one speculative read,
    // but two image tasks never use the recognizer concurrently.
    private var pending = 0
    val inFlight get() = pending != 0
    val usesV8 get() = OverlaySettings.useV8(context)
    val terminated get() = executor.isTerminated

    // The caller transfers one lease on acceptance. The reader can be replaced
    // immediately. Release its image before any expensive model or engine call.
    fun <T> submitFrame(frame: CaptureLease<Image>, vararg images: Bitmap,
                        compute: (Bitmap) -> T, done: (Result<T>) -> Unit) {
        submit(*images, compute = {
            val bitmap = frame.use { imageBitmap(it.get()) }
            try { compute(bitmap) } finally { bitmap.recycle() }
        }, done = done)
    }

    // On acceptance this takes ownership of every bitmap until compute returns.
    fun <T> submit(vararg images: Bitmap, compute: () -> T, done: (Result<T>) -> Unit) {
        check(pending < 2)
        executor.execute {
            val result = try { Result.success(compute()) }
                catch (error: Exception) { Result.failure<T>(error) }
                finally { images.forEach { it.recycle() } }
            main.post {
                pending--
                done(result)
            }
        }
        pending++
    }

    fun retire() {
        retired = true
        executor.execute {
            try { if (model.isInitialized()) recognizer.close() }
            finally { if (usi.isInitialized()) usi.value.close() }
        }
        executor.shutdown()
    }
}

/** A stalled worker must not own the next scan. Never queue work behind it or
 * create an unlimited number of model instances if native calls repeatedly hang. */
internal class ReviewWorkers(private val context: Context, private val main: Handler) {
    private var active: ReviewWorker? = null
    private val retiring = mutableListOf<ReviewWorker>()

    fun acquire(): ReviewWorker? {
        retiring.removeAll { it.terminated }
        if (retiring.size >= 2) return null
        return active ?: ReviewWorker(context, main).also { active = it }
    }

    fun retire(worker: ReviewWorker) {
        if (active !== worker) return
        active = null
        retiring.add(worker)
        worker.retire()
    }

    fun close() { active?.let(::retire) }
}
