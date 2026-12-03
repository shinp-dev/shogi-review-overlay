package com.shinpstudio.shogireviewoverlay

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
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
        private const val OVERLAY_REDRAW_MS = 150L
        private const val FRAME_TIMEOUT_MS = 950L
        @Volatile private var running: ReviewCaptureService? = null
        internal fun isScanBusy(): Boolean = running?.busy?.get() == true
        fun requestScan(turn: Side): Boolean {
            val service = running ?: return false
            if (service.stopped) return false
            if (!service.busy.compareAndSet(false, true)) return true
            service.main.post { service.requestedTurn = turn; service.beginCapture() }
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

    private fun sendOverlay(intent: Intent) {
        if (!stopped) OverlayService.deliver(intent, overlayEpoch)
    }
    private fun finishScan() {
        busy.set(false)
        sendOverlay(Intent(this, OverlayService::class.java).apply {
            action = ACTION_SCAN_STATE
        })
    }
    // The delay, listener, timeout, and cleanup all run on the main thread.
    private var pendingCapture: CaptureRequest? = null
    private inner class CaptureRequest {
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
        getSystemService(NotificationManager::class.java).createNotificationChannel(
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
            .setContentTitle("将棋振り返り・手動解析待機中")
            .setContentText("画面取得・駒認識は端末内のみ。対局後レビュー専用です")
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
            saveStatus("解析ボタンを押してください")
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

    private fun grabFrame(request: CaptureRequest, timedOut: Boolean = false) {
        if (pendingCapture !== request) return
        if (stopped || OverlayService.isCalibrating()) {
            endCapture(request)
            finishScan()
            return
        }
        val image = try { reader.acquireLatestImage() } catch (_: Exception) { null }
        if (image == null) {
            if (!timedOut) return
            endCapture(request)
            finishScan()
            saveStatus("画面を取得できません。解析を押し直してください")
            return
        }
        try {
            Log.d("ShogiOverlay", "Capture frame ready ${SystemClock.elapsedRealtime() - request.attachedAt} ms after attaching surface")
            // The on-screen green rectangle is relative to its overlay View.
            // Resolve it to the full-display capture frame before leaving main.
            val geometry = OverlayService.captureBoard(image.width, image.height)
            if (geometry == null) {
                finishScan()
                saveStatus("盤面枠の表示を待っています")
                return
            }
            val target = OverlaySettings.target(this)
            val handFrames = OverlayService.captureHands(image.width, image.height)
            val p = image.planes[0]
            val rowPixels = p.rowStride / p.pixelStride
            val raw = Bitmap.createBitmap(rowPixels, image.height, Bitmap.Config.ARGB_8888)
            raw.copyPixelsFromBuffer(p.buffer)
            val bitmap = Bitmap.createBitmap(raw, 0, 0, image.width, image.height)
            if (bitmap !== raw) raw.recycle()
            work.execute {
                try {
                    scan(bitmap, geometry, target, handFrames)
                } catch (error: Exception) {
                    Log.e("ShogiOverlay", "Review scan failed", error)
                    saveStatus("局面解析に失敗: " + (error.message ?: error.javaClass.simpleName))
                } finally {
                    bitmap.recycle()
                    finishScan()
                }
            }
        } catch (exception: Exception) {
            finishScan()
            saveStatus("画面の読み取りに失敗: " + exception.message)
        } finally {
            image.close()
            endCapture(request)
        }
    }

    /** No polling: attach the display surface only for an explicit review request. */
    private fun beginCapture() {
        if (stopped || projection == null || !::reader.isInitialized || OverlayService.isCalibrating()) {
            finishScan()
            return
        }
        val request = CaptureRequest()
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
            saveStatus("画面取得準備に失敗: " + error.message)
        }
    }

    private fun attachCapture(request: CaptureRequest) {
        if (pendingCapture !== request) return
        if (stopped || OverlayService.isCalibrating()) {
            endCapture(request)
            finishScan()
            return
        }
        try {
            // Drain the old queue while the display surface is still detached.
            reader.acquireLatestImage()?.close()
            reader.setOnImageAvailableListener({ grabFrame(request) }, main)
            request.attachedAt = SystemClock.elapsedRealtime()
            checkNotNull(virtualDisplay).surface = reader.surface
            main.postDelayed(request.timeout, FRAME_TIMEOUT_MS)
        } catch (error: Exception) {
            endCapture(request)
            finishScan()
            saveStatus("画面取得開始に失敗: " + error.message)
        }
    }

    private fun endCapture(request: CaptureRequest) {
        if (pendingCapture !== request) return
        pendingCapture = null
        main.removeCallbacks(request.start)
        main.removeCallbacks(request.timeout)
        reader.setOnImageAvailableListener(null, null)
        try { virtualDisplay?.surface = null } catch (_: Exception) {}
        finishOverlayCapture()
    }

    private fun scan(bitmap: Bitmap, geometry: BoardRect, capturedTarget: ReviewTarget, handFrames: Pair<BoardRect,BoardRect>?) {
        if (stopped || OverlayService.isCalibrating() ||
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
        val turn = requestedTurn
        val state = try {
            recognizer.recognize(bitmap, geometry, turn, handFrames = handFrames)
        } catch (error: Exception) {
            BoardRecognition(null, "画像認識に失敗: " + error.message, 0)
        }
        if (state.board == null && state.sfen == null) {
            Log.d("ShogiOverlay", state.message + " " +
                geometry.pixels(bitmap.width, bitmap.height))
        }
        saveStatus(state.message)
        val inferred = if (state.board != null && lastState != null)
            ReviewStateTracker.resolve(requireNotNull(lastState), state.board) else null
        // Prefer verified current-frame hands; fall back to a unique legal
        // transition only when its next mover agrees with the selected turn.
        val direct = state.sfen?.let { Sfen.parse(it) }
        // Screen-up pieces are BLACK in the recognition coordinate system.
        // User selection is authoritative; history is used only to recover hands.
        val position = (direct ?: inferred?.takeIf { it.turn == turn || lastState?.board == state.board })?.copy(turn = turn)
        // Publish recognized glyphs even if inventory or engine validation fails.
        sendOverlay(Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_CLEAR
                putExtra("uncertain_squares", state.uncertainSquares.toIntArray())
                putExtra("uncertain_dx", state.offsetX)
                putExtra("uncertain_dy", state.offsetY)
                putStringArrayListExtra("hand_crops", ArrayList(state.handCrops.map { it.encode() }))
                putStringArrayListExtra("recognized_pieces", ArrayList(state.diagnosticBoard.orEmpty().map { it?.let { p -> recognitionLabel(p) } ?: "" }))
            })
        if (position == null) {
            saveStatus(state.message + "。手番・持ち駒を確定できません")
            return
        }
        // A selected mover cannot legally leave the other king in check.
        if (ShogiRules.isInCheck(position, turn.opposite)) {
            saveStatus("手番が逆です。反対側の解析ボタンを選んでください")
            return
        }
        // Terminal review positions have no candidate arrows by definition.
        if (ShogiRules.legalMoves(position).isEmpty()) {
            lastState = position
            val reason = if (ShogiRules.isInCheck(position, turn)) "詰み" else "終局"
            saveStatus("合法手なし（$reason）")
            return
        }
        val sfen = ReviewStateTracker.format(position)
        try {
            val values = engine.analyze(
                sfen, position, OverlaySettings.count(this),
                prefs.getInt("think_ms", 1200)
            )
            val updated = Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_UPDATE
                putStringArrayListExtra("moves", ArrayList(values.map { it.move.usi() }))
                putStringArrayListExtra("labels", ArrayList(values.map { it.label }))
                putExtra("scores", values.map { it.score }.toIntArray())
            }
            // Do not publish work that finished after Exit or during calibration.
            if (stopped || overlayEpoch != OverlayService.sessionEpoch() || OverlayService.isCalibrating()) return
            // Only accepted, engine-validated positions may move the overlay.
            OverlaySettings.saveAlignment(this, state.offsetX, state.offsetY)
            sendOverlay(updated)
            lastState = position
            prefs.edit().putString("last_auto_sfen", sfen).apply()
            saveStatus("認識・探索成功: " + values.joinToString { it.label })
        } catch (error: Exception) {
            saveStatus("エンジン解析失敗: " + error.message)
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
        }, overlayEpoch)
        super.onDestroy()
    }
}
