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
    private val snapshot: (() -> Boolean, (QuestWindowShot?) -> Unit) -> Unit,
    private val projection: () -> CaptureLease<Image>?,
    private val current: () -> Boolean,
    private val refreshProjection: (() -> Unit) -> Unit,
    private val focused: () -> Boolean,
    private val onMatched: (ShogiPosition) -> Unit,
) {
    private val tag = "ShogiReviewOneMove"

    // This cache lives for one gesture on the serial worker. It can only contain
    // a direct reading of the expected position from the preceding observation.
    private data class Prepared(val source: QuestReviewTurn.Sample, val position: ShogiPosition)
    private var prepared: Prepared? = null

    // Main looper only. The controller accepts at most one early observation.
    private data class Projected(val source: CaptureLease<Image>, val position: ShogiPosition, val stamp: String)
    // Identity only. This does not retain the image or access a released handle.
    private var projected: Projected? = null

    fun projectionTime(): Long = runCatching { projection()?.get()?.timestamp }.getOrNull() ?: 0L

    fun probe(probe: QuestReviewTurn.Projection) {
        if (!current() || worker.inFlight || !worker.usesV8) return
        val frame = projection() ?: return
        val timestamp = runCatching { frame.get().timestamp }.getOrNull() ?: return
        if (!probe.canRead(timestamp)) return
        val lease = frame.retain()
        try {
            worker.submitFrame(lease, compute = early@{ bitmap ->
                if (!current()) return@early null
                val key = QuestCaptureFingerprint.bitmap(bitmap, regions) ?: return@early null
                val position = readExpected(bitmap) ?: return@early null
                key to position
            }) { result ->
                val (key, position) = result.getOrNull() ?: return@submitFrame
                if (current() && probe.offer(key, timestamp, ::recheck)) {
                    projected = Projected(frame, position, key)
                    Log.d(tag, "turn=$generation projection_prepared")
                }
            }
        } catch (error: Exception) {
            lease.close()
            Log.w(tag, "Projection preparation skipped", error)
        }
    }

    // The first image was recognized directly as a legal outcome. The second
    // must be newly acquired after the full interval, still focused and current,
    // with identical RGB throughout the board and both hands.
    private fun recheck(check: QuestReviewTurn.Recheck) {
        val first = projected
        if (first == null || !current() || worker.inFlight || !worker.usesV8 || !focused()) {
            check.unavailable()
            return
        }
        refreshProjection refresh@{
            if (!check.awaiting()) return@refresh
            val frame = projection()
            if (frame == null || frame === first.source || !current() || worker.inFlight || !focused()) {
                check.unavailable()
                return@refresh
            }
            val lease = frame.retain()
            try {
                val timestamp = lease.get().timestamp
                worker.submitFrame(lease, compute = { bitmap ->
                    QuestCaptureFingerprint.bitmap(bitmap, regions)
                }) { result ->
                    if (!check.awaiting()) return@submitFrame
                    val key = result.getOrNull()?.takeIf {
                        current() && worker.usesV8 && projectionUnchanged(frame, it) && focused()
                    }
                    check.complete(key, timestamp) {
                        onMatched(first.position)
                        Log.d(tag, "turn=$generation confirmed_by_projection")
                    }
                }
            } catch (error: Exception) {
                lease.close()
                check.unavailable()
                Log.w(tag, "Projection refresh skipped", error)
            }
        }
    }

    fun observe(sample: QuestReviewTurn.Sample) {
        if (!current()) { sample.cancel(); return }
        Log.d(tag, "turn=$generation snapshot=${sample.id}")
        snapshot({ sample.awaiting() && current() }) receive@{ shot ->
            if (!sample.awaiting()) { shot?.bitmap?.recycle(); return@receive }
            if (!current()) {
                shot?.bitmap?.recycle()
                sample.cancel()
                return@receive
            }
            val stable = sample.sampled(shot?.stamp, shot?.token ?: 0L)
            Log.d(tag, "turn=$generation reply=${sample.id} valid=${shot != null} stable=$stable")
            if (shot == null) return@receive
            when {
                stable -> compare(sample, shot.bitmap, shot.stamp)
                sample.mayPrepare() && !worker.inFlight && worker.usesV8 -> prepare(sample, shot.bitmap)
                else -> shot.bitmap.recycle()
            }
        }
    }

    private fun readExpected(bitmap: Bitmap): ShogiPosition? =
        read(bitmap, preparing = true)?.takeIf { position ->
            expected.any { QuestInputSettlement.expected(position, it) }
        }

    private fun prepare(sample: QuestReviewTurn.Sample, bitmap: Bitmap) {
        try {
            worker.submit<Unit>(bitmap, compute = {
                prepared = null
                readExpected(bitmap)?.let { prepared = Prepared(sample, it) }
            }) { result ->
                result.exceptionOrNull()?.let { Log.w(tag, "Early recognition skipped", it) }
            }
        } catch (error: Exception) {
            bitmap.recycle()
            Log.w(tag, "Early recognition unavailable", error)
        }
    }

    private fun compare(sample: QuestReviewTurn.Sample, window: Bitmap, stamp: String) {
        val hybrid = sample.confirmsProjection()
        val early = if (hybrid) projected else null
        projected = null
        val frame = projection()
        if (frame == null) {
            window.recycle()
            sample.verified(false)
            return
        }
        // A *different*, fresh window screenshot has already matched the first
        // projection after the stability interval. Recopying that same immutable
        // Image as a third check cannot add evidence. A replacement still needs a read.
        if (early != null && early.source === frame) {
            window.recycle()
            val matches = worker.usesV8 &&
                QuestInputSettlement.confirmsProjection(expected, early.position, stamp, early.stamp)
            Log.d(tag, "turn=$generation verify=${sample.id} hybrid=true sameFrame=true expected=$matches")
            if (matches) onMatched(early.position)
            sample.verified(matches)
            return
        }
        val lease = frame.retain()
        try {
            worker.submitFrame(lease, window, compute = checkImages@{ copy ->
                if (!current()) return@checkImages null
                val prior = prepared
                prepared = null
                val reusable = prior?.takeIf { sample.confirms(it.source) && worker.usesV8 }
                val key = QuestCaptureFingerprint.bitmap(copy, regions)
                // The early pair must still match the latest projection exactly.
                // Only two stable window captures permit a cross-source color difference.
                if (key == null) return@checkImages null
                val outcome = if (hybrid) {
                    early?.position?.takeIf {
                        worker.usesV8 && QuestInputSettlement.confirmsProjection(expected, it, stamp, key)
                    }
                } else QuestInputSettlement.matchingOutcome(
                    expected, reusable?.position ?: read(window), key == stamp
                ) { read(copy, independent = true) }
                Log.d(tag, "turn=$generation hybrid=$hybrid sourcesEqual=${key == stamp} sameOutcome=${outcome != null} " +
                    "prepared_hit=${reusable != null}")
                outcome?.let { key to it }
            }) { result ->
                if (!current()) { sample.cancel(); return@submitFrame }
                result.exceptionOrNull()?.let { Log.w(tag, "Verification failed", it) }
                val match = result.getOrNull()
                val unchanged = match != null && projectionUnchanged(frame, match.first)
                Log.d(tag, "turn=$generation verify=${sample.id} expected=${match != null} current=$unchanged")
                if (match != null && unchanged) onMatched(match.second)
                sample.verified(unchanged)
            }
        } catch (error: Exception) {
            window.recycle()
            lease.close()
            sample.verified(false)
        }
    }

    private fun read(bitmap: Bitmap, preparing: Boolean = false, independent: Boolean = false): ShogiPosition? {
        if (!current() || (preparing && !worker.usesV8)) return null
        val recognizer = worker.recognizer
        recognizer.clearCache(keepExactTiles = !independent)
        val state = recognizer.recognize(bitmap, geometry, expected.first().turn, handFrames = hands)
        // Repairs can inspect pixels outside the fingerprinted regions. Always redo those.
        if (preparing && state.gridOrCellRepair) return null
        if ((state.gridOrCellRepair && !state.confirmedKindRepair) || state.offsetX != 0 || state.offsetY != 0)
            return null
        return state.sfen?.let(Sfen::parse)
    }

    // The selected app may advance while recognition runs. Compare only within
    // that source here. A retained frame cannot count as a second observation.
    private fun projectionUnchanged(frame: CaptureLease<Image>, stamp: String): Boolean {
        val latest = projection() ?: return false
        if (latest === frame) return true
        return try {
            // Only the changed-frame fallback must compare against the exact
            // image current on this looper before enabling the buttons.
            val copy = imageBitmap(latest.get())
            try { QuestCaptureFingerprint.bitmap(copy, regions) == stamp }
            finally { copy.recycle() }
        } catch (_: Exception) { false }
    }
}
