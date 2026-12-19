package de.gsprotracer.cam

import kotlin.math.abs

/** Watches a small patch around a stationary ball, one shot per arming. */
internal class BallDeparture {
    companion object {
        const val PATCH_SIZE = 25
        private const val RADIUS = PATCH_SIZE / 2
    }

    private var reference: IntArray? = null
    private var stableFrames = 0
    private var changedFrames = 0
    val ready: Boolean get() = stableFrames >= 6

    fun reset() {
        reference = null
        stableFrames = 0
        changedFrames = 0
    }

    fun detect(patch: IntArray): Boolean {
        val baseline = reference
        if (baseline == null) {
            reference = patch.copyOf()
            return false
        }
        var centre = 0
        var surround = 0
        var centreCount = 0
        for (index in patch.indices) {
            val pixel = patch[index]
            val original = baseline[index]
            val diff = abs((pixel and 255) - (original and 255)) +
                abs(((pixel shr 8) and 255) - ((original shr 8) and 255)) +
                abs(((pixel shr 16) and 255) - ((original shr 16) and 255))
            val x = index % PATCH_SIZE - RADIUS
            val y = index / PATCH_SIZE - RADIUS
            if (x * x + y * y <= 36) {
                centre += diff
                centreCount++
            } else {
                surround += diff
            }
        }
        centre /= 3 * centreCount
        surround /= 3 * (patch.size - centreCount)
        if (!ready) {
            if (centre < 8 && surround < 8) stableFrames++
            else {
                stableFrames = 0
                patch.copyInto(baseline)
            }
            return false
        }
        // Reject full-patch changes such as lighting shifts and brief occlusions.
        changedFrames = if (centre >= 16 && centre - surround >= 9) changedFrames + 1 else 0
        return changedFrames >= 3
    }
}
