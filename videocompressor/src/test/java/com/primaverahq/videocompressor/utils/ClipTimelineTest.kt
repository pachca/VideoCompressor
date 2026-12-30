package com.primaverahq.videocompressor.utils

import com.primaverahq.videocompressor.settings.CompressionSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipTimelineTest {
    private fun builder() = CompressionSettings.Builder().setTargetSize(320, 192)

    @Test
    fun `no trim by default and either boundary can be omitted`() {
        assertNull(builder().build().trimRange)
        val tail = builder().setTrimRange(startMs = 500).build().trimRange!!
        val head = builder().setTrimRange(endMs = 500).build().trimRange!!
        assertEquals(1_500_123L, tail.resolve(2_000_123).durationUs)
        assertEquals(500_000L, head.resolve(2_000_123).durationUs)
        assertEquals(400_000L, head.resolve(400_000).durationUs)
        assertEquals(400_000L, TrimRange(0, Long.MAX_VALUE).resolve(400_000).durationUs)
    }

    @Test
    fun `invalid and incompatible ranges fail early`() {
        for ((start, end) in listOf(-1L to 1L, 0L to 0L, 2L to 1L, 5L to 5L)) {
            assertThrows(IllegalArgumentException::class.java) { builder().setTrimRange(start, end) }
        }
        assertThrows(IllegalArgumentException::class.java) { builder().setTrimRange(Long.MAX_VALUE) }
        assertThrows(IllegalArgumentException::class.java) { TrimRange(5, null).resolve(5_000) }
        assertThrows(IllegalArgumentException::class.java) {
            builder().setTrimRange(5).setFastStartOnly(true).build()
        }
    }

    @Test
    fun `clip inside a long pause keeps the visible picture for the full interval`() {
        val clip = TrimRange(4_000, 8_000).resolve(10_100_000)
        val frames = listOf(0L, 2_000_000L, 10_000_000L)
        frames.forEach(clip::observeFrame)
        assertTrue(clip.hasPrecedingFrame)
        assertEquals(listOf(0L), frames.mapNotNull(clip::videoTimeUs))
        assertEquals(4_000_000L, clip.durationUs)
    }

    @Test
    fun `negative preroll can hold the first picture at zero or precede a later cut`() {
        val frames = listOf(-500_000L, -300_000L, -100_000L, 100_000L, 300_000L, 500_000L)
        for ((startMs, heldUs) in listOf(0L to -100_000L, 350L to 300_000L)) {
            val clip = TrimRange(startMs, startMs + 50).resolve(1_000_000)
            frames.forEach(clip::observeFrame)
            assertEquals(0L, clip.videoTimeUs(heldUs))
            assertEquals(listOf(0L), frames.mapNotNull(clip::videoTimeUs))
        }
    }

    @Test
    fun `decoding order does not affect a cut between B frames`() {
        val clip = TrimRange(45, 120).resolve(1_000_000)
        val frames = listOf(0L, 133_333L, 66_667L, 33_333L, 100_000L)
        frames.forEach(clip::observeFrame)
        assertEquals(listOf(0L, 21_667L, 55_000L), frames.sorted().mapNotNull(clip::videoTimeUs))
    }

    @Test
    fun `exact start supersedes preroll and exact end is excluded`() {
        val clip = TrimRange(10, 60).resolve(1_000_000)
        val frames = (0L..70_000L step 10_000).toList()
        frames.forEach(clip::observeFrame)
        assertFalse(clip.hasPrecedingFrame)
        val times = frames.mapNotNull(clip::videoTimeUs)
        assertEquals(listOf(0L, 10_000L, 20_000L, 30_000L, 40_000L), times)
        val limiter = FrameLimiter(times.toLongArray(), 40)
        assertEquals(listOf(0L, 30_000L, 40_000L), times.filter(limiter::shouldKeep))
    }
}
