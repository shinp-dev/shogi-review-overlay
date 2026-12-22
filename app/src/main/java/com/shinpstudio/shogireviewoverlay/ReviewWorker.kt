package com.shinpstudio.shogireviewoverlay

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import java.util.concurrent.Executors

/** Owns the serial native resources. Only submit/retire and completion run on main. */
internal class ReviewWorker(private val context: Context, private val main: Handler) {
    private val executor = Executors.newSingleThreadExecutor()
    private val model = lazy { ShogiScreenRecognizer(context) }
    private val usi = lazy { UsiEngine(context, keepAlive = true) }
    val recognizer by model
    val analysis by lazy { ReviewAnalysis(context, recognizer, usi.value) }
    var inFlight = false
        private set
    val terminated get() = executor.isTerminated

    // On acceptance this takes ownership of every bitmap until compute returns.
    fun <T> submit(vararg images: Bitmap, compute: ReviewWorker.() -> T, done: (Result<T>) -> Unit) {
        check(!inFlight)
        executor.execute {
            val result = try { Result.success(compute()) }
                catch (error: Exception) { Result.failure<T>(error) }
                finally { images.forEach { it.recycle() } }
            main.post {
                inFlight = false
                done(result)
            }
        }
        inFlight = true
    }

    fun retire() {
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
