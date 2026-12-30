package com.primaverahq.videocompressor.utils

internal class TrimRange(private val startMs: Long, private val endMs: Long?) {
    init {
        require(startMs in 0..Long.MAX_VALUE / 1000) { "Invalid trim start" }
        require(endMs == null || endMs > startMs) { "Trim end must follow the start" }
    }

    fun resolve(videoDurationUs: Long): ClipTimeline {
        val startUs = startMs * 1000
        require(videoDurationUs > 0) { "Video duration unavailable" }
        require(startUs < videoDurationUs) { "Trim start is outside the video" }
        val endUs = if (endMs == null || endMs > videoDurationUs / 1000) {
            videoDurationUs
        } else {
            endMs * 1000
        }
        return ClipTimeline(startUs, endUs)
    }
}

internal class ClipTimeline(val startUs: Long, val endUs: Long) {
    val durationUs = endUs - startUs
    private var heldFrameUs: Long? = null
    val hasPrecedingFrame: Boolean get() = (heldFrameUs ?: startUs) < startUs

    // Extractor order can differ from presentation order. Keep the latest picture
    // visible at the cut, even when no new picture arrives during the entire clip.
    fun observeFrame(timeUs: Long) {
        if (timeUs <= startUs && timeUs > (heldFrameUs ?: Long.MIN_VALUE)) {
            heldFrameUs = timeUs
        }
    }

    fun videoTimeUs(timeUs: Long): Long? = when {
        timeUs == heldFrameUs -> 0L
        timeUs in startUs until endUs -> timeUs - startUs
        else -> null
    }
}
