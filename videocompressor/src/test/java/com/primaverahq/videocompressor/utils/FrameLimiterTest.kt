package com.primaverahq.videocompressor.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameLimiterTest {

    private fun kept(timestamps: LongArray, maxFrameRate: Int = 30): List<Long> {
        val limiter = FrameLimiter(timestamps, maxFrameRate)
        return timestamps.sorted().filter(limiter::shouldKeep)
    }

    @Test
    fun `keeps every frame of a source within the limit`() {
        val source = LongArray(30) { it * 33_333L }
        assertEquals(source.toList(), kept(source))
    }

    @Test
    fun `keeps every third frame of a 90 fps source`() {
        val source = LongArray(10) { it * 11_111L }
        assertEquals(listOf(0L, 33_333L, 66_666L, 99_999L), kept(source))
    }

    @Test
    fun `maintains the requested rate when source and output rates are not multiples`() {
        for ((sourceRate, limit) in listOf(32 to 30, 100 to 30, 60 to 50, 60 to 24)) {
            // Include the endpoint so the final frame falls on an output interval.
            val source = LongArray(sourceRate * 10 + 1) { it * 1_000_000L / sourceRate }
            val result = kept(source, limit)
            assertEquals("$sourceRate fps to $limit fps", limit * 10 + 1, result.size)
        }
    }

    @Test
    fun `resumes at the limit without catching up after a pause`() {
        val source = longArrayOf(0, 2_000_000, 2_011_111, 2_022_222, 2_033_333)
        assertEquals(listOf(0L, 2_000_000L, 2_033_333L), kept(source))
    }

    @Test
    fun `keeps the frame motion comes to rest on`() {
        val source = longArrayOf(0, 11_111, 22_222, 2_000_000)
        assertEquals(listOf(0L, 22_222L, 2_000_000L), kept(source))
    }

    @Test
    fun `keeps the last frame`() {
        assertEquals(listOf(0L, 11_111L), kept(longArrayOf(0, 11_111)))
    }

    @Test
    fun `accepts timestamps in decode order`() {
        val limiter = FrameLimiter(longArrayOf(0, 22_222, 11_111, 2_000_000), 30)
        val result = longArrayOf(0, 11_111, 22_222, 2_000_000).filter(limiter::shouldKeep)
        assertEquals(listOf(0L, 22_222L, 2_000_000L), result)
    }
}
