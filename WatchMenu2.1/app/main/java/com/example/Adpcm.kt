package com.example

/**
 * IMA ADPCM decoder for the watch microphone (the watch app's adpcm.rs, same blocks): a block is a 3-byte header
 * (predictor i16 LE, step index u8) and then 4-bit codes, low nibble first. The watch sends 8 kHz speech; the
 * decoder gives 16 kHz 16-bit mono (each sample followed by the midpoint to the next), which every recognizer takes.
 */
class Adpcm {
    private var prev = 0

    /** One block (header + codes) to 16 kHz little-endian PCM bytes; empty for a block with a bad header. */
    fun decode(src: ByteArray, off: Int, len: Int): ByteArray {
        if (len < HEADER || off < 0 || off + len > src.size) return ByteArray(0)
        var predictor = ((src[off].toInt() and 0xFF) or (src[off + 1].toInt() shl 8)).toShort().toInt()
        var index = src[off + 2].toInt() and 0xFF
        if (index > 88) return ByteArray(0)
        val codes = len - HEADER
        val out = ByteArray(codes * 2 * 2 * 2) // 2 samples a byte, 2 output samples a sample, 2 bytes each
        var at = 0
        fun put(v: Int) {
            out[at++] = v.toByte()
            out[at++] = (v shr 8).toByte()
        }
        for (i in 0 until codes) {
            val b = src[off + HEADER + i].toInt() and 0xFF
            for (code in intArrayOf(b and 0xF, b shr 4)) {
                val step = STEPS[index]
                var diff = step shr 3
                if (code and 4 != 0) diff += step
                if (code and 2 != 0) diff += step shr 1
                if (code and 1 != 0) diff += step shr 2
                predictor = (predictor + if (code and 8 != 0) -diff else diff).coerceIn(-32768, 32767)
                index = (index + INDEX[code and 7]).coerceIn(0, 88)
                put((prev + predictor) / 2)
                put(predictor)
                prev = predictor
            }
        }
        return out
    }

    companion object {
        const val HEADER = 3
        /** A silent block of the watch's size (240 samples at 8 kHz = 960 bytes of 16 kHz PCM). */
        const val SILENT_BLOCK_BYTES = 240 * 2 * 2

        private val STEPS = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97,
            107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
            876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871,
            5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623,
            27086, 29794, 32767,
        )
        private val INDEX = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)
    }
}
