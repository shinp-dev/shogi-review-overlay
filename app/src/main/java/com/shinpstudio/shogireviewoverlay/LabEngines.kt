package com.shinpstudio.shogireviewoverlay

import android.content.Context
import java.io.File
import java.security.MessageDigest

internal enum class LabEngine(val library: String, val metricName: String) {
    MATERIAL("libshogi_engine.so", "A-material"), MINI("libshogi_11mini.so", "B-11mini")
}

internal object LabEngines {
    @Volatile var lastRun = ""
        private set

    fun note(kind: String, engine: LabEngine, book: Long, boot: Long, search: Long,
             depth: Int?, count: Int, firstFull: Long? = null, runId: Long? = null) {
        val label = if (kind == "book-hit") "定跡ヒット（エンジン未使用）" else
            if (kind.endsWith("fallback")) "11miniを使えなかったため従来エンジン" else
            if (engine == LabEngine.MINI) "11mini SFNN" else "従来エンジン"
        lastRun = "$label ｜定跡 ${book}ms・起動 ${boot}ms・探索 ${search}ms" +
            (depth?.let { "・深さ $it" } ?: "") + "・候補 $count"
        android.util.Log.i("ShogiLabAB", "mode=$kind engine=${engine.metricName} run_id=$runId book_ms=$book " +
            "boot_ms=$boot search_ms=$search depth=$depth count=$count first_full_ms=$firstFull")
    }

    private const val QUICK_PREFERENCE = "lab_quick_300"
    fun quick(context: Context): Boolean =
        OverlaySettings.preferences(context).getBoolean(QUICK_PREFERENCE, false)
    fun setQuick(context: Context, enabled: Boolean) {
        OverlaySettings.preferences(context).edit().putBoolean(QUICK_PREFERENCE, enabled).apply()
        OverlayService.invalidateLab()
    }
    private const val MINI_PREFERENCE = "review_11mini_enabled"
    private const val ASSETS = "shogi_lab_11mini"
    fun miniAvailable(api: Int) = api >= 34
    fun miniRequested(context: Context) =
        OverlaySettings.preferences(context).getBoolean(MINI_PREFERENCE, false)
    fun setMini(context: Context, enabled: Boolean) {
        OverlaySettings.preferences(context).edit().putBoolean(MINI_PREFERENCE, enabled).apply()
        OverlayService.invalidateLab()
    }
    fun engineFor(api: Int, quick: Boolean, requested: Boolean) =
        if (!quick && requested && miniAvailable(api)) LabEngine.MINI else LabEngine.MATERIAL
    fun selected(context: Context) =
        engineFor(android.os.Build.VERSION.SDK_INT, quick(context), miniRequested(context))
    fun materialBudget(value: Int) = 400 + ((value.coerceIn(400,3000)-400+100)/200)*200
    fun thinkMillis(context: Context): Int = when {
        quick(context) -> 300
        selected(context) == LabEngine.MINI -> 1000
        else -> materialBudget(OverlaySettings.preferences(context).getInt("think_ms", 1200))
    }
    fun forecastProfile(context: Context) = ReviewForecast.Profile(
        selected(context), thinkMillis(context), OverlaySettings.threads(context),
        OverlaySettings.hashMb(context), OverlaySettings.count(context),
    )

    fun path(context: Context, engine: LabEngine) =
        File(context.applicationInfo.nativeLibraryDir, engine.library)
    private val hashes = mapOf(
        "nn.bin" to "45323c65135da65d6c2c364eea93a5af6a285c27ebfb07eab4afbe737ef74508",
        "progress.bin" to "a2d18f0564639c945b5d6469e9b437cd64a526ad4fbcef02ab1d8f547d08e5f1",
        "eval_options.txt" to "7c34b2222d30e2dae828d583dce5973b4a96dc4af427ec2ff174e1df63a57ed7"
    )
    private fun sha(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val bytes = ByteArray(32768)
            while (true) {
                val read = stream.read(bytes)
                if (read < 0) break
                digest.update(bytes, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private var staged: File? = null
    @Synchronized private fun weights(context: Context): File {
        staged?.let { return it }
        val out = File(context.filesDir, "${ASSETS}_45323c65")
        check(out.mkdirs() || out.isDirectory) { "11mini評価ファイルの保存先を作成できません" }
        for ((name, hash) in hashes) {
            val target = File(out, name)
            if (target.isFile && sha(target) == hash) continue
            val temp = File.createTempFile("weight-", ".tmp", out)
            try {
                context.assets.open("$ASSETS/$name").use { input ->
                    temp.outputStream().use { output -> input.copyTo(output) }
                }
                check(sha(temp) == hash) { "11mini評価ファイルのSHA-256不一致: $name" }
                check(temp.renameTo(target)) { "11mini評価ファイルを配置できません: $name" }
            } finally {
                temp.delete()
            }
        }
        return out.also { staged = it }
    }
    fun workingDirectory(context: Context, engine: LabEngine): File {
        if (engine == LabEngine.MATERIAL) return context.filesDir
        val out = File(context.filesDir, "shogi_lab_11mini_work")
        check(out.mkdirs() || out.isDirectory) { "11mini作業ディレクトリを作成できません" }
        check(!File(out, "engine_options.txt").exists()) { "不明な11miniエンジン設定を検出" }
        return out
    }
    fun extraOptions(context: Context, engine: LabEngine): List<String> {
        val common = listOf("setoption name PvInterval value 0",
            "setoption name OutputFailLHPV value false")
        if (engine == LabEngine.MATERIAL) return common
        return common + listOf("setoption name EvalDir value ${weights(context).absolutePath}",
            "setoption name FV_SCALE value 24")
    }
}
