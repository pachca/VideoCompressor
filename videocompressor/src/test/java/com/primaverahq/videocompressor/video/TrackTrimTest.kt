package com.primaverahq.videocompressor.video

import android.media.MediaCodec
import android.media.MediaFormat
import com.coremedia.iso.IsoFile
import com.coremedia.iso.boxes.EditListBox
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer

class TrackTrimTest {
    @get:Rule val temp = TemporaryFolder()

    private fun videoTrack(vararg timesUs: Long) = Track(0, MediaFormat(), false, isTrimmed = true).apply {
        for (timeUs in timesUs) {
            addSample(0, MediaCodec.BufferInfo().apply { presentationTimeUs = timeUs })
        }
    }

    @Test
    fun `single retained picture fills the clip`() {
        val track = videoTrack(0)
        track.finishClip(4_000_000)
        assertEquals(listOf(360_000L), track.getSampleDurations())
        assertEquals(360_000L, track.getDuration())
    }

    @Test
    fun `initial offset and sample durations add up to the requested end`() {
        val track = videoTrack(10_000, 43_333, 76_667, 110_000)
        track.finishClip(120_000)
        assertEquals(10_000L, track.startOffsetUs)
        assertEquals(listOf(3000L, 3000L, 3000L, 900L), track.getSampleDurations())
        assertEquals(9900L, track.getDuration())
    }

    @Test
    fun `edit list uses 64 bit entries only when a segment exceeds the signed limit`() {
        fun microseconds(ticks: Long) = (ticks * 1_000_000 + 45_000) / 90_000
        val limit = Int.MAX_VALUE.toLong()
        val cases = listOf(limit to 900L, 900L to limit, limit + 1 to 900L, 900L to limit + 1)
        for ((delay, media) in cases) {
            val file = temp.newFile()
            val movie = Mp4Movie().apply { setCacheFile(file) }
            MP4Builder(microseconds(delay) + microseconds(media)).createMovie(movie).use { writer ->
                val index = writer.addTrack(MediaFormat(), false)
                val sample = MediaCodec.BufferInfo().apply {
                    presentationTimeUs = microseconds(delay)
                    size = 8
                }
                writer.writeSampleData(index, ByteBuffer.allocate(sample.size), sample, false)
                writer.finishMovie()
            }
            IsoFile(file.path).use { mp4 ->
                val edits = mp4.getBoxes(EditListBox::class.java, true).single()
                assertEquals(if (maxOf(delay, media) > limit) 1 else 0, edits.version)
                assertEquals(listOf(delay, media), edits.entries.map { it.segmentDuration })
            }
        }
    }
}
