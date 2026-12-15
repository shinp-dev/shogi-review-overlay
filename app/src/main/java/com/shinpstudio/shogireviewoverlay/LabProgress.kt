package com.shinpstudio.shogireviewoverlay

import java.util.concurrent.atomic.AtomicLong

internal enum class LabSource { MANUAL, CAPTURE }
internal enum class LabStage { PREVIEW, FINAL, BOOK, FALLBACK }
internal class LabGeneration {
    private val counter = AtomicLong()
    fun next(): Long = counter.incrementAndGet()
    fun isCurrent(generation: Long): Boolean = counter.get() == generation
    fun invalidate(generation: Long): Boolean = generation > 0L && counter.compareAndSet(generation, generation + 1)
}

/** One accepted position, with one acknowledged render per actually drawn stage. */
internal class LabRun(
    val generation: Long, val source: LabSource, private val acceptedAt: Long,
    val budgetMs: Int = 1000, private val previewCount: Int = 3
) {
    private var previewDrawn = false
    private var finalDrawn = false
    @Synchronized fun markDrawn(stage: LabStage, count: Int, drawnAt: Long): Long? {
        if (count !in 1..3 || drawnAt < acceptedAt || finalDrawn) return null
        if (stage == LabStage.PREVIEW) {
            if (previewDrawn || count != previewCount) return null
            previewDrawn = true
        } else {
            finalDrawn = true
        }
        return drawnAt - acceptedAt
    }
}

internal class FirstLabTriple<T>(private val wanted: Int) {
    private var emitted = false
    // Called with only legal, distinct, definite candidates from a single depth.
    fun take(depth: Int, candidates: List<T>): List<T>? {
        if (emitted || wanted !in 1..3 || depth < 2 || candidates.size != wanted || candidates.distinct().size != wanted) return null
        emitted = true
        return candidates
    }
}

internal data class LabPresentation(val run: LabRun, val stage: LabStage)
