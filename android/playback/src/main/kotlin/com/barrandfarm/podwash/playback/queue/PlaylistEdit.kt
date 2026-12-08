package com.barrandfarm.podwash.playback.queue

/**
 * How to turn the player's playlist into `[current, planned next]`. Pure, so the rule is
 * unit-tested without a player.
 *
 * Apply in this order: remove `[tailFrom, size)` when [tailFrom] is set, then remove
 * `[0, removeBefore)`, then append [append] when set.
 */
internal data class PlaylistEdit(val removeBefore: Int, val tailFrom: Int?, val append: String?) {
    val isEmpty: Boolean get() = removeBefore == 0 && tailFrom == null && append == null

    companion object {
        val NONE = PlaylistEdit(0, null, null)

        /**
         * [mediaIds] is the player's playlist and [currentIndex] the playing item.
         * Earlier items are dropped (Previous restarts the episode instead of going back
         * to one the queue rules already left), and the tail becomes [wantedNext] alone.
         */
        fun toPlan(mediaIds: List<String>, currentIndex: Int, wantedNext: String?): PlaylistEdit {
            if (currentIndex !in mediaIds.indices) return NONE
            val tail = mediaIds.subList(currentIndex + 1, mediaIds.size)
            val (tailFrom, append) = when {
                wantedNext == null -> (if (tail.isEmpty()) null else currentIndex + 1) to null
                tail == listOf(wantedNext) -> null to null
                tail.firstOrNull() == wantedNext -> currentIndex + 2 to null
                tail.isEmpty() -> null to wantedNext
                else -> currentIndex + 1 to wantedNext
            }
            return PlaylistEdit(currentIndex, tailFrom, append)
        }
    }
}
