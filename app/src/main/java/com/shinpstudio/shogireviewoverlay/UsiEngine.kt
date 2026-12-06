package com.shinpstudio.shogireviewoverlay

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Real USI MultiPV runner for the native YaneuraOu material edition. */
class UsiEngine(private val context: Context, private val keepAlive: Boolean = false) : AutoCloseable {
    companion object {
        fun executablePath(context: Context) =
            context.applicationInfo.nativeLibraryDir + "/libshogi_engine.so"
        fun isInstalled(context: Context): Boolean =
            java.io.File(executablePath(context)).canExecute()
    }

    private class Session(val process: Process, val reader: BufferedReader,
                          val writer: BufferedWriter, val executor: java.util.concurrent.ExecutorService,
                          val options: List<String>)
    private var session: Session? = null

    @Synchronized override fun close() {
        val active = session ?: return
        session = null
        try { active.writer.write("quit\n"); active.writer.flush() } catch (_: Exception) {}
        active.process.destroy()
        try {
            if (!active.process.waitFor(400, TimeUnit.MILLISECONDS)) active.process.destroyForcibly()
        } catch (_: InterruptedException) {
            active.process.destroyForcibly()
            Thread.currentThread().interrupt()
        }
        try { active.writer.close() } catch (_: Exception) {}
        active.executor.shutdownNow()
    }

    @Synchronized
    fun analyze(sfen: String, position: ShogiPosition, count: Int, millis: Int,
                onProgress: ((List<Candidate>) -> Unit)? = null,
                legalMoves: List<ShogiMove> = ShogiRules.legalMoves(position)): List<Candidate> {
        val bookCandidates = ReviewOpeningBook.lookup(context, position, count, legalMoves)
        if (bookCandidates.isNotEmpty()) {
            Log.i("ShogiBook", "Opening book hit: ${bookCandidates.size} legal candidates")
            return bookCandidates
        }
        val commands = UsiSearchCommands(count, millis,
            OverlaySettings.threads(context), OverlaySettings.hashMb(context))
        check(isInstalled(context)) { "やねうら王本体がAPKにありません（完全なGitチェックアウトから再ビルドしてください）" }
        val options = listOf(commands.multiPv, commands.threadsOption, commands.hashOption)
        if (session?.let { !it.process.isAlive || it.options != options } == true) close()
        val fresh = session == null
        val active = session ?: run {
            val process = ProcessBuilder(executablePath(context))
                .directory(context.filesDir).redirectErrorStream(true).start()
            Session(process, BufferedReader(InputStreamReader(process.inputStream)),
                BufferedWriter(OutputStreamWriter(process.outputStream)),
                Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "shogi-usi-reader").apply { isDaemon = true }
                }, options).also { session = it }
        }
        val reader = active.reader
        val writer = active.writer
        val executor = active.executor
        fun send(command: String) {
            Log.d("ShogiUsi", "> $command")
            writer.write(command)
            writer.newLine()
            writer.flush()
        }
        fun awaitLine(expected: String, timeoutMs: Long) {
            val task = executor.submit {
                while (true) {
                    val line = reader.readLine() ?: error("エンジンが終了しました: $expected")
                    Log.d("ShogiUsi", "< " + line.take(500))
                    if (line.trim() == expected) return@submit
                }
            }
            task.get(timeoutMs, TimeUnit.MILLISECONDS)
        }
        try {
            if (fresh) {
                send("usi")
                awaitLine("usiok", 4500)
                options.forEach { send(it) }
                send("setoption name USI_OwnBook value false")
                send("setoption name BookFile value no_book")
                send("isready")
                awaitLine("readyok", 7000)
                send("usinewgame")
            }
            send("position sfen $sfen")

            val output = executor.submit<Pair<List<UsiPrincipalVariation>, String?>> {
                val pvByRank = mutableMapOf<Int, UsiPrincipalVariation>()
                var lastProgressAt = 0L
                var lastProgressDepth = -1
                var bestmove: String? = null
                val deadline = SystemClock.elapsedRealtime() + commands.thinkMillis + 5500L
                while (SystemClock.elapsedRealtime() < deadline) {
                    val text = reader.readLine()?.trim() ?: break
                    Log.d("ShogiUsi", "< " + text.take(1000))
                    if (text.startsWith("info string CRITICAL ERROR:")) error(text)
                    if (text.startsWith("bestmove ")) {
                        bestmove = text.split(Regex("\\s+")).getOrNull(1)
                        break
                    }
                    val pv = UsiInfoParser.parse(text) ?: continue
                    if (pv.rank !in 1..commands.candidateCount || pv.moves.isEmpty() ||
                        UsiInfoParser.score(pv) == null) continue
                    val old = pvByRank[pv.rank]
                    if (old == null || pv.depth >= old.depth) pvByRank[pv.rank] = pv
                    // Only complete MultiPV iterations; never mix search depths.
                    val now = SystemClock.elapsedRealtime()
                    val iteration = pvByRank.values.filter { it.depth == pv.depth }
                    val wanted = minOf(commands.candidateCount, legalMoves.size)
                    if (onProgress != null && wanted > 0 && pv.depth >= 2 &&
                        pv.depth > lastProgressDepth && iteration.size == wanted &&
                        now - lastProgressAt >= 180L) {
                        val preview = UsiInfoParser.candidates(position, iteration, null, wanted, legalMoves)
                        if (preview.size == wanted) {
                            lastProgressAt = now
                            lastProgressDepth = pv.depth
                            onProgress(preview)
                        }
                    }
                }
                pvByRank.values.sortedBy { it.rank } to bestmove
            }
            send(commands.go)
            val (multiPv, bestmove) = output.get(
                commands.thinkMillis + 6500L, TimeUnit.MILLISECONDS)
            check(bestmove != null) { "エンジンの探索が完了しませんでした" }
            val legal = legalMoves
            val parsed = UsiInfoParser.candidates(position, multiPv, bestmove, commands.candidateCount, legal)
            Log.i("ShogiUsi", "legal=${legal.size} pv=${multiPv.map { it.moves.firstOrNull() }} " +
                "bestmove=$bestmove accepted=${parsed.map { it.move.usi() }}")
            check(parsed.isNotEmpty()) {
                when {
                    legal.isEmpty() -> "合法手なし（詰み等）"
                    bestmove == "resign" || bestmove == "win" -> "エンジン終局応答: $bestmove"
                    bestmove == null -> "エンジン最善手なし（PV ${multiPv.size}件）"
                    else -> "エンジン応答 $bestmove を合法手として確認できません（PV ${multiPv.size}件）"
                }
            }
            return parsed
        } catch (error: Exception) {
            close()
            throw error
        } finally {
            if (!keepAlive) close()
        }
    }
}
