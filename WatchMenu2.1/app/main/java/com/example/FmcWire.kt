package com.example

import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** FMC ABI 1.4 K-channel wire implementation, isolated from WatchLink's legacy session. */
internal interface FmcGattLink {
    suspend fun write(uuid: String, bytes: ByteArray)
    fun onNotify(handler: (String, ByteArray) -> Unit)
    fun onDropped(handler: () -> Unit) {}
}

internal const val FMC_CMD_WRITE = "0000FFF2-0000-1000-8000-00805F9B34FB"
internal const val FMC_CMD_NOTIFY = "0000FFF1-0000-1000-8000-00805F9B34FB"
internal const val FMC_SHELL_WRITE = "77D4FF01-2FE2-2334-0D35-9CCD078F529C"
internal const val FMC_SHELL_NOTIFY = "77D4FF02-2FE2-2334-0D35-9CCD078F529C"
private const val FMC_SYSTEM = 0xFFFF
private const val FMC_INFO = 0x90A0
private const val FMC_INSTALL_BEGIN = 0x90A1
private const val FMC_INSTALL_DATA = 0x90A2
private const val FMC_INSTALL_END = 0x90A3
private const val FMC_MSG = 0x90A5
private const val FMC_PING = 0x90A7
private const val FMC_PUSH = 0x90A8
private const val FMC_EVENT = 0xB0A6

private val fmcIv = byteArrayOf(
    0x50, 0x51, 0x52, 0x53, 0x54, 0x55, 0x56, 0x57,
    0x60, 0x61, 0x62, 0x63, 0x64, 0x65, 0x66, 0x5A
)

private fun fmcCrc32(data: ByteArray): Long = CRC32().apply { update(data) }.value

private fun fmcCrcLe(data: ByteArray): ByteArray {
    val v = fmcCrc32(data).toInt()
    return byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte())
}

private fun fmcSeal(key: ByteArray, plain: ByteArray): ByteArray {
    require(key.size == 16)
    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(fmcIv))
    return cipher.doFinal(plain + fmcCrcLe(plain))
}

private fun fmcOpen(key: ByteArray, encrypted: ByteArray): ByteArray? {
    if (key.size != 16 || encrypted.isEmpty() || encrypted.size % 16 != 0) return null
    return try {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(fmcIv))
        val decoded = cipher.doFinal(encrypted)
        if (decoded.size < 4) return null
        val plain = decoded.copyOf(decoded.size - 4)
        val crc = decoded.copyOfRange(decoded.size - 4, decoded.size)
        if (!crc.contentEquals(fmcCrcLe(plain))) null else plain
    } catch (_: Exception) {
        null
    }
}

private fun fmcFrame(c2: Int, payload: ByteArray, key: ByteArray): ByteArray {
    val body = fmcSeal(key, payload)
    val header = byteArrayOf(
        0xF5.toByte(),
        (body.size ushr 8).toByte(), body.size.toByte(),
        0xFF.toByte(), 0xFF.toByte(),
        0x00, 0x01,
        0x00, 0x01,
        (c2 ushr 8).toByte(), c2.toByte()
    )
    return header + body
}

private data class FmcRawFrame(val c1: Int, val c2: Int, val body: ByteArray)

private class FmcFrameParser {
    private var buffer = ByteArray(0)

    @Synchronized
    fun feed(bytes: ByteArray): List<FmcRawFrame> {
        buffer += bytes
        val output = mutableListOf<FmcRawFrame>()
        while (true) {
            val start = buffer.indexOf(0xF5.toByte())
            if (start < 0) {
                buffer = ByteArray(0)
                break
            }
            if (start > 0) buffer = buffer.copyOfRange(start, buffer.size)
            if (buffer.size < 11) break
            val length = ((buffer[1].toInt() and 0xFF) shl 8) or (buffer[2].toInt() and 0xFF)
            val c1 = ((buffer[3].toInt() and 0xFF) shl 8) or (buffer[4].toInt() and 0xFF)
            val c2 = ((buffer[9].toInt() and 0xFF) shl 8) or (buffer[10].toInt() and 0xFF)
            if (length < 0 || length > 4096) {
                buffer = buffer.copyOfRange(1, buffer.size)
                continue
            }
            if (buffer.size < 11 + length) break
            output += FmcRawFrame(c1, c2, buffer.copyOfRange(11, 11 + length))
            buffer = buffer.copyOfRange(11 + length, buffer.size)
        }
        return output
    }
}

internal data class FmcInstalledPackage(val slot: Int, val name: String, val version: Long, val kind: Int, val abiMinor: Int)

internal class FmcKSession private constructor(
    private val link: FmcGattLink,
    private val key: ByteArray
) {
    private val parser = FmcFrameParser()
    private val frames = Channel<Pair<Int, ByteArray>>(Channel.UNLIMITED)
    private val events = Channel<ByteArray>(Channel.UNLIMITED)
    private val requestMutex = Mutex()

    companion object {
        suspend fun open(link: FmcGattLink): FmcKSession {
            val shell = Channel<ByteArray>(Channel.UNLIMITED)
            val ref = AtomicReference<FmcKSession?>(null)
            link.onNotify { uuid, value ->
                when (uuid.uppercase()) {
                    FMC_SHELL_NOTIFY -> shell.trySend(value)
                    FMC_CMD_NOTIFY -> ref.get()?.feed(value)
                }
            }

            var secret: String? = null
            for (attempt in 0 until 3) {
                if (secret != null) break
                link.write(FMC_SHELL_WRITE, "AT GETSECRET\r\n".toByteArray(Charsets.US_ASCII))
                val reply = StringBuilder()
                val deadline = System.currentTimeMillis() + 6_000L
                while (System.currentTimeMillis() < deadline && !reply.contains(",OK") &&
                    !reply.contains(",ERR") && !reply.contains(",FAIL")) {
                    val left = deadline - System.currentTimeMillis()
                    val part = withTimeoutOrNull(left.coerceAtLeast(1L)) { shell.receive() } ?: break
                    reply.append(String(part, Charsets.UTF_8))
                }
                val match = Regex("GETSECRET:([0-9A-Fa-f]{32}),OK").find(reply.toString())
                secret = match?.groupValues?.get(1)
            }
            val secretBytes = secret?.let { runCatching { ByteArray(16) { i -> it.substring(i * 2, i * 2 + 2).toInt(16).toByte() } }.getOrNull() }
                ?: throw IllegalStateException("The watch did not return its K channel secret. Check that Nothing X is paired and the watch firmware supports the FMC channel.")

            val session = FmcKSession(link, secretBytes)
            ref.set(session)
            return session
        }
    }

    @Synchronized
    private fun feed(bytes: ByteArray) {
        parser.feed(bytes).forEach { frame ->
            if (frame.c1 != FMC_SYSTEM) return@forEach
            if (frame.c2 == FMC_EVENT) events.trySend(frame.body)
            else frames.trySend(frame.c2 to frame.body)
        }
    }

    private suspend fun request(opcode: Int, payload: ByteArray, timeoutMs: Long = 6_000L): ByteArray =
        requestMutex.withLock {
            while (frames.tryReceive().isSuccess) { /* discard stale replies */ }
            link.write(FMC_CMD_WRITE, fmcFrame(opcode, payload, key))
            val deadline = System.currentTimeMillis() + timeoutMs
            var response: ByteArray? = null
            while (response == null) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) throw IllegalStateException("Timed out waiting for watch reply to %04X".format(opcode))
                val frame = withTimeoutOrNull(left) { frames.receive() }
                    ?: throw IllegalStateException("Timed out waiting for watch reply to %04X".format(opcode))
                if (frame.first == (opcode or 0xA000)) {
                    response = fmcOpen(key, frame.second)
                }
                // Frames sent by Nothing X are visible to every GATT client but do not decrypt with K.
            }
            response
        }

    suspend fun ping(): Pair<Int, Int> {
        val reply = request(FMC_PING, byteArrayOf(0))
        if (reply.size != 3 || (reply[0].toInt() and 0xFF) != 0) {
            throw IllegalStateException("The watch rejected the FMC app-channel PING")
        }
        return (reply[1].toInt() and 0xFF) to (reply[2].toInt() and 0xFF)
    }

    suspend fun send(data: ByteArray) {
        require(data.isNotEmpty() && data.size <= 128) { "Watch app messages must be 1–128 bytes" }
        val deadline = System.currentTimeMillis() + 10_000L
        var pause = 20L
        while (true) {
            val reply = request(FMC_MSG, byteArrayOf(0xFF.toByte()) + data)
            val status = reply.firstOrNull()?.toInt()?.and(0xFF) ?: 0xFF
            when (status) {
                0 -> return
                7 -> throw IllegalStateException("No compatible watch app is currently running")
                8, 9 -> {
                    if (System.currentTimeMillis() + pause >= deadline) {
                        throw IllegalStateException("The watch app inbox stayed busy or paused")
                    }
                    delay(pause)
                    pause = (pause * 2).coerceAtMost(500L)
                }
                else -> throw IllegalStateException("The watch rejected the app message (status $status)")
            }
        }
    }

    /** Read the watch's installed app headers. This is read-only; it does not install, remove or launch anything. */
    suspend fun listInstalledApps(onFound: (FmcInstalledPackage) -> Unit = {}): List<FmcInstalledPackage> {
        val stub = request(FMC_INFO, byteArrayOf(0xFE.toByte()))
        val stubStatus = stub.firstOrNull()?.toInt()?.and(0xFF)
            ?: throw IllegalStateException("The watch returned an empty INFO response")
        val slotCount = when {
            stubStatus == 1 -> 8 // older stub: INFO for 0xFE is not implemented
            stubStatus != 0 || stub.size !in 6..7 -> throw IllegalStateException("Unexpected stub INFO response: ${stub.joinToString(" ") { "%02X".format(it) }}")
            else -> {
                if (stub.size == 7 && (stub[6].toInt() and 0xFF) != 1) {
                    throw IllegalStateException("This installer supports CMF Watch Pro 2 only; the connected watch reports another model.")
                }
                val version = (stub[1].toLong() and 0xFF) or
                    ((stub[2].toLong() and 0xFF) shl 8) or
                    ((stub[3].toLong() and 0xFF) shl 16) or
                    ((stub[4].toLong() and 0xFF) shl 24)
                when {
                    version >= 29L -> 24 // Watch Pro 2 stub 29 exposes app slots 16..23
                    version >= 8L -> 16
                    else -> 8
                }
            }
        }

        val found = mutableListOf<FmcInstalledPackage>()
        for (slot in 0 until slotCount) {
            val reply = request(FMC_INFO, byteArrayOf(slot.toByte()))
            val status = reply.firstOrNull()?.toInt()?.and(0xFF)
                ?: throw IllegalStateException("Empty INFO response for slot $slot")
            if (status == 7 || (status == 0 && reply.size == 1)) continue // NO_APP / empty slot
            if (status != 0) throw IllegalStateException("INFO slot $slot failed with status $status")
            if (reply.size != 65) throw IllegalStateException("INFO slot $slot returned ${reply.size - 1} header bytes, expected 64")
            val header = reply.copyOfRange(1, reply.size)
            if (!header.copyOfRange(0, 4).contentEquals(byteArrayOf(0x57, 0x50, 0x32, 0x41))) continue // WP2A
            val kind = header[6].toInt() and 0xFF
            if (kind != 0) continue // apps only; do not expose the loader as an app tile
            val rawName = header.copyOfRange(8, 32)
            val end = rawName.indexOf(0.toByte()).let { if (it < 0) rawName.size else it }
            val name = String(rawName, 0, end, Charsets.UTF_8).trim()
            val version = (header[32].toLong() and 0xFF) or
                ((header[33].toLong() and 0xFF) shl 8) or
                ((header[34].toLong() and 0xFF) shl 16) or
                ((header[35].toLong() and 0xFF) shl 24)
            if (name.isNotBlank()) {
                val pkg = FmcInstalledPackage(slot, name, version, kind, header[7].toInt() and 0xFF)
                found += pkg
                onFound(pkg)
            }
        }
        return found
    }

    /** The watch stub's version (1 for a stub that does not answer INFO 0xFE). PUSH needs 8 or later. */
    suspend fun stubVersion(): Long {
        val stub = request(FMC_INFO, byteArrayOf(0xFE.toByte()))
        val status = stub.firstOrNull()?.toInt()?.and(0xFF) ?: return 1L
        if (status == 1) return 1L // pre-versioned stub
        if (status != 0 || stub.size !in 6..7) {
            throw IllegalStateException("Unexpected watch stub version response: ${stub.joinToString(" ") { "%02X".format(it) }}")
        }
        if (stub.size == 7 && (stub[6].toInt() and 0xFF) != 1) {
            throw IllegalStateException("App installation is configured for CMF Watch Pro 2, not this watch model.")
        }
        return (stub[1].toLong() and 0xFF) or ((stub[2].toLong() and 0xFF) shl 8) or
            ((stub[3].toLong() and 0xFF) shl 16) or ((stub[4].toLong() and 0xFF) shl 24)
    }

    /** Install or update a validated WP2A app using the watch stub's documented 0x90A1/0x90A2/0x90A3 protocol. */
    suspend fun installWp2App(fileBytes: ByteArray, onProgress: (Int) -> Unit = {}): FmcInstalledPackage {
        val pkg = Wp2PackageReader.parse(fileBytes)
        val stub = stubVersion()
        val uploadBytes = pkg.bytesForStub(stub)
        val installed = listInstalledApps()
        val slotCount = when {
            stub >= 29L -> 24
            stub >= 8L -> 16
            else -> 8
        }
        val slot = installed.firstOrNull { it.name == pkg.name }?.slot
            ?: (0 until slotCount).firstOrNull { candidate -> installed.none { it.slot == candidate } }
            ?: throw IllegalStateException("All $slotCount app slots are occupied. Delete an unused watch app first.")

        fun le32(value: Long): ByteArray = byteArrayOf(
            value.toByte(), (value ushr 8).toByte(), (value ushr 16).toByte(), (value ushr 24).toByte()
        )

        suspend fun systemCall(opcode: Int, payload: ByteArray): ByteArray {
            val reply = request(opcode, payload, 12_000L)
            val status = reply.firstOrNull()?.toInt()?.and(0xFF)
                ?: throw IllegalStateException("The watch returned an empty install response.")
            if (status != 0) {
                val reason = when (status) {
                    1 -> "bad request or unsupported installer command"
                    2 -> "watch storage I/O error"
                    3 -> "upload sequence mismatch"
                    4 -> "package CRC mismatch"
                    5 -> "watch installer is busy"
                    6 -> "invalid package"
                    7 -> "no compatible app/slot"
                    8 -> "watch app storage is full"
                    9 -> "installation paused"
                    10 -> "watch asked the phone to retry later"
                    else -> "status $status"
                }
                throw IllegalStateException("Watch installation failed: $reason.")
            }
            return reply.copyOfRange(1, reply.size)
        }

        var lastProgress = -1
        fun updateProgress(value: Int) {
            val clamped = value.coerceIn(0, 100)
            if (clamped != lastProgress) {
                lastProgress = clamped
                onProgress(clamped)
            }
        }
        updateProgress(0)
        // BEGIN payload: slot:u8, package length:u32 LE, CRC32:u32 LE.
        val packageCrc = fmcCrc32(uploadBytes)
        systemCall(FMC_INSTALL_BEGIN, byteArrayOf(slot.toByte()) + le32(uploadBytes.size.toLong()) + le32(packageCrc))

        // The WP2 stub accepts up to 128 package bytes per DATA request. The offset is acknowledged each time.
        val maxData = 128
        var offset = 0
        while (offset < uploadBytes.size) {
            val end = minOf(offset + maxData, uploadBytes.size)
            val part = uploadBytes.copyOfRange(offset, end)
            val reply = systemCall(FMC_INSTALL_DATA, le32(offset.toLong()) + part)
            if (reply.size < 4) throw IllegalStateException("The watch returned a short install acknowledgement at byte $offset.")
            val next = (reply[0].toLong() and 0xFF) or ((reply[1].toLong() and 0xFF) shl 8) or
                ((reply[2].toLong() and 0xFF) shl 16) or ((reply[3].toLong() and 0xFF) shl 24)
            if (next != end.toLong()) {
                throw IllegalStateException("The watch expected package byte $next, but the phone sent through byte $end.")
            }
            offset = end
            updateProgress((offset * 99L / uploadBytes.size.coerceAtLeast(1)).toInt())
        }
        systemCall(FMC_INSTALL_END, byteArrayOf(0))

        val verified = listInstalledApps().firstOrNull { it.slot == slot && it.name == pkg.name }
            ?: throw IllegalStateException("The watch accepted the upload but the app did not appear in its installed app list.")
        updateProgress(100)
        return verified
    }

    /**
     * PUSH (0x90A8): writes an app's widget tile record (64 bytes) without the app running.
     * Returns the status (0 ok, 0x0A written less than 60 s ago, 7 no app in that slot, 1 bad request, 2 I/O error)
     * and, for 0x0A, how many milliseconds to wait before trying again.
     */
    suspend fun pushWidget(slot: Int, record: ByteArray): Pair<Int, Long> {
        require(record.size == 64) { "A widget record is 64 bytes" }
        val reply = request(FMC_PUSH, byteArrayOf(slot.toByte(), 0) + record)
        val status = reply.firstOrNull()?.toInt()?.and(0xFF) ?: 0xFF
        val wait = if (status == 0x0A && reply.size >= 5)
            (reply[1].toLong() and 0xFF) or ((reply[2].toLong() and 0xFF) shl 8) or
                ((reply[3].toLong() and 0xFF) shl 16) or ((reply[4].toLong() and 0xFF) shl 24)
        else 0L
        return status to wait
    }

    /** PUSH: kind 0 writes an app's widget record, kind 1 its start note; the same replies as [pushWidget]. */
    suspend fun push(slot: Int, kind: Int, data: ByteArray): Pair<Int, Long> {
        val reply = request(FMC_PUSH, byteArrayOf(slot.toByte(), kind.toByte()) + data)
        val status = reply.firstOrNull()?.toInt()?.and(0xFF) ?: 0xFF
        var wait = 0L
        if (status == 0x0A && reply.size >= 5) for (i in 0 until 4) wait = wait or ((reply[1 + i].toLong() and 0xFF) shl (8 * i))
        return status to wait
    }

    /** Return EVENT's original sequence, originating slot and app payload. */
    suspend fun receive(): Triple<Int, Int, ByteArray> {
        while (true) {
            val body = events.receive()
            val plain = fmcOpen(key, body)
            if (plain != null && plain.size >= 3) {
                return Triple(
                    plain[0].toInt() and 0xFF,
                    plain[1].toInt() and 0xFF,
                    plain.copyOfRange(2, plain.size)
                )
            }
        }
    }
}
