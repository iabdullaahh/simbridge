package io.github.sparkcyf.voicesipagent.privileged.shell

import kotlin.math.abs

/**
 * Evens out the caller's voice before it is sent to the phone: turns loud speech down before it
 * clips (clipping sounds harsh and muffled, and G.711 saturates near full scale), lifts quiet
 * speech a little, and never lifts silence or line noise. Works on 16-bit little-endian PCM frames.
 *
 * Simple peak-envelope AGC: fast attack (a loud frame lowers the gain at once), slow release
 * (the gain rises again over about a second), and a soft limiter above [KNEE].
 */
internal class VoiceLeveler {
    private var envelope = 0f
    private var gain = 1f

    /** Frames whose raw input already reached full scale (clipped before it got to us). */
    var clippedFrames = 0L; private set
    /** Lowest and highest gain applied, for the call summary. */
    var minGain = 1f; private set
    var maxGain = 1f; private set

    /** Processes one frame in place. [rawPeak] is the frame's peak before processing. */
    fun process(buf: ByteArray, size: Int, rawPeak: Int) {
        if (rawPeak >= CLIP_LEVEL) clippedFrames++
        envelope = if (rawPeak > envelope) rawPeak.toFloat() else envelope * RELEASE
        if (envelope > NOISE_FLOOR) {
            val target = (TARGET_PEAK / envelope).coerceIn(MIN_GAIN, MAX_GAIN)
            gain = if (target < gain) target else gain + (target - gain) * RISE
        }
        if (gain < minGain) minGain = gain
        if (gain > maxGain) maxGain = gain
        if (gain == 1f && rawPeak < KNEE) return
        var i = 0
        while (i + 1 < size) {
            val s = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xff)).toShort().toInt()
            val out = limit(s * gain)
            buf[i] = out.toByte()
            buf[i + 1] = (out shr 8).toByte()
            i += 2
        }
    }

    /** Soft limiter: linear below [KNEE], compressed 4:1 above it, never past [CEILING]. */
    private fun limit(v: Float): Int {
        val a = abs(v)
        val y = if (a <= KNEE) a else (KNEE + (a - KNEE) / 4f).coerceAtMost(CEILING)
        return (if (v < 0) -y else y).toInt()
    }

    fun summary() = "clippedIn=$clippedFrames gain=${"%.2f".format(minGain)}..${"%.2f".format(maxGain)}"

    private companion object {
        const val CLIP_LEVEL = 32000
        const val NOISE_FLOOR = 600f       // below this is line noise: keep the gain, don't lift it
        const val TARGET_PEAK = 16000f     // about -6 dBFS peaks: loud enough, headroom for G.711
        const val MIN_GAIN = 0.35f
        const val MAX_GAIN = 2.5f          // at most about +8 dB for quiet callers
        const val RELEASE = 0.985f         // per 20 ms frame
        const val RISE = 0.04f             // per frame towards a higher target
        const val KNEE = 22000f
        const val CEILING = 31000f
    }
}
