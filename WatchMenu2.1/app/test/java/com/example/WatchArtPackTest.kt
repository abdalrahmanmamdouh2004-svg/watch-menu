package com.example

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchArtPackTest {
    @Test fun artworkIdIsStableAndNeverReservedZero() {
        assertEquals(WatchArtPack.artId("music-url-1"), WatchArtPack.artId("music-url-1"))
        assertTrue(WatchArtPack.artId("music-url-1") != WatchArtPack.artId("music-url-2"))
        assertTrue(WatchArtPack.artId("") != 0L)
    }

    @Test fun transferUsesTheSharedCrcAndFitsTheWatchMessageLimit() {
        val data = ByteArray(833) { (it * 13).toByte() }
        val transfer = WatchArtPack.transfer(0xFEDC_BA98L, 1, 73, data)
        assertEquals('U'.code.toByte(), transfer.messages.first()[0])
        assertEquals(14, transfer.messages.first().size)
        assertEquals(0xFEDC_BA98L, WatchArtPack.readU32(transfer.messages.first(), 1))
        assertEquals(transfer.crc, WatchArtPack.readU32(transfer.messages.first(), 10))
        val chunks = transfer.messages.drop(1)
        assertEquals(7, chunks.size)
        assertTrue(chunks.all { it[0] == 'B'.code.toByte() && it.size <= 127 })
        assertEquals(833, chunks.sumOf { it.size - 7 })
        assertEquals(0xCBF4_3926L, java.util.zip.CRC32().apply { update("123456789".toByteArray()) }.value)
    }

    @Test fun keepSetHasBoundedWireSizeAndLittleEndianIds() {
        val ids = (1L..WatchArtPack.MAX_ITEMS.toLong()).toList()
        val msg = WatchArtPack.keepMessage(ids)
        assertEquals('Y'.code.toByte(), msg[0])
        assertEquals(WatchArtPack.MAX_ITEMS.toByte(), msg[1])
        assertEquals(98, msg.size)
        assertEquals(24L, WatchArtPack.readU32(msg, msg.size - 4))
    }
}
