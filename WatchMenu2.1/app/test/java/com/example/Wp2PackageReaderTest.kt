package com.example

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

class Wp2PackageReaderTest {
    @Test
    fun validatesWp2aHeaderAndBody() {
        val pkg = Wp2PackageReader.parse(makePackage(withWidgetTrailer = false))
        assertEquals("sample-app", pkg.name)
        assertEquals(42L, pkg.version)
        assertEquals(8, pkg.imageSize)
        assertEquals(0, pkg.relocationCount)
        assertFalse(pkg.hasWidgetIcons)
    }

    @Test
    fun rejectsDamagedHeaderOrImageChecksums() {
        val damagedHeader = makePackage(false).also { it[10] = (it[10].toInt() xor 1).toByte() }
        assertThrows(IllegalArgumentException::class.java) { Wp2PackageReader.parse(damagedHeader) }

        val damagedBody = makePackage(false).also { it[64] = (it[64].toInt() xor 1).toByte() }
        assertThrows(IllegalArgumentException::class.java) { Wp2PackageReader.parse(damagedBody) }
    }

    @Test
    fun rejectsAnAppDeclaredForAnotherWatchModel() {
        val bytes = makePackage(withWidgetTrailer = false)
        bytes[64] = 'W'.code.toByte()
        bytes[65] = 'P'.code.toByte()
        bytes[66] = '2'.code.toByte()
        bytes[67] = 'F'.code.toByte()
        bytes[69] = 0x02 // WP3 only; Watch Pro 2 is bit 0.
        refreshChecksums(bytes, imageSize = 8)
        assertThrows(IllegalArgumentException::class.java) { Wp2PackageReader.parse(bytes) }
    }

    @Test
    fun stripsWidgetTrailerForStubsThatDoNotSupportIt() {
        val bytes = makePackage(withWidgetTrailer = true)
        val pkg = Wp2PackageReader.parse(bytes)
        assertTrue(pkg.hasWidgetIcons)
        assertEquals(64 + 8, pkg.bytesForStub(9).size)
        assertEquals(bytes.size, pkg.bytesForStub(10).size)
    }

    private fun makePackage(withWidgetTrailer: Boolean): ByteArray {
        val image = ByteArray(8) { (it + 1).toByte() }
        val trailerPixels = if (withWidgetTrailer) ByteArray(40 * 40 * 3) { (it % 251).toByte() } else ByteArray(0)
        val trailerSize = if (withWidgetTrailer) 12 + trailerPixels.size else 0
        val data = ByteArray(64 + image.size + trailerSize)
        data[0] = 'W'.code.toByte(); data[1] = 'P'.code.toByte()
        data[2] = '2'.code.toByte(); data[3] = 'A'.code.toByte()
        val header = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        header.putShort(4, 1)
        header.put(6, 0)
        header.put(7, 0)
        "sample-app".toByteArray().copyInto(data, 8)
        header.putInt(32, 42)
        header.putInt(36, image.size)
        header.putInt(40, 0)
        header.putInt(44, 0)
        header.putInt(48, crc(image))
        image.copyInto(data, 64)
        header.putInt(52, crc(data, 0, 52))
        if (withWidgetTrailer) {
            val at = 64 + image.size
            data[at] = 'W'.code.toByte(); data[at + 1] = 'P'.code.toByte()
            data[at + 2] = '2'.code.toByte(); data[at + 3] = 'W'.code.toByte()
            data[at + 4] = 1
            data[at + 5] = 1
            data[at + 6] = 40
            data[at + 7] = 0
            ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).putInt(at + 8, crc(trailerPixels))
            trailerPixels.copyInto(data, at + 12)
        }
        return data
    }

    private fun refreshChecksums(bytes: ByteArray, imageSize: Int) {
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(48, crc(bytes, 64, imageSize))
        header.putInt(52, crc(bytes, 0, 52))
    }

    private fun crc(bytes: ByteArray): Int = CRC32().apply { update(bytes) }.value.toInt()
    private fun crc(bytes: ByteArray, offset: Int, length: Int): Int =
        CRC32().apply { update(bytes, offset, length) }.value.toInt()
}
