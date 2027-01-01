package com.example

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The two blocks of the SDK's tests/fixtures/adpcm-vector.json (a 440 Hz sine, 32 samples each). */
class AdpcmTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun samples(pcm: ByteArray) =
        List(pcm.size / 4) { i -> ((pcm[i * 4 + 2].toInt() and 0xFF) or (pcm[i * 4 + 3].toInt() shl 8)).toShort().toInt() }

    @Test
    fun decodesTheSdkTestVector() {
        val d = Adpcm()
        val a = hex("00000070777777778098989abababaaa891042")
        val b = hex("43da354434343432220190caccbcbccbabab99")
        val first = samples(d.decode(a, 0, a.size))
        assertEquals(32, first.size) // 2 samples a code byte, 16 code bytes
        // the first samples of the vector's "decoded" list: 0, 11, 41, 104, 240, 533, 1164, 2521, 5431, 11667
        assertEquals(listOf(0, 11, 41, 104, 240, 533, 1164, 2521, 5431, 11667), first.take(10))
        assertEquals(32, samples(d.decode(b, 0, b.size)).size)
    }

    @Test
    fun badHeaderGivesNothing() {
        assertTrue(Adpcm().decode(byteArrayOf(0, 0, 99, 1, 2), 0, 5).isEmpty())
        assertTrue(Adpcm().decode(byteArrayOf(0, 0), 0, 2).isEmpty())
    }

    @Test
    fun aWatchBlockIsNineHundredSixtyBytes() {
        val block = ByteArray(3 + 120)
        assertEquals(Adpcm.SILENT_BLOCK_BYTES, Adpcm().decode(block, 0, block.size).size)
    }
}
