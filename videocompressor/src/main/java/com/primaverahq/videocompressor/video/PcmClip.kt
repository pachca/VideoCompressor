package com.primaverahq.videocompressor.video

import com.primaverahq.videocompressor.utils.ClipTimeline
import java.nio.ByteBuffer
import kotlin.math.abs

/** Maps the cut to the decoded sample clock, including tracks that start late. */
internal class PcmClip(
    private val clip: ClipTimeline,
    private val rate: Int,
    private val frameBytes: Int
) {
    private var originUs: Long? = null
    private var decoded = 0L
    private var start = 0L
    private var end = 0L
    var offsetUs = 0L
        private set

    // Count frame starts strictly before the cut. A packet PTS may have been
    // truncated to microseconds, e.g. 112640 / 48000 s becomes 2346666 us.
    // Treat a difference of less than one microsecond as an exact frame edge.
    private fun framesBefore(deltaUs: Long): Long =
        if (deltaUs <= 0) 0 else (deltaUs * rate + 1_000_000 - rate) / 1_000_000

    fun select(pcm: ByteBuffer, timeUs: Long) {
        val origin = originUs
        if (origin == null) {
            originUs = timeUs
            start = framesBefore(clip.startUs - timeUs)
            end = framesBefore(clip.endUs - timeUs)
            offsetUs = (timeUs - clip.startUs).coerceAtLeast(0)
        } else {
            val drift = (timeUs - origin) * rate - decoded * 1_000_000
            check(abs(drift) <= 2L * rate) { "Discontinuous decoded audio timestamps" }
        }
        check(pcm.remaining() % frameBytes == 0) { "Incomplete PCM frame" }
        val count = pcm.remaining() / frameBytes
        val from = (start - decoded).coerceIn(0, count.toLong()).toInt()
        val until = (end - decoded).coerceIn(0, count.toLong()).toInt()
        val position = pcm.position()
        pcm.position(position + from * frameBytes)
        pcm.limit(position + until * frameBytes)
        decoded += count
    }
}
