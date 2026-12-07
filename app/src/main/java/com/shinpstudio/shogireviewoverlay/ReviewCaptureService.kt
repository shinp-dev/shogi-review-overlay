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
        internal fun isScanBusy(): Boolean = running?.busy?.get() == true
        fun requestScan(turn: Side): Boolean {
            val service = running ?: return false
            if (service.stopped) return false
            if (!service.busy.compareAndSet(false, true)) return true
            service.main.post {
                service.pendingCapture?.takeIf { it.probe }?.let(service::endCapture)
                service.requestedTurn = turn
                service.beginCapture()
            }
            return true
        }
    }

    private lateinit var reader: ImageReader
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private val main = Handler(Looper.getMainLooper())
    private val work = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    @Volatile private var stopped = false
    private var overlayEpoch = 0L

    private fun valid(ticket: QuestAutoReview.Follow.Ticket?): Boolean =
        !stopped && overlayEpoch == OverlayService.sessionEpoch() &&
            (ticket == null || (!OverlayService.isCalibrating() && autoFollow.revision == ticket.revision))

    private fun sendOverlay(intent: Intent, ticket: QuestAutoReview.Follow.Ticket? = null) {
        if (valid(ticket)) OverlayService.deliver(intent, overlayEpoch) { valid(ticket) }
    }
    private fun finishScan() {
        busy.set(false)
        sendOverlay(Intent(this, OverlayService::class.java).apply {
            action = ACTION_SCAN_STATE
        })
    }
    // The delay, listener, timeout, and cleanup all run on the main thread.
    private var pendingCapture: CaptureRequest? = null
    private val autoFollow = QuestAutoReview.Follow()
    private var autoReview = false
    private var pendingPublication: Pair<QuestAutoReview.Follow.Ticket, () -> Unit>? = null
    private var wasCalibrating = false
    private val pulse = object : Runnable {
        override fun run() {
            if (stopped || !autoReview) return
            val calibrating = OverlayService.isCalibrating()
            if (calibrating && !wasCalibrating) {
                autoFollow.reset()
                pendingPublication = null
            }
            wasCalibrating = calibrating
            if (pendingCapture == null && !calibrating) {
                val request = CaptureRequest(probe = true)
                pendingCapture = request
                attachCapture(request)
            }
            main.postDelayed(this, PROBE_INTERVAL_MS)
        }
    }

    private inner class CaptureRequest(
        val probe: Boolean = false,
        val ticket: QuestAutoReview.Follow.Ticket? = null,
    ) {
        val start = Runnable { attachCapture(this) }
        val timeout = Runnable { grabFrame(this, timedOut = true) }
        var attachedAt = 0L
    }

    private var activeTarget: ReviewTarget? = null
    private var lastState: ShogiPosition? = null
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
            val token = manager.getMediaProjection(code, data)
            projection = token
            overlayEpoch = OverlayService.sessionEpoch()
            running = this
            token.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { main.post { stopSelf() } }
            }, main)

            val metrics = resources.displayMetrics
            val bounds = if (Build.VERSION.SDK_INT >= 30) {
                (getSystemService(WINDOW_SERVICE) as WindowManager).maximumWindowMetrics.bounds
            } else null
            val w = bounds?.width() ?: metrics.widthPixels
            val h = bounds?.height() ?: metrics.heightPixels
            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            virtualDisplay = token.createVirtualDisplay(
                "ShogiReviewCapture", w, h, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                null, null, main
            )
            autoReview = OverlaySettings.target(this) == ReviewTarget.SHOGI_QUEST
            if (autoReview) main.post(pulse)
            saveStatus(if (autoReview) "最終手のピンクを待っています（手動解析も可）" else "解析ボタンを押してください")
        } catch (exception: Exception) {
            saveStatus("画面取得を開始できません: " + exception.message)
            stopSelf()
        }
        return START_NOT_STICKY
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
        return QuestAutoReview.read(rect.left, rect.top, rect.right, rect.bottom, overlay) { x, y ->
            val at = base + y * plane.rowStride + x * plane.pixelStride
            ((bytes.get(at).toInt() and 255) shl 16) or
                ((bytes.get(at + 1).toInt() and 255) shl 8) or (bytes.get(at + 2).toInt() and 255)
        }
    }

    // Main thread only: coalesce updates and request an immediate fresh probe.
    private fun queuePublication(ticket: QuestAutoReview.Follow.Ticket, publish: () -> Unit) {
        main.post {
            if (!valid(ticket)) return@post
            pendingPublication = ticket to publish
            if (pendingCapture == null && !OverlayService.isCalibrating()) {
                val request = CaptureRequest(probe = true)
                pendingCapture = request
                attachCapture(request)
            }
        }
    }

    private fun observeProbe(frame: QuestAutoReview.Frame?) {
        val now = SystemClock.elapsedRealtime()
        if (autoFollow.observe(frame, now)) {
            pendingPublication = null
            sendOverlay(Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_CLEAR
            })
        }
        if (frame == null) return
        pendingPublication?.let { (ticket, publish) ->
            if (valid(ticket) && ticket.frame.matches(frame)) {
                pendingPublication = null
                publish()
            }
        }
        if (busy.get()) return
        val ticket = autoFollow.takeStable(now) ?: return
        if (busy.compareAndSet(false, true)) beginCapture(ticket)
    }

    private fun grabFrame(request: CaptureRequest, timedOut: Boolean = false) {
        if (pendingCapture !== request) return
        if (!valid(request.ticket) || OverlayService.isCalibrating()) {
            endCapture(request)
            if (!request.probe) finishScan()
            return
        }
        val image = try { reader.acquireLatestImage() } catch (_: Exception) { null }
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
            val frame = try {
                probeBoard(image, OverlayService.captureBoard(image.width, image.height), withOverlay = true)
            } catch (e: Exception) {
                Log.w("ShogiOverlay", "Quest board probe failed", e)
                null
            } finally {
                image.close()
                endCapture(request)
            }
            observeProbe(frame)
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
            val p = image.planes[0]
            val raw = Bitmap.createBitmap(p.rowStride / p.pixelStride, image.height, Bitmap.Config.ARGB_8888)
            ownedBitmap = raw
            raw.copyPixelsFromBuffer(p.buffer)
            val bitmap = Bitmap.createBitmap(raw, 0, 0, image.width, image.height)
            if (bitmap !== raw) raw.recycle()
            ownedBitmap = bitmap
            val turn = requestedTurn
            work.execute {
                try {
                    scan(bitmap, geometry, target, handFrames, turn, request.ticket)
                } catch (error: Exception) {
                    Log.e("ShogiOverlay", "Review scan failed", error)
                    if (request.ticket == null) saveStatus("局面解析に失敗: " + (error.message ?: error.javaClass.simpleName))
                } finally {
                    bitmap.recycle()
                    finishScan()
                }
            }
            ownedBitmap = null
        } catch (exception: Exception) {
            finishScan()
            if (request.ticket == null) saveStatus("画面の読み取りに失敗: " + exception.message)
        } finally {
            ownedBitmap?.recycle()
            image.close()
            endCapture(request)
        }
    }

    private fun beginCapture(ticket: QuestAutoReview.Follow.Ticket? = null) {
        if (stopped || projection == null || !::reader.isInitialized || OverlayService.isCalibrating()) {
            finishScan()
            return
        }
        val request = CaptureRequest(ticket = ticket)
        pendingCapture = request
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
        if (!valid(request.ticket) || OverlayService.isCalibrating()) {
            endCapture(request)
            if (!request.probe) finishScan()
            return
        }
        try {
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
        reader.setOnImageAvailableListener(null, null)
        try { virtualDisplay?.surface = null } catch (_: Exception) {}
        if (!request.probe) finishOverlayCapture()
    }

    private fun scan(
        bitmap: Bitmap, geometry: BoardRect, capturedTarget: ReviewTarget,
        handFrames: Pair<BoardRect,BoardRect>?, selectedTurn: Side, ticket: QuestAutoReview.Follow.Ticket?,
    ) {
        if (!valid(ticket) || OverlayService.isCalibrating() ||
            OverlaySettings.target(this) != capturedTarget) return
        val selected = OverlaySettings.target(this)
        if (activeTarget != selected) {
            // Captured state, inventory history, alignment and move count must
            // never be carried across different review applications.
            activeTarget = selected
            lastState = null
            recognizer.clearCache()
            sendOverlay(Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_CLEAR
            })
        }
        val prefs = OverlaySettings.preferences(this)
        fun status(text: String) {
            if (ticket == null) saveStatus(text)
            else if (valid(ticket)) prefs.edit().putString("last_auto_status", text).apply()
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
        if (!valid(ticket)) return
        status(state.message)
        val inferred = if (ticket == null && state.board != null && lastState != null)
            ReviewStateTracker.resolve(requireNotNull(lastState), state.board) else null
        // Prefer verified current-frame hands; fall back to a unique legal
        // transition only when its next mover agrees with the selected turn.
        val direct = state.sfen?.let { Sfen.parse(it) }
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
        if (ticket == null) sendOverlay(diagnostics)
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
        if (!valid(ticket)) return
        val searchStarted = SystemClock.elapsedRealtime()
        fun resultIntent(values: List<Candidate>, provisional: Boolean) =
            Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_UPDATE
                putStringArrayListExtra("moves", ArrayList(values.map { it.move.usi() }))
                putStringArrayListExtra("labels", ArrayList(values.map {
                    if (provisional) "暫 " + it.label else it.label
                }))
                putExtra("scores", values.map { it.score }.toIntArray())
            }
        try {
            val values = engine.analyze(
                sfen, position, OverlaySettings.count(this),
                prefs.getInt("think_ms", 1200),
                onProgress = { preview ->
                    if (valid(ticket) && !OverlayService.isCalibrating()) {
                        val updated = resultIntent(preview, true)
                        val publish: () -> Unit = {
                            Log.i("ShogiPerf", "preview_ms=${SystemClock.elapsedRealtime() - searchStarted}")
                            sendOverlay(updated, ticket)
                        }
                        if (ticket == null) publish()
                        else queuePublication(ticket, publish)
                    }
                },
                legalMoves = legalMoves
            )
            val updated = resultIntent(values, false).apply {
                if (ticket != null) putExtras(diagnostics)
            }
            if (!valid(ticket) || OverlayService.isCalibrating()) return
            lastState = position
            val publish: () -> Unit = {
                OverlaySettings.saveAlignment(this, state.offsetX, state.offsetY)
                sendOverlay(updated, ticket)
                prefs.edit().putString("last_auto_sfen", sfen).apply()
                status("認識・探索成功: " + values.joinToString { it.label })
                Log.i("ShogiPerf", "final_ms=${SystemClock.elapsedRealtime() - searchStarted}")
            }
            if (ticket == null) publish()
            else queuePublication(ticket, publish)
        } catch (error: Exception) {
            if (ticket == null) sendOverlay(diagnostics)
            else main.post {
                if (valid(ticket)) {
                    pendingPublication = null
                    sendOverlay(Intent(this, OverlayService::class.java).apply {
                        action = OverlayService.ACTION_CLEAR
                    }, ticket)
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

    private fun saveStatus(text: String) {
        if (stopped || overlayEpoch != OverlayService.sessionEpoch()) return
        OverlaySettings.preferences(this).edit().putString("last_auto_status", text).apply()
        sendOverlay(Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_STATUS
            putExtra("message", text)
        })
    }

    override fun onDestroy() {
        stopped = true
        if (running === this) running = null
        pendingCapture?.let(::endCapture)
        main.removeCallbacksAndMessages(null)
        pendingPublication = null
        virtualDisplay?.release()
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
        if (autoReview) OverlayService.deliver(Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_CLEAR
        }, overlayEpoch) { running == null }
        super.onDestroy()
    }
}
