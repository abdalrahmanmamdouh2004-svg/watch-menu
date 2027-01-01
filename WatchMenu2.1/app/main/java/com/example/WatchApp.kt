package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap

/** Connection state shared with the Home and Watch pages. */
object WatchAppState {
    /** The "Watch Music" app is open on the watch right now. */
    val open = MutableStateFlow(false)
    val status = MutableStateFlow("")
}

/** The colours of a song's pill on the watch. */
object WatchArt {
    /** A dark colour and a bright one (both RGB565) from a cover. */
    fun gradient(src: Bitmap): Pair<Int, Int> {
        val small = Bitmap.createScaledBitmap(src, 16, 16, true)
        val hsv = FloatArray(3)
        var r = 0L; var g = 0L; var b = 0L
        var bestScore = -1f
        var bright = 0
        for (y in 0 until 16) for (x in 0 until 16) {
            val c = small.getPixel(x, y)
            r += Color.red(c); g += Color.green(c); b += Color.blue(c)
            Color.colorToHSV(c, hsv)
            val score = hsv[1] * hsv[2]
            if (score > bestScore) { bestScore = score; bright = c }
        }
        val avg = Color.rgb((r / 256).toInt(), (g / 256).toInt(), (b / 256).toInt())
        val a = FloatArray(3)
        Color.colorToHSV(avg, a)
        val dark = Color.HSVToColor(floatArrayOf(a[0], minOf(1f, a[1] + 0.1f), a[2] * 0.35f))
        Color.colorToHSV(bright, hsv)
        val vivid = Color.HSVToColor(floatArrayOf(hsv[0], hsv[1].coerceIn(0.45f, 1f), hsv[2].coerceIn(0.6f, 0.9f)))
        return rgb565(dark) to rgb565(vivid)
    }

    /** The cover's four quarters (top-left, top-right, bottom-left, bottom-right), each as its average colour (RGB565). */
    fun quarters(src: Bitmap): IntArray {
        val small = Bitmap.createScaledBitmap(src, 16, 16, true)
        val out = IntArray(4)
        for (q in 0 until 4) {
            val x0 = (q % 2) * 8
            val y0 = (q / 2) * 8
            var r = 0; var g = 0; var b = 0
            for (y in y0 until y0 + 8) for (x in x0 until x0 + 8) {
                val c = small.getPixel(x, y)
                r += Color.red(c); g += Color.green(c); b += Color.blue(c)
            }
            out[q] = rgb565(Color.rgb(r / 64, g / 64, b / 64))
        }
        return out
    }

    /** For a song without a cover: the two name colours in the four quarters. */
    fun fallbackQuarters(c: Pair<Int, Int>): IntArray = intArrayOf(c.first, c.second, c.second, c.first)

    /** For a song without a cover: colours from its name. */
    fun fallback(title: String): Pair<Int, Int> {
        val hue = ((title.hashCode() and 0x7FFFFFFF) % 360).toFloat()
        return rgb565(Color.HSVToColor(floatArrayOf(hue, 0.6f, 0.3f))) to
            rgb565(Color.HSVToColor(floatArrayOf((hue + 30f) % 360f, 0.8f, 0.85f)))
    }

    private fun rgb565(c: Int): Int = ((Color.red(c) shr 3) shl 11) or ((Color.green(c) shr 2) shl 5) or (Color.blue(c) shr 3)
}

/**
 * Talks to the "Watch Music" app on the watch (wp2-apps ABI 1.1 host channel).
 * Frames: 0x90A5 MSG phone -> app (acked), 0xB0A6 EVENT app -> phone, 0x90A7 PING.
 * The message formats are listed at the top of watch-music/src/model.rs.
 */
object WatchApp {
    private const val MSG = 0x90A5
    private const val PING = 0x90A7
    private const val MAX_TRACKS = 50
    private const val TEXT_BYTES = 40
    /** 7 bytes of header and 6 per rectangle fit the watch app's 128-byte messages. */
    private const val RECTS_PER_MESSAGE = 20
    /** The sizes of a real picture on the watch (photo.rs), and how much of it one message carries. */
    private const val PHOTO_EDGE = 88
    private const val PHOTO_WIDE_W = 128
    private const val PHOTO_WIDE_H = 72
    private const val PHOTO_BYTES_PER_MESSAGE = 119
    /** The big square the player shows (photo.rs `ART`, `ART_BYTES`). */
    private const val PHOTO_ART = 112
    private const val PHOTO_ART_WIDE_W = 144
    private const val PHOTO_ART_WIDE_H = 80
    private const val PHOTO_ART_TALL_W = 64
    private const val PHOTO_ART_TALL_H = 112
    private const val PHOTO_ART_BYTES = 1100
    private const val MODE_EXTERNAL = 2
    private const val MODE_CUSTOM = 3
    private const val MODE_HISTORY = 4
    private val HISTORY_GROUP = MenuGroup(id = "history", type = GroupType.MUSIC, name = "History")
    private const val MODE_NONE = 0xFF
    /** messages in flight at once; the watch app's inbox holds 4 */
    private const val WINDOW = 3
    /** how long an unacknowledged message waits before it is sent again */
    private const val ACK_MS = 1200L

    private val handler = Handler(Looper.getMainLooper())
    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var app: Context
    private var started = false

    /** Current watch category: -1 Home, 0 Music, 1 Podcasts, 2 external controls, 3 Custom. */
    private var mode = -1
    private var tracks: List<MenuItem> = emptyList()
    private var current = -1
    private var currentMode = -2
    private var playing = false
    private var wasConnected = false
    private var seenEpoch = -1
    private var helloSeen = false
    private var lastHelloAt = 0L
    /** bumped whenever the list or the link changes: work started before that is dropped */
    private var gen = 0
    private var lastProgress = 0L
    /** Palette identity/cache for the generic live media session. */
    private var externalColourIdentity: String? = null
    private var externalColourSignature: String? = null
    private var externalColourPending: String? = null
    /** What picture of Control Media the watch already got, and the one being made. */
    private var extPicSent: String? = null
    private var extPicPending: String? = null
    /** Last external X state sent to the watch; unchanged snapshots must not redraw its player controls. */
    private var lastExternalInfoSignature: String? = null
    /** What the watch's heart last showed (song and saved state); cleared whenever the watch asks again, so it is sent again. */
    private var lastSavedSignature: String? = null
    /** Title and artist of the live Control media session: the song on the watch's player in that mode. */
    private var externalSong: Pair<String, String>? = null
    private var externalShareUrl: String = ""
    private var externalPackageName: String = ""
    private var externalRawIdentity: String? = null
    private var externalResolvedIdentity: String? = null
    private var externalResolvedSong: Pair<String, String>? = null
    /** Following the phone's player while the watch is open (see [followLive]). */
    private val follow = LiveFollow()
    private val homeStart = PlaybackStart()
    private var lastFollow = 0L
    private var openedAt = 0L
    private var lastAskAt = 0L
    private var asked = 0
    /** the watch was told to leave its Music / Podcast player: the row it showed no longer plays */
    private var rowStale = false
    /** a message was lost: what the watch shows may be behind */
    private var needsResync = false

    private val imageBytes = ConcurrentHashMap<String, ByteArray>()
    /** The small cover pictures the watch's list shows next to a song (RGB565, row by row), by song and size. */
    private val thumbs = ConcurrentHashMap<String, IntArray>()
    private val gradients = ConcurrentHashMap<String, Pair<Int, Int>>()
    private val quarters = ConcurrentHashMap<String, IntArray>()
    /** Watch's persistent art index: stable artwork ID -> CRC-32 reported by the watch. */
    private val watchArtChecksums = HashMap<Long, Long>()
    private val artSyncPending = HashMap<Long, Long>()
    private var artManifestParts: Array<Map<Long, Long>?>? = null
    private var artManifestTotal = 0
    private var artManifestReady = false
    private var artSyncJob: Job? = null
    private val netLimit = Semaphore(4)
    /** The picture size the watch app asks for; covers are prepared in it ahead of time. */
    private const val COVER_EDGE = 44
    /** The song whose cover the watch asked for last. */
    private var coverWanted = -1
    private val colourSent = HashSet<Int>()
    private var colourPending = false

    // up to WINDOW messages in flight, oldest first; acks come back in the same order
    private val out = ArrayDeque<ByteArray>()
    private val window = ArrayDeque<ByteArray>()
    private var tries = 0
    private var retrying = false
    private val timeout = Runnable { onTimeout() }

    private fun prefs() = app.getSharedPreferences("watch_app", Context.MODE_PRIVATE)

    /** Safe to call more than once. Starts the polling loop. */
    fun start(ctx: Context) {
        app = ctx.applicationContext
        MenuStore.init(app)
        SavedSongs.init(app)
        if (started) return
        started = true
        // The Watch Music bridge is a permanent core service in this release.
        prefs().edit().putBoolean("enabled", true).apply()
        handler.post(poll)
        prepareCovers()
    }

    /** Refresh category availability and the currently-open list from the phone's saved groups. */
    fun refreshCatalog(ctx: Context) {
        start(ctx)
        MenuStore.reload(app)
        prefs().edit().putInt("version", (prefs().getInt("version", 0) + 1) and 0xFF).apply()
        if (!WatchAppState.open.value) {
            WatchAppState.status.value = "Open Watch Music to refresh"
            return
        }
        gen++
        clearQueue()
        colourSent.clear()
        enqueue(byteArrayOf('R'.code.toByte(), catalogFlags().toByte()))
        when (mode) {
            0, 1, MODE_CUSTOM, MODE_HISTORY, 5 -> {
                refreshList()
                sendCurrentList(clearFirst = false)
            }
            MODE_EXTERNAL -> sendExternalSnapshot()
            else -> WatchAppState.status.value = "Watch categories refreshed"
        }
    }

    /** The watch-side Home page uses these bits to show only categories with actual entries. */
    private fun catalogFlags(): Int {
        MenuStore.init(app)
        val groups = MenuStore.groups.value
        var flags = 0
        if (groups.any { it.type == GroupType.MUSIC && it.items.isNotEmpty() }) flags = flags or 0x01
        if (groups.any { it.type == GroupType.PODCAST && it.items.isNotEmpty() }) flags = flags or 0x02
        if (groups.any { it.type == GroupType.CUSTOM && it.items.isNotEmpty() }) flags = flags or 0x04
        if (History.count(app) > 0) flags = flags or 0x20
        val live = MediaMenuService.instance?.watchAppMediaSnapshot()
        if (live != null && live.title.isNotBlank() && !live.title.equals("Nothing playing", true)) flags = flags or 0x08
        return flags
    }

    private fun version() = prefs().getInt("version", 0) and 0xFF

    // ---- polling ----

    private val poll = object : Runnable {
        override fun run() {
            val linked = WatchLink.connectedNow()
            val epoch = WatchLink.epoch
            // a link that dropped and came back between two polls is a new session too
            if ((wasConnected && !linked) || (linked && epoch != seenEpoch)) reset()
            seenEpoch = epoch
            wasConnected = linked
            // While sound streams every ping takes a turn on the link (one request at a time) and so delays a block.
            // A watch that pushes its own requests (the stop press) needs none; one that does not still gets one a second.
            val pingNow = !audioActive || (!FmcSharedConnection.pushSeen && ++audioPingTick % 4 == 0)
            if (linked && pingNow) WatchLink.appFrame(PING, byteArrayOf(0))
            // Watch Remote open: poll fast too. Without the stub's push ("kick") the watch only hands over a key press
            // in reply to a host frame, so a 1.5 s poll meant presses queued up (outbox 4) and arrived late or not at all.
            // ...but once the watch has been seen pushing on its own, fast polling only competes with the presses.
            val remoteFast = Remote.watchOpen.value && !FmcSharedConnection.pushSeen
            // a watch that does not push its requests hands them over with a ping: ask often while a list is loading
            val listFast = WatchAppState.open.value && inList() && window.isEmpty() &&
                SystemClock.elapsedRealtime() < boostUntil && FmcSharedConnection.isConnected() && !FmcSharedConnection.pushSeen
            handler.postDelayed(this, if (remoteFast || listFast) 120L else if (WatchAppState.open.value) 250L else 1500L)
            if (WatchAppState.open.value && mode >= 0 && System.currentTimeMillis() - lastProgress > 2000) {
                lastProgress = System.currentTimeMillis()
                sendProgress()
            }
            if (WatchAppState.open.value && SystemClock.elapsedRealtime() - lastFollow >= 750L) {
                lastFollow = SystemClock.elapsedRealtime()
                followLive()
            }
        }
    }

    /**
     * About every second while the watch is open: whatever the player moves to on its own reaches the watch, whether or
     * not the player or Android announced it.
     */
    private fun followLive() {
        val now = SystemClock.elapsedRealtime()
        if (!helloSeen) {
            // the watch is open but this app does not know which screen it shows (restarted, link dropped): ask
            if (asked < 3 && now - openedAt > 4000L && now - lastAskAt > 5000L) {
                asked++
                lastAskAt = now
                enqueue(byteArrayOf('A'.code.toByte()))
            }
            return
        }
        val live = liveTrack()
        val isPlaying = live?.playing == true
        // paused or resumed on the phone: tell the watch (not right after its own button, while the player catches up)
        if (inList() && live != null && live.playing != playing && now - toggledAt > 1500L) {
            playing = live.playing
            enqueue(byteArrayOf('S'.code.toByte(), if (playing) 1 else 0))
        }
        when {
            mode == -1 -> if (homeStart.started(isPlaying, now)) enqueue(byteArrayOf('E'.code.toByte()))
            mode == MODE_EXTERNAL -> {
                val identity = live?.let { "${it.packageName}\u0000${it.title}\u0000${it.artist}" }
                if (identity != null && (identity != externalRawIdentity || live.playing != playing)) sendExternalSnapshot()
            }
            inList() && current in tracks.indices -> {
                if (needsResync) {
                    needsResync = false
                    if (rowStale) {
                        rowStale = false
                        follow.reset()
                    } else {
                        enqueue(rowMessage(current))
                        sendNowPlaying()
                        sendCurrentColours()
                    }
                }
                if (live != null && isPlaying && !rowStale && follow.moved(live.title, rowMatches(current, live.title), now)) {
                    followTo(live.title)
                }
            }
        }
    }

    /** The player's track, or null when there is none worth showing. */
    private fun liveTrack(): WatchAppMediaSnapshot? = MediaMenuService.instance?.watchAppMediaSnapshot()
        ?.takeIf { it.title.isNotBlank() && !it.title.equals("Nothing playing", true) }

    private fun rowMatches(index: Int, title: String): Boolean {
        val item = tracks.getOrNull(index) ?: return false
        val texts = rowTexts(item)
        if (mode == 1) return TrackMatch.close(title, texts.first)
        return TrackMatch.close(title, texts.first) || TrackMatch.close(title, item.name) ||
            TrackMatch.exact(title, texts.second)
    }

    /**
     * The player moved on while the watch shows a Music / Podcast row. Another saved song or an episode of a saved
     * show keeps the watch on its player with the new name and colours; anything else opens Control media.
     */
    private fun followTo(title: String) {
        MenuStore.init(app)
        refreshList()
        if (mode == 1) {
            val order = listOf(current) + tracks.indices.filter { it != current }
            val found = order.firstOrNull { i ->
                val show = tracks.getOrNull(i)?.let { freshShow(it) } ?: return@firstOrNull false
                PodcastFeed.decodeEpisodes(show.podcastEpisodes).any { TrackMatch.exact(title, it.title) }
            } ?: current.takeIf { rowMatches(it, title) }
            if (found != null && showEpisode(found, title)) return
        } else {
            val found = tracks.indices.firstOrNull { TrackMatch.exact(title, rowTexts(tracks[it]).first) }
                ?: current.takeIf { rowMatches(it, title) }
                ?: tracks.indices.firstOrNull { rowMatches(it, title) }
            if (found != null) {
                if (found != current) {
                    current = found
                    rememberWatchSelection(found)
                    playing = true
                    enqueueFirst(listOf(byteArrayOf('N'.code.toByte(), found.toByte(), 1)))
                    sendCurrentColours(jumpQueue = false)
                    sendSaved()
                    handler.postDelayed({ sendProgress() }, 600)
                }
                return
            }
        }
        // ignored by the watch when it is on the list rather than the player
        rowStale = true
        enqueue(byteArrayOf('E'.code.toByte()))
        AppLogger.log("WatchApp", "the player moved to '${title.take(40)}', which is not saved: opening Control media")
    }

    /** Puts the episode [title] on podcast row [index] of the watch. False if the show could not be moved to it. */
    private fun showEpisode(index: Int, title: String): Boolean {
        val show = tracks.getOrNull(index)?.let { freshShow(it) } ?: return false
        val episodes = PodcastFeed.decodeEpisodes(show.podcastEpisodes)
        val at = episodes.indexOfFirst { TrackMatch.exact(title, it.title) }
        if (at >= 0) {
            val episode = episodes[at]
            MenuStore.update(app) { list ->
                list.map { g ->
                    g.copy(items = g.items.map {
                        if (it.id != show.id || it.podcastIndex == at) it else it.copy(
                            episode = episode.title, podcastIndex = at,
                            podcastCurrentUrl = episode.link.ifBlank { episode.audioUrl },
                            podcastPositionMs = 0L, podcastDurationMs = 0L
                        )
                    })
                }
            }
            PodcastPlayback.setActiveIfChanged(app, show.id)
            refreshList()
        }
        if (index !in tracks.indices || !rowMatches(index, title)) return false
        current = index
        rememberWatchSelection(index)
        playing = true
        enqueueFirst(listOf(rowMessage(index), byteArrayOf('N'.code.toByte(), index.toByte(), 1)))
        sendSaved()
        colourSent.remove(index)
        startCovers()
        handler.postDelayed({ sendProgress() }, 600)
        return true
    }

    /** A message did not arrive: forget what was "already sent", so it goes again. */
    private fun dropAndForget() {
        // a lost "open Control media" on the start screen is tried again
        val lostStart = mode == -1 && (window + out).any { it.firstOrNull() == 'E'.code.toByte() }
        clearQueue()
        if (lostStart) homeStart.seed(false, SystemClock.elapsedRealtime())
        lastExternalInfoSignature = null
        lastSavedSignature = null
        externalColourIdentity = null
        externalColourSignature = null
        externalColourPending = null
        extPicSent = null
        extPicPending = null
        colourSent.clear()
        needsResync = true
    }

    private fun clearQueue() {
        // what is dropped here must be sent again: Control media's picture and colours
        extPicSent = null
        externalColourIdentity = null
        externalColourSignature = null
        out.clear()
        window.clear()
        artSyncJob?.cancel()
        artSyncJob = null
        artSyncPending.clear()
        artManifestParts = null
        artManifestTotal = 0
        artManifestReady = false
        watchArtChecksums.clear()
        tries = 0
        retrying = false
        handler.removeCallbacks(timeout)
    }

    private fun reset() {
        // A BLE reconnect is not the same as the person closing Watch Music. Keep the current
        // watch page and its mode alive across a short link generation change; the next poll
        // will resume its snapshots as soon as the transport is back.
        val keepOpenPage = WatchAppState.open.value && mode >= 0
        gen++
        clearQueue()
        if (!keepOpenPage) {
            mode = -1
            current = -1
            currentMode = -2
            tracks = emptyList()
            helloSeen = false
        } else {
            lastProgress = 0L
        }
        lastExternalInfoSignature = null
        lastSavedSignature = null
        externalColourIdentity = null
        externalColourSignature = null
        externalColourPending = null
    }

    // ---- frames from WatchLink ----

    fun onPing(p: ByteArray) {
        if (p.size < 3) return
        if (Remote.onPing(p)) return // the Watch Remote app is the one running
        if (Replies.onPing(p)) return // the Watch Replies app is the one running
        onMain { musicPing(p) }
    }

    private fun musicPing(p: ByteArray) {
        val slot = p[1].toInt() and 0xFF
        val flags = p[2].toInt() and 0xFF
        val open = slot != 0xFF && (flags and 1) != 0
        if (open == WatchAppState.open.value) return
        if (open) {
            markOpen()
        } else {
            // a ping that was answered just before the app started must not close an app that already said hello
            if (SystemClock.elapsedRealtime() - lastHelloAt < 2500L) return
            WatchAppState.open.value = false
            mode = -1
            current = -1
            helloSeen = false
            gen++
            clearQueue()
            AudioStream.stop()
            WatchAppState.status.value = ""
        }
    }

    /**
     * The watch app is open. Its own hello proves that as well as the slower ping does, and it can arrive first:
     * state that the hello already set up (restored song, list) must survive the ping catching up.
     */
    private fun markOpen() {
        if (WatchAppState.open.value) return
        WatchAppState.open.value = true
        openedAt = SystemClock.elapsedRealtime()
        asked = 0
        if (helloSeen) return
        mode = -1
        current = -1
        WatchAppState.status.value = "Watch app open"
    }

    fun onAck(p: ByteArray) {
        if (Replies.onAck(p)) return // it is for the Watch Replies app
        onMain { musicAck(p) }
    }

    private fun musicAck(p: ByteArray) {
        if (window.isEmpty()) return
        when (if (p.isNotEmpty()) p[0].toInt() and 0xFF else 0) {
            0 -> {
                handler.removeCallbacks(timeout)
                window.removeFirst()
                tries = 0
                if (window.isNotEmpty()) handler.postDelayed(timeout, ACK_MS)
                pump()
            }
            8, 9 -> { // inbox full or a popup covers the app: send the window again shortly
                handler.removeCallbacks(timeout)
                if (retrying) return
                if (++tries > 60) { dropAndForget(); return }
                retrying = true
                handler.postDelayed({ retrying = false; resendWindow() }, 70)
            }
            else -> dropAndForget() // no app / bad request
        }
    }

    fun onEvent(p: ByteArray) {
        if (p.size < 3) return
        val d = p.copyOfRange(2, p.size)
        if (d.size >= 3 && d[0] == 'c'.code.toByte() && d[1] == '1'.code.toByte()) {
            Remote.onEvent(p[1].toInt() and 0xFF, d) // Watch Remote (the separate app)
            return
        }
        if (d.size >= 3 && d[0] == 'r'.code.toByte() && d[1] == '1'.code.toByte()) {
            Remote.otherAppHello()
            Replies.onEvent(p[1].toInt() and 0xFF, d) // Watch Replies (the separate app)
            return
        }
        onMain { musicEvent(p, d) }
    }

    private fun musicEvent(p: ByteArray, d: ByteArray) {
        when (d[0].toInt().toChar()) {
            'z' -> receiveArtManifest(d)
            'w' -> receiveArtStored(d)
            'h' -> if (d.size >= 3) { Remote.otherAppHello(); Replies.musicHello(p[1].toInt() and 0xFF); onHello(
                d[1].toInt() and 0xFF,
                d[2].toInt() and 0xFF,
                if (d.size >= 4) d[3].toInt() and 0xFF else 0,
                freshLaunch = d.size >= 5 && d[4].toInt() != 0,
                playerResume = d.size >= 6 && d[5].toInt() != 0
            ) }
            's' -> if (d.size >= 2) pickRow(d[1].toInt() and 0xFF)
            // the list stopped on this song: its cover (index, size, the most rectangles the watch has room for,
            // and 1 if the watch can draw a 16:9 one)
            'a' -> if (d.size >= 4) sendThumb(d[1].toInt() and 0xFF, d[2].toInt() and 0xFF, d[3].toInt() and 0xFF,
                wideOk = d.size >= 5 && d[4].toInt() == 1, real = d.size >= 6 && d[5].toInt() == 1)
            // the player's big cover of song idx (kind 2 pieces)
            'g' -> if (d.size >= 2) {
                val at = d[1].toInt() and 0xFF
                val shapes = d.size >= 3 && d[2].toInt() == 1
                if (at == EXTERNAL_ART) sendExternalArt(shapes, true) else sendArt(at, shapes)
            }
            'p' -> toggle()
            'r' -> if (d.size >= 2) { repeatOne = d[1].toInt() != 0; watchEnd() }
            'q' -> if (d.size >= 2) {
                val i = d[1].toInt() and 0xFF
                if (mode == modePlaylist && openPlaylist == null) {
                    tracks.getOrNull(i)?.id?.let { id ->
                        homePrefs().edit().putString("pinned", if (pinned() == id) null else id).apply()
                        sendHomeName()
                        showList()
                    }
                } else { tracks.getOrNull(i)?.let { if (queue.size < 8) queue.add(it) }; watchEnd() }
            }
            'u' -> sendQueue()
            'Q' -> if (d.size >= 2) queue.getOrNull(d[1].toInt())?.let { queue.removeAt(d[1].toInt()); playQueued(it) }
            'D' -> if (d.size >= 2 && d[1].toInt() in queue.indices) { queue.removeAt(d[1].toInt()); sendQueue() }
            'x' -> if (d.size >= 2) deleteRow(d[1].toInt() and 0xFF)
            'n' -> skip(true)
            'b' -> skip(false)
            'v' -> if (d.size >= 2) setVolume(d[1].toInt() and 0xFF)
            'j' -> if (d.size >= 3) jump(d[1].toInt() and 0xFF, d[2].toInt() != 0)   // taps in the burst, forward?
            'k' -> if (d.size >= 3) seek((d[1].toInt() and 0xFF) or ((d[2].toInt() and 0xFF) shl 8))
            'l' -> toggleSaved()
            // three quick presses of the speaker button on the watch: music on its speaker (1) or not (0)
            'e' -> if (d.size >= 2) AudioStream.onWatch(app, d[1].toInt() != 0)
            'm' -> volume {
                val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, 0)
            }
        }
    }

    // ---- sending ----

    private fun transmit(m: ByteArray) {
        WatchLink.appFrame(MSG, byteArrayOf(0xFF.toByte()) + m)
    }

    private fun resendWindow() {
        if (window.isEmpty()) return
        for (m in window) transmit(m)
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, ACK_MS)
    }

    private fun onTimeout() {
        if (window.isEmpty()) return
        // still queued on the phone (a busy watch): wait for it instead of sending it again
        if (FmcSharedConnection.isSending()) { handler.postDelayed(timeout, ACK_MS); return }
        if (++tries > 3) dropAndForget() else resendWindow()
    }

    private fun pump() {
        while (window.size < windowLimit) {
            val m = out.removeFirstOrNull()
            if (m == null) break
            val first = window.isEmpty()
            window.addLast(m)
            transmit(m)
            if (first) { handler.removeCallbacks(timeout); handler.postDelayed(timeout, ACK_MS) }
        }
    }

    private fun enqueue(m: ByteArray) {
        if (blockedByAudio(m)) return
        out.addLast(m)
        pump()
    }

    // ---- music on the watch's speaker (AudioStream) ----

    /**
     * More than this many messages waiting (about 5 s of sound): a block is dropped. It was 70 (2 s). The phone is silent
     * while it streams, so a few seconds of delay cost nothing, and a longer wait absorbs a Bluetooth hiccup instead of
     * turning it into a gap. (The watch's own speaker queue is only about 0.4 s, so this is the buffer that matters.)
     */
    private const val AUDIO_BACKLOG = 160

    /** The stream is on: only sound and the volume go to the watch, so the whole link is the sound's. */
    @Volatile private var audioActive = false
    private var audioPingTick = 0

    /** True while the speaker stream runs: the short Bluetooth interval must stay on. */
    fun isAudioActive(): Boolean = audioActive
    /** messages in flight at once: while the sound streams, all the watch's inbox holds */
    private var windowLimit = WINDOW

    private fun blockedByAudio(m: ByteArray): Boolean {
        if (!audioActive) return false
        return when (m.firstOrNull()?.toInt()?.toChar()) {
            'd', 'o', 'c', 'V' -> false
            else -> true
        }
    }

    /** The speaker opens at 8 kHz. */
    fun audioOpen() = onMain {
        audioActive = true
        windowLimit = 4
        AudioStreamStats.reset()
        // The sound needs about 4 KB/s, one block per round trip: the short connection interval is what makes that fit.
        // It stays on for the whole stream (the 8 s boost timer and the app-list read would otherwise turn it off).
        handler.removeCallbacks(unboost)
        WatchLink.setFastLink(true)
        enqueue(byteArrayOf('o'.code.toByte(), 8))
    }

    /** One `d` block of sound (128 bytes). */
    fun audioBlock(m: ByteArray) = onMain {
        val waiting = out.size + window.size
        AudioStreamStats.onMade(waiting)
        if (waiting <= AUDIO_BACKLOG) enqueue(m) else AudioStreamStats.onDropped()
    }

    /** The stream ended (or never started): the watch closes its speaker, then gets everything it missed again. */
    fun audioClose() = onMain {
        audioActive = false
        windowLimit = WINDOW
        AudioStreamStats.finish()
        if (!Remote.watchOpen.value && !isBoosted()) WatchLink.setFastLink(false) // back to the battery-friendly interval
        handler.post {
            if (!artManifestReady && (mode == 0 || (mode == modePlaylist && openPlaylist != null))) requestArtworkManifest()
            else queueArtworkSync()
        }
        enqueueFirst(listOf(byteArrayOf('c'.code.toByte())))
        lastExternalInfoSignature = null
        lastSavedSignature = null
        colourSent.clear()
        needsResync = true
    }


    /** Messages that jump the queue (what the person just picked), in the order given. */
    private fun enqueueFirst(list: List<ByteArray>) {
        for (m in list.asReversed()) if (!blockedByAudio(m)) out.addFirst(m)
        pump()
    }

    private fun inList() = mode == 0 || mode == 1 || mode == MODE_HISTORY || (mode == 5 && openPlaylist != null)

    // ---- home (most played / pinned playlist) and the Playlists tab ----

    private val modePlaylist = 5
    private var openPlaylist: String? = null
    private fun homePrefs() = app.getSharedPreferences("watch_home", Context.MODE_PRIVATE)
    private fun pinned(): String? = homePrefs().getString("pinned", null)
    private fun musicGroups() = MenuStore.groups.value.filter { it.type == GroupType.MUSIC }

    private var ranking: Map<String, Any?> = emptyMap()

    private fun musicRows(): List<MenuItem> {
        if (mode == modePlaylist) {
            val open = musicGroups().firstOrNull { it.id == openPlaylist }
            if (open != null) return open.items
            openPlaylist = null
            // the playlists themselves, the pinned one first
            return musicGroups().sortedByDescending { it.id == pinned() }
                .map { MenuItem(id = it.id, name = it.name, value = "") }
        }
        // home: the pinned playlist, else everything with the most played first
        musicGroups().firstOrNull { it.id == pinned() }?.let { return it.items }
        return musicGroups().flatMap { it.items }.sortedByDescending { ranking["n:" + it.value] as? Int ?: 0 }
    }

    private fun refreshList() {
        MenuStore.init(app)
        if (mode == 0 || mode == modePlaylist) {
            tracks = musicRows().take(MAX_TRACKS)
            countParts()
            return
        }
        if (mode == MODE_HISTORY) {
            tracks = History.items(app)
            countParts()
            return
        }
        val type = when (mode) {
            0 -> GroupType.MUSIC
            1 -> GroupType.PODCAST
            MODE_CUSTOM -> GroupType.CUSTOM
            else -> null
        }
        tracks = if (type == null) emptyList() else MenuStore.groups.value
            .filter { it.type == type }
            .flatMap { it.items }
            .take(MAX_TRACKS)
        countParts()
    }

    /** Every category can span multiple groups; an item is routed through the group that owns it. */
    private fun groupOf(item: MenuItem): MenuGroup? {
        val type = when (mode) {
            0, modePlaylist -> GroupType.MUSIC
            1 -> GroupType.PODCAST
            MODE_CUSTOM -> GroupType.CUSTOM
            MODE_HISTORY -> return HISTORY_GROUP
            else -> return null
        }
        return MenuStore.groups.value.firstOrNull { g -> g.type == type && g.items.any { it.id == item.id } }
    }

    /** The saved state of a podcast show (its episode and queue move while it plays). */
    private fun freshShow(item: MenuItem): MenuItem =
        MenuStore.groups.value.asSequence().flatMap { it.items.asSequence() }.firstOrNull { it.id == item.id } ?: item

    /** Send a single live-media row; X is deliberately separate from T so it is never saved as a playlist. */
    private fun liveTextBytes(value: String): ByteArray {
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.size <= TEXT_BYTES) return bytes
        var end = TEXT_BYTES
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
        return bytes.copyOf(end)
    }

    // ---- the heart: songs saved from the watch's player ----

    private data class PlayerSong(
        val title: String, val artist: String, val source: String, val playUrl: String, val packageName: String
    )

    /** Keep the playable URL attached to the row; never assemble playback from a creator name. */
    private fun playerSong(): PlayerSong? {
        val title: String
        val artist: String
        val playUrl: String
        val packageName: String
        val source: String
        when {
            mode == MODE_EXTERNAL -> {
                val live = externalSong ?: return null
                title = live.first; artist = live.second
                playUrl = externalShareUrl
                packageName = externalPackageName
                source = "Control media"
            }
            inList() && current in tracks.indices -> {
                val item = tracks[current]
                val text = rowTexts(item)
                title = text.first; artist = text.second
                playUrl = item.value
                packageName = when {
                    item.value.contains("open.spotify.com", true) -> "com.spotify.music"
                    item.value.contains("youtube.com", true) -> MediaMenuConfig.targetPackage(app)
                    else -> ""
                }
                source = if (mode == 1) "Podcasts" else "Music"
            }
            else -> return null
        }
        if (title.isBlank()) return null
        return PlayerSong(title, artist, source, playUrl, packageName)
    }

    /** Tells the watch whether the song on its player is saved (`L 0|1`). Sent only when that changed since last time. */
    private fun sendSaved() {
        if (!WatchAppState.open.value) return
        val song = playerSong() ?: return
        val saved = SavedSongs.isSaved(app, song.title, song.artist)
        val signature = "$mode\u0000${SavedSongKey.of(song.title, song.artist)}\u0000$saved"
        if (signature == lastSavedSignature) return
        lastSavedSignature = signature
        enqueue(byteArrayOf('L'.code.toByte(), if (saved) 1 else 0))
    }

    /** The heart was tapped on the watch: save or unsave the song on its player, then confirm with `L`. */
/** The heart on the watch also presses the player's own like button, when its media notification offers one. */
    private fun likeInPlayer(pkg: String, like: Boolean) {
        try {
            val msm = app.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val c = msm.getActiveSessions(MediaListenerService.getComponentName(app))
                .firstOrNull { it.packageName == pkg } ?: return
            // the button's label says what it does now, so an already liked song is never un-liked by a heart
            val adds = Regex("^(like|love|favou?rite|thumbs? ?up|save|add to (liked|favou?rites|library|your))")
            val removes = Regex("^(unlike|unlove|unfavou?rite|undo like|remove)")
            val action = c.playbackState?.customActions?.firstOrNull {
                val name = it.name.toString().trim().lowercase()
                (if (like) adds else removes).containsMatchIn(name)
            }
            if (action != null) c.transportControls.sendCustomAction(action, action.extras)
            else if (c.ratingType == android.media.Rating.RATING_HEART)
                c.transportControls.setRating(android.media.Rating.newHeartRating(like))
            AppLogger.log("WatchApp", "like in $pkg: ${action?.name ?: "no button found"}")
        } catch (e: Exception) {
            AppLogger.logError("WatchApp", "like in player", e)
        }
    }

    private fun toggleSaved() {
        val song = playerSong() ?: return
        ui.launch {
            var title = song.title
            var artist = song.artist
            var playUrl = song.playUrl
            val requestedIdentity = externalRawIdentity
            if (playUrl.isBlank() && song.packageName.contains("youtube", ignoreCase = true) && song.source == "Control media") {
                WatchAppState.status.value = "Finding song link"
                val resolved = Playlists.resolveYouTubeMusicTrack(song.title, song.artist)
                if (resolved == null) {
                    WatchAppState.status.value = "Couldn't identify this YouTube Music song"
                    AppLogger.log("WatchApp", "heart failed: no exact YTM result for ${song.title} - ${song.artist}")
                    return@launch
                }
                title = resolved.title
                artist = resolved.artist
                playUrl = resolved.url
                if (requestedIdentity != null && externalRawIdentity == requestedIdentity) {
                    externalResolvedIdentity = requestedIdentity
                    externalResolvedSong = title to artist
                    externalSong = title to artist
                    lastExternalInfoSignature = null
                    sendExternalInfo(title, artist, playing)
                }
            }
            val alreadySaved = SavedSongs.isSaved(app, title, artist)
            if (!alreadySaved && playUrl.isBlank() && song.source != "Podcasts") {
                WatchAppState.status.value = "Song link unavailable"
                AppLogger.log("WatchApp", "heart ignored: no share URL for $title - $artist (${song.packageName})")
                return@launch
            }
            val saved = SavedSongs.toggle(app, title, artist, song.source, playUrl)
            likeInPlayer(song.packageName, saved)
            WatchAppState.status.value = if (saved) "Saved ${title.take(30)}" else "Removed ${title.take(30)}"
            AppLogger.log("WatchApp", "heart: ${if (saved) "saved" else "removed"} $title - $artist; url=$playUrl")
            lastSavedSignature = null
            sendSaved()
        }
        lastSavedSignature = null
        sendSaved()
    }

    /** The saved list changed on the phone (a song was removed there): refresh the watch's heart. */
    fun savedChanged() {
        handler.post {
            lastSavedSignature = null
            sendSaved()
        }
    }

    private fun sendExternalInfo(title: String, artist: String, isPlaying: Boolean) {
        val t = liveTextBytes(title.ifBlank { "Nothing playing" })
        val a = liveTextBytes(artist)
        val signature = buildString {
            append(if (isPlaying) '1' else '0')
            append('\u0000')
            append(t.toString(Charsets.UTF_8))
            append('\u0000')
            append(a.toString(Charsets.UTF_8))
        }
        if (signature == lastExternalInfoSignature) return
        // a new name makes the watch drop its colours, so they have to be sent again
        if (lastExternalInfoSignature?.substringAfter('\u0000') != signature.substringAfter('\u0000')) {
            externalColourIdentity = null
            externalColourSignature = null
        }
        lastExternalInfoSignature = signature
        enqueue(byteArrayOf('X'.code.toByte(), (if (isPlaying) 1 else 0).toByte(), t.size.toByte()) + t + byteArrayOf(a.size.toByte()) + a)
    }

    /** Sends active album-art colours through the same K/Q pipeline used by saved Music and Podcasts. */
    private fun sendExternalColours(snapshot: WatchAppMediaSnapshot) {
        sendExternalArt(extShapes, false)
        val title = snapshot.title.ifBlank { "Nothing playing" }
        val artist = snapshot.artist
        val identity = "$title\u0000$artist\u0000${snapshot.artworkUri.orEmpty()}"

        fun sendPalette(pair: Pair<Int, Int>, qs: IntArray) {
            val signature = buildString {
                append(pair.first).append(':').append(pair.second).append(':')
                qs.forEach { append(it).append(',') }
            }
            if (identity == externalColourIdentity && signature == externalColourSignature) return
            externalColourIdentity = identity
            externalColourSignature = signature
            externalColourPending = null

            val gradientBytes = byteArrayOf(
                'K'.code.toByte(), 0, 1,
                (pair.first and 0xFF).toByte(), ((pair.first shr 8) and 0xFF).toByte(),
                (pair.second and 0xFF).toByte(), ((pair.second shr 8) and 0xFF).toByte(),
            )
            val quarterBytes = java.io.ByteArrayOutputStream(11).apply {
                write('Q'.code); write(0); write(1)
                qs.forEach { write(it and 0xFF); write((it shr 8) and 0xFF) }
            }.toByteArray()
            enqueue(gradientBytes)
            enqueue(quarterBytes)
        }

        snapshot.artwork?.let { bitmap ->
            val pair = WatchArt.gradient(bitmap)
            sendPalette(pair, WatchArt.quarters(bitmap))
            return
        }

        val uriText = snapshot.artworkUri
        if (!uriText.isNullOrBlank()) {
            if (identity == externalColourIdentity && externalColourSignature != null) return
            if (externalColourPending == identity) return
            externalColourPending = identity
            val requestGeneration = gen
            ui.launch {
                val bitmap = withContext(Dispatchers.IO) { loadExternalArtwork(uriText) }
                val pair = bitmap?.let { WatchArt.gradient(it) } ?: WatchArt.fallback(title)
                val qs = bitmap?.let { WatchArt.quarters(it) } ?: WatchArt.fallbackQuarters(pair)
                handler.post {
                    if (externalColourPending != identity) return@post
                    externalColourPending = null // dropped or sent, a later snapshot may ask again
                    if (requestGeneration != gen || mode != MODE_EXTERNAL) return@post
                    sendPalette(pair, qs)
                }
            }
            return
        }

        val pair = WatchArt.fallback(title)
        sendPalette(pair, WatchArt.fallbackQuarters(pair))
    }

    private var extShapes = true

    /**
     * Control Media's picture, from whatever the active media session (any app: music, podcast, video) offers: its
     * bitmap, else its artwork address. Sent when the watch asks ([force]) and whenever the picture changes.
     * When the app offers nothing the watch is told "no cover", so it never keeps the previous item's picture.
     */
    private fun sendExternalArt(shapes: Boolean, force: Boolean) {
        if (!WatchAppState.open.value || mode != MODE_EXTERNAL) return
        extShapes = shapes
        val snap = MediaMenuService.instance?.watchAppMediaSnapshot() ?: return
        val bmp = snap.artwork?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
        val sample = bmp?.let {
            var h = it.width * 31 + it.height
            for (i in 1..3) for (j in 1..3) h = h * 31 + it.getPixel(it.width * i / 4, it.height * j / 4)
            h
        }
        val identity = "${snap.packageName}\u0000${snap.title}\u0000${snap.artist}\u0000${snap.artworkUri.orEmpty()}\u0000$sample\u0000$shapes"
        if (!force && (identity == extPicSent || identity == extPicPending)) return
        if (identity == extPicPending) return
        extPicPending = identity
        val g = gen
        ui.launch {
            val src = bmp ?: snap.artworkUri?.takeIf { it.isNotBlank() }?.let {
                withContext(Dispatchers.IO) { loadExternalArtwork(it) }
            }
            val made = src?.takeIf { it.width > 0 && it.height > 0 }?.let { withContext(Dispatchers.IO) { packExternal(it, shapes) } }
            handler.post {
                if (extPicPending == identity) extPicPending = null
                if (g != gen || mode != MODE_EXTERNAL) return@post
                extPicSent = identity
                enqueueFirst(photoMessages(EXTERNAL_ART, made?.let { Photo(false, it.second) }, made?.first ?: 2))
            }
        }
    }

    private fun packExternal(src: Bitmap, shapes: Boolean): Pair<Int, PhotoCodec.Packed>? = try {
        val kind = when {
            !shapes -> 2
            src.width * 2 >= src.height * 3 -> 3
            src.height * 2 >= src.width * 3 -> 4
            else -> 2
        }
        val w = when (kind) { 3 -> PHOTO_ART_WIDE_W; 4 -> PHOTO_ART_TALL_W; else -> PHOTO_ART }
        val h = when (kind) { 3 -> PHOTO_ART_WIDE_H; 4 -> PHOTO_ART_TALL_H; else -> PHOTO_ART }
        PhotoCodec.pack(colours(src, w, h), w, h, PHOTO_ART_BYTES)?.let { kind to it }
    } catch (e: Exception) {
        AppLogger.logError("Covers", "external art", e)
        null
    }

    /** Supports artwork URIs exposed by media sessions, including content:// and HTTPS sources. */
    private fun loadExternalArtwork(uriText: String): Bitmap? = try {
        val uri = Uri.parse(uriText)
        val bytes = if (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) {
            get(uriText)
        } else {
            app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }
        bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
    } catch (_: Exception) {
        null
    }

    private fun sendExternalSnapshot() {
        if (!WatchAppState.open.value || mode != MODE_EXTERNAL) return
        val snapshot = MediaMenuService.instance?.watchAppMediaSnapshot()
        if (snapshot != null) {
            val rawIdentity = "${snapshot.packageName}\u0000${snapshot.title}\u0000${snapshot.artist}"
            if (rawIdentity != externalRawIdentity) {
                externalRawIdentity = rawIdentity
                externalResolvedIdentity = null
                externalResolvedSong = null
            }
            externalShareUrl = snapshot.shareUrl
            externalPackageName = snapshot.packageName
            externalSong = if (externalResolvedIdentity == rawIdentity) externalResolvedSong else snapshot.title to snapshot.artist
            val shown = externalSong ?: (snapshot.title to snapshot.artist)
            sendExternalInfo(shown.first, shown.second, snapshot.playing)
            sendSaved()
            sendExternalColours(snapshot)
            val p = (snapshot.positionMs / 1000L).coerceIn(0L, 65535L).toInt()
            val d = (snapshot.durationMs / 1000L).coerceIn(0L, 65535L).toInt()
            enqueue(byteArrayOf('G'.code.toByte(), (p and 0xFF).toByte(), (p shr 8).toByte(), (d and 0xFF).toByte(), (d shr 8).toByte()))
            playing = snapshot.playing
            WatchAppState.status.value = "Controlling ${shown.first.take(36)}"
        } else {
            externalRawIdentity = null
            externalResolvedIdentity = null
            externalResolvedSong = null
            externalShareUrl = ""
            externalPackageName = ""
            externalSong = MediaMenuState.title.value to MediaMenuState.artist.value
            sendExternalInfo(MediaMenuState.title.value.ifBlank { "Nothing playing" }, MediaMenuState.artist.value, false)
            sendSaved()
            WatchAppState.status.value = "No active media session"
        }
    }

    /** Called from the home menu and when the watch page resumes in external-control mode. */
    private fun enterExternalControls() {
        if (!WatchAppState.open.value) return
        // A hello retry or a quick page resume must not clear the in-flight window and reset
        // the artwork palette when Control media is already active.
        if (mode == MODE_EXTERNAL) {
            sendExternalSnapshot()
            return
        }
        mode = MODE_EXTERNAL
        follow.reset()
        rowStale = false
        needsResync = false
        current = -1
        currentMode = MODE_EXTERNAL
        tracks = emptyList()
        playing = false
        gen++
        clearQueue()
        colourSent.clear()
        externalColourIdentity = null
        externalColourSignature = null
        externalColourPending = null
        lastExternalInfoSignature = null
        lastSavedSignature = null
        sendVolume(false)
        sendExternalSnapshot()
    }

    /**
     * Next / previous while Control media shows an episode of a saved podcast: step through the app's own episode
     * list (Next = newer). The player's queue can run the other way round. False for everything else.
     */
    private fun externalPodcastStep(forward: Boolean): Boolean {
        val title = liveTrack()?.title ?: return false
        MenuStore.init(app)
        val active = PodcastPlayback.activeItemId(app)
        val show = MenuStore.groups.value.filter { it.type == GroupType.PODCAST }.flatMap { it.items }
            .sortedBy { if (it.id == active) 0 else 1 }
            .firstOrNull { s -> PodcastFeed.decodeEpisodes(s.podcastEpisodes).any { TrackMatch.exact(title, it.title) } }
            ?: return false
        PodcastPlayback.ensureOrder(app, show.id)
        val episodes = PodcastFeed.decodeEpisodes(freshShow(show).podcastEpisodes)
        val target = episodes.indexOfFirst { TrackMatch.exact(title, it.title) } + if (forward) 1 else -1
        if (target !in episodes.indices) return false
        ui.launch {
            PodcastPlayback.playEpisode(app, show.id, target)
            handler.postDelayed({ sendExternalSnapshot() }, 1500L)
        }
        return true
    }

    private fun externalCommand(token: String) {
        if ((token == "NEXT" || token == "PREV") && externalPodcastStep(token == "NEXT")) return
        val service = MediaMenuService.instance
        if (service != null) {
            service.watchAppMediaCommand(token)
        } else {
            val (code, name) = when (token) {
                "PLAY", "PAUSE" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to "PLAY_PAUSE"
                "NEXT" -> KeyEvent.KEYCODE_MEDIA_NEXT to "NEXT"
                "PREV" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS to "PREVIOUS"
                else -> return
            }
            TestEngine.sendMediaKeyAudioManager(app, code, name)
        }
        handler.postDelayed({ sendExternalSnapshot() }, if (token == "NEXT" || token == "PREV") 750L else 350L)
    }

    /** Remember the actual saved item ID chosen on the watch, not only its transient list index. */
    private fun rememberWatchSelection(index: Int) {
        if (mode != 0 && mode != 1 && !(mode == 5 && openPlaylist != null)) return
        val item = tracks.getOrNull(index) ?: return
        prefs().edit()
            .putInt("last_watch_selection_mode", mode)
            .putString("last_watch_selection_item_id", item.id)
            .apply()
    }

    /** Match the active player's title back to the same saved Music/Podcast row so its cover colours stay correct. */
    private fun matchRestoredTrack(title: String): Int {
        val wanted = title.trim()
        if (wanted.isBlank()) return -1
        val exact = tracks.indexOfFirst { rowTexts(it).first.trim().equals(wanted, ignoreCase = true) }
        if (exact >= 0) return exact
        return tracks.indexOfFirst {
            val candidate = rowTexts(it).first.trim()
            candidate.isNotBlank() && (candidate.startsWith(wanted, ignoreCase = true) || wanted.startsWith(candidate, ignoreCase = true))
        }
    }

    /**
     * Restore the track-specific Watch Music player after a cold app launch or a page resume.
     * This does not launch/restart media: it restores the selected Music/Podcast row, sends its playlist metadata,
     * matching live playback state/progress when available, and cover colours, then opens that row's own player.
     */
    private fun restoreLastWatchSelection(expectedMode: Int? = null): Boolean {
        val savedMode = prefs().getInt("last_watch_selection_mode", -1)
        val savedItemId = prefs().getString("last_watch_selection_item_id", "").orEmpty()
        if (savedMode !in 0..1 || savedItemId.isBlank() || (expectedMode != null && savedMode != expectedMode)) return false

        MenuStore.init(app)
        val modeBefore = mode
        val currentBefore = current
        mode = savedMode
        refreshList()
        var index = tracks.indexOfFirst { it.id == savedItemId }
        if (index !in tracks.indices) {
            prefs().edit()
                .remove("last_watch_selection_mode")
                .remove("last_watch_selection_item_id")
                .apply()
            mode = -1
            current = -1
            currentMode = -2
            tracks = emptyList()
            return false
        }

        // If the selected app advanced while Watch Music was away, follow the live title only when it
        // maps back to one of this category's saved rows. An unrelated video/session must not replace it.
        val snapshot = MediaMenuService.instance?.watchAppMediaSnapshot()
        val liveIndex = snapshot?.let { matchRestoredTrack(it.title) } ?: -1
        val matchedLiveItem = liveIndex in tracks.indices
        if (matchedLiveItem) {
            index = liveIndex
            rememberWatchSelection(index)
        }
        current = index
        currentMode = mode
        playing = matchedLiveItem && snapshot?.playing == true
        gen++
        clearQueue()
        colourSent.clear()
        // the tabs: without this a reopened watch only knows the list it is restored into
        if (ranking.isEmpty()) ranking = homePrefs().all.toMap() // fixed per session: the list must not reorder under your finger
        enqueue(byteArrayOf('H'.code.toByte(), catalogFlags().toByte()))
        sendHomeName()
        lastProgress = System.currentTimeMillis()

        if (mode != modeBefore || current != currentBefore || rowStale) follow.reset()
        rowStale = false
        needsResync = false
        // W tells the watch to rebuild this exact Music/Podcast player after receiving the fresh list.
        // It is deliberately not the generic external-session (Return to controls) mode.
        // Order matters: the watch opens the player as soon as the row it was told to restore has arrived, so that row,
        // its state and its colours go first and the rest of the list follows behind it.
        enqueue(byteArrayOf('W'.code.toByte(), mode.toByte(), index.toByte(), if (playing) 1 else 0))
        enqueue(byteArrayOf('C'.code.toByte(), tracks.size.toByte(), version().toByte()))
        enqueue(rowMessage(index))
        sendNowPlaying()
        loadCachedArt(tracks[index])
        sendCurrentColours()
        sendVolume(false)
        if (matchedLiveItem && snapshot != null) {
            val pos = (snapshot.positionMs / 1000L).coerceIn(0L, 65535L).toInt()
            val dur = (snapshot.durationMs / 1000L).coerceIn(0L, 65535L).toInt()
            enqueue(byteArrayOf('G'.code.toByte(), (pos and 0xFF).toByte(), (pos shr 8).toByte(), (dur and 0xFF).toByte(), (dur shr 8).toByte()))
        }
        sendListRows()
        sendArtIds()
        requestArtworkManifest()
        startCovers()
        WatchAppState.status.value = "Restoring ${if (mode == 1) "podcast" else "song"}: ${tracks[index].name.take(32)}"
        pump()
        return true
    }

    private fun onHello(count: Int, ver: Int, watchMode: Int, freshLaunch: Boolean, playerResume: Boolean) {
        lastHelloAt = SystemClock.elapsedRealtime()
        lastSavedSignature = null
        // the watch asks because it may not have what was sent before (it was covered, off, or just opened)
        lastExternalInfoSignature = null
        colourSent.clear() // resend colours: a fresh watch page has none
        MenuStore.init(app)
        refreshPlaylists()
        externalColourIdentity = null
        externalColourSignature = null
        extPicSent = null
        helloSeen = true
        markOpen()
        if (watchMode == MODE_EXTERNAL) {
            enterExternalControls()
            return
        }
        // MODE_NONE + freshLaunch means a new app instance. playerResume means the existing page was
        // paused while the user used another watch screen. In both cases restore only the last Music/Podcast
        // selection; never substitute the generic active Android media session.
        // Something is playing: a cold launch goes straight to its controls.
        val livePlaying = liveTrack()?.playing == true
        val jump = watchMode == MODE_NONE && freshLaunch && livePlaying
        if (!jump && ((watchMode == MODE_NONE && freshLaunch) || (playerResume && watchMode in 0..1))) {
            if (restoreLastWatchSelection(if (playerResume) watchMode else null)) return
        }
        if (watchMode == MODE_NONE || watchMode !in 0..1 && watchMode != MODE_CUSTOM && watchMode != MODE_HISTORY && watchMode != modePlaylist) {
            if (mode != -1) { mode = -1; current = -1; gen++; clearQueue() }
            homeStart.seed(livePlaying, SystemClock.elapsedRealtime())
            WatchAppState.status.value = "Watch app open"
            enqueue(byteArrayOf('H'.code.toByte(), (catalogFlags() or (if (jump) 0x10 else 0)).toByte()))
            return
        }
        if (watchMode != mode) { mode = watchMode; current = -1; playing = false; follow.reset(); rowStale = false }
        refreshList()
        gen++
        if (tracks.isEmpty()) {
            WatchAppState.status.value = when (mode) {
                1 -> "Add a podcast first"
                MODE_CUSTOM -> "Add a Custom item first"
                MODE_HISTORY -> "Nothing played yet"
                else -> "Add a Music item first"
            }
            clearQueue()
            enqueue(byteArrayOf('C'.code.toByte(), 0, version().toByte()))
            return
        }
        clearQueue()
        if (ranking.isEmpty()) ranking = homePrefs().all.toMap() // fixed per session: the list must not reorder under your finger
        enqueue(byteArrayOf('H'.code.toByte(), catalogFlags().toByte()))
        sendHomeName()
        colourSent.clear()
        // Music is aggregated from every Music group now; never trust an older one-group cache.
        // Podcasts and Custom are also sent from the phone on every entry.
        boostLink()
        sendList()
        sendNowPlaying()
        if (mode != MODE_CUSTOM) {
            sendVolume(false)
            sendProgress()
            if (mode == 0 || mode == 1 || mode == 5) {
                startCovers()
                warmCovers(current.coerceAtLeast(0), expectedBudget(tracks.size))
            }
        }
        WatchAppState.status.value = if (mode == MODE_CUSTOM) "${tracks.size} custom actions" else "${tracks.size} items"
        pump()
    }

    private fun sendEverything() {
        if (mode < 0) {
            WatchAppState.status.value = "Choose a category on the watch"
            return
        }
        refreshList()
        if (tracks.isEmpty()) {
            WatchAppState.status.value = when (mode) {
                1 -> "Add a podcast first"
                MODE_CUSTOM -> "Add a Custom item first"
                else -> "Add a Music item first"
            }
            return
        }
        gen++
        clearQueue()
        colourSent.clear()
        sendCurrentList(clearFirst = false)
    }

    /** Sends the selected category after an optional R catalog message has already been queued. */
    private fun sendCurrentList(clearFirst: Boolean) {
        if (mode < 0) return
        if (tracks.isEmpty()) {
            enqueue(byteArrayOf('C'.code.toByte(), 0, version().toByte()))
            return
        }
        if (clearFirst) {
            gen++
            clearQueue()
            colourSent.clear()
        }
        sendList()
        sendNowPlaying()
        if (mode != MODE_CUSTOM) {
            sendVolume(false)
            sendProgress()
            if (mode == 0 || mode == 1 || mode == 5) startCovers()
        }
        WatchAppState.status.value = if (mode == MODE_CUSTOM) "${tracks.size} custom actions sent" else "${tracks.size} items sent"
        pump()
    }

    /** "A - B" names are split in two; anything else is a title. */
    private fun split(name: String): Pair<String, String> {
        val at = name.indexOf(" - ")
        return if (at > 0) name.substring(0, at).trim() to name.substring(at + 3).trim() else name to ""
    }

    private fun low(s: String) = s.trim().lowercase()

    /** How often each name occurs as a part of a "A - B" name in the list: an artist has several songs. */
    private var partCounts: Map<String, Int> = emptyMap()

    private fun countParts() {
        val m = HashMap<String, Int>()
        for (t in tracks) {
            val (a, b) = split(t.name)
            if (b.isEmpty()) continue
            m[low(a)] = (m[low(a)] ?: 0) + 1
            m[low(b)] = (m[low(b)] ?: 0) + 1
        }
        partCounts = m
    }

    /**
     * (song, artist) of a music row. The part that comes back in other rows is the artist; when that does not decide
     * it, "Artist - Song" (the usual way) is assumed.
     */
    private fun musicTexts(item: MenuItem): Pair<String, String> {
        val (a, b) = split(item.name)
        if (b.isEmpty()) return a to ""
        val ca = partCounts[low(a)] ?: 0
        val cb = partCounts[low(b)] ?: 0
        return if (cb > ca) a to b else b to a
    }

    /**
     * The two texts of a row, in the order the watch expects. Music: "Song - Artist" split as before (the watch swaps
     * them, see SWAP_NAMES in model.rs). Podcasts: the last episode first (the big line), the show second.
     */
    private fun rowTexts(item: MenuItem): Pair<String, String> {
        if (mode == MODE_CUSTOM) return item.name to ""
        if (mode == modePlaylist && openPlaylist == null) {
            val count = musicGroups().firstOrNull { it.id == item.id }?.items?.size ?: 0
            // the watch shows "Unpin from home" for the row that says "On home"
            return item.name to if (item.id == pinned()) "On home" else "$count songs"
        }
        if (mode == MODE_HISTORY) return item.name to item.episode
        if (mode != 1) return musicTexts(item)
        val show = freshShow(item)
        val episode = show.episode.ifBlank {
            PodcastFeed.decodeEpisodes(show.podcastEpisodes).getOrNull(show.podcastIndex)?.title.orEmpty()
        }.ifBlank { "Latest episode" }
        return episode to show.name
    }

    /** One list entry: title length, title, artist length, artist. */
    private fun entry(i: Int): ByteArray {
        val (title, artist) = rowTexts(tracks[i])
        val t = watchText(title, i, true).toByteArray(Charsets.UTF_8)
        val a = watchText(artist, i, false).toByteArray(Charsets.UTF_8)
        return byteArrayOf(t.size.toByte()) + t + byteArrayOf(a.size.toByte()) + a
    }

    /** `T` for a single row (a podcast moved to another episode). */
    private fun rowMessage(i: Int): ByteArray = byteArrayOf('T'.code.toByte(), i.toByte(), 1) + entry(i)

    private fun sendList() {
        enqueue(byteArrayOf('C'.code.toByte(), tracks.size.toByte(), version().toByte()))
        sendListRows()
        sendArtIds()
        requestArtworkManifest()
    }

    /** Stable song ID for each watch row; podcasts, playlist category rows and other modes use 0. */
    private fun sendArtIds() {
        val cacheable = mode == 0 || (mode == modePlaylist && openPlaylist != null)
        var first = 0
        while (first < tracks.size) {
            val n = minOf(31, tracks.size - first) // 3 + 31*4 = 127 bytes, within the watch's 128-byte message size
            val msg = ByteArray(3 + n * 4)
            msg[0] = 'J'.code.toByte()
            msg[1] = first.toByte()
            msg[2] = n.toByte()
            if (cacheable) for (offset in 0 until n) {
                val item = freshShow(tracks[first + offset])
                val id = WatchArtPack.artId(item.artKey())
                for (b in 0 until 4) msg[3 + offset * 4 + b] = (id ushr (b * 8)).toByte()
            }
            enqueue(msg)
            first += n
        }
    }

    /** After the row IDs are queued, prune the watch to the selected 24 and ask for its current checksum list. */
    private fun requestArtworkManifest() {
        if (mode != 0 && !(mode == modePlaylist && openPlaylist != null)) return
        artSyncJob?.cancel()
        artSyncJob = null
        artSyncPending.clear()
        artManifestParts = null
        artManifestTotal = 0
        artManifestReady = false
        watchArtChecksums.clear()
        // Drop old not-yet-sent transfer payloads. Anything already in the ACK window is allowed to finish in order;
        // the subsequent keep-set removes it if the newly selected playlist no longer needs it.
        out.removeAll { it.firstOrNull() == 'U'.code.toByte() || it.firstOrNull() == 'B'.code.toByte() }
        val ids = artworkPriorityItems().map { WatchArtPack.artId(it.artKey()) }.distinct().take(WatchArtPack.MAX_ITEMS)
        enqueue(WatchArtPack.keepMessage(ids))
        enqueue(byteArrayOf('m'.code.toByte(), 0))
    }

    /** Current playlist first, then newest saved songs (groups and rows are appended as they are added). */
    private fun artworkPriorityItems(): List<MenuItem> {
        val ordered = LinkedHashMap<String, MenuItem>()
        fun add(item: MenuItem) {
            val key = item.artKey()
            if (item.value.isNotBlank() && key.isNotBlank()) ordered.putIfAbsent(key, item)
        }
        if (mode == modePlaylist && openPlaylist != null) {
            // The playlist currently being browsed gets first claim on the bounded cache.
            tracks.forEach { add(freshShow(it)) }
        } else if (mode == 0) {
            // A pinned list is the active home playlist, so its songs get first claim on the bounded cache.
            if (pinned() != null) tracks.forEach { add(freshShow(it)) }
            tracks.getOrNull(current)?.let { add(freshShow(it)) }
        }
        // Fill every remaining slot with newest saved additions, even while browsing a playlist.
        // This is independent of the watch's popularity-sorted display order.
        for (group in musicGroups().asReversed()) {
            for (item in group.items.asReversed()) add(freshShow(item))
        }
        return ordered.values.take(WatchArtPack.MAX_ITEMS)
    }

    private fun receiveArtManifest(message: ByteArray) {
        if (message.size < 4) return
        val sequence = message[1].toInt() and 0xFF
        val total = message[2].toInt() and 0xFF
        val count = message[3].toInt() and 0xFF
        if (total !in 1..4 || sequence !in 0 until total || count !in 0..6 || message.size != 4 + count * 8) return
        if (artManifestParts == null || artManifestTotal != total) {
            artManifestParts = arrayOfNulls(total)
            artManifestTotal = total
        }
        val entries = LinkedHashMap<Long, Long>()
        repeat(count) { i ->
            val at = 4 + i * 8
            val id = WatchArtPack.readU32(message, at)
            val crc = WatchArtPack.readU32(message, at + 4)
            if (id != 0L) entries[id] = crc
        }
        artManifestParts?.set(sequence, entries)
        val parts = artManifestParts ?: return
        if (parts.all { it != null }) {
            watchArtChecksums.clear()
            parts.filterNotNull().forEach { watchArtChecksums.putAll(it) }
            artManifestReady = true
            AppLogger.log("WatchApp", "watch artwork cache reports ${watchArtChecksums.size} cover(s)")
            queueArtworkSync()
        } else {
            val nextPage = parts.indexOfFirst { it == null }
            if (nextPage >= 0) enqueue(byteArrayOf('m'.code.toByte(), nextPage.toByte()))
        }
    }

    private fun receiveArtStored(message: ByteArray) {
        if (message.size != 10) return
        val id = WatchArtPack.readU32(message, 1)
        val crc = WatchArtPack.readU32(message, 5)
        val success = message[9].toInt() != 0
        artSyncPending.remove(id)
        if (success) {
            watchArtChecksums[id] = crc
            AppLogger.log("WatchApp", "artwork $id installed on watch")
        } else {
            watchArtChecksums.remove(id)
            AppLogger.log("WatchApp", "artwork $id transfer failed; on-demand cover remains available")
        }
    }

    /** Sends only locally prepared covers missing from the watch, in the selected priority order. */
    private fun queueArtworkSync() {
        if (!WatchAppState.open.value || !artManifestReady || audioActive ||
            (mode != 0 && !(mode == modePlaylist && openPlaylist != null)) || artSyncJob?.isActive == true
        ) return
        val generation = gen
        val candidates = artworkPriorityItems()
        val alreadyThere = watchArtChecksums.toMap()
        val alreadyPending = artSyncPending.keys.toSet()
        artSyncJob = ui.launch(Dispatchers.IO) {
            val transfers = ArrayList<WatchArtPack.Transfer>()
            for (item in candidates) {
                val id = WatchArtPack.artId(item.artKey())
                if (id in alreadyPending) continue
                val photo = savedPhoto(item, wide = false) ?: continue // reuse the phone's existing compressed cover
                val data = photo.packed.data
                if (data.isEmpty() || data.size > WatchArtPack.MAX_ART_BYTES || photo.packed.q !in 1..2048) continue
                val crc = WatchArtPack.checksum(if (photo.wide) 1 else 0, photo.packed.q, data)
                if (alreadyThere[id] == crc) continue
                transfers += WatchArtPack.transfer(id, if (photo.wide) 1 else 0, photo.packed.q, data)
            }
            withContext(Dispatchers.Main) {
                if (generation == gen && WatchAppState.open.value && artManifestReady && !audioActive) {
                    for (transfer in transfers) {
                        if (artSyncPending.containsKey(transfer.id) || watchArtChecksums[transfer.id] == transfer.crc) continue
                        artSyncPending[transfer.id] = transfer.crc
                        transfer.messages.forEach { enqueue(it) }
                    }
                    if (transfers.isNotEmpty()) AppLogger.log("WatchApp", "queued ${transfers.size} compressed album cover(s) for watch cache")
                }
                artSyncJob = null
            }
        }
    }

    private fun sendListRows() {
        var i = 0
        while (i < tracks.size) {
            val buf = java.io.ByteArrayOutputStream()
            val first = i
            var n = 0
            while (i < tracks.size) {
                val e = entry(i)
                // 3 header bytes + entries must stay within 128
                if (3 + buf.size() + e.size > 128) break
                buf.write(e)
                i++; n++
            }
            if (n == 0) { i++; continue }
            enqueue(byteArrayOf('T'.code.toByte(), first.toByte(), n.toByte()) + buf.toByteArray())
        }
    }

    private fun sendNowPlaying() {
        enqueue(byteArrayOf('N'.code.toByte(), (if (current in tracks.indices) current else 0xFF).toByte(), if (playing) 1 else 0))
        sendSaved()
    }

    private fun sendVolume(show: Boolean) {
        try {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            // while the sound streams to the watch the phone itself is silent: the watch's volume is the stream's
            val streaming = AudioStream.streaming
            val level = if (streaming) AudioStream.level else am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max
            val muted = !streaming && am.isStreamMute(AudioManager.STREAM_MUSIC)
            enqueue(byteArrayOf('V'.code.toByte(), level.toByte(), if (muted) 1 else 0, if (show) 1 else 0))
        } catch (e: Exception) { }
    }

    private val volumeEcho = Runnable { if (WatchAppState.open.value && mode >= 0) sendVolume(false) }

    private fun setVolume(level: Int) {
        if (AudioStream.streaming) AudioStream.level = level.coerceIn(0, 100)
        else try {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, (level.coerceIn(0, 100) * max + 50) / 100, 0)
        } catch (e: Exception) { }
        // the crown on the watch can send many levels a second: tell the watch the real level once, when it stops
        handler.removeCallbacks(volumeEcho)
        handler.postDelayed(volumeEcho, 600)
    }

    /** `k`: seek to a thousandth of the song. */
    private fun seek(permille: Int) {
        if (mode == MODE_EXTERNAL) {
            MediaMenuService.instance?.watchAppMediaCommand("SEEK", permille)
            handler.postDelayed({ sendExternalSnapshot() }, 250L)
            return
        }
        try {
            val msm = app.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val list = msm.getActiveSessions(MediaListenerService.getComponentName(app))
            val pkg = MediaMenuConfig.targetPackage(app)
            val c = list.firstOrNull { it.packageName == pkg } ?: list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: return
            val dur = c.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
            if (dur > 0) c.transportControls.seekTo(dur * permille.coerceIn(0, 1000) / 1000)
        } catch (e: Exception) { }
    }

    /** `j`: a burst of `taps` quick taps skips 5 s per double tap (2 taps = 5 s, 4 = 10 s, 6 = 15 s ... up to 60 s). */
    private fun jump(taps: Int, forward: Boolean) {
        val secs = ((taps / 2) * 5).coerceIn(0, 60)
        if (secs == 0) return
        try {
            val msm = app.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val list = msm.getActiveSessions(MediaListenerService.getComponentName(app))
            val pkg = MediaMenuConfig.targetPackage(app)
            val c = list.firstOrNull { it.packageName == pkg } ?: list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: return
            val st = c.playbackState ?: return
            val dur = c.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
            var pos = st.position
            if (st.state == PlaybackState.STATE_PLAYING) {
                pos += ((android.os.SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong()
            }
            var target = pos + (if (forward) secs else -secs) * 1000L
            target = if (dur > 0) target.coerceIn(0L, dur) else target.coerceAtLeast(0L)
            c.transportControls.seekTo(target)
            if (mode == MODE_EXTERNAL) handler.postDelayed({ sendExternalSnapshot() }, 250L)
        } catch (e: Exception) { }
    }

    private fun volume(change: () -> Unit) {
        change()
        handler.postDelayed({ if (WatchAppState.open.value) sendVolume(true) }, 120)
    }

    private fun artPrefs() = app.getSharedPreferences("watch_art", Context.MODE_PRIVATE)

    /** Covers already seen before (even in an earlier run of the app) need no download: their colours are on disk. */
    private fun loadCachedArt(item: MenuItem) {
        val key = artKeyNow(item)
        if (gradients.containsKey(key)) return
        val parts = artPrefs().getString(key, null)?.split(',') ?: return
        if (parts.size != 6) return
        val v = IntArray(6)
        for (k in 0 until 6) v[k] = parts[k].toIntOrNull() ?: return
        gradients[key] = v[0] to v[1]
        quarters[key] = intArrayOf(v[2], v[3], v[4], v[5])
    }

    private fun saveCachedArt(item: MenuItem, pair: Pair<Int, Int>, qs: IntArray) {
        try {
            val sp = artPrefs()
            if (sp.all.size > 300) sp.edit().clear().apply()
            sp.edit().putString(item.artKey(), "${pair.first},${pair.second},${qs[0]},${qs[1]},${qs[2]},${qs[3]}").apply()
        } catch (_: Exception) { }
    }

    /** The `K` and `Q` messages of one song. */
    private fun colourMessages(i: Int): List<ByteArray> {
        val item = tracks[i]
        val key = artKeyNow(item)
        val gr = gradients[key] ?: return emptyList()
        val k = java.io.ByteArrayOutputStream()
        k.write('K'.code); k.write(i); k.write(1)
        for (v in intArrayOf(gr.first, gr.second)) { k.write(v and 0xFF); k.write((v shr 8) and 0xFF) }
        val q = java.io.ByteArrayOutputStream()
        q.write('Q'.code); q.write(i); q.write(1)
        for (v in quarters[key] ?: intArrayOf(0, 0, 0, 0)) { q.write(v and 0xFF); q.write((v shr 8) and 0xFF) }
        return listOf(k.toByteArray(), q.toByteArray())
    }

    /** The song that plays now gets its colours first, ahead of the rest of the list. */
    private fun sendCurrentColours(jumpQueue: Boolean = false) {
        val i = current
        if (i !in tracks.indices || i in colourSent) return
        val msgs = colourMessages(i)
        if (msgs.isEmpty()) return
        colourSent.add(i)
        if (jumpQueue) enqueueFirst(msgs) else msgs.forEach { enqueue(it) }
    }

    /** Colours from disk go out at once; the missing covers are downloaded (four at a time), the playing one first. */
    private fun startCovers() {
        val g = gen
        for (t in tracks) loadCachedArt(t)
        sendColours()
        val order = tracks.indices.sortedBy { if (it == current) -1 else it }
        for (i in order) {
            val item = freshShow(tracks[i])
            val key = item.artKey()
            if (gradients.containsKey(key)) continue
            ui.launch {
                if (g != gen) return@launch
                netLimit.acquire()
                try {
                    withContext(Dispatchers.IO) {
                        val bmp = source(item)
                        val pair = bmp?.let { WatchArt.gradient(it) } ?: WatchArt.fallback(split(item.name).first)
                        val qs = bmp?.let { WatchArt.quarters(it) } ?: WatchArt.fallbackQuarters(pair)
                        quarters[key] = qs
                        gradients[key] = pair
                        // only a real cover is kept on disk; a stand-in colour is tried again next time
                        if (bmp != null) saveCachedArt(item, pair, qs)
                    }
                } finally { netLimit.release() }
                if (g != gen) return@launch
                if (i == current) {
                    sendCurrentColours(jumpQueue = true)
                } else if (!colourPending) {
                    colourPending = true
                    handler.postDelayed({ colourPending = false; if (g == gen) sendColours() }, 200)
                }
            }
        }
    }

    /** One `K` message per run of songs whose colours are known and not yet on the watch. */
    private fun sendColours() {
        var i = 0
        while (i < tracks.size) {
            if (i in colourSent || gradients[artKeyNow(tracks[i])] == null) { i++; continue }
            val buf = java.io.ByteArrayOutputStream()
            val first = i
            var n = 0
            while (i < tracks.size && n < 30 && i !in colourSent) {
                val gr = gradients[artKeyNow(tracks[i])] ?: break
                for (v in intArrayOf(gr.first, gr.second)) { buf.write(v and 0xFF); buf.write((v shr 8) and 0xFF) }
                colourSent.add(i)
                i++; n++
            }
            if (n > 0) enqueue(byteArrayOf('K'.code.toByte(), first.toByte(), n.toByte()) + buf.toByteArray())
            // `Q`: the cover's four quarter colours for the player's background, at most 14 songs per message
            var j = first
            while (j < first + n) {
                val m = minOf(14, first + n - j)
                val qb = java.io.ByteArrayOutputStream()
                for (k in j until j + m) {
                    val qs = quarters[artKeyNow(tracks[k])] ?: intArrayOf(0, 0, 0, 0)
                    for (v in qs) { qb.write(v and 0xFF); qb.write((v shr 8) and 0xFF) }
                }
                enqueue(byteArrayOf('Q'.code.toByte(), j.toByte(), m.toByte()) + qb.toByteArray())
                j += m
            }
        }
    }

    /** `G`: seconds played and song length, read from the player. */
    private fun sendProgress() {
        if (!WatchAppState.open.value || mode < 0 || mode == MODE_CUSTOM) return
        if (mode == MODE_EXTERNAL) {
            // Also clears stale metadata if Android no longer exposes an active media session.
            sendExternalSnapshot()
            return
        }
        try {
            val msm = app.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val list = msm.getActiveSessions(MediaListenerService.getComponentName(app))
            val pkg = MediaMenuConfig.targetPackage(app)
            val c: MediaController = list.firstOrNull { it.packageName == pkg }
                ?: list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: return
            val st = c.playbackState ?: return
            var pos = st.position.coerceAtLeast(0L)
            if (st.state == PlaybackState.STATE_PLAYING) {
                pos += ((SystemClock.elapsedRealtime() - st.lastPositionUpdateTime).coerceAtLeast(0L) * st.playbackSpeed).toLong()
            }
            val dur = c.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
            val p = (pos / 1000).coerceIn(0L, 65535L).toInt()
            val d = (dur / 1000).coerceIn(0L, 65535L).toInt()
            enqueueFirst(listOf(byteArrayOf('G'.code.toByte(), (p and 0xFF).toByte(), (p shr 8).toByte(), (d and 0xFF).toByte(), (d shr 8).toByte())))
        } catch (e: Exception) { }
    }

    // ---- what the watch asks for ----

    private fun nowPlayingIs(name: String): Boolean = try {
        val msm = app.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        msm.getActiveSessions(MediaListenerService.getComponentName(app))
            .filter { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            .any {
                val title = it.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE).orEmpty()
                title.isNotBlank() && (name.contains(title, true) || title.contains(name, true))
            }
    } catch (e: Exception) {
        false
    }

    private fun select(index: Int) {
        if (mode < 0) return
        refreshList()
        val item = tracks.getOrNull(index) ?: return
        val g = groupOf(item) ?: return
        if (mode == MODE_CUSTOM) {
            current = index
            currentMode = mode
            ui.launch {
                val result = ActionRunner.run(app, g, item)
                WatchAppState.status.value = if (result.startsWith("SUCCESS")) "Opened ${item.name.take(30)}" else result.take(80)
                AppLogger.log("WatchApp", "custom ${item.name}: ${result.take(80)}")
            }
            return
        }
        rememberWatchSelection(index)
        // the same song or episode is already loaded in the player: only open the watch's player, do not restart it
        val state = activeState()
        // For a podcast, any media session is not enough: the player must really show this show's episode,
        // otherwise a second tap on a podcast that never started would only open the watch's player page.
        val loadedHere = state != null && (mode != 1 || podcastIsLoaded(item))
        if (current == index && currentMode == mode && loadedHere && !rowStale &&
            state == PlaybackState.STATE_PLAYING && nowPlayingIs(item.name)) {
            playing = state == PlaybackState.STATE_PLAYING
            enqueueFirst(listOf(byteArrayOf('N'.code.toByte(), index.toByte(), if (playing) 1 else 0)))
            sendSaved()
            handler.postDelayed({ sendProgress() }, 300)
            return
        }
        current = index
        currentMode = mode
        playing = true
        rowStale = false
        needsResync = false
        follow.launched(SystemClock.elapsedRealtime())
        enqueueFirst(listOf(byteArrayOf('N'.code.toByte(), index.toByte(), 1)))
        sendSaved()
        handler.postDelayed({ sendProgress() }, 1200)
        if (mode == MODE_HISTORY) History.mute()
        ui.launch {
            val saved = if (mode != MODE_HISTORY) null else MenuStore.groups.value.filter { it.type == GroupType.MUSIC }
                    .flatMap { gr -> gr.items.map { gr to it } }
                    .firstOrNull { it.second.name.equals(item.name, true) }
                val r = when {
                    saved != null -> ActionRunner.run(app, saved.first, saved.second)
                    mode == MODE_HISTORY -> History.replay(app, item)
                    else -> ActionRunner.run(app, g, item)
                }
            AppLogger.log("WatchApp", "play ${item.name}: ${r.take(120)}")
            if (r.startsWith("SUCCESS")) {
                WatchAppState.status.value = "Playing ${item.name.take(30)}"
            } else {
                // let the next tap try again instead of treating the item as loaded, and show why on the phone
                if (current == index && currentMode == mode) current = -1
                WatchAppState.status.value = r.take(100)
            }
        }
    }

    /** True when the live player shows the episode this podcast row is on. */
    private fun podcastIsLoaded(item: MenuItem): Boolean {
        val show = freshShow(item)
        val episode = PodcastFeed.decodeEpisodes(show.podcastEpisodes).getOrNull(show.podcastIndex)?.title ?: show.episode
        val live = MediaMenuService.instance?.watchAppMediaSnapshot()?.title ?: return false
        val want = episode.lowercase().filter { it.isLetterOrDigit() }
        val actual = live.lowercase().filter { it.isLetterOrDigit() }
        return want.isNotEmpty() && actual.isNotEmpty() && (actual.contains(want) || want.contains(actual))
    }

    /** The playback state of the media session that carries the music (playing, paused, buffering), or null. */
    private fun activeState(): Int? = try {
        val msm = app.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val list = msm.getActiveSessions(MediaListenerService.getComponentName(app))
        val pkg = MediaMenuConfig.targetPackage(app)
        val c = list.firstOrNull { it.packageName == pkg } ?: list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        val st = c?.playbackState?.state
        if (st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_PAUSED || st == PlaybackState.STATE_BUFFERING) st else null
    } catch (e: Exception) { null }

    private fun mediaKey(code: Int, name: String) {
        // the key goes to the player that the watch controls
        val preferred = MediaMenuConfig.targetPackage(app)
        val pkg = try {
            val msm = app.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val list = msm.getActiveSessions(MediaListenerService.getComponentName(app))
            (list.firstOrNull { it.packageName == preferred } ?: list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING })?.packageName ?: preferred
        } catch (e: Exception) { preferred }
        val r = TestEngine.sendMediaKeySession(app, pkg, code, name)
        if (!r.startsWith("SUCCESS")) TestEngine.sendMediaKeyAudioManager(app, code, name)
    }

    // ---- repeat this song / play next / delete ----

    private var repeatOne = false
    private val queue = ArrayList<MenuItem>()
    private var endHandledAt = 0L

    /** Looks twice a second for the end of the song: Android has no common "repeat" or "queue" command. */
    private val endCheck = object : Runnable {
        override fun run() {
            if (!repeatOne && queue.isEmpty()) return
            try {
                val msm = app.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                val list = msm.getActiveSessions(MediaListenerService.getComponentName(app))
                val pkg = MediaMenuConfig.targetPackage(app)
                val c = list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING && it.packageName == pkg }
                    ?: list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
                val st = c?.playbackState
                val dur = c?.metadata?.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION) ?: 0L
                val now = SystemClock.elapsedRealtime()
                if (c != null && st != null && dur > 0 && now - endHandledAt > 5000) {
                    val pos = st.position + ((now - st.lastPositionUpdateTime) * st.playbackSpeed).toLong()
                    if (dur - pos <= 1500) {
                        endHandledAt = now
                        if (repeatOne) {
                            c.transportControls.seekTo(0)
                        } else if (queue.isNotEmpty()) {
                            playQueued(queue.removeAt(0))
                        }
                    }
                }
            } catch (e: Exception) {
                AppLogger.logError("WatchApp", "end of song check", e)
            }
            handler.postDelayed(this, 500)
        }
    }

    private fun watchEnd() {
        handler.removeCallbacks(endCheck)
        handler.post(endCheck)
    }

    /** A tap: in the Playlists tab it opens a playlist (255 = back), otherwise it plays and counts the play. */
    private fun pickRow(index: Int) {
        if (mode == modePlaylist && (index == 255 || openPlaylist == null)) {
            openPlaylist = if (index == 255) null else tracks.getOrNull(index)?.id
            showList()
            return
        }
        if (mode == 0 || mode == modePlaylist) tracks.getOrNull(index)?.let {
            val key = "n:" + it.value
            homePrefs().edit().putInt(key, homePrefs().getInt(key, 0) + 1).apply()
        }
        select(index)
    }

    /** The rows changed: send them again. */
    private fun showList() {
        current = -1
        refreshList()
        sendList()
    }

    private fun sendHomeName() {
        var label = musicGroups().firstOrNull { it.id == pinned() }?.let { it.name + " playlist" } ?: ""
        while (label.toByteArray().size > 47) label = label.dropLast(1)
        enqueue(byteArrayOf('y'.code.toByte()) + label.toByteArray())
    }

    /** The play-next list, one message per song: `u count index name`. */
    private fun sendQueue() {
        val n = queue.size
        val out = if (n == 0) listOf(byteArrayOf('u'.code.toByte(), 0, 0)) else queue.mapIndexed { i, item ->
            var text = item.name
            while (text.toByteArray().size > 100) text = text.dropLast(1)
            byteArrayOf('u'.code.toByte(), n.toByte(), i.toByte()) + text.toByteArray()
        }
        enqueueFirst(out)
    }

    private fun playQueued(item: MenuItem) {
        val group = MenuStore.groups.value.firstOrNull { g -> g.items.any { it.id == item.id } }
        ui.launch {
            if (group != null) ActionRunner.run(app, group, item) else History.replay(app, item)
        }
    }

    /** Adds what was added to a shared playlist since it was imported. Songs removed here stay removed. */
    private fun refreshPlaylists() {
        if (System.currentTimeMillis() - refreshedAt < 60_000L) return
        refreshedAt = System.currentTimeMillis()
        val links = app.getSharedPreferences("playlist_links", Context.MODE_PRIVATE)
        val removed = homePrefs().getStringSet("removed", emptySet()).orEmpty()
        ui.launch(Dispatchers.IO) {
            for (group in musicGroups()) {
                val link = links.getString(group.name, null) ?: continue
                try {
                    val fresh = Playlists.fetch(link)?.items ?: continue
                    MenuStore.update(app) { list ->
                        list.map { g ->
                            if (g.id != group.id) return@map g
                            val have = g.items.map { it.value }.toSet()
                            g.copy(items = g.items + fresh.filter { it.value !in have && it.value !in removed })
                        }
                    }
                } catch (e: Exception) {
                    AppLogger.logError("WatchApp", "playlist refresh", e)
                }
            }
        }
    }

    private var refreshedAt = 0L

    /** Removes the row the watch long-pressed from its saved list (or from the history). */
    private fun deleteRow(index: Int) {
        if (mode < 0) return
        refreshList()
        if (mode == modePlaylist && openPlaylist == null) {
            val id = tracks.getOrNull(index)?.id ?: return
            MenuStore.update(app) { list -> list.filterNot { it.id == id } }
            showList()
            return
        }
        val item = tracks.getOrNull(index) ?: return
        if (mode == MODE_HISTORY) {
            val prefs = app.getSharedPreferences("watch_history", Context.MODE_PRIVATE)
            val arr = org.json.JSONArray(prefs.getString("items", "[]") ?: "[]")
            if (index < arr.length()) arr.remove(index)
            prefs.edit().putString("items", arr.toString()).apply()
        } else {
            val g = groupOf(item) ?: return
            val removed = homePrefs().getStringSet("removed", emptySet()).orEmpty() + item.value
            homePrefs().edit().putStringSet("removed", removed).apply()
            MenuStore.update(app) { list ->
                list.map { if (it.id == g.id) it.copy(items = it.items.filterNot { i -> i.id == item.id }) else it }
            }
        }
        current = -1
        refreshList()
        sendList()
    }

    private var toggledAt = 0L

    private fun toggle() {
        if (mode == MODE_EXTERNAL) {
            val snapshot = MediaMenuService.instance?.watchAppMediaSnapshot()
            externalCommand(if (snapshot?.playing == true) "PAUSE" else "PLAY")
            return
        }
        playing = !playing
        toggledAt = SystemClock.elapsedRealtime()
        mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "PLAY_PAUSE")
        handler.postDelayed({ sendProgress() }, 400)
    }

    private fun skip(forward: Boolean) {
        if (mode == MODE_EXTERNAL) { externalCommand(if (forward) "NEXT" else "PREV"); return }
        if (mode == 1) { podcastSkip(forward); return }
        if (mode < 0 || mode == MODE_CUSTOM) return
        // the player decides what comes next (its queue need not be the saved list): followLive shows what it chose
        liveTrack()?.let { follow.lock(it.title) }
        mediaKey(if (forward) KeyEvent.KEYCODE_MEDIA_NEXT else KeyEvent.KEYCODE_MEDIA_PREVIOUS, if (forward) "NEXT" else "PREVIOUS")
        handler.postDelayed({ sendProgress() }, 1200)
    }

    /** Podcasts: previous / next episode of the show that plays, then the watch gets the new episode's name. */
    private fun podcastSkip(forward: Boolean) {
        val index = current
        val shown = tracks.getOrNull(index) ?: return
        PodcastPlayback.ensureOrder(app, shown.id)
        val show = freshShow(shown)
        val target = show.podcastIndex + if (forward) 1 else -1
        val queue = PodcastFeed.decodeEpisodes(show.podcastEpisodes)
        if (target !in queue.indices) {
            AppLogger.log("WatchApp", "No ${if (forward) "next" else "previous"} episode of ${show.name}")
            return
        }
        val g = gen
        rowStale = false
        follow.launched(SystemClock.elapsedRealtime())
        ui.launch {
            PodcastPlayback.playEpisode(app, show.id, target)
            if (g != gen || mode != 1) return@launch
            refreshList()
            if (index in tracks.indices) {
                rememberWatchSelection(index)
                enqueueFirst(listOf(rowMessage(index), byteArrayOf('N'.code.toByte(), index.toByte(), 1)))
                playing = true
                sendSaved()
                colourSent.remove(index)
                startCovers()
            }
            handler.postDelayed({ sendProgress() }, 1500)
            AppLogger.log("WatchApp", "podcast ${if (forward) "next" else "previous"}: ${show.name} -> episode ${target + 1}")
        }
    }

    /** From WatchLink.pushMusic: keeps the watch app's title and picture in step when the player moves on by itself. */
    fun onMusic(state: Int, title: String, artist: String) {
        if (!WatchAppState.open.value || mode < 0 || mode == MODE_CUSTOM) return
        val nowPlaying = state == 2
        val changed = nowPlaying != playing
        playing = nowPlaying
        if (mode == MODE_EXTERNAL) {
            // Re-read the selected Android media session so title, artist, playback state and
            // position all come from the same player (including video/browser sessions).
            handler.postDelayed({ sendExternalSnapshot() }, 60L)
            return
        }
        // play / pause only: which song or episode shows is decided by followLive from the player itself
        if (tracks.isEmpty()) return
        if (changed) enqueue(byteArrayOf('S'.code.toByte(), if (playing) 1 else 0))
    }

    // ---- pictures ----

    private fun get(u: String): ByteArray? = try {
        val c = URL(u).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 6000
            c.readTimeout = 8000
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (X11; Linux x86_64; rv:120.0) Gecko/20100101 Firefox/120.0")
            if (c.responseCode in 200..299) c.inputStream.use { it.readBytes() } else null
        } finally { c.disconnect() }
    } catch (e: Exception) { null }

    private fun pictureUrl(item: MenuItem): String? {
        // a podcast shows the episode it is on, not the show's (or the newest episode's) picture
        val episode = item.episodeLink()
        youtubeVideoId(episode)?.let { return "https://i.ytimg.com/vi/$it/mqdefault.jpg" }
        if (episode.contains("open.spotify.com/episode")) spotifyArt(episode)?.let { return it }
        val v = item.value
        val yt = youtubeVideoId(v)
        if (yt != null) return "https://i.ytimg.com/vi/$yt/mqdefault.jpg"
        if (v.contains("open.spotify.com")) return spotifyArt(v)
        return podcastArtUrl(item)
    }

    private fun spotifyArt(link: String): String? {
        val o = get("https://open.spotify.com/oembed?url=" + java.net.URLEncoder.encode(link, "UTF-8")) ?: return null
        return try { JSONObject(String(o)).optString("thumbnail_url").ifBlank { null } } catch (e: Exception) { null }
    }

    /** The cover name of a list row as it is now (a podcast may have moved on since the list was read). */
    private fun artKeyNow(item: MenuItem): String = freshShow(item).artKey()

    /**
     * A podcast's cover: Apple Podcasts links through Apple's public lookup, anything else from the show's RSS feed
     * (itunes:image, the RSS image url, or a YouTube playlist feed's first media:thumbnail).
     */
    private fun podcastArtUrl(item: MenuItem): String? {
        val feed = item.podcastFeedUrl.trim()
        // YouTube / YouTube Music podcasts are saved as a playlist page link, which holds no picture of its own.
        val playlistId = listOf(item.value, feed).firstNotNullOfOrNull { link ->
            if (!link.contains("youtube.com", true) && !link.contains("youtu.be", true)) null
            else Regex("[?&](?:list|playlist_id)=([A-Za-z0-9_-]+)").find(link)?.groupValues?.get(1)
        }
        if (playlistId != null) {
            // 1) the playlist's own cover (for a podcast this is the show's artwork), from YouTube's public oEmbed
            val o = get("https://www.youtube.com/oembed?format=json&url=" +
                java.net.URLEncoder.encode("https://www.youtube.com/playlist?list=$playlistId", "UTF-8"))
            val art = o?.let { try { JSONObject(String(it)).optString("thumbnail_url").ifBlank { null } } catch (e: Exception) { null } }
            if (art != null) return art
            // 2) otherwise the newest saved episode's video thumbnail
            val newest = PodcastFeed.decodeEpisodes(item.podcastEpisodes).asReversed().firstNotNullOfOrNull { ep ->
                Regex("(?:[?&]v=|youtu\\.be/)([\\w-]{11})").find(ep.link)?.groupValues?.get(1)
            }
            if (newest != null) return "https://i.ytimg.com/vi/$newest/mqdefault.jpg"
            return null
        }
        for (link in listOf(item.value, feed)) {
            if (!link.contains("apple.com")) continue
            val id = Regex("/id(\\d+)").find(link)?.groupValues?.get(1) ?: continue
            val o = get("https://itunes.apple.com/lookup?id=$id&entity=podcast") ?: continue
            val art = try {
                val r = JSONObject(String(o)).optJSONArray("results")?.optJSONObject(0)
                r?.optString("artworkUrl600")?.ifBlank { null } ?: r?.optString("artworkUrl100")?.ifBlank { null }
            } catch (e: Exception) { null }
            if (art != null) return art
        }
        val url = feed.ifBlank { item.value.trim() }
        if (!url.startsWith("http", true)) return null
        val xml = get(url)?.let { String(it, Charsets.UTF_8) } ?: return null
        // only the part before the first episode: the show's own picture, not an episode's
        val head = xml.substringBefore("<item").substringBefore("<entry>").let { if (it.length < 200) xml else it }
        val found = Regex("<itunes:image[^>]*href\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).find(head)?.groupValues?.get(1)
            ?: Regex("<image>.*?<url>\\s*([^<\\s]+)\\s*</url>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(head)?.groupValues?.get(1)
            ?: Regex("<media:thumbnail[^>]*url\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).find(xml)?.groupValues?.get(1)
        return found?.replace("&amp;", "&")
    }

    /** A prepared cover: [code] is the size byte the watch gets, [px] holds [width] x [height] RGB565 pixels. */
    private class Cover(val code: Int, val width: Int, val height: Int, val px: IntArray)

    /** Pictures already turned into rectangles (also kept on disk, so each is worked out only once). */
    private val fitted = java.util.concurrent.ConcurrentHashMap<String, List<IntArray>>()
    private val fitLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    /** The most rectangles a cover ever takes, and what is left for one on a list of n rows (as in the watch app). */
    private const val MAX_RECTS = 150
    private const val SPARE_OBJECTS = 153
    private var warmJob: kotlinx.coroutines.Job? = null

    /**
     * The rectangles for a cover: ready-made if it was worked out before, otherwise worked out now and kept.
     * A song's first n rectangles are the same whatever the limit, so one result serves every list; the finer
     * podcast fit differs with the limit, so each limit is kept on its own.
     */
    private fun rectsFor(art: String, c: Cover, podcast: Boolean, budget: Int): List<IntArray>? {
        val limit = if (podcast) budget else MAX_RECTS
        val kind = "${if (podcast) "p" else "m"}.${c.code}.$limit.${c.px.contentHashCode()}"
        val key = "$art#$kind"
        val rects = fitted[key] ?: synchronized(fitLocks.getOrPut(key) { Any() }) {
            fitted[key] ?: (CoverStore.loadFit(app, art, kind)
                ?: CoverFit.rects(c.px, c.width, c.height, limit, fine = podcast)
                    ?.also { CoverStore.saveFit(app, art, kind, it) })
                ?.also {
                    if (fitted.size >= 160) fitted.clear()
                    fitted[key] = it
                }
        }
        return if (podcast) rects else rects?.take(budget)
    }

    /** The rectangle limit the watch will ask with on a list of [rows] songs (its Back row counts as one more). */
    private fun expectedBudget(rows: Int): Int =
        (SPARE_OBJECTS - rows - prefs().getInt("back_rows", 1)).coerceIn(1, MAX_RECTS)

    /** Works out the saved covers of the open list in the background, the rows near [around] first. */
    private fun warmCovers(around: Int, budget: Int) {
        warmJob?.cancel()
        // real pictures are small files made ahead of time; only block pictures need working out here
        if ((mode != 0 && mode != 1 && !(mode == 5 && openPlaylist != null)) || prefs().getBoolean("photo_ok", true)) return
        val podcast = mode == 1
        val wide = podcast && prefs().getBoolean("wide_ok", true)
        val items = tracks.indices.sortedBy { kotlin.math.abs(it - around) }.map { freshShow(tracks[it]) }
        warmJob = ui.launch(Dispatchers.Default) {
            for (item in items) {
                if (!isActive) return@launch
                val cover = savedCover(item, COVER_EDGE, wide) ?: continue
                rectsFor(item.artKey(), cover, podcast, budget)
            }
        }
    }

    /** A short Bluetooth interval while lists and pictures are on their way; back to the saving one when quiet. */
    private var boostUntil = 0L
    private val unboost = Runnable { if (!Remote.watchOpen.value && !audioActive) WatchLink.setFastLink(false) }

    private fun boostLink() {
        boostUntil = SystemClock.elapsedRealtime() + 8_000L
        WatchLink.setFastLink(true)
        handler.removeCallbacks(unboost)
        handler.postDelayed(unboost, 8_000L)
    }

    /** True while lists or pictures are on their way. */
    fun isBoosted(): Boolean = SystemClock.elapsedRealtime() < boostUntil

    private fun onMain(work: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) work() else handler.post(work)
    }

    /** The `I` message size byte of a 16:9 picture. */
    private const val WIDE_CODE = 0x80

    /**
     * The watch's list stopped on song [index] and asks for its cover as an [edge] x [edge] picture: `I` messages,
     * ahead of everything else in the queue. A song without a cover is answered with edge 0, so the watch stops waiting.
     * When the watch says it can ([wideOk]), a podcast whose picture is 16:9 is sent in that shape instead.
     */
    private fun sendThumb(index: Int, edge: Int, budget: Int, wideOk: Boolean, real: Boolean) {
        if (mode != 0 && mode != 1 && !(mode == 5 && openPlaylist != null)) return
        val item = freshShow(tracks.getOrNull(index) ?: return)
        val e = edge.coerceIn(2, 44)
        val wide = wideOk && mode == 1
        val g = gen
        coverWanted = index
        // pieces of other covers that have not gone out yet are not wanted any more
        out.removeAll { it.size > 1 && (it[0] == 'I'.code.toByte() || it[0] == 'P'.code.toByte()) }
        val podcast = mode == 1
        boostLink()
        prefs().edit().putBoolean("photo_ok", real).apply()
        if (real) {
            sendPhoto(item, index, wide, g)
            return
        }
        // remember how the watch counts, so covers can be worked out before it asks
        if (budget in 1 until MAX_RECTS) {
            prefs().edit().putInt("back_rows", (SPARE_OBJECTS - budget - tracks.size).coerceIn(0, 1)).apply()
        }
        prefs().edit().putBoolean("wide_ok", wideOk).apply()
        fun fit(c: Cover): Pair<Int, List<IntArray>>? = rectsFor(item.artKey(), c, podcast, budget)?.let { c.code to it }
        ui.launch {
            if (g != gen) return@launch
            // a prepared cover does not wait behind downloads
            var answer = withContext(Dispatchers.IO) { savedCover(item, e, wide)?.let(::fit) }
            if (answer == null) {
                netLimit.acquire()
                try {
                    answer = withContext(Dispatchers.IO) { cover(item, e, wide)?.let(::fit) }
                } finally { netLimit.release() }
            }
            if (g != gen || index != coverWanted) return@launch
            enqueueFirst(thumbMessages(index, answer?.first ?: 0, answer?.second))
            warmCovers(index, budget)
        }
    }

    /** Answers with the cover as a real picture: ready-made when it was prepared, otherwise made now. */
    private fun sendPhoto(item: MenuItem, index: Int, wide: Boolean, g: Int) {
        ui.launch {
            if (g != gen) return@launch
            // a prepared picture does not wait behind downloads
            var answer = withContext(Dispatchers.IO) { savedPhoto(item, wide) }
            if (answer == null) {
                netLimit.acquire()
                try {
                    answer = withContext(Dispatchers.IO) { makePhoto(item, wide) }
                } finally { netLimit.release() }
            }
            if (g != gen || index != coverWanted) return@launch
            enqueueFirst(photoMessages(index, answer))
            // If this on-demand request had to prepare a new local cover, also add it to the bounded watch cache
            // after the direct image response has been queued. The next visit can then use local watch storage.
            handler.post { queueArtworkSync() }
        }
    }

    private val EXTERNAL_ART = 0xFE
    private var artWanted = -1

    /** The watch's player asks for the big cover of song [index]: ready-made when kept, otherwise made now. */
    /** History rows keep no picture of their own: the cover of the song if it is the one playing, else none. */
    private fun sendHistoryArt(index: Int, shapes: Boolean) {
        val item = tracks.getOrNull(index) ?: return
        val g = gen
        artWanted = index
        ui.launch {
            fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
            val want = norm(item.name)
            var snap = MediaMenuService.instance?.watchAppMediaSnapshot()
            // a replay takes a moment to start
            var tries = 0
            while (tries++ < 8 && (snap == null || norm(snap.title) != want)) {
                kotlinx.coroutines.delay(1000)
                if (g != gen || index != artWanted) return@launch
                snap = MediaMenuService.instance?.watchAppMediaSnapshot()
            }
            val live = snap?.takeIf { norm(it.title) == want }
            val src = live?.artwork ?: live?.artworkUri?.takeIf { it.isNotBlank() }?.let {
                withContext(Dispatchers.IO) { loadExternalArtwork(it) }
            }
            val made = src?.takeIf { it.width > 0 && it.height > 0 }?.let { withContext(Dispatchers.IO) { packExternal(it, shapes) } }
            if (g != gen || index != artWanted) return@launch
            enqueueFirst(photoMessages(index, made?.let { Photo(false, it.second) }, made?.first ?: 2))
        }
    }

    private fun sendArt(index: Int, wantShapes: Boolean) {
        if (mode == MODE_HISTORY) { sendHistoryArt(index, wantShapes); return }
        if (mode != 0 && mode != 1 && !(mode == 5 && openPlaylist != null)) return
        // a podcast or a YouTube video keeps its picture's own shape; any other song's cover is square, even when
        // the link's thumbnail is a 16:9 frame
        val item0 = tracks.getOrNull(index)
        val video = item0 != null && item0.value.let { (it.contains("youtube.com", true) || it.contains("youtu.be", true)) && !it.contains("music.youtube.com", true) }
        val shapes = wantShapes && (mode == 1 || video)
        val item = freshShow(tracks.getOrNull(index) ?: return)
        val g = gen
        artWanted = index
        boostLink()
        ui.launch {
            if (g != gen) return@launch
            var pic = withContext(Dispatchers.IO) { CoverStore.loadArtAny(app, item.artKey(), shapes) }
            if (pic == null) {
                netLimit.acquire()
                try {
                    pic = withContext(Dispatchers.IO) { makeArt(item, shapes) }
                } finally { netLimit.release() }
            }
            if (g != gen || index != artWanted) return@launch
            enqueueFirst(photoMessages(index, pic?.let { Photo(false, it.second) }, pic?.first ?: 2))
        }
    }

    /**
     * Makes (and keeps) the big cover of a song, in its own shape when the watch app can show it: kind 3 (16:9) for
     * a picture 1.5:1 or wider, kind 4 (9:16) for one 1:1.5 or taller, else kind 2 (square). Null when there is no
     * picture to be had.
     */
    private fun makeArt(item: MenuItem, shapes: Boolean): Pair<Int, PhotoCodec.Packed>? = try {
        val src = source(item)?.takeIf { it.width > 0 && it.height > 0 }
        src?.let {
            val kind = when {
                !shapes -> 2
                it.width * 2 >= it.height * 3 -> 3
                it.height * 2 >= it.width * 3 -> 4
                else -> 2
            }
            val width = when (kind) { 3 -> PHOTO_ART_WIDE_W; 4 -> PHOTO_ART_TALL_W; else -> PHOTO_ART }
            val height = when (kind) { 3 -> PHOTO_ART_WIDE_H; 4 -> PHOTO_ART_TALL_H; else -> PHOTO_ART }
            PhotoCodec.pack(colours(it, width, height), width, height, PHOTO_ART_BYTES)?.let { packed ->
                CoverStore.saveArt(app, item.artKey(), packed, kind, shapes)
                kind to packed
            }
        }
    } catch (e: Exception) {
        AppLogger.logError("Covers", "art", e)
        null
    }

    /** A picture ready to send, and whether it is the 16:9 one. */
    private class Photo(val wide: Boolean, val packed: PhotoCodec.Packed)

    /** The prepared picture, or null when it still has to be made (or the picture's shape is not known yet). */
    private fun savedPhoto(item: MenuItem, wide: Boolean): Photo? {
        val art = item.artKey()
        val shape = if (wide) CoverStore.isWide(app, art) ?: return null else false
        return CoverStore.loadPhoto(app, art, shape)?.let { Photo(shape, it) }
    }

    /** Makes (and keeps) the real picture of a cover; null when there is none to be had. */
    private fun makePhoto(item: MenuItem, wide: Boolean): Photo? = try {
        val art = item.artKey()
        if (wide && CoverStore.isWide(app, art) == null) preparePodcast(item)
        savedPhoto(item, wide) ?: run {
            val shape = if (wide) CoverStore.isWide(app, art) else false
            val width = if (shape == true) PHOTO_WIDE_W else PHOTO_EDGE
            val height = if (shape == true) PHOTO_WIDE_H else PHOTO_EDGE
            val src = source(item)?.takeIf { it.width > 0 && it.height > 0 }
            if (src != null) {
                PhotoCodec.pack(colours(src, width, height), width, height)?.let {
                    // a podcast whose shape could not be checked is not kept: it is looked at again later
                    if (shape != null) CoverStore.savePhoto(app, art, shape, it)
                    Photo(shape == true, it)
                }
            } else {
                // no download now: the small cover saved earlier is better than nothing, and is not kept
                CoverStore.load(app, art, COVER_EDGE)?.let { small ->
                    val argb = IntArray(small.size) {
                        val c = small[it]
                        Color.rgb(((c shr 11) and 31) * 255 / 31, ((c shr 5) and 63) * 255 / 63, (c and 31) * 255 / 31)
                    }
                    val bitmap = Bitmap.createBitmap(argb, COVER_EDGE, COVER_EDGE, Bitmap.Config.ARGB_8888)
                    PhotoCodec.pack(colours(bitmap, PHOTO_EDGE, PHOTO_EDGE), PHOTO_EDGE, PHOTO_EDGE)
                        ?.let { Photo(false, it) }
                }
            }
        }
    } catch (e: Exception) {
        AppLogger.logError("Covers", "photo", e)
        null
    }

    /** [src], cut to the middle in the shape asked for and shrunk to [width] x [height] ARGB pixels. */
    private fun colours(src: Bitmap, width: Int, height: Int): IntArray {
        var cutW = src.width
        var cutH = (src.width.toLong() * height / width).toInt()
        if (cutH > src.height) {
            cutH = src.height
            cutW = (src.height.toLong() * width / height).toInt()
        }
        cutW = cutW.coerceIn(1, src.width)
        cutH = cutH.coerceIn(1, src.height)
        var cut = Bitmap.createBitmap(src, (src.width - cutW) / 2, (src.height - cutH) / 2, cutW, cutH)
        // halved step by step: shrinking a large picture in one go loses and invents detail
        while (cut.width >= width * 8 && cut.height >= height * 8) {
            cut = Bitmap.createScaledBitmap(cut, cut.width / 2, cut.height / 2, true)
        }
        val big = Bitmap.createScaledBitmap(cut, width * 4, height * 4, true)
        val all = IntArray(big.width * big.height)
        big.getPixels(all, 0, big.width, 0, 0, big.width, big.height)
        return IntArray(width * height) {
            val x = it % width
            val y = it / width
            var r = 0; var gr = 0; var bl = 0
            for (dy in 0 until 4) for (dx in 0 until 4) {
                val c = all[(y * 4 + dy) * big.width + x * 4 + dx]
                r += Color.red(c); gr += Color.green(c); bl += Color.blue(c)
            }
            Color.rgb((r + 8) / 16, (gr + 8) / 16, (bl + 8) / 16)
        }
    }

    /**
     * `P idx kind q(u16) offset(u16) total(u16) bytes...` in pieces that fit the watch app's 128-byte messages;
     * a total of 0 says there is no cover.
     */
    private fun photoMessages(index: Int, photo: Photo?, kindOverride: Int = -1): List<ByteArray> {
        fun message(kind: Int, q: Int, at: Int, total: Int, bytes: ByteArray) = byteArrayOf(
            'P'.code.toByte(), index.toByte(), kind.toByte(), q.toByte(), (q shr 8).toByte(),
            at.toByte(), (at shr 8).toByte(), total.toByte(), (total shr 8).toByte()
        ) + bytes
        if (photo == null) return listOf(message(maxOf(kindOverride, 0), 0, 0, 0, ByteArray(0)))
        val data = photo.packed.data
        return (data.indices step PHOTO_BYTES_PER_MESSAGE).map { at ->
            message(if (kindOverride >= 0) kindOverride else if (photo.wide) 1 else 0, photo.packed.q, at, data.size,
                data.copyOfRange(at, minOf(at + PHOTO_BYTES_PER_MESSAGE, data.size)))
        }
    }

    /** The cover as it is already saved on the phone, or null when something still has to be downloaded. */
    private fun savedCover(item: MenuItem, edge: Int, wide: Boolean): Cover? {
        val art = item.artKey()
        if (wide) {
            val shape = CoverStore.isWide(app, art) ?: return null
            if (shape) {
                return CoverStore.loadWide(app, art)?.let { Cover(WIDE_CODE, CoverStore.WIDE_W, CoverStore.WIDE_H, it) }
            }
        }
        return CoverStore.load(app, art, edge)?.let { Cover(edge, edge, edge, it) }
    }

    /** The saved cover, made first if needed. A picture whose shape can't be checked now is still shown square. */
    private fun cover(item: MenuItem, edge: Int, wide: Boolean): Cover? {
        savedCover(item, edge, wide)?.let { return it }
        if (wide && preparePodcast(item)) savedCover(item, edge, true)?.let { return it }
        return thumbPixels(item, edge)?.let { Cover(edge, edge, edge, it) }
    }

    /**
     * Looks at the shape of a podcast's picture and saves the 16:9 version when it is wide (1.5:1 or more; square
     * and nearly square pictures stay square). False when the picture could not be downloaded.
     */
    private fun preparePodcast(item: MenuItem): Boolean {
        val art = item.artKey()
        val src = source(item) ?: return false
        if (src.width <= 0 || src.height <= 0) return false
        val wide = src.width * 2 >= src.height * 3
        if (wide) CoverStore.saveWide(app, art, pixels(src, CoverStore.WIDE_W, CoverStore.WIDE_H))
        CoverStore.saveShape(app, art, wide)
        return true
    }

    /**
     * `I idx edge startLo startHi n total (x y w h colourLo colourHi)...`: at most [RECTS_PER_MESSAGE] rectangles a message, painted in
     * this order by the watch. A song without a cover is answered with edge 0.
     */
    private fun thumbMessages(index: Int, edge: Int, rects: List<IntArray>?): List<ByteArray> {
        if (rects == null || rects.isEmpty()) return listOf(byteArrayOf('I'.code.toByte(), index.toByte(), 0))
        val list = ArrayList<ByteArray>()
        var start = 0
        while (start < rects.size) {
            val n = minOf(RECTS_PER_MESSAGE, rects.size - start)
            val m = ByteArray(7 + 6 * n)
            m[0] = 'I'.code.toByte(); m[1] = index.toByte(); m[2] = edge.toByte()
            m[3] = start.toByte(); m[4] = (start shr 8).toByte(); m[5] = n.toByte(); m[6] = rects.size.toByte()
            for (k in 0 until n) {
                val r = rects[start + k]
                val o = 7 + 6 * k
                m[o] = r[0].toByte(); m[o + 1] = r[1].toByte(); m[o + 2] = r[2].toByte(); m[o + 3] = r[3].toByte()
                m[o + 4] = (r[4] and 0xFF).toByte(); m[o + 5] = ((r[4] shr 8) and 0xFF).toByte()
            }
            list.add(m)
            start += n
        }
        return list
    }

    /**
     * A song's cover as [edge] x [edge] RGB565 pixels, row by row, or null when it has none.
     */
    private fun thumbPixels(item: MenuItem, edge: Int): IntArray? {
        val art = item.artKey()
        val key = "$art#$edge"
        thumbs[key]?.let { return it }
        CoverStore.load(app, art, edge)?.let { thumbs[key] = it; return it }
        val src = source(item) ?: return null
        if (src.width <= 0 || src.height <= 0) return null
        val out = pixels(src, edge, edge)
        thumbs[key] = out
        CoverStore.save(app, art, edge, out)
        return out
    }

    /**
     * The middle of [src], cut to the shape of [width] x [height] and averaged block by block (a plain downscale of a
     * big cover to a few pixels is noisy), in full colour; [CoverFit] then chooses the rectangles the watch draws.
     */
    private fun pixels(src: Bitmap, width: Int, height: Int): IntArray {
        var cutW = src.width
        var cutH = (src.width.toLong() * height / width).toInt()
        if (cutH > src.height) {
            cutH = src.height
            cutW = (src.height.toLong() * width / height).toInt()
        }
        cutW = cutW.coerceIn(1, src.width)
        cutH = cutH.coerceIn(1, src.height)
        val cut = Bitmap.createBitmap(src, (src.width - cutW) / 2, (src.height - cutH) / 2, cutW, cutH)
        val big = Bitmap.createScaledBitmap(cut, width * 8, height * 8, true)
        val all = IntArray(big.width * big.height)
        big.getPixels(all, 0, big.width, 0, 0, big.width, big.height)
        val out = IntArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            var r = 0; var gr = 0; var bl = 0
            for (dy in 0 until 8) for (dx in 0 until 8) {
                val c = all[(y * 8 + dy) * big.width + x * 8 + dx]
                r += Color.red(c); gr += Color.green(c); bl += Color.blue(c)
            }
            // the average colour of the block, kept in full (RGB565) so fine differences survive
            val r8 = r / 64
            val g8 = gr / 64
            val b8 = bl / 64
            out[y * width + x] = ((r8 shr 3) shl 11) or ((g8 shr 2) shl 5) or (b8 shr 3)
        }
        return out
    }

    /**
     * Prepares the cover of every saved song and podcast as soon as it is saved (and once for those saved before),
     * one at a time in the background. A cover that could not be fetched is tried again after ten minutes, at the
     * next change of the saved list or the next start.
     */
    private fun prepareCovers() {
        ui.launch(Dispatchers.IO) {
            val failed = HashMap<String, Long>()
            // the list starts empty until it is read from storage: never delete covers because of that first empty value
            var seenList = false
            MenuStore.groups.collect { groups ->
                val items = groups.filter { it.type == GroupType.MUSIC || it.type == GroupType.PODCAST }
                    .flatMap { it.items }
                if (groups.isNotEmpty()) seenList = true
                if (seenList) {
                    // a song or podcast that was removed loses its saved cover (on disk and in memory)
                    val keep = items.mapTo(HashSet()) { it.artKey() }
                    val gone = try { CoverStore.prune(app, keep) } catch (e: Exception) {
                        AppLogger.logError("Covers", "prune", e); 0
                    }
                    thumbs.keys.removeAll { it.substringBeforeLast('#') !in keep }
                    imageBytes.keys.removeAll { it !in keep }
                    failed.keys.removeAll { it !in keep }
                    if (gone > 0) AppLogger.log("Covers", "deleted $gone saved cover(s) of removed items")
                }
                val podcastKeys = groups.filter { it.type == GroupType.PODCAST }
                    .flatMap { it.items }.mapTo(HashSet()) { it.artKey() }
                for (item in items) {
                    val art = item.artKey()
                    val podcast = art in podcastKeys
                    // a podcast also needs its picture's shape looked at (and its 16:9 version when it is wide)
                    val shaped = !podcast || when (CoverStore.isWide(app, art)) {
                        null -> false
                        true -> CoverStore.loadWide(app, art) != null
                        false -> true
                    }
                    if (shaped && CoverStore.has(app, art, COVER_EDGE) && savedPhoto(item, podcast) != null) {
                        fitAhead(groups, item, podcast)
                        continue
                    }
                    val last = failed[art]
                    if (last != null && SystemClock.elapsedRealtime() - last < 10 * 60_000L) continue
                    val held = imageBytes.containsKey(art)
                    netLimit.acquire()
                    val ready = try {
                        (shaped || preparePodcast(item)) && thumbPixels(item, COVER_EDGE) != null &&
                            makePhoto(item, podcast) != null && savedPhoto(item, podcast) != null
                    } catch (e: Exception) {
                        AppLogger.logError("Covers", "prepare", e)
                        false
                    } finally {
                        netLimit.release()
                    }
                    // the full downloaded picture is not kept in memory for songs nobody has looked at
                    if (!held) imageBytes.remove(art)
                    if (ready) fitAhead(groups, item, podcast) else failed[art] = SystemClock.elapsedRealtime()
                }
                // Some of the 24 priority songs may only become available after this background preparation pass.
                handler.post { queueArtworkSync() }
            }
        }
    }

    /** Works a prepared cover out into rectangles before the watch ever asks for it. */
    private fun fitAhead(groups: List<MenuGroup>, item: MenuItem, podcast: Boolean) {
        if (prefs().getBoolean("photo_ok", true)) return
        val cover = savedCover(item, COVER_EDGE, podcast && prefs().getBoolean("wide_ok", true)) ?: return
        val type = if (podcast) GroupType.PODCAST else GroupType.MUSIC
        val rows = groups.filter { it.type == type }.sumOf { it.items.size }.coerceAtMost(MAX_TRACKS)
        rectsFor(item.artKey(), cover, podcast, expectedBudget(rows))
    }

    /** The downloaded cover as a bitmap, or the placeholder. Each cover is downloaded once. */
    private fun source(item: MenuItem): Bitmap? {
        val art = item.artKey()
        var bytes = imageBytes[art]
        if (bytes == null) {
            bytes = pictureUrl(item)?.let { get(it) }
            if (bytes != null) imageBytes[art] = bytes
        }
        return bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
    }

    // ---- text the watch font can draw: ASCII and Cyrillic ----

    private fun drawable(ch: Char) = ch.code in 32..126 || ch.code in 0x0410..0x044F || ch == 'Ё' || ch == 'ё'

    internal fun watchText(name: String, index: Int, isTitle: Boolean): String {
        val plain = Normalizer.normalize(name, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        val sb = StringBuilder()
        for (ch in plain) {
            val c = if (drawable(ch)) ch else '?'
            if (c == '?' && sb.isNotEmpty() && sb.last() == '?') continue
            sb.append(c)
        }
        var s = sb.toString().trim()
        if (s.none { it != '?' && it != ' ' && it != '-' }) s = if (isTitle) "Song ${index + 1}" else ""
        // at most TEXT_BYTES bytes, never cutting a character in half
        while (s.toByteArray(Charsets.UTF_8).size > TEXT_BYTES) s = s.dropLast(1)
        return s
    }
}
