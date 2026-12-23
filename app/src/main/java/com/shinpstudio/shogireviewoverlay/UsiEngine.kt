package com.shinpstudio.shogireviewoverlay

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Isolated CPU A/B USI runner, retaining the production opening book. */
class UsiEngine(private val context: Context, private val keepAlive: Boolean = false) : AutoCloseable {
    companion object {
        private val stopTimer = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "shogi-lab-stop").apply { isDaemon = true }
        }

        fun executablePath(context: Context) =
            context.applicationInfo.nativeLibraryDir + "/libshogi_engine.so"
        fun isInstalled(context: Context): Boolean =
            java.io.File(executablePath(context)).canExecute()
    }

    private class Session(val process: Process, val reader: BufferedReader,
                          val writer: BufferedWriter, val executor: java.util.concurrent.ExecutorService,
                          val options: List<String>, val engine: LabEngine) {
        fun send(command: String) = synchronized(writer) {
            writer.write(command)
            writer.newLine()
            writer.flush()
        }

        private fun awaitLine(expected: String, timeoutMs: Long) {
            val task = executor.submit {
                while (true) {
                    val line = reader.readLine() ?: error("エンジンが終了しました: $expected")
                    if (line.trim() == expected) return@submit
                }
            }
            task.get(timeoutMs, TimeUnit.MILLISECONDS)
        }

        fun initialize() {
            send("usi")
            awaitLine("usiok", 4500)
            options.forEach { send(it) }
            send("setoption name USI_OwnBook value false")
            send("setoption name BookFile value no_book")
            send("isready")
            awaitLine("readyok", 7000)
            send("usinewgame")
        }
    }

    private var session: Session? = null
    private val book = if (keepAlive) ReviewOpeningBook.Reader(context) else null

    @Synchronized override fun close() {
        try { closeProcess() } finally { book?.close() }
    }

    private fun closeProcess() {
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

    internal fun analyze(sfen: String, position: ShogiPosition, count: Int, millis: Int,
                onProgress: ((List<Candidate>) -> Unit)? = null,
                legalMoves: List<ShogiMove> = ShogiRules.legalMoves(position),
                isCurrent: () -> Boolean = { true },
                onFinalKind: (LabStage) -> Unit = {},
                onFallback: () -> Unit = {}, runId: Long? = null,
                forecast: ReviewForecast.Profile? = null): List<Candidate> {
        if (!isCurrent()) throw CancellationException()
        val entered = SystemClock.elapsedRealtime()
        val selected = forecast?.engine ?: LabEngines.selected(context)
        val bookCandidates = book?.lookup(position, count, legalMoves)
            ?: ReviewOpeningBook.lookup(context, position, count, legalMoves)
        val bookMs = SystemClock.elapsedRealtime() - entered
        if (!isCurrent()) throw CancellationException()
        if (bookCandidates.isNotEmpty()) {
            onFinalKind(LabStage.BOOK)
            if (forecast == null)
                LabEngines.note("book-hit", selected, bookMs, 0, 0, null, bookCandidates.size, runId = runId)
            return bookCandidates
        }
        try {
            return search(selected, sfen, position, count, millis, onProgress, legalMoves, bookMs,
                isCurrent, onFinalKind, runId, forecast = forecast)
        } catch (error: Exception) {
            if (forecast != null || selected != LabEngine.MINI || legalMoves.isEmpty() ||
                    error is InterruptedException || error is CancellationException ||
                    !isCurrent() || Thread.currentThread().isInterrupted) throw error
            close()
            Log.w("ShogiLabAB", "11mini failed; using stock engine (${error.javaClass.simpleName})")
            onFallback()
            return search(LabEngine.MATERIAL, sfen, position, count, millis, null, legalMoves, bookMs,
                isCurrent, onFinalKind, runId, true)
        }
    }

    // Only a handshake. A separate, bounded forecast session never uses this worker.
    @Synchronized
    internal fun warmUp(current: () -> Boolean) {
        if (!keepAlive || session != null || !current()) return
        // Only the armed one-move path schedules this handshake.
        val commands = UsiSearchCommands(1, LabEngines.thinkMillis(context),
            OverlaySettings.threads(context), OverlaySettings.hashMb(context))
        readySession(LabEngines.selected(context), commands, commands.candidateCount)
    }

    // Called under the engine lock. Always re-check options, even for a prepared process.
    private fun readySession(engine: LabEngine, commands: UsiSearchCommands, wanted: Int): Session {
        check(engine != LabEngine.MINI || android.os.Build.VERSION.SDK_INT >= 34) {
            "11miniはAndroid 14以上に対応"
        }
        val executable = LabEngines.path(context, engine)
        check(executable.canExecute()) { "選択した将棋解析エンジンがAPKにありません" }
        val options = listOf("setoption name MultiPV value $wanted",
            commands.threadsOption, commands.hashOption) + LabEngines.extraOptions(context, engine)
        if (session?.let { !it.process.isAlive || it.options != options || it.engine != engine } == true) closeProcess()
        session?.let { return it }
        val active = run {
            val process = ProcessBuilder(executable.absolutePath)
                .directory(LabEngines.workingDirectory(context, engine)).redirectErrorStream(true).start()
            Session(process, BufferedReader(InputStreamReader(process.inputStream)),
                BufferedWriter(OutputStreamWriter(process.outputStream)),
                Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "shogi-usi-reader").apply { isDaemon = true }
                }, options, engine).also { session = it }
        }
        try {
            active.initialize()
            return active
        } catch (error: Exception) {
            closeProcess()
            throw error
        }
    }

    // Book lookup is independent of the process and must not wait for a cold start.
    @Synchronized
    private fun search(engine: LabEngine, sfen: String, position: ShogiPosition, count: Int, millis: Int,
                       onProgress: ((List<Candidate>) -> Unit)?, legalMoves: List<ShogiMove>,
                       bookMs: Long, isCurrent: () -> Boolean, onFinalKind: (LabStage) -> Unit, runId: Long?,
                       fallback: Boolean = false, forecast: ReviewForecast.Profile? = null): List<Candidate> {
        require(legalMoves.isNotEmpty()) { "合法手なし（詰み等）" }
        val started = SystemClock.elapsedRealtime()
        if (!isCurrent()) throw CancellationException()
        val commands = UsiSearchCommands(count, millis,
            forecast?.threads ?: OverlaySettings.threads(context),
            forecast?.hashMb ?: OverlaySettings.hashMb(context))
        val wanted = minOf(commands.candidateCount, legalMoves.size)
        val previous = session
        val active = readySession(engine, commands, wanted)
        val fresh = active !== previous
        val reader = active.reader
        val writer = active.writer
        val executor = active.executor
        try {
            if (!isCurrent()) throw CancellationException()
            val bootMs = if (fresh) SystemClock.elapsedRealtime() - started else 0L
            active.send("position sfen $sfen")
            val searchStart = SystemClock.elapsedRealtime()
            data class SearchResult(val depth: Int?, val pv: List<UsiPrincipalVariation>,
                                    val best: String?, val firstPreviewMs: Long?)
            val output = executor.submit<SearchResult> {
                val sameDepth = LabMultiPv<UsiPrincipalVariation>(wanted) { it.moves.first() }
                val first = FirstLabTriple<Candidate>(wanted)
                var firstPreviewMs: Long? = null
                var bestmove: String? = null
                val legalUsi = legalMoves.map { it.usi() }.toHashSet()
                while (true) {
                    val text = reader.readLine()?.trim() ?: break
                    if (!isCurrent()) throw CancellationException()
                    if (text.startsWith("info string CRITICAL ERROR:")) error(text)
                    if (text.startsWith("bestmove ")) {
                        bestmove = text.split(Regex("\\s+")).getOrNull(1)
                        break
                    }
                    val pv = UsiInfoParser.parse(text) ?: continue
                    val beforePv = text.substringBefore(" pv ")
                    if (pv.rank !in 1..wanted || pv.moves.firstOrNull() !in legalUsi ||
                        UsiInfoParser.score(pv) == null ||
                        " lowerbound" in beforePv || " upperbound" in beforePv) {
                        sameDepth.moveRejected(pv.depth, pv.rank)
                        continue
                    }
                    sameDepth.record(pv.depth, pv.rank, pv)
                    val iteration = sameDepth.complete() ?: continue
                    val now = SystemClock.elapsedRealtime()
                    if (iteration.first >= 2) {
                        if (firstPreviewMs == null) firstPreviewMs = now - searchStart
                        if (onProgress != null) {
                            val candidates = UsiInfoParser.candidates(position, iteration.second, null, wanted, legalMoves)
                            first.take(iteration.first, candidates)?.let { onProgress(it) }
                        }
                    }
                }
                val best = sameDepth.bestAvailable()
                SearchResult(best?.first, best?.second.orEmpty(), bestmove, firstPreviewMs)
            }
            // Both engines receive the exact same externally enforced search window.
            val finished = AtomicBoolean(false)
            active.send("go infinite")
            val stop = stopTimer.schedule({
                synchronized(writer) {
                    if (!finished.get()) {
                        try { active.send("stop") } catch (_: Exception) { active.process.destroy() }
                    }
                }
            }, commands.thinkMillis.toLong(), TimeUnit.MILLISECONDS)
            val result = try {
                output.get(commands.thinkMillis + 5000L, TimeUnit.MILLISECONDS)
            } finally {
                synchronized(writer) { finished.set(true) }
                stop.cancel(false)
            }
            val (_, multiPv, bestmove, _) = result
            check(bestmove != null) { "エンジンの探索が完了しませんでした" }
            val legal = legalMoves
            val parsed = UsiInfoParser.candidates(position, multiPv, bestmove, commands.candidateCount, legal)
            if (!isCurrent()) throw CancellationException()
            check(parsed.isNotEmpty()) {
                when {
                    legal.isEmpty() -> "合法手なし（詰み等）"
                    bestmove == "resign" || bestmove == "win" -> "エンジン終局応答: $bestmove"
                    bestmove == null -> "エンジン最善手なし（PV ${multiPv.size}件）"
                    else -> "エンジン応答 $bestmove を合法手として確認できません（PV ${multiPv.size}件）"
                }
            }
            // Only store a completed legal result. A provisional PV can disagree
            // with bestmove on a stop boundary. Do not speculate from it.
            if (forecast != null) {
                if (parsed.first().move.usi() != bestmove) return emptyList()
                // A missing MultiPV rank must not promote a lower-ranked line.
                if (multiPv.isNotEmpty() && multiPv.withIndex().any { (i, pv) -> pv.rank != i + 1 })
                    return emptyList()
            }
            if (forecast == null) LabEngines.note(
                if (fallback) "book-miss-fallback" else "book-miss", engine, bookMs, bootMs,
                SystemClock.elapsedRealtime() - searchStart, result.depth, parsed.size,
                result.firstPreviewMs, runId)
            onFinalKind(if (fallback) LabStage.FALLBACK else LabStage.FINAL)
            return parsed
        } catch (error: Exception) {
            close()
            throw error
        } finally {
            if (!keepAlive) close()
        }
    }
}

/** A single short-lived session for one branch set. Never takes the
 * foreground process lock or writes its progress, fallback or timing state. */
internal class ForecastSearch(context: Context, private val profile: ReviewForecast.Profile) :
    ReviewForecast.Search {
    private val engine = UsiEngine(context, keepAlive = true)

    override fun candidates(position: ShogiPosition, count: Int, legal: List<ShogiMove>,
                            current: () -> Boolean): List<Candidate> {
        val canonical = position.copy(ply = 1)
        return engine.analyze(ReviewStateTracker.format(canonical), canonical, count, profile.millis,
            legalMoves = legal, isCurrent = current, forecast = profile)
    }

    override fun close() = engine.close()
}
