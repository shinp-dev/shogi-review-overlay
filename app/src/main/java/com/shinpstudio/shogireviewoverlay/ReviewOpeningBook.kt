package com.shinpstudio.shogireviewoverlay

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import java.io.File

/** Read-only, indexed opening-book lookup for review positions. No network or engine startup. */
internal object ReviewOpeningBook {
    const val FILE_NAME = "review-book-v1.sqlite"
    private var checkedAsset = false

    @Synchronized
    private fun databaseFile(context: Context): File? {
        val file = File(context.filesDir, FILE_NAME)
        if (file.isFile) return file
        if (checkedAsset) return null
        checkedAsset = true
        val tmp = File(context.filesDir, "$FILE_NAME.tmp")
        try {
            context.assets.open(FILE_NAME).use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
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

    fun lookup(context: Context, position: ShogiPosition, count: Int,
               legalMoves: List<ShogiMove>): List<Candidate> {
        if (legalMoves.isEmpty()) return emptyList()
        return try {
            val file = databaseFile(context) ?: return emptyList()
            val legal = legalMoves.associateBy { it.usi() }
            val result = mutableListOf<Candidate>()
            SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery(
                    "SELECT move, score FROM book WHERE position = ? ORDER BY score DESC, depth DESC, move ASC",
                    arrayOf(key(ReviewStateTracker.format(position)))
                ).use { cursor ->
                    while (cursor.moveToNext() && result.size < count.coerceIn(1, 3)) {
                        val move = legal[cursor.getString(0)] ?: continue
                        result += Candidate(move, cursor.getInt(1), "定跡 " + move.japanese(position))
                    }
                }
            }
            result
        } catch (e: Exception) {
            Log.w("ShogiBook", "Book lookup failed; using search", e)
            emptyList()
        }
    }
}
