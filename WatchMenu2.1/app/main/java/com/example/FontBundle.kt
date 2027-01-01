package com.example

import java.util.zip.CRC32

/** One transfer containing the shared typeface and exactly the language packs chosen in Replies settings. */
internal object FontBundle {
    const val PACK_ID = 9
    private const val HEADER_BYTES = 12
    private const val ENTRY_BYTES = 9
    private const val TRAILER_BYTES = 4
    private const val MAX_ENTRIES = 4 // core + English dictionary + two selected language packs

    data class Entry(val id: Int, val offset: Int, val length: Int)

    fun encode(packs: Map<Int, ByteArray>): ByteArray {
        val ordered = packs.toSortedMap()
        require(ordered.keys.containsAll(listOf(LangPacks.CORE_FONT, LangPacks.ENGLISH_PACK))) {
            "The selected-font bundle must contain the core typeface and English dictionary."
        }
        require(ordered.size in 2..MAX_ENTRIES && ordered.keys.all { it in 1..7 }) {
            "The selected-font bundle contains an unsupported resource set."
        }
        require(ordered.values.all { it.isNotEmpty() }) { "A selected font resource is empty." }

        val tableBytes = ordered.size * ENTRY_BYTES
        val payloadStart = HEADER_BYTES + tableBytes
        val payloadBytes = ordered.values.sumOf { it.size }
        val totalBytes = payloadStart + payloadBytes + TRAILER_BYTES
        require(totalBytes <= 32 * 1024) { "The selected language combination is larger than the watch PSRAM font area." }

        val result = ByteArray(totalBytes)
        result[0] = 'W'.code.toByte()
        result[1] = 'F'.code.toByte()
        result[2] = 'B'.code.toByte()
        result[3] = '1'.code.toByte()
        result[5] = ordered.size.toByte()
        putU16(result, 6, tableBytes)
        putU32(result, 8, totalBytes)

        var tableAt = HEADER_BYTES
        var dataAt = payloadStart
        val contentHash = CRC32()
        ordered.forEach { (id, bytes) ->
            result[tableAt] = id.toByte()
            putU32(result, tableAt + 1, dataAt)
            putU32(result, tableAt + 5, bytes.size)
            bytes.copyInto(result, dataAt)
            contentHash.update(id)
            contentHash.update(bytes)
            tableAt += ENTRY_BYTES
            dataAt += bytes.size
        }
        val version = (contentHash.value and 0xFF).toInt().let { if (it == 0) 1 else it }
        result[4] = version.toByte()
        val checksum = CRC32().apply { update(result, 0, totalBytes - TRAILER_BYTES) }.value
        putU32(result, totalBytes - TRAILER_BYTES, checksum.toInt())
        return result
    }

    fun validate(data: ByteArray): Boolean = parse(data) != null

    fun entries(data: ByteArray): Map<Int, ByteArray>? {
        val parsed = parse(data) ?: return null
        return parsed.associate { entry ->
            entry.id to data.copyOfRange(entry.offset, entry.offset + entry.length)
        }
    }

    private fun parse(data: ByteArray): List<Entry>? {
        if (data.size < HEADER_BYTES + 2 * ENTRY_BYTES + TRAILER_BYTES) return null
        if (data[0] != 'W'.code.toByte() || data[1] != 'F'.code.toByte() ||
            data[2] != 'B'.code.toByte() || data[3] != '1'.code.toByte()) return null
        if ((data[4].toInt() and 0xFF) == 0) return null
        val count = data[5].toInt() and 0xFF
        val tableBytes = u16(data, 6)
        val totalBytes = u32(data, 8)
        if (count !in 2..MAX_ENTRIES || tableBytes != count * ENTRY_BYTES || totalBytes != data.size.toLong()) return null

        val result = ArrayList<Entry>(count)
        val seen = HashSet<Int>()
        var expectedOffset = HEADER_BYTES + tableBytes
        repeat(count) { index ->
            val at = HEADER_BYTES + index * ENTRY_BYTES
            val id = data[at].toInt() and 0xFF
            val offset = u32(data, at + 1)
            val length = u32(data, at + 5)
            if (id !in 1..7 || !seen.add(id) || offset != expectedOffset.toLong() || length <= 0L ||
                offset + length > data.size.toLong() - TRAILER_BYTES) return null
            result += Entry(id, offset.toInt(), length.toInt())
            expectedOffset += length.toInt()
        }
        if (expectedOffset != data.size - TRAILER_BYTES) return null
        if (!seen.contains(LangPacks.CORE_FONT) || !seen.contains(LangPacks.ENGLISH_PACK)) return null
        val expectedCrc = u32(data, data.size - TRAILER_BYTES)
        val actualCrc = CRC32().apply { update(data, 0, data.size - TRAILER_BYTES) }.value
        if (actualCrc != expectedCrc) return null
        return result
    }

    private fun putU16(data: ByteArray, at: Int, value: Int) {
        data[at] = value.toByte()
        data[at + 1] = (value ushr 8).toByte()
    }

    private fun putU32(data: ByteArray, at: Int, value: Int) {
        data[at] = value.toByte()
        data[at + 1] = (value ushr 8).toByte()
        data[at + 2] = (value ushr 16).toByte()
        data[at + 3] = (value ushr 24).toByte()
    }

    private fun u16(data: ByteArray, at: Int): Int =
        (data[at].toInt() and 0xFF) or ((data[at + 1].toInt() and 0xFF) shl 8)

    private fun u32(data: ByteArray, at: Int): Long =
        (data[at].toLong() and 0xFFL) or ((data[at + 1].toLong() and 0xFFL) shl 8) or
            ((data[at + 2].toLong() and 0xFFL) shl 16) or ((data[at + 3].toLong() and 0xFFL) shl 24)
}
