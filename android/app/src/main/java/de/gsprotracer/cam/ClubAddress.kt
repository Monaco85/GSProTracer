package de.gsprotracer.cam

import kotlin.math.abs

/** Watches a marked clubhead position behind the ball at preview rate. */
internal class ClubAddress {
    enum class State { CALIBRATING, WAITING, ADDRESSED, TAKEAWAY }

    var state = State.CALIBRATING
        private set
    private var empty: IntArray? = null
    private var previous: IntArray? = null
    private var stable = 0

    fun reset() {
        state = State.CALIBRATING
        empty = null
        previous = null
        stable = 0
    }

    fun sample(patch: IntArray): State {
        val baseline = empty
        if (baseline == null) {
            empty = patch.copyOf()
            return state
        }
        val distance = difference(patch, baseline)
        val still = previous?.let { difference(patch, it) < 6 } ?: false
        when (state) {
            State.CALIBRATING -> {
                stable = if (distance < 7) stable + 1 else 0
                if (stable == 0) patch.copyInto(baseline)
                if (stable >= 6) { state = State.WAITING; stable = 0 }
            }
            State.WAITING -> {
                stable = if (distance >= 13 && still) stable + 1 else 0
                if (stable >= 5) { state = State.ADDRESSED; stable = 0 }
            }
            State.ADDRESSED -> {
                stable = if (distance < 9) stable + 1 else 0
                if (stable >= 2) state = State.TAKEAWAY
            }
            State.TAKEAWAY -> Unit
        }
        val last = previous
        if (last == null) previous = patch.copyOf() else patch.copyInto(last)
        return state
    }

    private fun difference(a: IntArray, b: IntArray): Int {
        var sum = 0
        for (i in a.indices) {
            for (shift in 0..16 step 8) sum += abs(((a[i] shr shift) and 255) - ((b[i] shr shift) and 255))
        }
        return sum / (a.size * 3)
    }
}
