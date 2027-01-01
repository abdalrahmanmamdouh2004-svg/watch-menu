package com.example

import java.security.MessageDigest
import java.util.zip.CRC32

/** Wire-format helpers for the bounded, persistent Watch Music album-art cache. */
internal object WatchArtPack {
    const val MAX_ITEMS = 24
    const val MAX_ART_BYTES = 840
    const val DATA_PER_MESSAGE = 120

    data class Transfer(val id: Long, val crc: Long, val messages: List<ByteArray>)

    /** A stable, unsigned 32-bit key derived from the exact same MenuItem.artKey() used by CoverStore. */
    fun artId(key: String): Long {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        var id = 0L
        for (i in 0 until 4) id = (id shl 8) or (digest[i].toLong() and 0xFFL)
        return if (id == 0L) 1L else id
    }

    /** CRC-32/ISO-HDLC over kind, quantiser (little-endian), then the compressed cover bytes. */
    fun checksum(kind: Int, q: Int, data: ByteArray): Long {
        require(kind in 0..1)
        require(q in 1..2048)
        require(data.size in 1..MAX_ART_BYTES)
        val crc = CRC32()
        crc.update(byteArrayOf(kind.toByte(), q.toByte(), (q ushr 8).toByte()))
        crc.update(data)
        return crc.value
    }

    /** One `U` begin frame followed by ordered `B` data frames (maximum 127 bytes per message). */
    fun transfer(id: Long, kind: Int, q: Int, data: ByteArray): Transfer {
        require(id in 1..0xFFFF_FFFFL)
        val crc = checksum(kind, q, data)
        val begin = ByteArray(14)
        begin[0] = 'U'.code.toByte()
        putU32(begin, 1, id)
        begin[5] = kind.toByte()
        putU16(begin, 6, q)
        putU16(begin, 8, data.size)
        putU32(begin, 10, crc)
        val chunks = ArrayList<ByteArray>((data.size + DATA_PER_MESSAGE - 1) / DATA_PER_MESSAGE + 1)
        chunks += begin
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + DATA_PER_MESSAGE, data.size)
            val frame = ByteArray(7 + end - offset)
            frame[0] = 'B'.code.toByte()
            putU32(frame, 1, id)
            putU16(frame, 5, offset)
            data.copyInto(frame, 7, offset, end)
            chunks += frame
            offset = end
        }
        return Transfer(id, crc, chunks)
    }

    /** `Y count id:u32le...`: the watch keeps only these selected items. */
    fun keepMessage(ids: List<Long>): ByteArray {
        require(ids.size <= MAX_ITEMS)
        val out = ByteArray(2 + ids.size * 4)
        out[0] = 'Y'.code.toByte()
        out[1] = ids.size.toByte()
        ids.forEachIndexed { i, id -> putU32(out, 2 + i * 4, id) }
        return out
    }

    fun readU32(bytes: ByteArray, at: Int): Long =
        (bytes[at].toLong() and 0xFFL) or
            ((bytes[at + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[at + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[at + 3].toLong() and 0xFFL) shl 24)

    private fun putU16(out: ByteArray, at: Int, value: Int) {
        out[at] = value.toByte()
        out[at + 1] = (value ushr 8).toByte()
    }

    private fun putU32(out: ByteArray, at: Int, value: Long) {
        for (i in 0 until 4) out[at + i] = (value ushr (i * 8)).toByte()
    }
}
