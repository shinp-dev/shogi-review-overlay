package com.shinpstudio.shogireviewoverlay

import android.graphics.Bitmap
import android.graphics.Rect
import android.media.Image
import android.util.Log

/** Read-only verification of one expected move. No engine, input service or UI handle. */
internal class QuestInputVerifier(
    private val generation: Long,
    private val worker: ReviewWorker,
    private val geometry: BoardRect,
    private val hands: Pair<BoardRect, BoardRect>,
    private val expected: List<ShogiPosition>,
    private val regions: List<Rect>,
    private val snapshot: ((Bitmap?, Long) -> Unit) -> Unit,
    private val projection: () -> Image?,
    private val current: () -> Boolean,
) {
    private val tag = "ShogiReviewOneMove"

    fun observe(sample: QuestReviewTurn.Sample) {
        if (!current()) { sample.cancel(); return }
        Log.d(tag, "turn=$generation snapshot=${sample.id}")
        snapshot receive@{ bitmap, token ->
            if (!sample.awaiting()) { bitmap?.recycle(); return@receive }
            if (!current()) {
                bitmap?.recycle()
                sample.cancel()
                return@receive
            }
            val stamp = try { bitmap?.let { QuestCaptureFingerprint.bitmap(it, regions) } }
                catch (_: Exception) { null }
            val stable = sample.sampled(stamp, token)
            Log.d(tag, "turn=$generation reply=${sample.id} valid=${stamp != null} stable=$stable")
            if (!stable || bitmap == null || stamp == null) {
                bitmap?.recycle()
                return@receive
            }
            compare(sample, bitmap, stamp)
        }
    }

    private fun compare(sample: QuestReviewTurn.Sample, window: Bitmap, stamp: String) {
        val frame = projection()
        val copy = try { frame?.let(::imageBitmap) } catch (_: Exception) { null }
        if (copy == null) {
            window.recycle()
            sample.verified(false)
            return
        }
        try {
            worker.submit(window, copy, compute = {
                val key = QuestCaptureFingerprint.bitmap(copy, regions)
                val matches = key != null && QuestInputSettlement.matches(
                    expected, read(window), key == stamp
                ) { read(copy) }
                Log.d(tag, "turn=$generation sourcesEqual=${key == stamp} sameOutcome=$matches")
                if (matches) key else null
            }) { result ->
                if (!current()) { sample.cancel(); return@submit }
                result.exceptionOrNull()?.let { Log.w(tag, "Verification failed", it) }
                val key = result.getOrNull()
                val unchanged = key != null && projectionUnchanged(frame, key)
                Log.d(tag, "turn=$generation verify=${sample.id} expected=${key != null} current=$unchanged")
                sample.verified(unchanged)
            }
        } catch (error: Exception) {
            window.recycle()
            copy.recycle()
            sample.verified(false)
        }
    }

    private fun read(bitmap: Bitmap): ShogiPosition? {
        if (!current()) return null
        val recognizer = worker.recognizer
        recognizer.clearCache()
        val state = recognizer.recognize(bitmap, geometry, expected.first().turn, handFrames = hands)
        if ((state.gridOrCellRepair && !state.confirmedKindRepair) || state.offsetX != 0 || state.offsetY != 0)
            return null
        return state.sfen?.let(Sfen::parse)
    }

    // The selected app may advance while recognition runs. Compare only within
    // that source here. A retained frame cannot count as a second observation.
    private fun projectionUnchanged(frame: Image?, stamp: String): Boolean {
        val latest = projection() ?: return false
        if (latest === frame) return true
        return try {
            val copy = imageBitmap(latest)
            try { QuestCaptureFingerprint.bitmap(copy, regions) == stamp }
            finally { copy.recycle() }
        } catch (_: Exception) { false }
    }
}
