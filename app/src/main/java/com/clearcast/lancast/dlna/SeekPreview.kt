package com.clearcast.lancast.dlna

import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** A local cursor for one media item. Moving it never issues a network seek. */
internal class SeekPreview(
    val item: Long,
    val durationMs: Long,
    startMs: Long
) {
    init { require(durationMs > 0) }
    var positionMs = startMs.coerceIn(0, durationMs)
        private set

    fun move(direction: Int, heldMs: Long) {
        // One second per tap. At full speed, cross even a long film in about 10 s.
        val step = when {
            heldMs < 750 -> 1_000L
            heldMs < 1_600 -> (durationMs / 600).coerceIn(1_000L, 5_000L)
            heldMs < 2_800 -> (durationMs / 240).coerceAtLeast(1_000L)
            else -> (durationMs / 100).coerceAtLeast(1_000L)
        }
        positionMs = (positionMs + direction.coerceIn(-1, 1) * step).coerceIn(0L, durationMs)
    }

    fun drag(progress: Int) {
        positionMs = (durationMs.toDouble() * progress.coerceIn(0, SCALE) / SCALE).roundToLong()
    }

    fun validFor(state: DlnaPlaybackState): Boolean =
        state.active && state.canSeek && state.item == item && state.durationMs > 0 && state.errorMessage == null

    companion object {
        const val SCALE = 100_000
        fun progress(positionMs: Long, durationMs: Long): Int =
            if (durationMs <= 0L) 0
            else (positionMs.coerceIn(0L, durationMs).toDouble() * SCALE / durationMs).roundToInt()
    }
}
