package com.shinpstudio.shogireviewoverlay

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.media.projection.MediaProjectionManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * A small native settings screen. The overlay is never used for entering SFEN,
 * to avoid stealing taps from the reviewed shogi application.
 */
class MainActivity : Activity() {
    private lateinit var sfenInput: EditText
    private lateinit var status: TextView
    private lateinit var reviewTiming: TextView
    private var manualGeneration = 0L

    private fun dp(amount: Int): Int = (amount * resources.displayMetrics.density).toInt()

    private fun showFramePresets() {
        val presets = OverlaySettings.framePresets(this)
        val title = "将棋クエストの枠セット"
        val builder = AlertDialog.Builder(this).setTitle(title)
            .setPositiveButton("今の枠を保存") { _, _ -> saveCurrentFrames() }
            .setNegativeButton("閉じる", null)
        if (presets.isEmpty()) {
            builder.setMessage("保存済みの枠セットはありません。盤面と上下の持ち駒枠をまとめて保存できます。")
        } else {
            builder.setItems(presets.map { it.name }.toTypedArray()) { _, index ->
                val preset = presets[index]
                AlertDialog.Builder(this).setTitle(preset.name)
                    .setMessage("適用すると今の枠が切り替わり、実行中の解析は停止します。今の枠を残したい場合は先に保存してください。")
                    .setPositiveButton("適用") { _, _ ->
                        OverlayService.stopAll(this)
                        OverlaySettings.applyFramePreset(this, preset)
                        status.text = "「${preset.name}」を適用しました。「解析オーバーレイ開始」を押してください。"
                    }
                    .setNegativeButton("戻る") { _, _ -> showFramePresets() }
                    .setNeutralButton("削除") { _, _ ->
                        AlertDialog.Builder(this).setTitle("「${preset.name}」を削除しますか？")
                            .setMessage("保存したセットだけを削除します。現在の枠は変わりません。")
                            .setPositiveButton("削除") { _, _ ->
                                OverlaySettings.storeFramePresets(this, presets.filterNot { it.name == preset.name })
                                showFramePresets()
                            }
                            .setNegativeButton("キャンセル") { _, _ -> showFramePresets() }
                            .show()
                    }.show()
            }
        }
        builder.show()
    }

    private fun saveCurrentFrames() {
        val input = EditText(this).apply {
            hint = "例：観戦用"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters = arrayOf(android.text.InputFilter.LengthFilter(FramePreset.MAX_NAME_LENGTH))
            setSingleLine(true)
        }
        val container = LinearLayout(this).apply {
            setPadding(dp(24), 0, dp(24), 0)
            addView(input, LinearLayout.LayoutParams(-1, -2))
        }
        val dialog = AlertDialog.Builder(this).setTitle("今の枠を保存")
            .setView(container)
            .setPositiveButton("保存", null)
            .setNegativeButton("キャンセル") { _, _ -> showFramePresets() }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = input.text.toString().trim()
                if (!FramePreset.validName(name)) {
                    input.error = "枠セット名を入力してください"
                    return@setOnClickListener
                }
                val presets = OverlaySettings.framePresets(this)
                val exists = presets.any { it.name == name }
                if (!exists && presets.size >= FramePreset.MAX_COUNT) {
                    input.error = "最大${FramePreset.MAX_COUNT}件です。不要な枠を削除するか、保存済みの名前を指定してください。"
                    return@setOnClickListener
                }
                val preset = OverlaySettings.currentFrames(this, name)
                fun save() {
                    OverlaySettings.storeFramePresets(this, presets.filterNot { it.name == name } + preset)
                    status.text = "「$name」に今の枠を保存しました"
                    dialog.dismiss()
                    showFramePresets()
                }
                if (exists) {
                    AlertDialog.Builder(this).setTitle("「$name」を上書きしますか？")
                        .setPositiveButton("上書き") { _, _ -> save() }
                        .setNegativeButton("キャンセル", null).show()
                } else save()
            }
        }
        dialog.show()
    }

    override fun onResume() {
        super.onResume()
        val latest = ReviewCaptureService.lastTiming
        reviewTiming.text = latest
        reviewTiming.visibility = if (latest.isBlank()) View.GONE else View.VISIBLE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        OverlaySettings.migrateToQuest(this)
        val prefs = OverlaySettings.preferences(this)
        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(20))
            setBackgroundColor(0xFFF2F0F7.toInt())
        }
        scroll.addView(content)

        fun text(message: String, size: Float = 15f): TextView =
            TextView(this).apply {
                this.text = message
                textSize = size
                setTextColor(if (size >= 18f) 0xFF40346B.toInt() else 0xFF373442.toInt())
                if (size >= 18f) { setTypeface(typeface, android.graphics.Typeface.BOLD); isAccessibilityHeading = true }
                setPadding(0, dp(7), 0, dp(7))
            }

        var destination = content
        fun button(message: String, prominent: Boolean = false, handler: () -> Unit) {
            val view = Button(this).apply {
                text = message
                isAllCaps = false
                styleButton(this, prominent)
                setOnClickListener { handler() }
            }
            destination.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }

        fun expandable(label: String): LinearLayout {
            val toggle = Button(this).apply {
                text = "$label ＋"
                styleButton(this, false)
            }
            val body = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
            content.addView(toggle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            content.addView(body)
            toggle.setOnClickListener {
                val open = body.visibility != View.VISIBLE
                body.visibility = if (open) View.VISIBLE else View.GONE
                toggle.text = label + if (open) " −" else " ＋"
            }
            return body
        }

        content.addView(text("将棋レビュー", 26f))
        content.addView(text("対局後の振り返り・観戦用です。自分の対局中には使用しないでください。", 14f))
        content.addView(text("端末内のやねうら王で解析します。認識が難しい局面はSFENを手入力できます。", 13f))
        fun switch(message: String, key: String, default: Boolean) {
            val view = Switch(this).apply {
                text = message
                isChecked = prefs.getBoolean(key, default)
                setPadding(0, dp(8), 0, dp(8))
                setOnCheckedChangeListener { _, checked ->
                    prefs.edit().putBoolean(key, checked).apply()
                    refreshOverlay()
                }
            }
            content.addView(view)
        }
        content.addView(text("盤面・認識", 18f))
        content.addView(text("対象アプリ：将棋クエスト"))
        button("枠セットを保存・切替") { showFramePresets() }
        content.addView(text("クエストの盤面・上下の持ち駒枠を記憶します。開始後に緑枠が出ます。位置が違う場合だけ画面上の「枠調整」を使ってください。", 13f))

        switch("新DNN認識（試験版・OFFで従来方式）", "recognition_v8", true)
        content.addView(text("新DNNでは枠調整で盤面・上持ち駒・下持ち駒を個別に調整してください。実画面で認識できない場合は従来方式へ戻せます。",13f))

        button("解析オーバーレイを開始", prominent = true) { requestReview() }
        val sharingGuide = if (ReviewProjection.appWindowOnly) {
            "共有画面で将棋クエストを選び、全画面で開いてください。"
        } else {
            "画面共有を許可して振り返り・観戦画面を開いてください。"
        }
        content.addView(text(sharingGuide + "将棋クエストではピンクの最終手を自動で追います。手動では次に指す駒の向きの「解析」を押してください。", 13f))
        status = text(prefs.getString("last_auto_status", "未解析") ?: "未解析", 14f)
        content.addView(status)
        reviewTiming = text("", 13f).apply {
            visibility = View.GONE
            setTextIsSelectable(true)
        }
        content.addView(reviewTiming)
        button("すべて停止") {
            OverlayService.stopAll(this)
            status.text = "画面共有・枠・解析を停止しました"
        }

        content.addView(text("解析・表示", 18f))
        content.addView(text("設定は変更すると自動保存されます。", 13f))
        content.addView(text("手動解析の手番は画面上の上向き・下向きの駒ボタンで指定します。", 13f))
        content.addView(Switch(this).apply {
            text = "クイック：従来エンジンで300ms"
            isChecked = LabEngines.quick(this@MainActivity)
            setOnCheckedChangeListener { _, enabled -> LabEngines.setQuick(this@MainActivity, enabled) }
        })

        content.addView(Switch(this).apply {
            text = "レビューに11miniを使う（1秒）"
            isEnabled = LabEngines.miniAvailable(Build.VERSION.SDK_INT)
            isChecked = LabEngines.miniRequested(this@MainActivity) && isEnabled
            setOnCheckedChangeListener { _, enabled ->
                LabEngines.setMini(this@MainActivity, enabled)
            }
        })
        content.addView(text(if (LabEngines.miniAvailable(Build.VERSION.SDK_INT))
            "通常は従来エンジン。クイックでは11miniを使いません。定跡は共通で、11miniが起動しない場合は従来エンジンに戻ります。"
            else "11miniはAndroid 14以上に対応します。", 13f))

        fun engineChoice(label: String, key: String, choices: List<Int>, initial: Int, unit: String) {
            val valueText = text(label + ": " + initial + unit, 14f)
            content.addView(valueText)
            val slider = SeekBar(this).apply {
                max = choices.lastIndex
                progress = choices.indexOf(initial).coerceAtLeast(0)
            }
            slider.setOnSeekBarChangeListener(changeListener { index ->
                val selected = choices[index.coerceIn(0, choices.lastIndex)]
                prefs.edit().putInt(key, selected).apply()
                OverlayService.invalidateLab()
                valueText.text = label + ": " + selected + unit
            })
            content.addView(slider)
        }
        engineChoice("従来エンジンの通常探索時間", "think_ms", (400..3000 step 200).toList(),
            LabEngines.materialBudget(prefs.getInt("think_ms", 1200)), "ms")
        engineChoice("探索スレッド数", "engine_threads", UsiEngineOptions.threadChoices,
            OverlaySettings.threads(this), "")
        engineChoice("探索Hash", "engine_hash_mb", UsiEngineOptions.hashChoices,
            OverlaySettings.hashMb(this), " MB")
        content.addView(text("高い設定は発熱・電池消費・メモリ使用量が増えます。変更は次回の探索から反映します。", 13f))

        content.addView(text("候補数（A・定跡は1〜3、B探索は最大3手）"))
        val countText = text("候補: " + OverlaySettings.count(this), 14f)
        content.addView(countText)
        val countSlider = SeekBar(this).apply {
            max = 2
            progress = OverlaySettings.count(this@MainActivity) - 1
        }
        countSlider.setOnSeekBarChangeListener(changeListener { value ->
            prefs.edit().putInt("count", value + 1).apply()
            OverlayService.invalidateLab()
            countText.text = "候補: " + (value + 1)
        })
        content.addView(countSlider)

        content.addView(text("オーバーレイ文字サイズ"))
        val fontText = text("文字サイズ: " + OverlaySettings.fontSp(this) + "sp", 14f)
        content.addView(fontText)
        val fontSlider = SeekBar(this).apply {
            max = 14
            progress = OverlaySettings.fontSp(this@MainActivity) - 10
        }
        fontSlider.setOnSeekBarChangeListener(changeListener { value ->
            val sp = value + 10
            prefs.edit().putInt("font_sp", sp).apply()
            fontText.text = "文字サイズ: " + sp + "sp"
            refreshOverlay()
        })
        content.addView(fontSlider)

        switch("移動矢印を表示", "arrows", true)
        switch("候補一覧を表示", "panel", true)


        val manualBody = expandable("SFEN手動解析")
        destination = manualBody
        button("認識した最新SFENを入力欄に取り込む") {
            val value = prefs.getString("last_auto_sfen", null)
            if (value != null) sfenInput.setText(value)
            status.text = prefs.getString("last_auto_status", "認識結果がありません")
        }
        manualBody.addView(text("解析する局面（SFEN）", 15f))
        sfenInput = EditText(this).apply {
            setText(OverlaySettings.sfen(this@MainActivity))
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 3
            maxLines = 5
            setHorizontallyScrolling(false)
            setBackgroundColor(0xFFF0F2F5.toInt())
            setPadding(dp(12), dp(10), dp(12), dp(10))
            gravity = Gravity.TOP or Gravity.START
            textSize = 13f
        }
        manualBody.addView(sfenInput, LinearLayout.LayoutParams(-1, -2))
        button("初期局面を入力") { sfenInput.setText(Sfen.INITIAL) }

        sfenInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (OverlayService.labGenerations.invalidate(manualGeneration)) OverlayService.invalidateLab()
            }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        button("候補を計算・表示") { calculateAndShow() }

        val advanced = expandable("詳細設定・動作確認")
        destination = advanced
        val cropLabel = text("枠線の除外: 外周8%（盤面の線を含めない）", 14f)
        advanced.addView(cropLabel)
        val cropSlider = SeekBar(this).apply {
            max = 6
            progress = prefs.getInt("crop_margin_pct", 8).coerceIn(6, 12) - 6
        }
        cropLabel.text = "枠線の除外: 外周" + (cropSlider.progress + 6) + "%"
        cropSlider.setOnSeekBarChangeListener(changeListener { step ->
            val pct = step + 6
            prefs.edit().putInt("crop_margin_pct", pct).apply()
            cropLabel.text = "枠線の除外: 外周" + pct + "%"
        })
        advanced.addView(cropSlider)

        button("他のアプリの上に表示を許可") { requestOverlayPermission() }
        button("枠だけ表示（解析なし）") {
            OverlayService.stopAll(this)
            if (startOverlay(OverlayService.ACTION_TEST)) {
                status.text = "枠の表示テストを開始しました。画面上の「終了」で停止できます。"
                moveTaskToBack(true)
            }
        }
        button("枠の表示状態を確認") {
            status.text = prefs.getString("last_overlay_status", "まだ枠表示サービスの記録がありません")
                ?: "表示状態を取得できません"
        }
        destination = content
        content.addView(text("設定の引き継ぎ", 18f))
        content.addView(text("盤面・持ち駒の枠や保存済みの枠セット、解析と表示の設定をまとめて移せます。同じ将棋レビューアプリで貼り付けてください。", 13f))
        button("設定をコピー") {
            val clipboard = getSystemService(ClipboardManager::class.java)
            clipboard.setPrimaryClip(ClipData.newPlainText("将棋レビューの設定", SettingsTransfer.encode(prefs.all)))
            if (Build.VERSION.SDK_INT < 33)
                Toast.makeText(this, "設定をコピーしました", Toast.LENGTH_SHORT).show()
        }
        button("設定を貼り付け") {
            val clipboard = getSystemService(ClipboardManager::class.java)
            val clip = clipboard.primaryClip
            val raw = if (clip != null && clip.itemCount == 1) clip.getItemAt(0).text?.toString() else null
            val restored = raw?.let { runCatching { SettingsTransfer.decode(it) }.getOrNull() }
            if (restored == null) {
                AlertDialog.Builder(this).setTitle("設定を貼り付け")
                    .setMessage("将棋レビューの設定が見つからないか、内容が正しくありません。今の設定は変更していません。")
                    .setPositiveButton("閉じる", null).show()
            } else {
                AlertDialog.Builder(this).setTitle("設定を復元しますか？")
                    .setMessage("今の設定と座標を置き換え、実行中の解析を停止します。今の設定を残したい場合は先にコピーしてください。")
                    .setPositiveButton("復元") { _, _ ->
                        OverlayService.stopAll(this)
                        SettingsTransfer.restore(prefs, restored)
                        Toast.makeText(this, "設定を復元しました", Toast.LENGTH_SHORT).show()
                        recreate()
                    }
                    .setNegativeButton("キャンセル", null).show()
            }
        }
        groupCards(content)
        scroll.isFillViewport = true
        scroll.fitsSystemWindows = true
        setContentView(scroll)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
    }

    private fun surface(fill: Int, radius: Int) = android.graphics.drawable.GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
    }

    private fun styleButton(button: Button, primary: Boolean) = with(button) {
        isAllCaps = false
        minHeight = dp(48)
        stateListAnimator = null
        backgroundTintList = null
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setTextColor(if (primary) Color.WHITE else 0xFF40346B.toInt())
        background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x3340346B),
            surface(if (primary) 0xFF40346B.toInt() else 0xFFECE8F5.toInt(), 12), null)
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun groupCards(content: LinearLayout) {
        val views = mutableListOf<View>()
        while (content.childCount > 0) {
            val child = content.getChildAt(0)
            content.removeViewAt(0)
            views.add(child)
        }
        var card: LinearLayout? = null
        for (child in views) {
            if (card == null || (child is TextView && child.isAccessibilityHeading)) {
                card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = surface(Color.WHITE, 18)
                    setPadding(dp(16), dp(16), dp(16), dp(16))
                }
                content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
            }
            card!!.addView(child, LinearLayout.LayoutParams(-1, -2))
            if (child is Switch) child.minHeight = dp(48)
        }
    }

    private fun requestOverlayPermission() {
        startActivityForResult(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:" + packageName)), 62)
    }

    private var waitingForOverlayPermission = false

    private fun requestReview() {
        if (!Settings.canDrawOverlays(this)) {
            waitingForOverlayPermission = true
            requestOverlayPermission()
            return
        }
        // One explicit start creates a fresh capture/overlay session.
        OverlayService.stopAll(this)
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(ReviewProjection.consentIntent(manager), 61)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 62) {
            val resume = waitingForOverlayPermission
            waitingForOverlayPermission = false
            if (resume && Settings.canDrawOverlays(this)) requestReview()
            else if (!Settings.canDrawOverlays(this)) status.text = "オーバーレイ権限が必要です"
            return
        }
        if (requestCode != 61) return
        if (resultCode != RESULT_OK || data == null) {
            status.text = "画面取得の許可がキャンセルされました"
            return
        }
        val intent = Intent(this, ReviewCaptureService::class.java).apply {
            action = ReviewCaptureService.ACTION_START
            putExtra(ReviewCaptureService.EXTRA_CODE, resultCode)
            putExtra(ReviewCaptureService.EXTRA_DATA, data)
        }
        try {
            if (!startOverlay(OverlayService.ACTION_START_REVIEW)) return
            startForegroundService(intent)
            status.text = "認識を開始しました。画面上の「終了」で停止できます"
            moveTaskToBack(true)
        } catch (e: Exception) {
            status.text = "画面認識を開始できません: " + e.message
        }
    }

    private fun changeListener(change: (Int) -> Unit): SeekBar.OnSeekBarChangeListener =
        object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) change(progress)
            }
            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        }

    private fun startOverlay(action: String, extras: (Intent.() -> Unit)? = null): Boolean {
        if (!Settings.canDrawOverlays(this)) {
            val message = "先に「他のアプリの上に表示」を許可してください"
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            if (::status.isInitialized) status.text = message
            return false
        }
        val intent = Intent(this, OverlayService::class.java).apply {
            this.action = action
            extras?.invoke(this)
        }
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent)
            else startService(intent)
            return true
        } catch (exception: Exception) {
            val message = "オーバーレイ開始に失敗: " +
                exception.javaClass.simpleName + " " + exception.message
            OverlaySettings.preferences(this).edit()
                .putString("last_overlay_status", message).apply()
            if (::status.isInitialized) status.text = message
            return false
        }
    }

    private fun refreshOverlay() {
        if (Settings.canDrawOverlays(this)) OverlayService.deliver(
            Intent(this, OverlayService::class.java).apply { action = OverlayService.ACTION_REFRESH }
        )
    }

    private fun calculateAndShow() {
        val text = sfenInput.text.toString().trim()
        val position = try {
            Sfen.parse(text)
        } catch (error: Exception) {
            status.text = "SFENを確認してください: " + error.message
            return
        }
        if (OverlayService.isCalibrating()) return
        val legal = ShogiRules.legalMoves(position)
        if (legal.isEmpty()) {
            status.text = "合法手がありません。王手・終局を確認してください。"
            return
        }
        val acceptedAt = android.os.SystemClock.elapsedRealtime()
        val prefs = OverlaySettings.preferences(this)
        prefs.edit().putString("sfen", text).apply()
        if (!startOverlay(OverlayService.ACTION_START_REVIEW) {
                putExtra("lab_manual_sfen", true)
            }) return
        val session = OverlayService.sessionEpoch()
        val generation = OverlayService.labGenerations.next()
        manualGeneration = generation
        val count = OverlaySettings.count(this)
        val accepted = LabRun(generation, LabSource.MANUAL, acceptedAt, LabEngines.thinkMillis(this),
            minOf(count, legal.size))
        fun current() = session == OverlayService.sessionEpoch() &&
            OverlayService.labGenerations.isCurrent(generation) && !OverlayService.isCalibrating()
        status.text = "やねうら王で探索中..."
        val millis = accepted.budgetMs
        fun show(candidates: List<Candidate>, stage: LabStage, heading: String) {
            if (!current()) return
            OverlayService.deliverLab(Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_UPDATE
                putStringArrayListExtra("moves", ArrayList(candidates.map { it.move.usi() }))
                putStringArrayListExtra("labels", ArrayList(candidates.map { it.label }))
                putExtra("scores", candidates.map { it.score }.toIntArray())
            }, session, LabPresentation(accepted, stage)) { current() }
            status.text = heading + "\n" + candidates.mapIndexed { i, candidate ->
                (i + 1).toString() + ". " + candidate.label +
                    "  " + formatEngineScore(candidate.score)
            }.joinToString("\n")
        }
        Thread {
            try {
                var finalStage = LabStage.FINAL
                val candidates = UsiEngine(this).analyze(text, position, count, millis,
                    onProgress = { v -> runOnUiThread { show(v, LabStage.PREVIEW, "暫定（探索中）") } },
                    legalMoves = legal, isCurrent = { current() }, onFinalKind = { finalStage = it },
                    runId = accepted.generation,
                    onFallback = {
                        runOnUiThread {
                            if (current()) {
                                OverlayService.deliver(Intent(this, OverlayService::class.java).apply {
                                    action = OverlayService.ACTION_CLEAR
                                }, session) { current() }
                                status.text = "11miniを使えなかったため従来エンジンで探索中..."
                            }
                        }
                    })
                val metrics = LabEngines.lastRun
                runOnUiThread { show(candidates, finalStage, metrics) }
            } catch (error: Exception) {
                runOnUiThread {
                    if (current()) {
                        OverlayService.deliver(Intent(this, OverlayService::class.java).apply {
                            action = OverlayService.ACTION_CLEAR
                        }, session) { current() }
                        status.text = "解析失敗: " + error.message
                    }
                }
            }
        }.start()
    }

    override fun onDestroy() {
        OverlayService.labGenerations.invalidate(manualGeneration)
        super.onDestroy()
    }
}
