package com.example

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.util.zip.CRC32

/** A validated Watch Pro 2 app package (WP2A), matching cmf-watch-sdk/src/wp2apps/package.py. */
internal data class Wp2AppPackage(
    val name: String,
    val version: Long,
    val imageSize: Int,
    val relocationCount: Int,
    val bodyEnd: Int,
    val hasWidgetIcons: Boolean,
    val bytes: ByteArray
) {
    fun bytesForStub(stubVersion: Long): ByteArray =
        if (hasWidgetIcons && stubVersion < 10L) bytes.copyOf(bodyEnd) else bytes
}

internal object Wp2PackageReader {
    private const val HEADER_SIZE = 64
    private const val HEADER_CRC_SPAN = 0x34
    private const val APP_KIND = 0
    private const val MAX_APP_IMAGE = 0x20000
    private const val WIDGET_TRAILER_SIZE = 12
    private const val WIDGET_SIDE = 40
    private const val WIDGET_PIXEL_BYTES = WIDGET_SIDE * WIDGET_SIDE * 3

    fun parse(bytes: ByteArray): Wp2AppPackage {
        require(bytes.size >= HEADER_SIZE) { "This file is shorter than a WP2 app package header." }
        require(bytes.copyOfRange(0, 4).contentEquals(byteArrayOf(0x57, 0x50, 0x32, 0x41))) {
            "This is not a CMF Watch Pro 2 .wp2app file (WP2A header missing)."
        }
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val abi = b.getShort(4).toInt() and 0xFFFF
        val kind = b.get(6).toInt() and 0xFF
        val version = b.getInt(32).toLong() and 0xFFFF_FFFFL
        val imageSizeLong = b.getInt(36).toLong() and 0xFFFF_FFFFL
        val entry = b.getInt(40).toLong() and 0xFFFF_FFFFL
        val relocLong = b.getInt(44).toLong() and 0xFFFF_FFFFL
        val bodyCrc = b.getInt(48).toLong() and 0xFFFF_FFFFL
        val headerCrc = b.getInt(52).toLong() and 0xFFFF_FFFFL

        require(abi == 1) { "Unsupported WP2 package ABI: $abi." }
        require(kind == APP_KIND) { "This file is not a watch app package. Loaders and figOS packages cannot be installed here." }
        require((56 until 64).all { bytes[it] == 0.toByte() }) { "The package has unsupported reserved header bytes." }
        require(crc(bytes, 0, HEADER_CRC_SPAN) == headerCrc) { "The package header CRC is invalid. The file may be damaged." }
        require(imageSizeLong in 1..MAX_APP_IMAGE.toLong()) { "The app image size is invalid or exceeds the watch's 128 KB app limit." }
        require(entry < imageSizeLong) { "The app entry point is outside the app image." }
        require(relocLong <= (imageSizeLong / 4L)) { "The package relocation table is invalid." }

        val imageSize = imageSizeLong.toInt()
        val relocationCount = relocLong.toInt()
        val imageStart = HEADER_SIZE
        val imageEnd = imageStart + imageSize
        val bodyEndLong = HEADER_SIZE.toLong() + imageSizeLong + relocLong * 4L
        require(bodyEndLong <= bytes.size.toLong()) { "The app image or relocation table is truncated." }
        val bodyEnd = bodyEndLong.toInt()
        require(crc(bytes, HEADER_SIZE, bodyEnd - HEADER_SIZE) == bodyCrc) {
            "The app image CRC is invalid. The file may be damaged."
        }
        validateWp2Image(bytes, imageStart, imageEnd)

        // The relocation table is ordered and each entry must point to a complete 32-bit word in the image.
        var previous = -1L
        for (i in 0 until relocationCount) {
            val at = HEADER_SIZE + imageSize + i * 4
            val offset = b.getInt(at).toLong() and 0xFFFF_FFFFL
            require(offset > previous && offset + 4L <= imageSizeLong) { "The app relocation table is invalid." }
            previous = offset
        }

        val nameEnd = (8 until 32).firstOrNull { bytes[it] == 0.toByte() } ?: 32
        val rawName = bytes.copyOfRange(8, nameEnd)
        require(rawName.isNotEmpty() && rawName.size <= 23) { "The app package has no valid name." }
        val name = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(rawName)).toString()
        } catch (_: Exception) {
            throw IllegalArgumentException("The app package name is not valid UTF-8.")
        }

        val trailerSize = bytes.size - bodyEnd
        var hasIcons = false
        if (trailerSize > 0) {
            require(trailerSize >= WIDGET_TRAILER_SIZE) { "The app's widget icon trailer is truncated." }
            val trailer = ByteBuffer.wrap(bytes, bodyEnd, trailerSize).slice().order(ByteOrder.LITTLE_ENDIAN)
            val magic = bytes.copyOfRange(bodyEnd, bodyEnd + 4)
            val trailerVersion = trailer.get(4).toInt() and 0xFF
            val count = trailer.get(5).toInt() and 0xFF
            val side = trailer.get(6).toInt() and 0xFF
            val reserved = trailer.get(7).toInt() and 0xFF
            val iconsCrc = trailer.getInt(8).toLong() and 0xFFFF_FFFFL
            require(magic.contentEquals(byteArrayOf(0x57, 0x50, 0x32, 0x57)) && trailerVersion == 1 &&
                count in 1..16 && side == WIDGET_SIDE && reserved == 0) {
                "The app contains an unsupported widget icon trailer."
            }
            require(trailerSize == WIDGET_TRAILER_SIZE + count * WIDGET_PIXEL_BYTES) {
                "The app's widget icon data is incomplete."
            }
            require(crc(bytes, bodyEnd + WIDGET_TRAILER_SIZE, trailerSize - WIDGET_TRAILER_SIZE) == iconsCrc) {
                "The app's widget icon data failed its CRC check."
            }
            hasIcons = true
        }

        return Wp2AppPackage(name, version, imageSize, relocationCount, bodyEnd, hasIcons, bytes.copyOf())
    }

    /** Match the SDK's app_models() check: WP2F byte 5 is a bitset (bit 0 = Watch Pro 2). */
    private fun validateWp2Image(bytes: ByteArray, start: Int, end: Int) {
        var featureAt = start
        val imageLength = end - start
        if (imageLength >= 4 && bytes.copyOfRange(start, start + 4).contentEquals(
                byteArrayOf(0x57, 0x50, 0x32, 0x49)
            )) {
            require(imageLength >= 16) { "The app icon descriptor is truncated." }
            val icon = ByteBuffer.wrap(bytes, start, 16).slice().order(ByteOrder.LITTLE_ENDIAN)
            val version = icon.get(4).toInt() and 0xFF
            val format = icon.get(5).toInt() and 0xFF
            val width = icon.getShort(6).toInt() and 0xFFFF
            val height = icon.getShort(8).toInt() and 0xFFFF
            val reserved = icon.getShort(10).toInt() and 0xFFFF
            val pixelBytes = icon.getInt(12).toLong() and 0xFFFF_FFFFL
            require(version == 1 && format == 5 && width == 96 && height == 96 && reserved == 0 && pixelBytes == 96L * 96L * 3L) {
                "The app icon descriptor is invalid."
            }
            require(16L + pixelBytes <= imageLength.toLong()) { "The app icon pixels are truncated." }
            featureAt += 16 + pixelBytes.toInt()
        }

        if (end - featureAt >= 8 && bytes.copyOfRange(featureAt, featureAt + 4).contentEquals(
                byteArrayOf(0x57, 0x50, 0x32, 0x46)
            )) {
            val modelBits = bytes[featureAt + 5].toInt() and 0xFF
            require(modelBits == 0 || (modelBits and 0x01) != 0) {
                "This app declares support for another watch model, not CMF Watch Pro 2."
            }
        }
    }

    private fun crc(bytes: ByteArray, offset: Int, length: Int): Long =
        CRC32().apply { update(bytes, offset, length) }.value
}
