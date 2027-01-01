package com.example

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque
import java.util.zip.CRC32

/**
 * Persistent watch resources. Pack 6 is the shared core typeface, pack 7 is the English dictionary, and pack 8 is
 * one ID-tagged batch containing all six built-in app marks. Additional language packs are installed only when selected.
 */
object LangPacks {
    const val HINDI = 1
    const val ITALIAN = 2
    const val ARABIC = 3
    const val GERMAN = 4
    const val RUSSIAN = 5
    const val CORE_FONT = 6
    const val ENGLISH_PACK = 7
    const val APP_ICONS = 8
    const val FONT_BUNDLE = FontBundle.PACK_ID
    private const val PIECE = 96
    private const val WATCH_LIST_TIMEOUT_MS = 2200L
    private const val MAX_WATCH_LIST_RETRIES = 3

    data class SyncState(
        val syncing: Boolean = false,
        val waitingForWatch: Boolean = false,
        val ready: Boolean = false,
        val percent: Int = 0,
        val label: String = "Not prepared",
        val error: String? = null
    )

    private val _state = MutableStateFlow(SyncState())
    val state: StateFlow<SyncState> = _state.asStateFlow()

    private val files = linkedMapOf(
        CORE_FONT to "packs/core.pack",
        APP_ICONS to "packs/app-icons.pack",
        ENGLISH_PACK to "packs/english.pack",
        HINDI to "packs/hindi.pack",
        ITALIAN to "packs/italian.pack",
        ARABIC to "packs/arabic.pack",
        GERMAN to "packs/german.pack",
        RUSSIAN to "packs/russian.pack"
    )
    private var appContext: Context? = null
    private var plan: LinkedHashMap<Int, ByteArray>? = null
    private val pending = ArrayDeque<Int>()
    private var activeId: Int? = null
    private var activeBytes: ByteArray? = null
    private var activeAcked = 0
    private var activeAttempts = 0
    private var completedBytes = 0
    private var totalBytes = 0
    private var deletingExtras = false
    private var lastFontMode = -1
    private val watchdogHandler = Handler(Looper.getMainLooper())
    private var watchListRetries = 0
    // True from the moment a list request/finalize asks the watch for its verified list until r1q arrives.
    // The timer starts only after the corresponding packet is ACKed by the watch.
    private var watchListAwaitingResponse = false
    private var queryAwaitingAck = false
    private val watchListWatchdog = object : Runnable {
        override fun run() {
            if (!_state.value.syncing || !watchListAwaitingResponse) return
            if (!Replies.isOpen()) {
                onWatchClosed()
                return
            }
            if (watchListRetries >= MAX_WATCH_LIST_RETRIES) {
                watchListAwaitingResponse = false
                queryAwaitingAck = false
                _state.value = _state.value.copy(
                    syncing = false,
                    waitingForWatch = false,
                    ready = false,
                    label = "Watch verification timed out",
                    error = "The watch did not return its installed-resource list. Tap Retry resource sync to check again."
                )
                AppLogger.log("LangPacks", "watch resource-list verification timed out")
                return
            }
            watchListRetries++
            AppLogger.log("LangPacks", "resource verification query retry $watchListRetries")
            queryAwaitingAck = true
            Replies.sendPack(msg(4))
            // Wait for the query packet's ACK before starting another response timeout.
            // A busy message queue must not be mistaken for a missing watch response.
        }
    }

    private fun armWatchListWatchdog() {
        watchdogHandler.removeCallbacks(watchListWatchdog)
        watchdogHandler.postDelayed(watchListWatchdog, WATCH_LIST_TIMEOUT_MS)
    }

    private fun cancelWatchListWatchdog() {
        watchdogHandler.removeCallbacks(watchListWatchdog)
    }

    /** The phone sends one pair-specific font bundle plus the independent app-icon resource. */
    fun wanted(): Set<Int> = setOf(FONT_BUNDLE, APP_ICONS)

    private fun selectedFontPackIds(): Set<Int> = buildSet {
        add(CORE_FONT)
        add(ENGLISH_PACK)
        listOf(RepliesIgnoreConfig.kb1, RepliesIgnoreConfig.kb2).forEach { language ->
            when (language) {
                1 -> add(ARABIC)
                2 -> add(HINDI)
                4 -> add(ITALIAN)
                5 -> add(GERMAN)
                6 -> add(RUSSIAN)
            }
        }
    }

    private fun msg(vararg b: Int) = ByteArray(b.size + 3).also {
        it[0] = 'r'.code.toByte(); it[1] = '1'.code.toByte(); it[2] = 'P'.code.toByte()
        for (i in b.indices) it[3 + i] = b[i].toByte()
    }

    /** Begins a sync after Replies starts, or records that it must be prepared on the next watch launch. */
    fun sync(context: Context? = null) {
        val supplied = context?.applicationContext
        // The queue and this state machine are serialized with watch ACKs; this also preserves K-before-query ordering.
        Replies.dispatch {
            supplied?.let {
                appContext = it
                RepliesIgnoreConfig.loadKeyboards(it)
            }
            cancelWatchListWatchdog()
            watchListRetries = 0
            watchListAwaitingResponse = false
            queryAwaitingAck = false
            plan = null
            pending.clear()
            activeId = null
            activeBytes = null
            activeAcked = 0
            activeAttempts = 0
            completedBytes = 0
            totalBytes = 0
            deletingExtras = false
            lastFontMode = -1
            if (!Replies.isOpen()) {
                _state.value = SyncState(syncing = true, waitingForWatch = true, percent = 0, label = "Open Watch Replies on the watch to prepare resources")
                return@dispatch
            }
            _state.value = SyncState(syncing = true, label = "Checking watch resources…")
            watchListAwaitingResponse = true
            queryAwaitingAck = true
            Replies.sendPack(msg(4))
        }
    }

    fun onWatchClosed() {
        cancelWatchListWatchdog()
        watchListRetries = 0
        watchListAwaitingResponse = false
        queryAwaitingAck = false
        val old = _state.value
        if (old.syncing && !old.ready) {
            _state.value = old.copy(waitingForWatch = true, label = "Waiting for Watch Replies on the watch")
        }
    }

    private fun updateProgress(label: String) {
        val active = activeAcked
        val pct = if (totalBytes <= 0) 99 else ((completedBytes + active).coerceAtMost(totalBytes) * 100 / totalBytes).coerceIn(0, 99)
        _state.value = SyncState(syncing = true, percent = pct, label = label)
    }

    /** Count a piece only after the watch has acknowledged receipt of that exact packet. */
    fun onPacketAck(packet: ByteArray) {
        if (packet.size < 4 || packet[0] != 'r'.code.toByte() || packet[1] != '1'.code.toByte() || packet[2] != 'P'.code.toByte()) return
        val operation = packet[3].toInt() and 0xFF
        // Query packets have no pack ID. A query's ACK is the point from which it is fair to
        // expect the watch's r1q response; if r1q arrived before the ACK, onList already cleared
        // watchListAwaitingResponse and no stale watchdog is armed.
        if (operation == 4) {
            if (queryAwaitingAck) {
                queryAwaitingAck = false
                if (watchListAwaitingResponse) armWatchListWatchdog()
            }
            return
        }
        val id = packet.getOrNull(4)?.toInt()?.and(0xFF) ?: return
        when (operation) {
            1 -> {
                if (packet.size < 8 || activeId != id) return
                activeAcked = (activeAcked + packet.size - 7).coerceAtMost(activeBytes?.size ?: 0)
                updateProgress("Installing ${resourceLabel(id)}…")
            }
            2 -> {
                // The watch normally answers END with a fresh verified pack list. If that reply is
                // dropped, query it again instead of leaving the Android tile in Loading forever.
                if (activeId == id && watchListAwaitingResponse) {
                    watchListRetries = 0
                    armWatchListWatchdog()
                }
            }
        }
    }

    /** Watch reply: `r1q n (id version)*`. A pack is complete only when this list confirms its version. */
    fun onList(context: Context, d: ByteArray) {
        appContext = context.applicationContext
        if (!Replies.isOpen()) { onWatchClosed(); return }
        // A duplicate list from an old query is not proof that the pack currently being written
        // has been finalized. Its DATA packets must all be ACKed before a list can verify it.
        if (activeId != null && activeAcked < (activeBytes?.size ?: 0)) {
            AppLogger.log("LangPacks", "ignored resource list received before active pack data was fully acknowledged")
            return
        }
        // A late response makes any not-yet-sent retry redundant. This prevents a stale query
        // from interrupting the next pack's ordered BEGIN/DATA/END sequence.
        Replies.cancelQueuedPackQueries()
        cancelWatchListWatchdog()
        watchListRetries = 0
        watchListAwaitingResponse = false
        queryAwaitingAck = false
        val n = if (d.size > 3) d[3].toInt() and 0xFF else 0
        val have = HashMap<Int, Int>()
        for (i in 0 until n) {
            val at = 4 + 2 * i
            if (at + 1 < d.size) have[d[at].toInt() and 0xFF] = d[at + 1].toInt() and 0xFF
        }
        // Newer watch builds append a diagnostic byte without changing the original r1q list.
        // Older watches omit it, so they remain fully compatible with this phone app.
        val fontMode = d.getOrNull(4 + 2 * n)?.toInt()?.and(0xFF) ?: 0
        if (fontMode in 1..2 && fontMode != lastFontMode) {
            val detail = if (fontMode == 2) {
                "Watch Replies preloaded the selected font bundle into PSRAM"
            } else {
                "Watch Replies verified the selected font bundle but is using storage reads (PSRAM unavailable or too small)"
            }
            AppLogger.log("LangPacks", detail)
            lastFontMode = fontMode
        }

        if (plan == null) {
            val loaded = linkedMapOf<Int, ByteArray>()
            try {
                // Read and validate only the two selected keyboard resources, then combine them
                // with the shared Latin typeface and English dictionary into one watch transfer.
                val selected = linkedMapOf<Int, ByteArray>()
                for (id in selectedFontPackIds().sorted()) {
                    val asset = files[id] ?: error("No phone resource is registered for pack $id")
                    val data = context.assets.open(asset).use { it.readBytes() }
                    if (!validatePack(data, id)) error("The $asset font file is invalid")
                    selected[id] = data
                }
                val iconsAsset = files.getValue(APP_ICONS)
                val icons = context.assets.open(iconsAsset).use { it.readBytes() }
                if (!validatePack(icons, APP_ICONS)) error("The $iconsAsset file is invalid")
                loaded[FONT_BUNDLE] = FontBundle.encode(selected)
                loaded[APP_ICONS] = icons
            } catch (e: Exception) {
                AppLogger.logError("LangPacks", "prepare selected-language bundle", e)
                _state.value = SyncState(
                    syncing = false,
                    percent = 0,
                    label = "Font bundle unavailable",
                    error = e.message ?: "Could not prepare the selected keyboard languages"
                )
                cancelWatchListWatchdog()
                watchListAwaitingResponse = false
                queryAwaitingAck = false
                return
            }
            plan = loaded
            val missing = loaded.filter { (id, data) -> have[id] != (data[4].toInt() and 0xFF) }
            totalBytes = missing.values.sumOf { it.size }
            completedBytes = 0
            pending.clear()
            missing.keys.forEach { pending.addLast(it) }
            // Tell the watch the transfer size before the first chunk arrives; its loading screen uses this same total.
            Replies.sendPack(msg(6, totalBytes and 0xFF, (totalBytes shr 8) and 0xFF, (totalBytes shr 16) and 0xFF, (totalBytes shr 24) and 0xFF))
            AppLogger.log("LangPacks", "need ${missing.size} resource pack(s), $totalBytes bytes")
        } else if (activeId != null) {
            val id = activeId!!
            val expected = activeBytes?.getOrNull(4)?.toInt()?.and(0xFF)
            if (expected != null && have[id] == expected) {
                completedBytes = (completedBytes + (activeBytes?.size ?: 0)).coerceAtMost(totalBytes)
                activeId = null
                activeBytes = null
                activeAcked = 0
                activeAttempts = 0
            } else {
                if (activeAttempts >= 2) {
                    _state.value = SyncState(syncing = false, percent = (completedBytes * 100 / totalBytes.coerceAtLeast(1)).coerceIn(0, 99), label = "Resource transfer failed", error = "The watch did not verify pack $id. Reopen Watch Replies to retry.")
                    cancelWatchListWatchdog()
                    watchListAwaitingResponse = false
                    queryAwaitingAck = false
                    AppLogger.log("LangPacks", "pack $id failed verification after 3 attempts")
                    return
                }
                activeAttempts++
                activeAcked = 0
                updateProgress("Retrying ${files[id]?.substringAfterLast('/')?.removeSuffix(".pack") ?: "resource"}…")
                sendActive()
                return
            }
        }

        if (activeId == null && pending.isNotEmpty()) {
            val id = pending.removeFirst()
            activeId = id
            activeBytes = plan?.get(id)
            activeAcked = 0
            activeAttempts = 0
            sendActive()
            val label = if (id == CORE_FONT) "Installing core font…" else "Installing ${resourceLabel(id)}…"
            updateProgress(label)
            return
        }

        if (activeId == null && pending.isEmpty()) {
            if (!deletingExtras) {
                deletingExtras = true
                val keep = wanted()
                have.keys.filter { it !in keep }.forEach { extra -> Replies.sendPack(msg(3, extra)) }
            }
            cancelWatchListWatchdog()
            watchListAwaitingResponse = false
            queryAwaitingAck = false
            _state.value = SyncState(syncing = false, waitingForWatch = false, ready = true, percent = 100, label = "All watch resources are ready")
            AppLogger.log("LangPacks", "all required watch resources verified")
        }
    }

    private fun resourceLabel(id: Int): String = when (id) {
        FONT_BUNDLE -> "selected fonts"
        CORE_FONT -> "core font"
        APP_ICONS -> "app icons"
        else -> files[id]?.substringAfterLast('/')?.removeSuffix(".pack") ?: "resource"
    }

    /** Validate the complete on-phone resource before sending it. The watch repeats these checks after storage. */
    private fun validatePack(data: ByteArray, id: Int): Boolean {
        if (id == FONT_BUNDLE) return FontBundle.validate(data)
        if (id == APP_ICONS) return validateAppIcons(data)
        val v1 = id == HINDI || id == CORE_FONT
        val header = if (v1) 7 else 11
        val magic = if (v1) "WRP1" else "WRP2"
        if (data.size < header || !data.copyOfRange(0, 4).contentEquals(magic.toByteArray()) ||
            (data[5].toInt() and 0xFF) != id || (data[4].toInt() and 0xFF) == 0) return false
        val count = data[6].toInt() and 0xFF
        // Pack 7 is intentionally word-only: ASCII glyphs remain in core.pack.
        if ((count == 0 && id != ENGLISH_PACK) || (count != 0 && id == ENGLISH_PACK) || count > 142 || data.size < header + count * 9) return false
        val bitBytes = if (v1) -1 else u16(data, 7)
        val wordBytes = if (v1) 0 else u16(data, 9)
        val payloadAt = header + count * 9
        var previous = -1
        var maxBitmapEnd = 0
        for (i in 0 until count) {
            val at = header + i * 9
            val cp = u16(data, at)
            val width = data[at + 5].toInt() and 0xFF
            val height = data[at + 6].toInt() and 0xFF
            val offset = u16(data, at + 7)
            val length = (width * height + 3) / 4
            if (cp <= previous || length > 224 || offset + length > 0xFFFF) return false
            previous = cp
            maxBitmapEnd = maxOf(maxBitmapEnd, offset + length)
        }
        return if (v1) {
            payloadAt + maxBitmapEnd == data.size
        } else {
            maxBitmapEnd <= bitBytes && payloadAt + bitBytes + wordBytes == data.size
        }
    }

    /** ICN1 contains exactly six app-ID-tagged 64x64 palette/RLE images in one acknowledged transfer. */
    private fun validateAppIcons(data: ByteArray): Boolean {
        if (data.size < 16 || !data.copyOfRange(0, 4).contentEquals(byteArrayOf(73, 67, 78, 49)) ||
            (data[4].toInt() and 0xFF) != 1 || (data[5].toInt() and 0xFF) != 6 || data[6] != 0.toByte() || data[7] != 0.toByte()) return false
        val payloadLength = u32(data, 8)
        val expectedCrc = u32(data, 12)
        if (payloadLength <= 0 || payloadLength != data.size.toLong() - 16L) return false
        val crc = CRC32().apply { update(data, 16, payloadLength.toInt()) }.value
        if (crc != expectedCrc) return false

        var at = 16
        var seen = 0
        repeat(6) {
            if (at + 4 > data.size) return false
            val id = data[at].toInt() and 0xFF
            val paletteCount = data[at + 1].toInt() and 0xFF
            val dataLength = u16(data, at + 2)
            if (id !in 1..6 || paletteCount !in 1..64 || dataLength !in 1..1600 || (seen and (1 shl (id - 1))) != 0) return false
            val dataAt = at + 4 + paletteCount * 2
            val end = dataAt + dataLength
            if (end > data.size) return false

            var rowAt = dataAt
            repeat(64) {
                if (rowAt >= end) return false
                val runs = data[rowAt].toInt() and 0xFF
                rowAt++
                if (runs !in 1..64) return false
                val encodedBytes = (3 * runs + 1) / 2
                if (rowAt + encodedBytes > end) return false
                var width = 0
                for (run in 0 until runs) {
                    val index = rowAt + run * 3 / 2
                    val a = data[index].toInt() and 0xFF
                    val b = data[index + 1].toInt() and 0xFF
                    val packed = if (run % 2 == 0) (a shl 4) or (b ushr 4) else ((a and 15) shl 8) or b
                    val length = (packed ushr 6) + 1
                    val color = packed and 63
                    if (color >= paletteCount) return false
                    width += length
                    if (width > 64) return false
                }
                if (width != 64) return false
                rowAt += encodedBytes
            }
            if (rowAt != end) return false
            seen = seen or (1 shl (id - 1))
            at = end
        }
        return seen == 0x3F && at == data.size
    }

    private fun u32(data: ByteArray, at: Int): Long =
        (data[at].toLong() and 0xFFL) or ((data[at + 1].toLong() and 0xFFL) shl 8) or
            ((data[at + 2].toLong() and 0xFFL) shl 16) or ((data[at + 3].toLong() and 0xFFL) shl 24)

    private fun u16(data: ByteArray, at: Int): Int =
        (data[at].toInt() and 0xFF) or ((data[at + 1].toInt() and 0xFF) shl 8)

    fun isResourcePacket(packet: ByteArray?): Boolean =
        packet != null && packet.size >= 4 && packet[0] == 'r'.code.toByte() && packet[1] == '1'.code.toByte() && packet[2] == 'P'.code.toByte()

    /** A transport timeout/rejection must be visible; never leave the launcher stuck at a fake percentage. */
    fun onTransportFailure(packet: ByteArray?, reason: String) {
        if (!isResourcePacket(packet)) return
        cancelWatchListWatchdog()
        watchListRetries = 0
        watchListAwaitingResponse = false
        queryAwaitingAck = false
        val old = _state.value
        if (old.syncing) {
            _state.value = old.copy(syncing = false, waitingForWatch = false, ready = false,
                label = "Resource transfer failed", error = reason)
        }
    }

    private fun sendActive() {
        val id = activeId ?: return
        val file = activeBytes ?: return
        Replies.sendPack(msg(0, id))
        var at = 0
        var seq = 0
        while (at < file.size) {
            val end = minOf(at + PIECE, file.size)
            Replies.sendPack(msg(1, id, seq and 0xFF, (seq shr 8) and 0xFF) + file.copyOfRange(at, end))
            at = end
            seq++
        }
        // The watch emits a fresh verified pack list after END. Mark it pending before queueing
        // END so a fast r1q arriving before the transport ACK cannot leave a stale timeout behind.
        watchListAwaitingResponse = true
        Replies.sendPack(msg(2, id, file.size and 0xFF, (file.size shr 8) and 0xFF, (file.size shr 16) and 0xFF, (file.size shr 24) and 0xFF))
    }
}
