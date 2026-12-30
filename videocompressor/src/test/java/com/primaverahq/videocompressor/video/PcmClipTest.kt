package com.primaverahq.videocompressor.video

import com.primaverahq.videocompressor.utils.ClipTimeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer

class PcmClipTest {
    @Test
    fun `only in-range stereo frames survive both partial AAC packets`() {
        for (rate in listOf(44_100, 48_000)) {
            for (start in listOf(600L, 603L)) {
                val clip = PcmClip(ClipTimeline(start * 1000, 2_360_000), rate, 4)
                val buffer = ByteBuffer.allocate(8 + 1024 * 4)
                var expected = (start.toInt() * rate + 999) / 1000
                // Each stereo pair carries its source frame number. Include nonzero
                // buffer offsets and a rounded-down PTS for every access unit.
                for (base in 24 * 1024 until 120 * 1024 step 1024) {
                    buffer.clear()
                    buffer.position(8)
                    repeat(1024) { buffer.putInt(base + it) }
                    buffer.position(8)
                    clip.select(buffer, base * 1_000_000L / rate)
                    while (buffer.hasRemaining()) assertEquals(expected++, buffer.int)
                }
                assertEquals(2360 * rate / 1000, expected)
            }
        }
    }

    @Test
    fun `both cuts in one packet retain just the millisecond selected`() {
        val clip = PcmClip(ClipTimeline(600_000, 601_000), 48_000, 2)
        val pcm = ByteBuffer.allocate(2048)
        clip.select(pcm, 597_333)
        assertEquals(128 * 2, pcm.position())
        assertEquals(48 * 2, pcm.remaining())
    }

    @Test
    fun `delayed audio keeps its offset and discontinuities fail closed`() {
        val clip = PcmClip(ClipTimeline(0, 1_000_000), 48_000, 2)
        clip.select(ByteBuffer.allocate(2048), 125_000)
        assertEquals(125_000L, clip.offsetUs)
        assertThrows(IllegalStateException::class.java) {
            clip.select(ByteBuffer.allocate(2048), 200_000)
        }
    }
}
