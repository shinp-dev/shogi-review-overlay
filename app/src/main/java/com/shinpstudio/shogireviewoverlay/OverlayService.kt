package com.shinpstudio.shogireviewoverlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.Toast
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager

class OverlayService : Service() {
    companion object {
        internal fun inputPermit(): ReviewInputSession.Permit? = running?.reviewInput?.permit()
        const val ACTION_UPDATE = "overlay.UPDATE"
        const val ACTION_REFRESH = "overlay.REFRESH"
        const val ACTION_CALIBRATE = "overlay.CALIBRATE"
        const val ACTION_STOP = "overlay.STOP"
        const val ACTION_START_REVIEW = "overlay.START_REVIEW"
        const val ACTION_PREPARE_CAPTURE = "overlay.PREPARE_CAPTURE"
        const val ACTION_FINISH_CAPTURE = "overlay.FINISH_CAPTURE"
        const val ACTION_CAPTURE_AVAILABILITY = "overlay.CAPTURE_AVAILABILITY"
        const val ACTION_CLEAR = "overlay.CLEAR"
        const val ACTION_TEST = "overlay.TEST"
        private const val NOTIFICATION_ID = 310
        const val ACTION_STATUS = "overlay.STATUS"
        private const val CHANNEL_ID = "shogi_review_overlay"

        @Volatile private var running: OverlayService? = null
        @Volatile private var epoch: Long = 0
        fun sessionEpoch(): Long = epoch
        internal val labGenerations = LabGeneration()

        // End any queued or currently drawn result when the analysis input/settings change.
        internal fun invalidateLab() {
            ReviewCaptureService.clearForecast()
            val marker = labGenerations.next()
            val owner = running ?: return
            Handler(Looper.getMainLooper()).post {
                if (running === owner && labGenerations.isCurrent(marker)) owner.clearLab()
            }
        }
        fun isCalibrating(): Boolean = running?.calibrating == true

        /** Call on the main thread; never read a View from the inference worker. */
        internal fun captureBoard(screenWidth: Int, screenHeight: Int): BoardRect? {
            check(Looper.myLooper() == Looper.getMainLooper())
            val owner = running ?: return null
            if (owner.closing || owner.calibrating) return null
            val view = owner.overlayView as? CandidateOverlayView ?: return null
            if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return null
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            val geometry = BoardRect.fromViewport(
                OverlaySettings.board(owner), location[0], location[1],
                view.width, view.height, screenWidth, screenHeight
            )
            val report = "frame=${screenWidth}x${screenHeight} " +
                "view=${view.width}x${view.height}@${location[0]},${location[1]} " +
                "board=${geometry.pixels(screenWidth, screenHeight)}"
            val prefs = OverlaySettings.preferences(owner)
            if (prefs.getString("last_capture_geometry", null) != report) {
                prefs.edit().putString("last_capture_geometry", report).apply()
                Log.i("ShogiOverlay", report)
            }
            return geometry
        }

        internal fun captureHands(screenWidth: Int, screenHeight: Int): Pair<BoardRect,BoardRect>? {
            check(Looper.myLooper() == Looper.getMainLooper())
            val owner=running ?: return null
            if (owner.closing || owner.calibrating) return null
            val view=owner.overlayView as? CandidateOverlayView ?: return null
            if (!view.isAttachedToWindow || view.width<=0 || view.height<=0) return null
            val xy=IntArray(2);view.getLocationOnScreen(xy)
            fun geometry(upper:Boolean)=BoardRect.fromViewport(OverlaySettings.handFrame(owner,upper),xy[0],xy[1],view.width,view.height,screenWidth,screenHeight)
            return geometry(true) to geometry(false)
        }

        internal fun probeOverlay(boardOnScreen: RectF): ((Int, Int) -> Int)? =
            (running?.overlayView as? CandidateOverlayView)?.probeOverlay(boardOnScreen)

        // Called directly on the main looper. A capture revision can invalidate a
        // result, but must never suppress a refresh of the current button state.
        internal fun scanStateChanged() {
            check(Looper.myLooper() == Looper.getMainLooper())
            val owner = running ?: return
            if (!owner.closing) {
                owner.refreshScanControls()
                owner.showPendingStatusToast()
            }
        }

        // Capture callbacks may only update an existing overlay. They must
        // never start a stopped service or recreate a window after Exit.
        fun deliver(intent: Intent, expectedEpoch: Long = epoch, isCurrent: () -> Boolean = { true }) =
            enqueue(intent, expectedEpoch, null, isCurrent)

        internal fun deliverLab(intent: Intent, expectedEpoch: Long, presentation: LabPresentation,
                                isCurrent: () -> Boolean) =
            enqueue(intent, expectedEpoch, presentation, isCurrent)

        private fun enqueue(intent: Intent, expectedEpoch: Long, presentation: LabPresentation?,
                            isCurrent: () -> Boolean) {
            val ownerAtEnqueue = running
            Handler(Looper.getMainLooper()).post {
                val owner = running ?: return@post
                val valid: () -> Boolean = {
                    running === owner && !owner.closing && epoch == expectedEpoch && isCurrent() &&
                        (presentation == null || labGenerations.isCurrent(presentation.run.generation))
                }
                if ((ownerAtEnqueue == null || ownerAtEnqueue === owner) && valid()) {
                    owner.handleAction(intent, presentation, valid)
                }
            }
        }

        fun stopAll(context: Context) {
            epoch++
            labGenerations.next()
            running?.closeSession()
            context.stopService(Intent(context, ReviewCaptureService::class.java))
            context.stopService(Intent(context, OverlayService::class.java))
        }
    }

    private lateinit var windows: WindowManager
    private var overlayView: View? = null
    private var values: List<OverlayCandidate> = emptyList()
    private var labPresentation: LabPresentation? = null
    private var labDrawValid: (() -> Boolean)? = null

    private fun clearLab() {
        if (labPresentation == null) return
        labPresentation = null
        labDrawValid = null
        values = emptyList()
        (overlayView as? CandidateOverlayView)?.setCandidates(values)
    }
    private var uncertainSquares = intArrayOf()
    private var uncertainDx = 0
    private var uncertainDy = 0
    @Volatile private var calibrating = false
    private val reviewInput = ReviewInputSession()
    private var controls: LinearLayout? = null
    private var adjustButton: Button? = null
    private var resultVisibilityButton: Button? = null
    private var annotationsVisible = true
    private var captureAvailable = true
    private var analyzeButton: Button? = null
    private var analyzeDownButton: Button? = null
    private var recognizedPieces: List<String> = emptyList()
    private var handCrops: List<HandCropBox> = emptyList()
    private var recognizedDx = 0
    private var recognizedDy = 0
    private var statusMessage = "枠を合わせ、解析ボタンを押してください"
    private var pendingStatusToast: String? = null
    private var closing = false
    private var capturingFrame = false
    private var diagnostic = false
    private var hasWindowError = false

    private fun publishStatus(message: String) {
        OverlaySettings.preferences(this).edit()
            .putString("last_overlay_status", message)
            .apply()
    }

    override fun onCreate() {
        super.onCreate()
        windows = getSystemService(WINDOW_SERVICE) as WindowManager
        running = this
        val channel = NotificationChannel(
            CHANNEL_ID, "将棋レビュー・オーバーレイ", NotificationManager.IMPORTANCE_LOW
        )
        requireNotNull(getSystemService(NotificationManager::class.java)).createNotificationChannel(channel)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopAll(this)
            return START_NOT_STICKY
        }
        if (closing) return START_NOT_STICKY
        if (!Settings.canDrawOverlays(this)) {
            publishStatus("表示権限なし：設定で「他のアプリの上に表示」を許可してください")
            hasWindowError = true
            stopSelf()
            return START_NOT_STICKY
        }

        val stopIntent = Intent(this, OverlayService::class.java).apply { action = ACTION_STOP }
        val stopAction = PendingIntent.getService(
            this, 0, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("将棋レビュー・オーバーレイ")
            .setContentText("対局後の振り返りのみ使用してください")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stopAction)
            .build()
        try {
            startForeground(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            hasWindowError = true
            Log.e("ShogiOverlay", "Failed to start overlay foreground service", e)
            publishStatus("オーバーレイの常駐開始に失敗: " + e.javaClass.simpleName +
                " " + (e.message ?: ""))
            stopSelf()
            return START_NOT_STICKY
        }

        handleAction(intent)
        // An explicit start is needed after service destruction or Exit.
        return START_NOT_STICKY
    }

    private fun clearRecognizedPieces() {
        recognizedPieces = emptyList()
        handCrops = emptyList()
        recognizedDx = 0
        recognizedDy = 0
    }

    private fun clearUncertainSquares() {
        uncertainSquares = intArrayOf()
        uncertainDx = 0
        uncertainDy = 0
    }

    private fun readDiagnostics(intent: Intent) {
        uncertainSquares = intent.getIntArrayExtra("uncertain_squares") ?: intArrayOf()
        uncertainDx = intent.getIntExtra("uncertain_dx", 0)
        uncertainDy = intent.getIntExtra("uncertain_dy", 0)
        recognizedPieces = intent.getStringArrayListExtra("recognized_pieces").orEmpty()
        handCrops = intent.getStringArrayListExtra("hand_crops").orEmpty().mapNotNull { HandCropBox.decode(it) }
        recognizedDx = uncertainDx
        recognizedDy = uncertainDy
    }

    private fun handleAction(intent: Intent?, presentation: LabPresentation? = null,
                             drawValid: () -> Boolean = { true }) {
        if (closing) return
        when (intent?.action) {
            ACTION_STATUS -> setStatus(intent.getStringExtra("message") ?: "")
            ACTION_PREPARE_CAPTURE -> {
                clearLab()
                capturingFrame = true
                values = emptyList()
                clearRecognizedPieces()
                clearUncertainSquares()
                (overlayView as? CandidateOverlayView)?.apply {
                    setCapturingFrame(true)
                    setCandidates(values)
                    setRecognizedPieces(recognizedPieces, 0, 0)
                    setHandCrops(handCrops)
                    setUncertainSquares(uncertainSquares, 0, 0)
                }
                // Avoid reading the control panel as holding pieces. The
                // green board outline itself stays visible.
                controls?.visibility = View.INVISIBLE
            }
            ACTION_FINISH_CAPTURE -> {
                capturingFrame = false
                // Also recreates the frame if the service lost its window.
                if (!calibrating) showPassive()
                controls?.visibility = View.VISIBLE
            }
            ACTION_CAPTURE_AVAILABILITY -> {
                captureAvailable = intent.getBooleanExtra("available", false)
                val validManual = labPresentation?.run?.source == LabSource.MANUAL &&
                    labDrawValid?.invoke() == true
                if (!validManual) { clearLab(); values = emptyList() }
                clearRecognizedPieces()
                clearUncertainSquares()
                setStatus(intent.getStringExtra("message").orEmpty())
                if (!calibrating) showPassive()
            }
            ACTION_START_REVIEW -> {
                annotationsVisible = true
                clearLab()
                captureAvailable = intent.getBooleanExtra("lab_manual_sfen", false) ||
                    !ReviewProjection.appWindowOnly
                clearRecognizedPieces()
                clearUncertainSquares()
                values = emptyList()
                diagnostic = false
                setStatus("枠を合わせ、局面を解析してください")
                showPassive()
            }
            ACTION_TEST -> {
                clearLab()
                annotationsVisible = true
                captureAvailable = true
                clearRecognizedPieces()
                clearUncertainSquares()
                values = emptyList() // Display test must be independent of stale engine candidates.
                diagnostic = true
                setStatus("枠表示中・解析なし")
                showPassive()
            }
            ACTION_CLEAR -> {
                clearLab()
                clearRecognizedPieces()
                values = emptyList()
                clearUncertainSquares()
                if (!calibrating) {
                    readDiagnostics(intent)
                    showPassive()
                }
            }
            ACTION_UPDATE -> {
                val preceding = labPresentation
                if (calibrating ||
                    (presentation?.stage == LabStage.PREVIEW &&
                        preceding?.run?.generation == presentation.run.generation &&
                        preceding?.stage != LabStage.PREVIEW)) return
                labPresentation = presentation
                labDrawValid = if (presentation == null) null else drawValid
                if (intent.hasExtra("recognized_pieces")) readDiagnostics(intent)
                clearUncertainSquares()
                val usi = intent.getStringArrayListExtra("moves").orEmpty()
                val labels = intent.getStringArrayListExtra("labels").orEmpty()
                val scores = intent.getIntArrayExtra("scores") ?: intArrayOf()
                values = usi.mapIndexedNotNull { i, raw ->
                    try {
                        OverlayCandidate(
                            MoveParser.fromUsi(raw),
                            labels.getOrElse(i) { raw },
                            scores.getOrElse(i) { 0 },
                            i == 0 && intent.getBooleanExtra("observed_first", false)
                        )
                    } catch (_: Exception) {
                        null
                    }
                }
                if (!calibrating) showPassive()
            }
            ACTION_CALIBRATE -> if (!calibrating) showCalibration()
            else -> {
                if (intent?.action == ACTION_REFRESH) diagnostic = false
                if (!calibrating) showPassive()
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun setStatus(message: String) {
        statusMessage = message
        refreshScanControls()
        pendingStatusToast = message.takeIf {
            it.contains("失敗") || it.contains("できません") ||
                it.contains("押し直して") || it.contains("認識でき") ||
                it.contains("画面共有を開始") || it.contains("不確実") ||
                it.contains("合法手なし") || it.contains("手番が逆") || it.startsWith("実測")
        }
        showPendingStatusToast()
    }

    private fun showPendingStatusToast() {
        if (ReviewCaptureService.isScanBusy()) return
        val message = pendingStatusToast ?: return
        pendingStatusToast = null
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun refreshScanControls() {
        val busy = ReviewCaptureService.isScanBusy()
        listOf(analyzeButton to "上向き", analyzeDownButton to "下向き").forEach { (button, direction) ->
            button?.apply {
                isEnabled = !busy && !calibrating
                text = when {
                    ReviewCaptureService.waitingForBoard() -> "確認中"
                    busy -> "解析中"
                    else -> "解析"
                }
                contentDescription = "$direction の駒の手番。" +
                    if (ReviewCaptureService.waitingForBoard()) "盤面を確認しています" else statusMessage
            }
        }
        adjustButton?.isEnabled = !busy
        resultVisibilityButton?.apply {
            isEnabled = !calibrating && !busy
            text = "実測"
            contentDescription = "実測：駒を動かす前と後に押してください"
            isSelected = false
        }
    }

    private fun clearControls() {
        controls?.let { try { windows.removeView(it) } catch (_: Exception) {} }
        controls = null
        adjustButton = null
        resultVisibilityButton = null
        analyzeButton = null
        analyzeDownButton = null
    }

    private fun controlBackground(primary: Boolean): RippleDrawable {
        fun surface(color: Int) = GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(12).toFloat()
        }
        val states = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), surface(0xFF56616A.toInt()))
            addState(intArrayOf(), surface(if (primary) 0xFF137365.toInt() else 0xFF465363.toInt()))
        }
        return RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), states, null)
    }

    private fun ensureControls() {
        if (closing) return
        if (controls != null) {
            controls?.visibility = if (capturingFrame) View.INVISIBLE else View.VISIBLE
            refreshScanControls()
            return
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = GradientDrawable().apply {
                setColor(0xED263342.toInt())
                cornerRadius = dp(13).toFloat()
            }
        }
        val armReview = if ((packageName.endsWith(".onemovetrial") || packageName.endsWith(".personal"))) CheckBox(this).apply {
            text = "\u691c\u8a0e\u4e2d\u30fb\u89e3\u6790\u30671\u624b\u5165\u529b"
            setTextColor(Color.WHITE)
            textSize = 13f
            // Bind before listening. Recreating the panel does not arm a new gesture.
            isChecked = reviewInput.isChecked()
            setOnCheckedChangeListener { _, checked ->
                if (controls !== panel || closing) return@setOnCheckedChangeListener
                reviewInput.setChecked(checked)
                if (checked) ReviewCaptureService.prepareEngine() else ReviewCaptureService.disarm()
            }
            panel.addView(this, LinearLayout.LayoutParams(-1, -2))
        } else null
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun addButton(
            label: String,
            weight: Float = 1f,
            primary: Boolean = false,
            fixedWidthLabel: String? = null,
            minWidthDp: Int = 36,
            click: () -> Unit
        ): Button {
            val button = Button(this).apply {
                text = label
                textSize = if (primary) 17f else 14f
                isAllCaps = false
                setSingleLine(true)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(dp(3), 0, dp(3), 0)
                stateListAnimator = null
                backgroundTintList = null
                background = controlBackground(primary)
                setTextColor(Color.WHITE)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setOnClickListener { click() }
            }
            val width = fixedWidthLabel?.let {
                (kotlin.math.ceil(button.paint.measureText(it).toDouble()).toInt() + dp(12))
                    .coerceAtLeast(dp(minWidthDp))
            } ?: 0
            buttons.addView(button, LinearLayout.LayoutParams(width, dp(44), if (fixedWidthLabel == null) weight else 0f).apply {
                if (buttons.childCount > 0) marginStart = dp(6)
            })
            return button
        }
        addButton("終了", fixedWidthLabel = "終了", minWidthDp = 44) { stopAll(this) }
        val adjustLabel = if (calibrating) "調整完了" else "枠"
        adjustButton = addButton(adjustLabel, fixedWidthLabel = adjustLabel) {
            if (!ReviewCaptureService.isScanBusy()) {
                val calibration = overlayView as? BoardCalibrationView
                if (calibration != null) calibration.finish()
                else showCalibration()
            }
        }
        resultVisibilityButton = addButton("実測", fixedWidthLabel = "実測", minWidthDp = 48) {
            if (!calibrating && !ReviewCaptureService.isScanBusy()) {
                if (ReviewCaptureService.requestScan(Side.BLACK, motionOnly = true)) setStatus("盤面を記録しています")
                else setStatus("設定画面で画面共有を開始してください")
            }
        }
        fun analyze(turn: Side) {
            val oneMove = armReview != null && reviewInput.isChecked()
            if (calibrating) setStatus("先に枠調整を完了してください")
            else if (ReviewCaptureService.isScanBusy()) refreshScanControls()
            else if (ReviewCaptureService.requestScan(turn, oneMove = oneMove)) {
                if (oneMove && ReviewCaptureService.isScanBusy()) {
                    // Remove the preceding analysis or manual measurement immediately.
                    if (values.isNotEmpty() || recognizedPieces.isNotEmpty() ||
                        handCrops.isNotEmpty() || uncertainSquares.isNotEmpty()) {
                        handleAction(Intent(ACTION_CLEAR))
                    }
                    val pressed = if (turn == Side.WHITE) analyzeDownButton else analyzeButton
                    pressed?.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                }
                setStatus("盤面を解析しています")
            }
            else setStatus("設定画面で画面共有を開始してください")
        }
        analyzeDownButton = addButton("解析", weight = 1.25f, primary = true) { analyze(Side.WHITE) }.apply {
            setCompoundDrawablesRelativeWithIntrinsicBounds(PieceDirectionDrawable(true), null, null, null)
            compoundDrawablePadding = dp(2)
            textSize = 14f
        }
        analyzeButton = addButton("解析", weight = 1.25f, primary = true) { analyze(Side.BLACK) }.apply {
            setCompoundDrawablesRelativeWithIntrinsicBounds(PieceDirectionDrawable(false), null, null, null)
            compoundDrawablePadding = dp(2)
            textSize = 14f
        }
        panel.addView(buttons, LinearLayout.LayoutParams(-1, -2))
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            // Lift the controls by one panel height (44dp buttons + 10dp padding).
            y = dp(if (armReview != null) 18 + 18 else 18 + 54)
            width = (resources.displayMetrics.widthPixels - dp(24)).coerceAtLeast(dp(160))
            alpha = 0.9f
        }
        try {
            windows.addView(panel, params)
            controls = panel
            panel.visibility = if (capturingFrame) View.INVISIBLE else View.VISIBLE
            refreshScanControls()
        } catch (e: Exception) {
            adjustButton = null
            resultVisibilityButton = null
            analyzeButton = null
            analyzeDownButton = null
            Log.e("ShogiOverlay", "Control panel could not be displayed", e)
            publishStatus("操作パネルの表示に失敗: " + e.message)
        }
    }

    private inner class PieceDirectionDrawable(private val down: Boolean) : android.graphics.drawable.Drawable() {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        override fun getIntrinsicWidth() = dp(20)
        override fun getIntrinsicHeight() = dp(24)
        override fun draw(canvas: android.graphics.Canvas) {
            val b = bounds
            canvas.save()
            canvas.translate(b.left.toFloat(), b.top.toFloat())
            canvas.scale(b.width() / 20f, b.height() / 24f)
            if (down) canvas.rotate(180f, 10f, 12f)
            val shape = android.graphics.Path().apply {
                moveTo(10f, 1f); lineTo(17f, 5f); lineTo(19f, 23f)
                lineTo(1f, 23f); lineTo(3f, 5f); close()
            }
            paint.color = 0xFFE8C58A.toInt()
            paint.style = android.graphics.Paint.Style.FILL
            canvas.drawPath(shape, paint)
            paint.color = 0xFF302416.toInt()
            paint.typeface = android.graphics.Typeface.DEFAULT_BOLD
            paint.textSize = 12f
            paint.textAlign = android.graphics.Paint.Align.CENTER
            canvas.drawText("歩", 10f, 17f, paint)
            canvas.restore()
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { paint.colorFilter = colorFilter }
        @Suppress("DEPRECATION")
        override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }

    private fun closeSession() {
        ReviewCaptureService.clearForecast()
        if (closing) return
        closing = true
        reviewInput.close()
        clearControls()
        clearView()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun passiveParams(): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // Android 12+ restricts touches through untrusted overlays above a maximum opacity.
            alpha = 0.74f
            if (Build.VERSION.SDK_INT >= 28)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

    private fun calibrationParams(): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

    private fun clearView() {
        overlayView?.let {
            try { windows.removeView(it) } catch (_: Exception) { }
        }
        overlayView = null
    }

    private fun addWindow(view: View, params: WindowManager.LayoutParams): Boolean {
        return try {
            windows.addView(view, params)
            overlayView = view
            hasWindowError = false
            publishStatus("枠のウィンドウ作成成功（表示許可あり）")
            true
        } catch (e: Exception) {
            hasWindowError = true
            Log.e("ShogiOverlay", "WindowManager.addView failed", e)
            publishStatus("枠の表示に失敗: " + e.javaClass.simpleName +
                " " + (e.message ?: ""))
            overlayView = null
            false
        }
    }

    private fun showPassive() {
        calibrating = false
        val existing = overlayView as? CandidateOverlayView
        if (existing != null && existing.parent != null) {
            // Reuse the same window. Recreating a fullscreen application
            // overlay every 4.5 seconds causes flicker and can lose the
            // window when Android briefly suspends our background service.
            existing.setOverlayVisible(annotationsVisible && (captureAvailable || labPresentation?.run?.source == LabSource.MANUAL))
            existing.setCandidates(values, labPresentation, labDrawValid)
            existing.setRecognizedPieces(recognizedPieces, recognizedDx, recognizedDy)
            existing.setHandCrops(handCrops)
            existing.setUncertainSquares(uncertainSquares, uncertainDx, uncertainDy)
            existing.setDiagnostic(diagnostic)
            existing.setCapturingFrame(capturingFrame)
            publishStatus("枠のウィンドウ維持中（表示許可あり）")
            ensureControls()
            return
        }
        clearView()
        val view = CandidateOverlayView(this).apply {
            setOverlayVisible(annotationsVisible && (captureAvailable || labPresentation?.run?.source == LabSource.MANUAL))
            setCandidates(values, labPresentation, labDrawValid)
            setRecognizedPieces(recognizedPieces, recognizedDx, recognizedDy)
            setHandCrops(handCrops)
            setUncertainSquares(uncertainSquares, uncertainDx, uncertainDy)
            setDiagnostic(diagnostic)
            setCapturingFrame(capturingFrame)
        }
        addWindow(view, passiveParams())
        ensureControls()
    }

    private fun showCalibration() {
        ReviewCaptureService.clearForecast()
        labGenerations.next()
        clearLab()
        calibrating = true
        capturingFrame = false
        clearUncertainSquares()
        clearRecognizedPieces()
        values = emptyList()
        clearControls()
        clearView()
        val view = BoardCalibrationView(this) {
            calibrating = false
            clearControls()
            showPassive()
            setStatus("枠調整完了。解析ボタンを押してください")
        }
        addWindow(view, calibrationParams())
        ensureControls()
    }

    override fun onDestroy() {
        closing = true
        reviewInput.close()
        ReviewCaptureService.clearForecast()
        clearLab()
        if (running === this) running = null
        clearControls()
        clearView()
        if (!hasWindowError) publishStatus("枠表示サービス停止")
        super.onDestroy()
    }
}

/** Conversion of engine-first-move USI strings to shared arrow-rendering moves. */
object MoveParser {
    fun fromUsi(usi: String): ShogiMove {
        val input = usi.trim()
        if (input.length == 4 && input[1] == '*') {
            return ShogiMove(
                null,
                Squares.fromUsi(input.substring(2, 4)),
                drop = PieceType.fromSfen(input[0])
            )
        }
        require(input.length == 4 || input.length == 5) { "USI指し手が不正です" }
        require(input.length == 4 || input[4] == '+') { "成り指定が不正です" }
        return ShogiMove(
            Squares.fromUsi(input.substring(0, 2)),
            Squares.fromUsi(input.substring(2, 4)),
            promote = input.length == 5
        )
    }
}
