package com.clearcast.lancast

import com.clearcast.lancast.dlna.DlnaPlaybackState
import com.clearcast.lancast.dlna.SeekPreview
import org.junit.Assert.*
import org.junit.Test

class SeekPreviewTest {
    @Test fun tapsArePreciseAndCannotLeaveTheClip() {
        val preview = SeekPreview(2, 75_000, 500)
        preview.move(-1, 0)
        assertEquals(0L, preview.positionMs)
        preview.move(1, 0)
        assertEquals(1000L, preview.positionMs)
        preview.drag(SeekPreview.SCALE)
        preview.move(1, 20_000)
        assertEquals(75_000L, preview.positionMs)
        assertEquals(0, SeekPreview.progress(10, 0))
    }

    @Test fun holdAcceleratesAndReversingStartsFineAgain() {
        val preview = SeekPreview(8, 7_200_000, 0)
        val steps = listOf(0L, 800L, 1800L, 3200L).map {
            val before = preview.positionMs
            preview.move(1, it)
            preview.positionMs - before
        }
        assertEquals(listOf(1000L, 5000L, 30000L, 72000L), steps)
        preview.move(-1, 0)
        assertEquals(107_000L, preview.positionMs)
    }

    @Test fun touchAndRemoteUseSameTimeline() {
        val preview = SeekPreview(1, 2_580_000L, 0)
        preview.drag(SeekPreview.SCALE / 2)
        assertEquals(1_290_000L, preview.positionMs)
        assertEquals(50_000, SeekPreview.progress(preview.positionMs, preview.durationMs))
        preview.drag(-12)
        assertEquals(0L, preview.positionMs)
    }

    @Test fun ticksDoNotOverrideSelectionAndNewMediaInvalidatesIt() {
        val preview = SeekPreview(3, 90_000L, 12_000L)
        val state = DlnaPlaybackState(active = true, canSeek = true, item = 3, durationMs = 90_000)
        assertTrue(preview.validFor(state.copy(positionMs = 49_000)))
        assertEquals(12_000L, preview.positionMs)
        assertFalse(preview.validFor(state.copy(item = 4)))
        assertFalse(preview.validFor(state.copy(active = false)))
        assertFalse(preview.validFor(state.copy(canSeek = false)))
        assertFalse(preview.validFor(state.copy(durationMs = 0)))
        assertFalse(preview.validFor(state.copy(errorMessage = "error")))
    }
}
