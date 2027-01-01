package com.example

import org.junit.Assert.*
import org.junit.Test

class FontBundleTest {
    private fun pack(id: Int) = byteArrayOf(0x57, 0x52, 0x50, 0x31, 1, id.toByte(), 0)

    @Test fun englishArabicSelectionIsBundledAsOneTransfer() {
        val encoded = FontBundle.encode(mapOf(6 to pack(6), 7 to byteArrayOf(0x57, 0x52, 0x50, 0x32, 1, 7, 0), 3 to pack(3)))
        assertTrue(FontBundle.validate(encoded))
        assertEquals(setOf(3, 6, 7), FontBundle.entries(encoded)?.keys)
    }

    @Test fun arabicItalianSelectionKeepsBothLanguageResources() {
        val encoded = FontBundle.encode(mapOf(6 to pack(6), 7 to pack(7), 2 to pack(2), 3 to pack(3)))
        val decoded = FontBundle.entries(encoded)
        assertEquals(setOf(2, 3, 6, 7), decoded?.keys)
        assertArrayEquals(pack(2), decoded?.get(2))
        assertArrayEquals(pack(3), decoded?.get(3))
    }

    @Test fun changedSelectionChangesBundleVersion() {
        val englishArabic = FontBundle.encode(mapOf(6 to pack(6), 7 to pack(7), 3 to pack(3)))
        val arabicItalian = FontBundle.encode(mapOf(6 to pack(6), 7 to pack(7), 2 to pack(2), 3 to pack(3)))
        assertNotEquals(englishArabic[4], arabicItalian[4])
    }

    @Test fun checksumAndTableCorruptionAreRejected() {
        val good = FontBundle.encode(mapOf(6 to pack(6), 7 to pack(7), 3 to pack(3)))
        val badPayload = good.copyOf().also { it[it.lastIndex - 4] = (it[it.lastIndex - 4].toInt() xor 1).toByte() }
        val badOffset = good.copyOf().also { it[13] = (it[13].toInt() + 1).toByte() }
        assertFalse(FontBundle.validate(badPayload))
        assertFalse(FontBundle.validate(badOffset))
    }
}
