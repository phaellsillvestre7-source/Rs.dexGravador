package com.rs.dexgravador.recording

/**
 * Pure Kotlin 16-bit PCM mixing helpers for combining internal playback audio with microphone audio.
 */
object PcmMixer {

    /**
     * Mixes two little-endian 16-bit PCM byte arrays into outBuffer (or returns a new array).
     * Applies gentle gain scaling and hard clipping protection to avoid distortion.
     */
    fun mix16BitPcm(
        internalPcm: ByteArray,
        internalBytesRead: Int,
        micPcm: ByteArray,
        micBytesRead: Int,
        internalGain: Float = 0.85f,
        micGain: Float = 1.0f
    ): ByteArray {
        val outLen = maxOf(internalBytesRead, micBytesRead) and 1.inv()
        val out = ByteArray(outLen)

        var i = 0
        while (i < outLen) {
            val s1 = if (i + 1 < internalBytesRead) readShortLE(internalPcm, i) else 0
            val s2 = if (i + 1 < micBytesRead) readShortLE(micPcm, i) else 0
            val mixed = (s1 * internalGain + s2 * micGain).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            writeShortLE(out, i, mixed.toShort())
            i += 2
        }
        return out
    }

    /**
     * Duplicates mono 16-bit PCM samples into interleaved stereo 16-bit PCM.
     */
    fun monoToStereo(monoPcm: ByteArray, bytesRead: Int): ByteArray {
        val sampleCount = bytesRead / 2
        val stereo = ByteArray(sampleCount * 4)
        for (s in 0 until sampleCount) {
            val lo = monoPcm[s * 2]
            val hi = monoPcm[s * 2 + 1]
            val dst = s * 4
            stereo[dst] = lo
            stereo[dst + 1] = hi
            stereo[dst + 2] = lo
            stereo[dst + 3] = hi
        }
        return stereo
    }

    private fun readShortLE(buf: ByteArray, offset: Int): Int {
        val lo = buf[offset].toInt() and 0xFF
        val hi = buf[offset + 1].toInt()
        return (hi shl 8) or lo
    }

    private fun writeShortLE(buf: ByteArray, offset: Int, value: Short) {
        val v = value.toInt()
        buf[offset] = (v and 0xFF).toByte()
        buf[offset + 1] = ((v shr 8) and 0xFF).toByte()
    }
}
