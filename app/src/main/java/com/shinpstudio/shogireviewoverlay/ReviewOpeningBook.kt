package com.shinpstudio.shogireviewoverlay

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/** Read-only, indexed opening-book lookup for review positions. No network or engine startup. */
internal object ReviewOpeningBook {
    const val FILE_NAME = "review-book-v2.sqlite"
    internal fun decodeMove(code: Int): String? {
        val origin = code ushr 8
        val target = (code ushr 1) and 127
        val promotes = code and 1 != 0
        if (origin >= 88 || target >= 81 || (origin >= 81 && promotes)) return null
        fun square(n: Int): String = "${n / 9 + 1}${'a' + n % 9}"
        val from = if (origin < 81) square(origin) else "${"PLNSGBR"[origin - 81]}*"
        return from + square(target) + if (promotes) "+" else ""
    }

    private var checkedAsset = false

    // Stage only the same bundled file that lookup requires. No position,
    // database connection or candidate is created by preparation.
    fun prepare(context: Context) { databaseFile(context) }

    @Synchronized
    private fun databaseFile(context: Context): File? {
        val file = File(context.filesDir, FILE_NAME)
        if (file.isFile) return file
        if (checkedAsset) return null
        checkedAsset = true
        val tmp = File(context.filesDir, "$FILE_NAME.tmp")
        try {
            context.assets.open(FILE_NAME).use { input ->
                tmp.outputStream().use { output -> input.copyTo(output, 256 * 1024) }
            }
            check(tmp.renameTo(file)) { "Cannot install opening book" }
            return file
        } catch (e: java.io.FileNotFoundException) {
            return null
        } catch (e: Exception) {
            Log.w("ShogiBook", "Book installation failed; using search", e)
            return null
        } finally {
            tmp.delete()
        }
    }

    // Move number is deliberately excluded; hand ownership and side to move are retained.
    fun key(sfen: String): String = sfen.trim().split(Regex("\\s+")).take(3).joinToString(" ")

    private fun swapCase(ch: Char): Char =
        if (ch.isUpperCase()) ch.lowercaseChar() else ch.uppercaseChar()

    // The bundled 2,252,115 positions all use Black to move. Prefer that
    // orientation first. Keep the opposite lookup for other compatible books.
    fun lookupOrder(turn: Side): List<Boolean> =
        if (turn == Side.WHITE) listOf(true, false) else listOf(false, true)

    // The published petabook uses flipped positions to reduce its size.
    fun flippedKey(sfen: String): String {
        val parts = key(sfen).split(" ")
        val board = parts[0].split("/").asReversed().joinToString("/") { row ->
            Regex("\\+?[A-Za-z]|[1-9]").findAll(row).map { it.value }.toList()
                .asReversed().joinToString("") { token -> token.map { swapCase(it) }.joinToString("") }
        }
        val handCounts = Regex("([0-9]*)([A-Za-z])").findAll(parts[2]).associate {
            swapCase(it.groupValues[2][0]) to it.groupValues[1]
        }
        val hands = "RBGSNLPrbgsnlp".mapNotNull { ch ->
            handCounts[ch]?.let { it + ch }
        }.joinToString("").ifEmpty { "-" }
        return board + (if (parts[1] == "b") " w " else " b ") + hands
    }

    fun flippedMove(move: String): String {
        fun square(s: String): String = (10 - s[0].digitToInt()).toString() + ('i' - (s[1] - 'a'))
        return if (move.length == 4 && move[1] == '*') move.take(2) + square(move.substring(2))
        else if (move.length in 4..5) square(move.take(2)) + square(move.substring(2, 4)) + move.drop(4)
        else move
    }

    /** One read-only connection per review engine. Cursors and results are always per query. */
    class Reader(private val context: Context) : java.io.Closeable {
        private var connection: SQLiteDatabase? = null

        @Synchronized
        override fun close() {
            val old = connection
            connection = null
            old?.close()
        }

        @Synchronized
        fun lookup(position: ShogiPosition, count: Int, legalMoves: List<ShogiMove>): List<Candidate> {
            if (legalMoves.isEmpty()) return emptyList()
            return try {
                val db = connection ?: run {
                    val file = databaseFile(context) ?: return emptyList()
                    SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
                        .also { connection = it }
                }
                val legal = legalMoves.associateBy { it.usi() }
                val result = mutableListOf<Candidate>()
                val sfen = ReviewStateTracker.format(position)
                for (flipped in lookupOrder(position.turn)) {
                    val lookupKey = if (flipped) flippedKey(sfen) else key(sfen)
                    db.rawQuery("SELECT moves FROM book WHERE position = ?", arrayOf(lookupKey)).use { cursor ->
                        if (cursor.moveToFirst()) {
                            val bytes = ByteBuffer.wrap(cursor.getBlob(0))
                            check(bytes.remaining() % 8 == 0) { "Invalid opening book record size" }
                            while (bytes.remaining() >= 8 && result.size < count.coerceIn(1, 3)) {
                                val code = bytes.short.toInt() and 0xffff
                                val score = bytes.short.toInt()
                                bytes.int // already ordered by score, then depth at build time
                                val usi = decodeMove(code) ?: continue
                                val move = legal[if (flipped) flippedMove(usi) else usi] ?: continue
                                result += Candidate(move, score, "定跡 " + move.japanese(position))
                            }
                        }
                    }
                    if (result.isNotEmpty()) break
                }
                result
            } catch (e: Exception) {
                runCatching { close() }
                Log.w("ShogiBook", "Book lookup failed; using search", e)
                emptyList()
            }
        }
    }

    // Standalone/manual analysis has no worker lifetime.
    fun lookup(context: Context, position: ShogiPosition, count: Int,
               legalMoves: List<ShogiMove>): List<Candidate> =
        Reader(context).use { it.lookup(position, count, legalMoves) }
}
