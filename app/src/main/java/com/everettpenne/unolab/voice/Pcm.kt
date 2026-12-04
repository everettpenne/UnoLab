package com.everettpenne.unolab.voice

import java.io.InputStream
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Audio as dictation handles it: 16 kHz mono, 16-bit samples, kept in memory only. Pure (no Android), so it is unit-tested.
 */
object Pcm {
    const val RATE = 16_000

    /** Reads 16-bit little-endian PCM from [input] to its end. An odd last byte is dropped. */
    fun read(input: InputStream): ShortArray {
        val bytes = input.readBytes()
        return ShortArray(bytes.size / 2) { i -> ((bytes[2 * i].toInt() and 0xff) or (bytes[2 * i + 1].toInt() shl 8)).toShort() }
    }

    /** Samples as the recogniser takes them, -1 to 1. */
    fun floats(samples: ShortArray, from: Int = 0, to: Int = samples.size): FloatArray = FloatArray(to - from) { samples[from + it] / 32768f }

    /**
     * How loud [n] samples of [buf] are, 0 to 1, for the keyboard's meter. The RMS in dB below full scale is mapped linearly from
     * [QUIET_DB] (0) to [LOUD_DB] (1): a phone held to talk into picks up speech at roughly -38 to -18 dBFS, which lands at 0.3 to 0.8, while
     * a quiet room (-60 dBFS or below) reads 0.
     */
    fun level(buf: ShortArray, n: Int = buf.size): Float {
        if (n <= 0) return 0f
        var sum = 0.0
        for (i in 0 until n) { val s = buf[i].toDouble(); sum += s * s }
        val rms = sqrt(sum / n) / 32768.0
        if (rms <= 0.0) return 0f
        val db = 20 * log10(rms)
        return ((db - QUIET_DB) / (LOUD_DB - QUIET_DB)).toFloat().coerceIn(0f, 1f)
    }

    const val QUIET_DB = -50.0
    const val LOUD_DB = -10.0

    /** A growing buffer of samples, for one dictation (5 minutes is 9.6 MB). Not thread-safe: the recording thread alone writes it. */
    class Buffer(initial: Int = RATE * 10) {
        private var data = ShortArray(initial)
        var size = 0; private set

        fun append(src: ShortArray, n: Int) {
            if (size + n > data.size) data = data.copyOf(maxOf(data.size * 2, size + n))
            System.arraycopy(src, 0, data, size, n); size += n
        }

        fun toArray(): ShortArray = data.copyOf(size)
    }
}
