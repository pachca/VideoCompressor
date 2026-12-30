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
    private val intervalUs = 1_000_000.0 / maxFrameRate
    private val jitterUs = intervalUs / 10
    private var nextTargetUs: Double? = null

    fun shouldKeep(timestamp: Long): Boolean {
        val target = nextTargetUs
        nextTargetUs = when {
            // Start a new schedule after a gap instead of catching up on missed frames.
            target == null || timestamp >= target + intervalUs -> timestamp + intervalUs
            // Advance from the target so timing errors do not accumulate.
            timestamp >= target - jitterUs -> target + intervalUs
            isHeld(timestamp) -> timestamp + intervalUs
            else -> return false
        }
        return true
    }

    /** True for the last frame and for a frame followed by a pause: it is what the viewer sees. */
    private fun isHeld(timestamp: Long): Boolean {
        val found = timestamps.binarySearch(timestamp)
        val next = if (found >= 0) found + 1 else -found - 1
        return next >= timestamps.size || timestamps[next] - timestamp >= intervalUs.toLong()
    }
}
