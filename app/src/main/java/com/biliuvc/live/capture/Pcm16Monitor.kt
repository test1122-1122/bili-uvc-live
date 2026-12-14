package com.biliuvc.live.capture

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt

/** Tracks the peak of the PCM sent to AAC between two UI updates. */
internal class Pcm16Monitor {
    @Volatile
    var muted = false
        private set
    private var peak = 0

    @Synchronized
    fun toggleMute() {
        muted = !muted
        peak = 0
    }

    @Synchronized
    fun process(pcm: ByteArray, offset: Int, size: Int) {
        val end = offset + size
        if (muted) {
            pcm.fill(0, offset, end)
            return
        }
        var i = offset
        while (i + 1 < end) {
            val sample = (pcm[i].toInt() and 0xff) or (pcm[i + 1].toInt() shl 8)
            peak = maxOf(peak, abs(sample))
            i += 2
        }
    }

    /** Full scale is 0 dBFS. Silence has no finite decibel value. */
    @Synchronized
    fun takePeakDbfs(): Int? {
        val level = peak
        peak = 0
        return if (level == 0) null else (20 * log10(level / 32768.0)).roundToInt()
    }
}
