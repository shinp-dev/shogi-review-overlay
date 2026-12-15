package com.shinpstudio.shogireviewoverlay

/** Single-entry auto-review cache. A digest covers exactly the configured board and both trays. */
internal class QuestReviewReuse<Profile, Result> {
    private data class Saved<P, R>(
        val revision: Long, val profile: P, val imageKey: String?, val square: Int,
        val sfen: String, val result: R,
    )
    private var saved: Saved<Profile, Result>? = null

    fun clear() { saved = null }

    fun exact(revision: Long, profile: Profile, imageKey: String?, square: Int): Result? {
        if (imageKey == null) return null
        return saved?.takeIf {
            it.revision == revision && it.profile == profile && it.imageKey == imageKey && it.square == square
        }?.result
    }

    fun position(revision: Long, profile: Profile, sfen: String): Result? =
        saved?.takeIf { it.revision == revision && it.profile == profile && it.sfen == sfen }?.result

    fun record(revision: Long, profile: Profile, imageKey: String?, square: Int, sfen: String, result: Result) {
        saved = Saved(revision, profile, imageKey, square, sfen, result)
    }
}
