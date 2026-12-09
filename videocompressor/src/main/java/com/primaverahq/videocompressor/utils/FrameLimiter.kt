package com.primaverahq.videocompressor.utils

/**
 * Chooses which decoded frames to encode so that the output stays around [maxFrameRate].
 *
 * Must be asked about frames in presentation order.
 *
 * @param sourceTimestamps Presentation times of all source frames in microseconds, in any order
 */
internal class FrameLimiter(sourceTimestamps: LongArray, maxFrameRate: Int) {

    private val timestamps = sourceTimestamps.sortedArray()
    private val interval = 1_000_000L / maxFrameRate

    // Source timestamps jitter, so a frame arriving slightly early still counts
    private val minInterval = interval * 9 / 10
    private var lastKept: Long? = null

    fun shouldKeep(timestamp: Long): Boolean {
        val previous = lastKept
        val keep = previous == null || timestamp - previous >= minInterval || isHeld(timestamp)
        if (keep) lastKept = timestamp
        return keep
    }

    /** True for the last frame and for a frame followed by a pause: it is what the viewer sees. */
    private fun isHeld(timestamp: Long): Boolean {
        val found = timestamps.binarySearch(timestamp)
        val next = if (found >= 0) found + 1 else -found - 1
        return next >= timestamps.size || timestamps[next] - timestamp >= interval
    }
}
