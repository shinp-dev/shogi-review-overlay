package com.shinpstudio.shogireviewoverlay

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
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

/**
 * User-approved MediaProjection capture session.
 * The grayscale CNN + engine run entirely on the handset; images are never persisted.
 * An invalid or partial position never replaces the preceding display.
 */
class ReviewCaptureService : Service() {
    companion object {
        const val ACTION_START = "reviewcapture.START"
        const val ACTION_STOP = "reviewcapture.STOP"
        const val EXTRA_CODE = "projection_code"
        const val EXTRA_DATA = "projection_data"
        private const val CHANNEL = "shogi_capture"
        private const val NOTIFICATION_ID = 311
        private const val OVERLAY_REDRAW_MS = 100L
        private const val TAG = "ShogiReviewOneMove"
        @Volatile private var running: ReviewCaptureService? = null
        // Main looper only. Read on returning to settings, even after overlay exit.
        internal var lastTiming: String = ""
            private set
        internal fun isScanBusy() = running?.active != null
        internal fun waitingForBoard() = running?.active?.gestureAt != null

        internal fun prepareEngine() {
            val service = running ?: return
            if (OverlayService.inputPermit() != null && !service.stopped && service.active == null &&
                service.appWindow?.availability == AppWindowCapture.Availability.READY) {
                service.workers.acquire()?.warmUp()
            }
        }

        internal fun clearForecast() { running?.forecast?.clear() }

        internal fun disarm() {
            clearForecast()
            running?.active?.takeIf { it.oneMove }?.cycle?.cancel()
        }

        fun requestScan(turn: Side, motionOnly: Boolean = false, oneMove: Boolean = false): Boolean {
            check(Looper.myLooper() == Looper.getMainLooper())
            val service = running ?: return false
            if (service.stopped) return false
            if (service.active == null) service.startScan(turn, motionOnly, oneMove && !motionOnly)
            return true
        }
    }

    private lateinit var reader: CaptureLease<ImageReader>
    private var appWindow: AppWindowCapture? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private val main = Handler(Looper.getMainLooper())
    private val timer = object : QuestReviewTurn.Timer {
        override fun now() = SystemClock.elapsedRealtime()
        override fun post(task: Runnable, delayMs: Long) { main.postDelayed(task, delayMs) }
        override fun remove(task: Runnable) { main.removeCallbacks(task) }
    }

    @Volatile private var stopped = false
    private var overlayEpoch = 0L
    @Volatile private var captureRevision = 0L
    private var labGeneration = 0L
    private fun invalidateCaptureLab() {
        if (OverlayService.labGenerations.invalidate(labGeneration)) labGeneration = 0L
    }

    private fun valid(revision: Long) =
        !stopped && overlayEpoch == OverlayService.sessionEpoch() && revision == captureRevision

    private fun sendOverlay(intent: Intent, revision: Long = captureRevision) {
        if (valid(revision)) OverlayService.deliver(intent, overlayEpoch) { valid(revision) }
    }

    private val workers = ReviewWorkers(this, main)
    private val refreshPolicy = QuestReviewTurn.RefreshPolicy()
    private val forecast = ReviewForecast(
        open = { profile -> ForecastSearch(applicationContext, profile) },
        failure = { error -> Log.w(TAG, "Lookahead skipped", error) },
    )

    // Only the main looper writes active. It remains set across analysis -> input -> verification.
    @Volatile private var active: CaptureRequest? = null
    private inner class CaptureRequest(
        val turn: Side, val motionOnly: Boolean, val oneMove: Boolean, val owner: ReviewWorker,
    ) {
        val startedAt = SystemClock.elapsedRealtime()
        val timing = ReviewTiming(startedAt)
        var gestureAt: Long? = null
        val revision = captureRevision
        private val permit = OverlayService.inputPermit()
        val scope = if (oneMove && permit != null) ReviewForecast.Scope(
            revision, permit, LabEngines.forecastProfile(this@ReviewCaptureService)
        ) else null
        val ready = forecast.take(scope)
        val verifiedTiles = owner.takeVerifiedTiles(if (oneMove) permit else null)
        private var onRefresh: (() -> Unit)? = null

        // requestFreshFrame swaps the reader. Only its first new frame may
        // complete this check. Never route the refresh through analysis.
        fun refreshProjection(onFrame: () -> Unit) {
            checkNotNull(appWindow).requestFreshFrame()
            onRefresh = onFrame
        }

        fun frameAvailable() {
            val callback = onRefresh
            onRefresh = null
            if (callback != null) callback() else grabFrame(this)
        }

        var matched: ShogiPosition? = null
        var forecastStarted = false
        val generation = OverlayService.labGenerations.next()
        val cycle: QuestReviewTurn = QuestReviewTurn(timer, oneMove, refreshPolicy) {
            result -> finishTurn(this, result)
        }
        var overlayHidden = false
        var inputError: String? = null
        val start = Runnable { attachCapture(this) }
        fun current() = valid(revision) && OverlayService.labGenerations.isCurrent(generation) &&
            !OverlayService.isCalibrating() && (!oneMove ||
            (permit != null && OverlayService.inputPermit() === permit))
    }

    private fun startScan(turn: Side, motionOnly: Boolean, oneMove: Boolean) {
        val worker = workers.acquire() ?: run {
            main.post { saveStatus("解析処理が応答しません。画面共有を開始し直してください") }
            return
        }
        val request = CaptureRequest(turn, motionOnly, oneMove, worker)
        labGeneration = request.generation
        active = request
        Log.i(TAG, "turn=${request.generation} revision=${request.revision} start oneMove=$oneMove")
        OverlayService.scanStateChanged()
        main.post {
            if (active !== request) return@post
            if (!request.current() || projection == null) {
                request.cycle.cancel()
                return@post
            }
            val shared = appWindow
            if (shared != null && shared.availability != AppWindowCapture.Availability.READY) {
                request.cycle.cancel()
                saveStatus(appCaptureStatus(shared.availability))
                return@post
            }
            if (shared != null) attachCapture(request)
            else {
                request.overlayHidden = true
                sendOverlay(Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_PREPARE_CAPTURE
                })
                main.postDelayed(request.start, OVERLAY_REDRAW_MS)
            }
        }
    }

    private fun startForecast(request: CaptureRequest, outcome: ShogiPosition) {
        val scope = request.scope ?: return
        if (!request.current() || request.forecastStarted ||
            scope.profile != LabEngines.forecastProfile(this)) return
        try {
            forecast.start(request.generation, scope, outcome, request.ready)
            request.forecastStarted = true
        } catch (error: Exception) {
            forecast.clear()
            Log.w(TAG, "Lookahead unavailable", error)
        }
    }

    private fun finishTurn(request: CaptureRequest, result: QuestReviewTurn.End) {
        if (active !== request) return
        active = null
        try {
            endCapture(request)
            val actual = request.matched
            if (result == QuestReviewTurn.End.CONFIRMED && actual != null && request.current()) {
                // A human promotion choice becomes known only at this point.
                startForecast(request, actual)
                forecast.confirm(request.generation, actual)
                request.owner.verifiedFor = request.scope?.permit
            } else forecast.clear()
            if (result != QuestReviewTurn.End.ANALYZED) invalidateCaptureLab()
            if (request.owner.inFlight) workers.retire(request.owner)
            val now = SystemClock.elapsedRealtime()
            if (!request.motionOnly && result != QuestReviewTurn.End.CANCELLED) {
                lastTiming = request.timing.finish(now, result, request.cycle.snapshotCount())
            }
            val settleMs = request.gestureAt?.let { now - it }
            Log.i(TAG, "turn=${request.generation} revision=${request.revision} end=$result " +
                "total_ms=${now - request.startedAt} settle_ms=$settleMs")
            if (!valid(request.revision)) return
            if (result != QuestReviewTurn.End.ANALYZED) {
                sendOverlay(Intent(this, OverlayService::class.java).apply { action = OverlayService.ACTION_CLEAR })
            }
            when (result) {
                QuestReviewTurn.End.CONFIRMED -> saveStatus("着手完了・盤面確認済")
                QuestReviewTurn.End.UNCONFIRMED -> saveStatus("着手後の盤面を確認できません。盤面を確認して押し直してください")
                QuestReviewTurn.End.INPUT_FAILED -> saveStatus(request.inputError
                    ?: "入力結果を確認できません。検討盤を確認してください")
                QuestReviewTurn.End.FRAME_TIMEOUT -> saveStatus("新しい画面を取得できません。解析を押し直してください")
                QuestReviewTurn.End.SCAN_TIMEOUT -> saveStatus("解析が時間切れです。解析を押し直してください")
                else -> Unit
            }
        } finally {
            OverlayService.scanStateChanged()
        }
    }

    // Only this method may hand a final suggestion to the accessibility service.
    private fun beginInput(request: CaptureRequest, ticket: QuestReviewInputService.Ticket,
                           stamp: String, geometry: BoardRect, hands: Pair<BoardRect, BoardRect>,
                           suggestion: ReviewAnalysis.Suggestion) {
        val expected = suggestion.expected
        if (expected.isEmpty()) return
        val cycle = request.cycle
        val current = { active === request && request.current() }
        val verifier = QuestInputVerifier(
            request.generation, request.owner, geometry, hands, expected, ticket.regions,
            snapshot = { valid, callback -> ticket.owner.snapshot(ticket, valid, callback) },
            projection = { appWindow?.latestFrame }, current = current,
            refreshProjection = request::refreshProjection,
            focused = { ticket.owner.stillFocused(ticket) },
            onMatched = { request.matched = it },
        )
        val promotion = suggestion.move.promote || expected.size > 1
        if (!cycle.beginInput(stamp, promotion, verifier::observe)) return
        val boardMove = !promotion && suggestion.move.from != null
        try {
            ticket.owner.tryMove(ticket, stamp, suggestion, current,
                {
                    val claimed = cycle.claimGesture(if (boardMove) verifier.projectionTime() else 0L)
                    if (claimed) request.timing.next("タップ", SystemClock.elapsedRealtime())
                    claimed
                }, { reason ->
                    request.inputError = "1手入力に失敗：$reason"
                    Log.i(TAG, "turn=${request.generation} skip=$reason")
                }, request.generation, timing = request.timing) { dispatched, preflightToken ->
                if (!current()) { cycle.cancel(); return@tryMove }
                val now = SystemClock.elapsedRealtime()
                if (dispatched) {
                    request.gestureAt = now
                    request.timing.next("確認", now)
                }
                Log.d(TAG, "turn=${request.generation} gesture_completed=$dispatched " +
                    "press_to_gesture_ms=${now - request.startedAt}")
                cycle.inputCompleted(dispatched, preflightToken, verifier::probe)
                if (dispatched && current()) {
                    OverlayService.scanStateChanged()
                    if (!promotion) expected.singleOrNull()?.let { startForecast(request, it) }
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "Input failed", error)
            cycle.inputCompleted(false)
        }
    }

    private fun reportInput(reason: String) {
        Log.i(TAG, "skip: $reason")
        android.widget.Toast.makeText(this, "1手入力：$reason", android.widget.Toast.LENGTH_LONG).show()
    }

    override fun onCreate() {
        super.onCreate()
        requireNotNull(getSystemService(NotificationManager::class.java)).createNotificationChannel(
            NotificationChannel(CHANNEL, "将棋の盤面認識", NotificationManager.IMPORTANCE_LOW)
        )
    }
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            active?.cycle?.cancel()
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
                override fun onStop() {
                    active?.cycle?.cancel()
                    stopSelf()
                }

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
            if (ReviewProjection.appWindowOnly) {
                appWindow = AppWindowCapture(display, main, density, ::displaySize, ::onAppAvailabilityChanged) {
                    active?.frameAvailable()
                }
                saveStatus(appCaptureStatus(AppWindowCapture.Availability.WAITING))
            } else {
                reader = CaptureLease.own(ImageReader.newInstance(size.width, size.height, PixelFormat.RGBA_8888, 3))
                workers.acquire()?.prepareRecognition()
                saveStatus(readyStatus())
            }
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

    private fun readyStatus() = "解析ボタンを押してください"

    private fun appCaptureStatus(availability: AppWindowCapture.Availability): String =
        when (availability) {
            AppWindowCapture.Availability.WAITING -> "共有先アプリの表示を待っています"
            AppWindowCapture.Availability.HIDDEN -> "共有先アプリを開いてください"
            AppWindowCapture.Availability.WINDOWED -> "共有先アプリを全画面で開いてください"
            AppWindowCapture.Availability.READY -> readyStatus()
        }

    private fun onAppAvailabilityChanged(availability: AppWindowCapture.Availability) {
        captureRevision++
        forecast.clear()
        active?.cycle?.cancel()
        invalidateCaptureLab()
        if (availability == AppWindowCapture.Availability.READY) {
            workers.acquire()?.prepareRecognition()
            prepareEngine()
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

    private fun probeBoard(image: Image, geometry: BoardRect): QuestAutoReview.Frame? {
        val rect = geometry.pixels(image.width, image.height)
        if (rect.left < 0 || rect.top < 0 || rect.right > image.width || rect.bottom > image.height)
            return null
        val plane = image.planes[0]
        val bytes = plane.buffer
        val base = bytes.position()
        return QuestAutoReview.read(rect.left, rect.top, rect.right, rect.bottom) { x, y ->
            val at = base + y * plane.rowStride + x * plane.pixelStride
            ((bytes.get(at).toInt() and 255) shl 16) or
                ((bytes.get(at + 1).toInt() and 255) shl 8) or (bytes.get(at + 2).toInt() and 255)
        }
    }

    private fun attachCapture(request: CaptureRequest) {
        if (active !== request) return
        if (!request.current()) { request.cycle.cancel(); return }
        try {
            // Ignore old-reader callbacks queued between the press and this attachment.
            if (!request.cycle.beginFrame()) return
            val shared = appWindow
            if (shared != null) {
                shared.requestFreshFrame()
            } else {
                val displayReader = reader.get()
                displayReader.acquireLatestImage()?.close()
                displayReader.setOnImageAvailableListener({ grabFrame(request) }, main)
                checkNotNull(virtualDisplay).surface = displayReader.surface
            }
        } catch (error: Exception) {
            request.cycle.cancel()
            saveStatus("画面取得開始に失敗: " + error.message)
        }
    }

    private fun endCapture(request: CaptureRequest) {
        main.removeCallbacks(request.start)
        if (!request.overlayHidden) return
        request.overlayHidden = false
        runCatching { reader.get().setOnImageAvailableListener(null, null) }
        runCatching { virtualDisplay?.surface = null }
        finishOverlayCapture()
    }

    private fun grabFrame(request: CaptureRequest) {
        if (active !== request || !request.cycle.awaitingFrame()) return
        if (!request.current()) { request.cycle.cancel(); return }
        val shared = appWindow
        val frame = (if (shared != null) shared.latestFrame?.retain()
            else try { reader.get().acquireLatestImage()?.let { reader.child(it) } }
            catch (_: Exception) { null }) ?: return
        if (!request.cycle.acceptFrame()) {
            frame.close()
            return
        }
        var submitted = false
        try {
            val image = frame.get()
            val geometry = OverlayService.captureBoard(image.width, image.height)
                ?: error("盤面枠の表示を待っています")
            val hands = OverlayService.captureHands(image.width, image.height)
            val input = if (request.oneMove && shared != null)
                QuestReviewInputService.begin(image.width, image.height, geometry, hands) else null
            val lastSquare = if (input != null) probeBoard(image, geometry)?.square else null
            val skipReason = when {
                !QuestReviewInputService.connected() -> "ユーザー補助「将棋レビュー：検討盤に1手」がオフです"
                shared == null -> "画面共有で「将棋クエスト」だけを選んでください"
                input == null -> "検討画面を確認できませんでした"
                else -> ""
            }
            val query = ReviewAnalysis.Query(request.revision, request.generation, request.turn,
                request.motionOnly, request.oneMove, geometry, hands, skipReason, lastSquare, request.timing,
                request.ready, request.verifiedTiles)
            Log.d(TAG, "turn=${request.generation} fresh_frame_received")
            request.owner.submitFrame(frame, compute = { bitmap ->
                val stamp = input?.let { QuestCaptureFingerprint.bitmap(bitmap, it.regions) }
                val suggestion = request.owner.analysis.analyze(bitmap, query, request::current,
                    publish = { intent, presentation ->
                        if (presentation == null) OverlayService.deliver(intent, overlayEpoch, request::current)
                        else OverlayService.deliverLab(intent, overlayEpoch, presentation, request::current)
                    },
                    onStatus = { message -> main.post { if (request.current()) saveStatus(message, request.revision) } },
                    onSkip = { reason -> main.post { if (request.current()) reportInput(reason) } })
                suggestion to stamp
            }) { result ->
                if (active !== request) return@submitFrame
                if (!request.current()) { request.cycle.cancel(); return@submitFrame }
                request.cycle.analysisReady {
                    try {
                        val (suggestion, stamp) = result.getOrThrow()
                        if (suggestion != null && input != null && hands != null) {
                            if (stamp == null) reportInput("盤面枠と持ち駒枠を確認してください")
                            else beginInput(request, input, stamp, geometry, hands, suggestion)
                        }
                    } catch (error: Exception) {
                        Log.e(TAG, "Review scan failed", error)
                        saveStatus("局面解析に失敗: " + error.javaClass.simpleName, request.revision)
                    }
                }
            }
            submitted = true
        } catch (error: Exception) {
            request.cycle.cancel()
            saveStatus("画面の読み取りに失敗: " + error.message)
        } finally {
            if (!submitted) frame.close()
            endCapture(request)
        }
    }

    private fun saveStatus(text: String, revision: Long = captureRevision) {
        if (!valid(revision)) return
        OverlaySettings.preferences(this).edit().putString("last_auto_status", text).apply()
        sendOverlay(Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_STATUS
            putExtra("message", text)
        }, revision = revision)
    }

    override fun onDestroy() {
        stopped = true
        forecast.close()
        active?.cycle?.cancel()
        invalidateCaptureLab()
        if (running === this) running = null
        main.removeCallbacksAndMessages(null)
        virtualDisplay?.release()
        appWindow?.close()
        projection?.stop()
        if (::reader.isInitialized) reader.close()
        workers.close()
        OverlayService.deliver(Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_FINISH_CAPTURE
        }, overlayEpoch) { running == null }
        if (appWindow != null) {
            OverlayService.deliver(Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_CAPTURE_AVAILABILITY
                putExtra("available", false)
                putExtra("message", "画面共有を停止しました")
            }, overlayEpoch) { running == null }
        }
        super.onDestroy()
    }
}
