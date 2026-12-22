package com.shinpstudio.shogireviewoverlay

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.util.Log
import android.view.WindowManager
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * User-approved MediaProjection capture session.
 * The grayscale CNN + engine run entirely on the handset; images are never persisted.
 * An invalid or partial position never replaces the preceding display.
 */
class ReviewCaptureService : Service() {
    companion object {
        const val ACTION_START = "reviewcapture.START"
        const val ACTION_STOP = "reviewcapture.STOP"
        internal const val ACTION_SCAN_STATE = "reviewcapture.SCAN_STATE"
        const val EXTRA_CODE = "projection_code"
        const val EXTRA_DATA = "projection_data"
        private const val CHANNEL = "shogi_capture"
        private const val NOTIFICATION_ID = 311
        private const val OVERLAY_REDRAW_MS = 100L
        private const val FRAME_TIMEOUT_MS = 950L
        private const val PROBE_INTERVAL_MS = 120L
        private const val PROBE_TIMEOUT_MS = 300L
        @Volatile private var running: ReviewCaptureService? = null
        internal fun isScanBusy(): Boolean = running?.let { it.busy.get() || it.pendingInput != null } == true
        fun requestScan(turn: Side, motionOnly: Boolean = false, oneMove: Boolean = false): Boolean {
            val service = running ?: return false
            if (service.stopped) return false
            if (service.pendingInput != null || !service.busy.compareAndSet(false, true)) return true
            service.main.post {
                service.pendingCapture?.takeIf { it.probe }?.let(service::endCapture)
                service.requestedTurn = turn
                service.beginCapture(motionOnly = motionOnly, oneMove = oneMove)
            }
            return true
        }
    }

    private lateinit var reader: ImageReader
    private var appWindow: AppWindowCapture? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private val main = Handler(Looper.getMainLooper())
    private val work = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    private class InputAttempt(
        val ticket: QuestReviewInputService.Ticket, val expected: List<ShogiPosition>,
        val geometry: BoardRect, val hands: Pair<BoardRect,BoardRect>,
        val revision: Long, val isCurrent: () -> Boolean,
    ) {
        val settle = QuestInputSettlement(ticket.stamp)
        var deadline = 0L
    }
    private val inputAutoGate = QuestReviewTurnGate<InputAttempt>()
    private val pendingInput: InputAttempt? get() = inputAutoGate.pending

    private fun refreshInputControls() {
        sendOverlay(Intent(this, OverlayService::class.java).apply { action = ACTION_SCAN_STATE })
    }

    private fun endInput(attempt: InputAttempt, confirmed: Boolean) {
        if (!inputAutoGate.release(attempt)) return
        // Any queued automatic observation must be rebuilt from a fresh frame
        // after the gesture and its independent verification have finished.
        autoFollow.reset()
        lastProbe = null
        pendingPublication = null
        if (valid(null, attempt.revision)) {
            if (confirmed) {
                invalidateCaptureLab()
                sendOverlay(Intent(this, OverlayService::class.java).apply { action = OverlayService.ACTION_CLEAR })
                saveStatus("着手完了・盤面確認済")
            } else {
                saveStatus("着手後の盤面を確認できませんでした")
            }
        }
        refreshInputControls()
    }

    private fun imageBitmap(image: Image): Bitmap {
        val p = image.planes[0]
        val raw = Bitmap.createBitmap(p.rowStride / p.pixelStride, image.height, Bitmap.Config.ARGB_8888)
        try {
            raw.copyPixelsFromBuffer(p.buffer.duplicate())
            val result = Bitmap.createBitmap(raw, 0, 0, image.width, image.height)
            if (result !== raw) raw.recycle()
            return result
        } catch (e: Exception) { raw.recycle(); throw e }
    }

    private fun settleInput(attempt: InputAttempt) {
        if (pendingInput !== attempt) return
        if (!attempt.isCurrent() || SystemClock.elapsedRealtime() >= attempt.deadline) {
            endInput(attempt, false); return
        }
        fun again() { main.postDelayed({ settleInput(attempt) }, 360L) }
        attempt.ticket.owner.snapshot(attempt.ticket) { bitmap, token ->
            if (pendingInput !== attempt || !attempt.isCurrent()) {
                bitmap?.recycle(); endInput(attempt, false); return@snapshot
            }
            if (bitmap == null) { attempt.settle.reject(); again(); return@snapshot }
            val stamp = QuestReviewInputService.fingerprint(bitmap, attempt.ticket.regions)
            val stable = attempt.settle.observe(stamp, SystemClock.elapsedRealtime(), token)
            if (!stable) { bitmap.recycle(); again(); return@snapshot }
            // Only a stable, independently captured image of the exact expected
            // position can reopen the next request. Animation labels are not pieces.
            val frame = appWindow?.latestFrame
            val aligned = try {
                frame?.let { imageBitmap(it) }?.let { latest ->
                    try { QuestReviewInputService.fingerprint(latest, attempt.ticket.regions) == stamp }
                    finally { latest.recycle() }
                } == true
            } catch (_: Exception) { false }
            if (!aligned) { bitmap.recycle(); again(); return@snapshot }
            work.execute {
                val verified = try {
                    recognizer.clearCache()
                    val state = recognizer.recognize(bitmap, attempt.geometry, attempt.expected.first().turn,
                        handFrames = attempt.hands)
                    val observed = state.sfen?.let(Sfen::parse)
                    attempt.expected.any { attempt.settle.expected(observed, it) } &&
                        (!state.gridOrCellRepair || state.confirmedKindRepair) && state.offsetX == 0 && state.offsetY == 0
                } catch (_: Exception) { false }
                finally { bitmap.recycle() }
                main.post {
                    if (pendingInput !== attempt) return@post
                    if (!attempt.isCurrent()) { endInput(attempt, false); return@post }
                    if (verified) {
                        // Another frame could arrive during recognition; require the
                        // current projection to still match the verified screenshot.
                        val currentFrame = try {
                            appWindow?.latestFrame?.let { imageBitmap(it) }?.let { latest ->
                                try { QuestReviewInputService.fingerprint(latest, attempt.ticket.regions) == stamp }
                                finally { latest.recycle() }
                            } == true
                        } catch (_: Exception) { false }
                        if (currentFrame) { endInput(attempt, true); return@post }
                    }
                    attempt.settle.reject()
                    again()
                }
            }
        }
    }

    @Volatile private var stopped = false
    private var overlayEpoch = 0L
    @Volatile private var captureRevision = 0L
    @Volatile private var labGeneration = 0L
    private fun invalidateCaptureLab() {
        if (OverlayService.labGenerations.invalidate(labGeneration)) labGeneration = 0L
    }

    private fun valid(ticket: QuestAutoReview.Follow.Ticket?, revision: Long = captureRevision): Boolean =
        !stopped && overlayEpoch == OverlayService.sessionEpoch() && revision == captureRevision &&
            (ticket == null || (!OverlayService.isCalibrating() && autoFollow.revision == ticket.revision))

    private fun sendOverlay(intent: Intent, ticket: QuestAutoReview.Follow.Ticket? = null, revision: Long = captureRevision) {
        if (valid(ticket, revision)) OverlayService.deliver(intent, overlayEpoch) { valid(ticket, revision) }
    }
    private fun finishScan(completedAuto: CaptureRequest? = null) {
        busy.set(false)
        sendOverlay(Intent(this, OverlayService::class.java).apply {
            action = ACTION_SCAN_STATE
        })
        val revision = completedAuto?.takeIf { it.ticket != null }?.revision ?: return
        main.post {
            // A different projection, manual scan, calibration, or an already
            // queued probe must own the next attempt instead of this callback.
            if (!autoReview || !valid(null, revision) || busy.get() || pendingInput != null ||
                pendingCapture != null || OverlayService.isCalibrating() || !captureReady()) return@post
            if (!autoFollow.takeDeferredProbe(SystemClock.elapsedRealtime())) return@post
            val probe = CaptureRequest(probe = true)
            pendingCapture = probe
            attachCapture(probe)
        }
    }
    // The delay, listener, timeout, and cleanup all run on the main thread.
    private var pendingCapture: CaptureRequest? = null
    private val autoFollow = QuestAutoReview.Follow()
    private var autoReview = false
    private var pendingPublication: Pair<QuestAutoReview.Follow.Ticket, () -> Unit>? = null
    private var wasCalibrating = false
    private fun captureReady(): Boolean =
        appWindow?.let { it.availability == AppWindowCapture.Availability.READY } ?: ::reader.isInitialized

    private val pulse = object : Runnable {
        override fun run() {
            if (stopped || !autoReview) return
            val calibrating = OverlayService.isCalibrating()
            if (calibrating && !wasCalibrating) {
                autoFollow.reset()
                lastProbe = null
                pendingPublication = null
            }
            wasCalibrating = calibrating
            if (pendingInput == null && pendingCapture == null && !calibrating && captureReady()) {
                val request = CaptureRequest(probe = true)
                pendingCapture = request
                attachCapture(request)
            }
            main.postDelayed(this, PROBE_INTERVAL_MS)
        }
    }

    private inner class CaptureRequest(
        val probe: Boolean = false,
        val motionOnly: Boolean = false,
        val oneMove: Boolean = false,
        val ticket: QuestAutoReview.Follow.Ticket? = null,
    ) {
        val revision = captureRevision
        val armGeneration = OverlayService.reviewArmGeneration.get()
        val searchGeneration = if (probe) 0L else labGeneration
        val start = Runnable { attachCapture(this) }
        val timeout = Runnable { grabFrame(this, timedOut = true) }
        var attachedAt = 0L
    }

    private var activeTarget: ReviewTarget? = null
    private var stateRevision = -1L
    private var lastState: ShogiPosition? = null
    private data class TraceFrame(val revision: Long, val box: BoardRect, val frame: ShogiPosition, val at: Long)
    private data class TraceExpected(val revision: Long, val frame: ShogiPosition, val candidate: Candidate)
    // Worker-only; only retained for this review session and never recorded to disk.
    private var traceBefore: TraceFrame? = null
    private var traceExpected: TraceExpected? = null
    private data class AutoProfile(
        val engine: LabEngine, val count: Int, val millis: Int, val threads: Int, val hash: Int,
        val v8: Boolean, val cropMargin: Int,
    )
    private data class AutoResult(
        val sfen: String, val values: List<Candidate>, val stage: LabStage, val diagnostics: Intent,
    )
    // Used only on the scan worker. Cleared on capture changes and manual scans.
    private val recentAuto = QuestReviewReuse<AutoProfile, AutoResult>()
    // Main thread only. Android can retain one app-window Image across multiple polls.
    private data class ProbeMemo(val revision: Long, val timestamp: Long, val frame: QuestAutoReview.Frame?)
    private var lastProbe: ProbeMemo? = null
    private lateinit var recognizer: ShogiScreenRecognizer
    private lateinit var engine: UsiEngine
    private var requestedTurn = Side.BLACK

    override fun onCreate() {
        super.onCreate()
        requireNotNull(getSystemService(NotificationManager::class.java)).createNotificationChannel(
            NotificationChannel(CHANNEL, "将棋の盤面認識", NotificationManager.IMPORTANCE_LOW)
        )
        recognizer = ShogiScreenRecognizer(this)
        engine = UsiEngine(this, keepAlive = true)
    }
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action != ACTION_START || projection != null) return START_NOT_STICKY
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, ReviewCaptureService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("将棋レビュー・盤面解析")
            .setContentText("画面取得と解析は端末内のみ。振り返り・観戦用です")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stop)
            .build()
        startForeground(
            NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )

        val code = intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
        if (code != Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val token = checkNotNull(manager.getMediaProjection(code, data)) { "画面共有の許可を取得できません" }
            projection = token
            overlayEpoch = OverlayService.sessionEpoch()
            running = this
            token.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { main.post { stopSelf() } }

                override fun onCapturedContentResize(width: Int, height: Int) {
                    updateAppWindow { onResize(width, height) }
                }

                override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                    updateAppWindow { onVisibilityChanged(isVisible) }
                }
            }, main)

            val size = displaySize()
            val density = resources.displayMetrics.densityDpi
            val display = checkNotNull(token.createVirtualDisplay(
                "ShogiReviewCapture", size.width, size.height, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                null, null, main
            ))
            virtualDisplay = display
            autoReview = false // Manual observations must not be overwritten by background analysis.
            if (ReviewProjection.appWindowOnly) {
                appWindow = AppWindowCapture(display, main, density, ::displaySize, ::onAppAvailabilityChanged) {
                    pendingCapture?.let { grabFrame(it) }
                }
                saveStatus(appCaptureStatus(AppWindowCapture.Availability.WAITING))
            } else {
                reader = ImageReader.newInstance(size.width, size.height, PixelFormat.RGBA_8888, 2)
                saveStatus(readyStatus())
            }
            if (autoReview) main.post(pulse)
        } catch (exception: Exception) {
            saveStatus("画面取得を開始できません: " + exception.message)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun displaySize(): AppWindowCapture.Size {
        if (Build.VERSION.SDK_INT >= 30) {
            val bounds = (getSystemService(WINDOW_SERVICE) as WindowManager).maximumWindowMetrics.bounds
            return AppWindowCapture.Size(bounds.width(), bounds.height())
        }
        val metrics = resources.displayMetrics
        return AppWindowCapture.Size(metrics.widthPixels, metrics.heightPixels)
    }

    private fun updateAppWindow(update: AppWindowCapture.() -> Unit) {
        if (stopped) return
        try {
            appWindow?.update()
        } catch (error: Exception) {
            Log.e("ShogiOverlay", "App window capture failed", error)
            saveStatus("共有アプリの画面取得に失敗: " + error.message)
            stopSelf()
        }
    }

    private fun readyStatus(): String =
        if (autoReview) "最終手のピンクを待っています（手動解析も可）" else "解析ボタンを押してください"

    private fun appCaptureStatus(availability: AppWindowCapture.Availability): String =
        when (availability) {
            AppWindowCapture.Availability.WAITING -> "共有先アプリの表示を待っています"
            AppWindowCapture.Availability.HIDDEN -> "共有先アプリを開いてください"
            AppWindowCapture.Availability.WINDOWED -> "共有先アプリを全画面で開いてください"
            AppWindowCapture.Availability.READY -> readyStatus()
        }

    private fun onAppAvailabilityChanged(availability: AppWindowCapture.Availability) {
        captureRevision++
        pendingInput?.let { endInput(it, false) }
        invalidateCaptureLab()
        autoFollow.reset()
        lastProbe = null
        pendingPublication = null
        pendingCapture?.let { request ->
            endCapture(request)
            if (!request.probe) finishScan()
        }
        val message = appCaptureStatus(availability)
        OverlaySettings.preferences(this).edit().putString("last_auto_status", message).apply()
        sendOverlay(Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_CAPTURE_AVAILABILITY
            putExtra("available", availability == AppWindowCapture.Availability.READY)
            putExtra("message", message)
        })
    }

    private fun reportOverlayFailure(operation: String, error: Exception) {
        val message = operation + ": " + error.javaClass.simpleName +
            " " + (error.message ?: "")
        Log.e("ShogiOverlay", message, error)
        OverlaySettings.preferences(this).edit()
            .putString("last_overlay_status", message)
            .apply()
    }

    private fun finishOverlayCapture() {
        try {
            sendOverlay(Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_FINISH_CAPTURE
            })
        } catch (error: Exception) {
            // Android may reject a background service start if the overlay
            // service was killed while MediaProjection continued capturing.
            // Never swallow this: the user otherwise sees no border and no
            // indication of why it disappeared.
            reportOverlayFailure("画面取得後の候補表示の復帰に失敗", error)
        }
    }

    private fun probeBoard(image: Image, geometry: BoardRect?, withOverlay: Boolean = false): QuestAutoReview.Frame? {
        val rect = geometry?.pixels(image.width, image.height) ?: return null
        if (rect.left < 0 || rect.top < 0 || rect.right > image.width || rect.bottom > image.height)
            return null
        val plane = image.planes[0]
        val bytes = plane.buffer
        val base = bytes.position()
        val overlay = if (withOverlay) OverlayService.probeOverlay(rect) else null
        val mark = QuestAutoReview.read(rect.left, rect.top, rect.right, rect.bottom, overlay) { x, y ->
            val at = base + y * plane.rowStride + x * plane.pixelStride
            ((bytes.get(at).toInt() and 255) shl 16) or
                ((bytes.get(at + 1).toInt() and 255) shl 8) or (bytes.get(at + 2).toInt() and 255)
        } ?: return null
        // App-window frames do not include our own guidance/candidate HUD.
        // On full-display capture, the HUD is hidden only for the actual scan;
        // comparing exact tray pixels between visible and hidden would reject it.
        // Keep the legacy marker check and validated inventory on that path.
        if (appWindow == null) return mark
        val hands = OverlayService.captureHands(image.width, image.height) ?: return null
        val markAndHands = QuestCaptureFingerprint.regions(image, hands.first, hands.second) ?: return null
        return mark.copy(hands = markAndHands)
    }

    // Main thread only: coalesce updates and request an immediate fresh probe.
    private fun queuePublication(ticket: QuestAutoReview.Follow.Ticket, revision: Long, publish: () -> Unit) {
        main.post {
            if (pendingInput != null || !valid(ticket, revision)) return@post
            pendingPublication = ticket to publish
            if (pendingCapture == null && !OverlayService.isCalibrating() && captureReady()) {
                val request = CaptureRequest(probe = true)
                pendingCapture = request
                attachCapture(request)
            }
        }
    }

    private fun observeProbe(frame: QuestAutoReview.Frame?, frameToken: Long) {
        // Reservation is made on the scan worker. Serialize it with this
        // main-thread observation so it cannot invalidate a reserved input.
        inputAutoGate.automatic {
            observeAutomaticProbe(frame, frameToken)
        }
    }

    private fun observeAutomaticProbe(frame: QuestAutoReview.Frame?, frameToken: Long) {
        val now = SystemClock.elapsedRealtime()
        if (autoFollow.observe(frame, now, frameToken)) {
            invalidateCaptureLab()
            pendingPublication = null
            sendOverlay(Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_CLEAR
            })
        }
        if (frame == null) {
            autoFollow.clearDeferred()
            return
        }
        pendingPublication?.let { (ticket, publish) ->
            if (valid(ticket) && ticket.frame.matches(frame)) {
                pendingPublication = null
                publish()
            }
        }
        if (busy.get()) {
            autoFollow.deferIfReady(now)
            return
        }
        autoFollow.clearDeferred()
        val ticket = autoFollow.takeStable(now) ?: return
        if (busy.compareAndSet(false, true)) beginCapture(ticket)
    }

    private fun grabFrame(request: CaptureRequest, timedOut: Boolean = false) {
        if (pendingCapture !== request) return
        if (!valid(request.ticket, request.revision) || OverlayService.isCalibrating()) {
            endCapture(request)
            if (!request.probe) finishScan()
            return
        }
        val sharedApp = appWindow
        val image = if (sharedApp != null) sharedApp.latestFrame
            else try { reader.acquireLatestImage() } catch (_: Exception) { null }
        if (image == null) {
            if (!timedOut) return
            endCapture(request)
            if (!request.probe) {
                finishScan()
                if (request.ticket == null) saveStatus("画面を取得できません。解析を押し直してください")
            }
            return
        }
        if (request.probe) {
            val timestamp = image.timestamp
            val frame = try {
                val previous = lastProbe
                if (previous != null && previous.revision == request.revision && previous.timestamp == timestamp)
                    previous.frame
                else probeBoard(image, OverlayService.captureBoard(image.width, image.height),
                    withOverlay = sharedApp == null).also {
                    lastProbe = ProbeMemo(request.revision, timestamp, it)
                }
            } catch (e: Exception) {
                Log.w("ShogiOverlay", "Quest board probe failed", e)
                null
            } finally {
                if (sharedApp == null) image.close()
                endCapture(request)
            }
            observeProbe(frame, timestamp)
            return
        }

        var ownedBitmap: Bitmap? = null
        try {
            val geometry = OverlayService.captureBoard(image.width, image.height) ?: run {
                finishScan()
                if (request.ticket == null) saveStatus("盤面枠の表示を待っています")
                return
            }
            if (request.ticket != null && probeBoard(image, geometry)?.matches(request.ticket.frame) != true) {
                autoFollow.reset()
                finishScan()
                return
            }
            val target = OverlaySettings.target(this)
            val handFrames = OverlayService.captureHands(image.width, image.height)
            val imageKey = if (request.ticket != null && handFrames != null && OverlaySettings.useV8(this))
                QuestCaptureFingerprint.regions(image,
                    QuestCaptureFingerprint.paddedBoard(geometry, image.width, image.height),
                    handFrames.first, handFrames.second) else null
            val p = image.planes[0]
            val raw = Bitmap.createBitmap(p.rowStride / p.pixelStride, image.height, Bitmap.Config.ARGB_8888)
            ownedBitmap = raw
            // The app-window frame can be reused by later probes on a static board.
            raw.copyPixelsFromBuffer(p.buffer.duplicate())
            val bitmap = Bitmap.createBitmap(raw, 0, 0, image.width, image.height)
            if (bitmap !== raw) raw.recycle()
            ownedBitmap = bitmap
            val turn = requestedTurn
            val reviewInput = if (request.oneMove && OverlayService.reviewArmed && request.ticket == null && !request.motionOnly && sharedApp != null)
                QuestReviewInputService.begin(bitmap, geometry, handFrames) else null
            val reviewLastSquare = if (reviewInput != null)
                probeBoard(image, geometry)?.square else null
            val skipReason = when {
                request.ticket != null -> ""
                !QuestReviewInputService.connected() -> "ユーザー補助「将棋レビュー：検討盤に1手」がオフです"
                sharedApp == null -> "画面共有で「将棋クエスト」だけを選んでください"
                reviewInput == null -> "検討画面を確認できませんでした"
                else -> ""
            }
            work.execute {
                try {
                    scan(bitmap, geometry, target, handFrames, turn, request.ticket, request.revision, request.searchGeneration, imageKey, reviewInput, skipReason, reviewLastSquare, request.motionOnly, request.oneMove, request.armGeneration)
                } catch (error: Exception) {
                    Log.e("ShogiOverlay", "Review scan failed", error)
                    if (request.ticket == null && valid(null, request.revision)) {
                        saveStatus("局面解析に失敗: " + (error.message ?: error.javaClass.simpleName), request.revision)
                    }
                } finally {
                    bitmap.recycle()
                    finishScan(request)
                }
            }
            ownedBitmap = null
        } catch (exception: Exception) {
            finishScan()
            if (request.ticket == null) saveStatus("画面の読み取りに失敗: " + exception.message)
        } finally {
            ownedBitmap?.recycle()
            if (sharedApp == null) image.close()
            endCapture(request)
        }
    }

    private fun beginCapture(ticket: QuestAutoReview.Follow.Ticket? = null, motionOnly: Boolean = false, oneMove: Boolean = false) {
        if (stopped || projection == null || OverlayService.isCalibrating() || pendingInput != null) {
            finishScan()
            return
        }
        if (!captureReady()) {
            finishScan()
            if (ticket == null) appWindow?.let { saveStatus(appCaptureStatus(it.availability)) }
            return
        }
        labGeneration = OverlayService.labGenerations.next()
        val request = CaptureRequest(ticket = ticket, motionOnly = motionOnly, oneMove = oneMove)
        pendingCapture = request
        if (appWindow != null) {
            attachCapture(request)
            return
        }
        try {
            sendOverlay(Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_PREPARE_CAPTURE
            })
            // Allow the overlay to redraw before the display starts producing frames.
            main.postDelayed(request.start, OVERLAY_REDRAW_MS)
        } catch (error: Exception) {
            endCapture(request)
            finishScan()
            if (ticket == null) saveStatus("画面取得準備に失敗: " + error.message)
        }
    }

    private fun attachCapture(request: CaptureRequest) {
        if (pendingCapture !== request) return
        if (!valid(request.ticket, request.revision) || OverlayService.isCalibrating()) {
            endCapture(request)
            if (!request.probe) finishScan()
            return
        }
        try {
            if (appWindow != null) {
                main.postDelayed(request.timeout, if (request.probe) PROBE_TIMEOUT_MS else FRAME_TIMEOUT_MS)
                grabFrame(request)
                return
            }
            // Drain the old queue while the display surface is still detached.
            reader.acquireLatestImage()?.close()
            reader.setOnImageAvailableListener({ grabFrame(request) }, main)
            request.attachedAt = SystemClock.elapsedRealtime()
            checkNotNull(virtualDisplay).surface = reader.surface
            main.postDelayed(request.timeout, if (request.probe) PROBE_TIMEOUT_MS else FRAME_TIMEOUT_MS)
        } catch (error: Exception) {
            endCapture(request)
            if (!request.probe) finishScan()
            if (!request.probe && request.ticket == null) saveStatus("画面取得開始に失敗: " + error.message)
        }
    }

    private fun endCapture(request: CaptureRequest) {
        if (pendingCapture !== request) return
        pendingCapture = null
        main.removeCallbacks(request.start)
        main.removeCallbacks(request.timeout)
        if (appWindow != null) return
        reader.setOnImageAvailableListener(null, null)
        try { virtualDisplay?.surface = null } catch (_: Exception) {}
        if (!request.probe) finishOverlayCapture()
    }

    private fun scan(
        bitmap: Bitmap, geometry: BoardRect, capturedTarget: ReviewTarget,
        handFrames: Pair<BoardRect,BoardRect>?, selectedTurn: Side, ticket: QuestAutoReview.Follow.Ticket?,
        revision: Long, searchGeneration: Long, imageKey: String?, reviewInput: QuestReviewInputService.Ticket?, skipReason: String, reviewLastSquare: Int?, motionOnly: Boolean, oneMove: Boolean, armGeneration: Long,
    ) {
        fun current() = valid(ticket, revision) &&
            OverlayService.labGenerations.isCurrent(searchGeneration) && !OverlayService.isCalibrating() &&
            (!oneMove || (OverlayService.reviewArmed && OverlayService.reviewArmGeneration.get() == armGeneration))
        fun sendResult(intent: Intent) {
            if (current()) OverlayService.deliver(intent, overlayEpoch) { current() }
        }

        if (!current() || OverlayService.isCalibrating() ||
            OverlaySettings.target(this) != capturedTarget) return
        val selected = OverlaySettings.target(this)
        if (activeTarget != selected || stateRevision != revision) {
            val targetChanged = activeTarget != selected
            activeTarget = selected
            stateRevision = revision
            lastState = null
            recentAuto.clear()
            recognizer.clearCache()
            if (targetChanged) sendResult(Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_CLEAR
            })
        }
        val prefs = OverlaySettings.preferences(this)
        fun status(text: String) {
            if (!current()) return
            if (ticket == null) saveStatus(text, revision)
            else prefs.edit().putString("last_auto_status", text).apply()
        }
        if (ticket == null) recentAuto.clear()
        val count = OverlaySettings.count(this)
        val millis = LabEngines.thinkMillis(this)
        val profile = AutoProfile(LabEngines.selected(this), count, millis,
            OverlaySettings.threads(this), OverlaySettings.hashMb(this),
            OverlaySettings.useV8(this), prefs.getInt("crop_margin_pct", 8))
        fun publishChecked(action: () -> Unit) {
            if (!current()) return
            if (ticket == null) action()
            else queuePublication(ticket, revision) { if (current()) action() }
        }
        fun show(values: List<Candidate>, stage: LabStage, diagnostics: Intent, run: LabRun) {
            if (!current()) return
            val intent = Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_UPDATE
                putStringArrayListExtra("moves", ArrayList(values.map { it.move.usi() }))
                putStringArrayListExtra("labels", ArrayList(values.map { it.label }))
                putExtra("scores", values.map { it.score }.toIntArray())
                if (stage != LabStage.PREVIEW && ticket != null) putExtras(diagnostics)
            }
            OverlayService.deliverLab(intent, overlayEpoch, LabPresentation(run, stage)) { current() }
        }
        fun publishCached(saved: AutoResult, alignment: Pair<Int, Int>? = null) {
            val run = LabRun(searchGeneration, LabSource.CAPTURE, SystemClock.elapsedRealtime(), millis)
            publishChecked {
                alignment?.let { OverlaySettings.saveAlignment(this, it.first, it.second) }
                show(saved.values, saved.stage, saved.diagnostics, run)
                prefs.edit().putString("last_auto_sfen", saved.sfen).apply()
                status("同じ局面の候補を再表示: " + saved.values.joinToString { it.label })
            }
        }
        if (ticket != null && profile.v8) {
            recentAuto.exact(revision, profile, imageKey, ticket.square)?.let {
                Log.i("ShogiPerf", "auto_reuse=recognition_and_search")
                publishCached(it)
                return
            }
        }
        val recognitionStarted = SystemClock.elapsedRealtime()
        val state = try {
            recognizer.recognize(bitmap, geometry, selectedTurn, handFrames = handFrames)
        } catch (error: Exception) {
            BoardRecognition(null, "画像認識に失敗: " + error.message, 0)
        }
        Log.i("ShogiPerf", "recognition_ms=${SystemClock.elapsedRealtime() - recognitionStarted}")
        if (state.board == null && state.sfen == null) {
            Log.d("ShogiOverlay", state.message + " " +
                geometry.pixels(bitmap.width, bitmap.height))
        }
        if (!current()) return
        status(state.message)
        val inferred = if (ticket == null && state.board != null && lastState != null)
            ReviewStateTracker.resolve(requireNotNull(lastState), state.board) else null
        // Prefer verified current-frame hands; fall back to a unique legal
        // transition only when its next mover agrees with the selected turn.
        val direct = state.sfen?.let { Sfen.parse(it) }
        if (motionOnly) {
            if (direct == null) {
                status("実測：盤面を認識できません。枠と持ち駒を確認してください")
                return
            }
            val old = traceBefore
            if (old == null || old.revision != revision || old.box != geometry ||
                SystemClock.elapsedRealtime() - old.at !in 0..120000) {
                traceBefore = TraceFrame(revision, geometry, direct, SystemClock.elapsedRealtime())
                status("実測：開始盤面を記録。1手だけ動かし、もう一度「実測」を押してください")
                return
            }
            if (old.frame.board == direct.board) {
                status("実測：盤面は変わっていません")
                return
            }
            traceBefore = null
            val found = ObservedBoardMove.between(old.frame, direct)
            if (found == null) {
                status("実測：1手の移動を確定できません。実測ボタンで撮り直してください")
                return
            }
            val expected = traceExpected?.takeIf { it.revision == revision &&
                it.frame.board == old.frame.board && it.frame.hands == old.frame.hands }?.candidate
            val label = ObservedBoardMove.label(found)
            sendResult(Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_UPDATE
                putStringArrayListExtra("moves", arrayListOf(found.move.usi()).apply { expected?.let { add(it.move.usi()) } })
                putStringArrayListExtra("labels", arrayListOf(label).apply { expected?.let { add("解析 " + it.label) } })
                putExtra("scores", intArrayOf(UNKNOWN_ENGINE_SCORE, expected?.score ?: UNKNOWN_ENGINE_SCORE))
                putExtra("observed_first", true)
            })
            status(label)
            return
        }
        val turn = if (ticket == null) selectedTurn
            else direct?.let { QuestAutoReview.nextTurn(it.board, ticket.square) } ?: return
        // Automatic analysis needs a fully validated reading and a piece on the mark.
        val position = (direct ?: inferred?.takeIf { it.turn == turn || lastState?.board == state.board })?.copy(turn = turn)
        // Manual requests still show diagnostic glyphs even if inventory fails.
        val diagnostics = Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_CLEAR
                putExtra("uncertain_squares", state.uncertainSquares.toIntArray())
                putExtra("uncertain_dx", state.offsetX)
                putExtra("uncertain_dy", state.offsetY)
                putStringArrayListExtra("hand_crops", ArrayList(state.handCrops.map { it.encode() }))
                putStringArrayListExtra("recognized_pieces", ArrayList(state.diagnosticBoard.orEmpty().map { it?.let { p -> recognitionLabel(p) } ?: "" }))
            }
        if (ticket == null) sendResult(diagnostics)
        if (position == null) {
            status(state.message + "。手番・持ち駒を確定できません")
            return
        }
        // A selected mover cannot legally leave the other king in check.
        if (ShogiRules.isInCheck(position, turn.opposite)) {
            status("手番が逆です。反対側の解析ボタンを選んでください")
            return
        }
        // Terminal review positions have no candidate arrows by definition.
        val legalMoves = ShogiRules.legalMoves(position)
        if (legalMoves.isEmpty()) {
            lastState = position
            val reason = if (ShogiRules.isInCheck(position, turn)) "詰み" else "終局"
            status("合法手なし（$reason）")
            return
        }
        val sfen = ReviewStateTracker.format(position)
        if (!current()) return
        // Grid/cell repair consults pixels beyond the nominal sampling window.
        // Confirm recognition again before reusing its engine result.
        val reusableImageKey = imageKey.takeIf { profile.v8 && !state.gridOrCellRepair }
        if (ticket != null) {
            recentAuto.position(revision, profile, sfen)?.let {
                Log.i("ShogiPerf", "auto_reuse=search")
                val rebound = it.copy(diagnostics = diagnostics)
                recentAuto.record(revision, profile, reusableImageKey, ticket.square, sfen, rebound)
                lastState = position
                publishCached(rebound, state.offsetX to state.offsetY)
                return
            }
        }
        val run = LabRun(searchGeneration, LabSource.CAPTURE, SystemClock.elapsedRealtime(),
            millis, minOf(count, legalMoves.size))
        try {
            var finalStage = LabStage.FINAL
            val values = engine.analyze(
                sfen, position, count, run.budgetMs,
                onProgress = { preview -> publishChecked { show(preview, LabStage.PREVIEW, diagnostics, run) } },
                legalMoves = legalMoves, isCurrent = { current() },
                onFinalKind = { finalStage = it }, runId = run.generation,
                onFallback = {
                    if (current()) {
                        main.post { if (current()) pendingPublication = null }
                        sendResult(diagnostics)
                    }
                }
            )
            if (!current()) return
            lastState = position
            if (ticket != null && finalStage != LabStage.FALLBACK)
                recentAuto.record(revision, profile, reusableImageKey, ticket.square, sfen,
                    AutoResult(sfen, values, finalStage, diagnostics))
            publishChecked {
                OverlaySettings.saveAlignment(this, state.offsetX, state.offsetY)
                show(values, finalStage, diagnostics, run)
                prefs.edit().putString("last_auto_sfen", sfen).apply()
                status("認識・探索成功: " + values.joinToString { it.label })
                if (ticket == null) {
                    traceExpected = values.firstOrNull()?.let { TraceExpected(revision, position, it) }
                }
                if (ticket == null && oneMove) {
                    fun report(reason: String) {
                        if (!current()) return
                        Log.i("ShogiReviewOneMove", "skip: " + reason)
                        android.widget.Toast.makeText(this@ReviewCaptureService,
                            "1手入力：$reason", android.widget.Toast.LENGTH_LONG).show()
                    }
                    val reason = when {
                        reviewInput == null -> skipReason
                        direct == null || (state.gridOrCellRepair && !state.confirmedKindRepair) ||
                            state.offsetX != 0 || state.offsetY != 0 -> "盤面枠がずれています。枠を調整してください"
                        reviewLastSquare != null && QuestAutoReview.nextTurn(position.board, reviewLastSquare)?.let { it != selectedTurn } == true ->
                            "検討盤と解析ボタンの手番が一致しません"
                        finalStage == LabStage.FALLBACK -> "エンジンの確定結果ではありません"
                        values.isEmpty() -> "候補手がありません"
                        else -> ""
                    }
                    if (reason.isNotEmpty()) {
                        main.post { if (current()) report(reason) }
                    } else if (reviewInput != null && handFrames != null) {
                        val move = values.first().move
                        // Reserve the gate before posting the asynchronous gesture.
                        // The worker's finishScan must not reopen the button early.
                        val attempt = InputAttempt(reviewInput, QuestReviewInputPlan.outcomes(position, move),
                            geometry, handFrames, revision) { current() && OverlayService.reviewArmed }
                        if (!inputAutoGate.reserve(attempt) { attempt.isCurrent() }) return@publishChecked
                        main.post {
                            if (pendingInput !== attempt || !attempt.isCurrent()) {
                                endInput(attempt, false); return@post
                            }
                            refreshInputControls()
                            val settleMs = if (move.promote || attempt.expected.size > 1) 12000L else 4500L
                            main.postDelayed({ endInput(attempt, false) }, settleMs + 2000L)
                            reviewInput.owner.tryMove(reviewInput, position, move, state.handCrops,
                                { pendingInput === attempt && attempt.isCurrent() }, ::report) { dispatched ->
                                if (pendingInput === attempt) {
                                    if (!dispatched || !attempt.isCurrent()) endInput(attempt, false)
                                    else {
                                        attempt.deadline = SystemClock.elapsedRealtime() + settleMs
                                        main.postDelayed({ settleInput(attempt) }, 360L)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (error: Exception) {
            if (!current()) return
            if (ticket == null) sendResult(diagnostics)
            else main.post {
                if (current()) {
                    pendingPublication = null
                    sendResult(Intent(this, OverlayService::class.java).apply {
                        action = OverlayService.ACTION_CLEAR
                    })
                }
            }
            status("エンジン解析失敗: " + error.message)
        }
    }

    private fun recognitionLabel(piece: Piece): String {
        val glyph = if (!piece.promoted) piece.type.kanji else when (piece.type) {
            PieceType.PAWN -> "と"
            PieceType.LANCE -> "杏"
            PieceType.KNIGHT -> "圭"
            PieceType.SILVER -> "全"
            PieceType.BISHOP -> "馬"
            PieceType.ROOK -> "龍"
            else -> piece.type.kanji
        }
        return (if (piece.side == Side.BLACK) "↑" else "↓") + glyph
    }

    private fun saveStatus(text: String, revision: Long = captureRevision) {
        if (!valid(null, revision)) return
        OverlaySettings.preferences(this).edit().putString("last_auto_status", text).apply()
        sendOverlay(Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_STATUS
            putExtra("message", text)
        }, revision = revision)
    }

    override fun onDestroy() {
        stopped = true
        inputAutoGate.clear()
        invalidateCaptureLab()
        if (running === this) running = null
        pendingCapture?.let(::endCapture)
        main.removeCallbacksAndMessages(null)
        pendingPublication = null
        virtualDisplay?.release()
        appWindow?.close()
        projection?.stop()
        if (::reader.isInitialized) reader.close()
        // Release the persistent engine off the UI thread, after any active scan.
        work.execute {
            if (::recognizer.isInitialized) recognizer.close()
            if (::engine.isInitialized) engine.close()
        }
        work.shutdown()
        OverlayService.deliver(Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_FINISH_CAPTURE
        }, overlayEpoch) { running == null }
        if (appWindow != null) {
            OverlayService.deliver(Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_CAPTURE_AVAILABILITY
                putExtra("available", false)
                putExtra("message", "画面共有を停止しました")
            }, overlayEpoch) { running == null }
        } else if (autoReview) {
            OverlayService.deliver(Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_CLEAR
            }, overlayEpoch) { running == null }
        }
        super.onDestroy()
    }
}
