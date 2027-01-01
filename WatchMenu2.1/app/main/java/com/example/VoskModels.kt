package com.example

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.mutableStateMapOf
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Install / delete the offline voice models from Watch Replies settings.
 * - The download size is read from the server (HEAD request) so it is never a guess; a built-in estimate shows when offline.
 * - The zip is unpacked while it downloads (no zip file is kept), into "<folder>.tmp"; only a complete, valid model is
 *   renamed to its real folder, so a failed or cancelled download never leaves a half model behind.
 * - After install the model is loaded at once (VoskEngine.load); after delete it is freed first (VoskEngine.unload).
 * To offer another model (for example a bigger Arabic one) change a url in [packs].
 */
object VoskModels {
    /** One downloadable model of a language: a Vosk .zip, or a Whisper ggml .bin ([whisper], 64-bit phones only). */
    data class Variant(
        val title: String, val url: String, val fallbackBytes: Long?, val note: String,
        val whisper: Boolean = false, val acft: Boolean = false
    ) {
        /** The model's name as shown (small) under the title, taken from its file name. */
        val model: String get() = url.substringAfterLast('/').substringBefore('?').removeSuffix(".zip").removeSuffix(".bin")
    }

    data class Pack(val tag: String, val label: String, val variants: List<Variant>)

    sealed interface State {
        data class Absent(val downloadBytes: Long?) : State
        data class Downloading(val percent: Int) : State
        data class Installed(val diskBytes: Long) : State
        data class Failed(val message: String, val downloadBytes: Long?) : State
    }

    private const val MB = 1024L * 1024L

    private const val TAIL = " Works without internet. Less accurate than an online recognizer. Tap an installed model to delete it."

    val packs = listOf(
        Pack("en-US", "English", listOf(
            Variant("US English", "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip", 40 * MB, "Small English model.$TAIL")
        )),
        Pack("ar-EG", "Arabic", listOf(
            Variant("Arabic", "https://alphacephei.com/vosk/models/vosk-model-ar-mgb2-0.4.zip", 318 * MB,
                "Standard Arabic model. A large download.$TAIL"),
            Variant("Tunisian Arabic", "https://alphacephei.com/vosk/models/vosk-model-small-ar-tn-0.1-linto.zip", 158 * MB,
                "Small Arabic model.$TAIL"),
            Variant("Egyptian Arabic", "https://huggingface.co/AshrafMMahdy/futo-egyptian-arabic-models/resolve/main/small_egy_acft_q5_0.bin", 175 * MB,
                "Whisper model. Slower and heavier, needs a stronger phone. Works without internet. Tap an installed model to delete it.",
                whisper = true, acft = true)
        )),
        Pack("hi-IN", "Hindi", listOf(
            Variant("Hindi", "https://alphacephei.com/vosk/models/vosk-model-small-hi-0.22.zip", 42 * MB, "Small Hindi model. Works without internet. Tap an installed model to delete it.")
        )),
        Pack("it-IT", "Italian", listOf(
            Variant("Italian", "https://alphacephei.com/vosk/models/vosk-model-small-it-0.22.zip", 48 * MB, "Small Italian model.$TAIL")
        )),
        Pack("de-DE", "German", listOf(
            Variant("German", "https://alphacephei.com/vosk/models/vosk-model-small-de-0.15.zip", 45 * MB, "Small German model.$TAIL")
        )),
        Pack("ru-RU", "Russian", listOf(
            Variant("Russian", "https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip", 45 * MB, "Small Russian model.$TAIL")
        ))
    )

    /** What the settings page shows; written from background threads, read by Compose. */
    val states = mutableStateMapOf<String, State>()

    private val sizes = ConcurrentHashMap<String, Long>()
    private val cancelled = ConcurrentHashMap.newKeySet<String>()
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    fun mb(bytes: Long) = "${maxOf(1L, (bytes + MB / 2) / MB)} MB"

    private fun key(p: Pack, i: Int) = "${p.tag}#$i"

    /** The download size of variant [i] of the language (null: unknown). */
    fun sizeOf(p: Pack, i: Int): Long? = sizes[key(p, i)] ?: p.variants[i].fallbackBytes
    private fun known(p: Pack): Long? = sizeOf(p, 0)
    private fun dir(app: Context, tag: String) = File(app.filesDir, VoskEngine.folder(tag)!!)

    private fun isInstalled(app: Context, tag: String) = VoskEngine.installed(app, tag) || WhisperEngine.installed(app, tag)

    private fun installedBytes(app: Context, tag: String) =
        if (WhisperEngine.installed(app, tag)) WhisperEngine.file(app, tag).length() else diskSize(dir(app, tag))

    private fun diskSize(f: File): Long =
        if (f.isFile) f.length() else f.listFiles().orEmpty().sumOf { diskSize(it) }

    /** Reads what is installed, then asks the server for the sizes still unknown. Call from a background thread. */
    fun refresh(context: Context) {
        val app = context.applicationContext
        for (p in packs) {
            if (states[p.tag] is State.Downloading) continue
            if (isInstalled(app, p.tag)) states[p.tag] = State.Installed(installedBytes(app, p.tag))
            else if (states[p.tag] !is State.Failed) states[p.tag] = State.Absent(known(p))
        }
        for (p in packs) {
            if (states[p.tag] !is State.Absent) continue
            for ((i, v) in p.variants.withIndex()) {
                if (sizes.containsKey(key(p, i))) continue
                try {
                    client.newCall(Request.Builder().url(v.url).head().build()).execute().use { r ->
                        r.header("Content-Length")?.toLongOrNull()?.let { sizes[key(p, i)] = it }
                    }
                    if (states[p.tag] is State.Absent) states[p.tag] = State.Absent(known(p))
                } catch (_: Exception) { /* offline: the estimate stays */ }
            }
        }
    }

    fun cancel(tag: String) { cancelled.add(tag) }

    fun install(context: Context, p: Pack, variant: Int = 0) {
        val v = p.variants[variant]
        if (v.whisper) { installWhisper(context, p, variant); return }
        if (states[p.tag] is State.Downloading) return
        val app = context.applicationContext
        cancelled.remove(p.tag)
        states[p.tag] = State.Downloading(0)
        Thread {
            val name = VoskEngine.folder(p.tag) ?: return@Thread
            val tmp = File(app.filesDir, "$name.tmp")
            try {
                tmp.deleteRecursively()
                tmp.mkdirs()
                client.newCall(Request.Builder().url(v.url).build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    val body = resp.body ?: throw IOException("empty answer")
                    val total = body.contentLength()
                    if (total > 0) {
                        sizes[key(p, variant)] = total
                        // unpacked models are bigger than the download: ask for a safe margin
                        if (app.filesDir.usableSpace < total * 2) throw IOException("not enough space")
                    }
                    var last = -1
                    val counting = Counting(body.byteStream()) { n ->
                        if (total > 0) {
                            val pct = (n * 100 / total).toInt().coerceIn(0, 99)
                            if (pct != last) { last = pct; states[p.tag] = State.Downloading(pct) }
                        }
                    }
                    unzip(counting, tmp, p.tag)
                }
                if (!File(tmp, "am").isDirectory || !File(tmp, "conf").isDirectory) throw IOException("not a Vosk model")
                val dir = File(app.filesDir, name)
                dir.deleteRecursively()
                if (!tmp.renameTo(dir)) throw IOException("could not save")
                File(dir, ".copied").writeText("1")
                states[p.tag] = State.Installed(diskSize(dir))
                VoskEngine.load(app, p.tag)
            } catch (e: Exception) {
                tmp.deleteRecursively()
                states[p.tag] =
                    if (cancelled.remove(p.tag)) State.Absent(known(p))
                    else State.Failed((e.message ?: "error").take(40), known(p))
                AppLogger.logError("VoskModels", "install ${p.tag}", e)
            }
        }.start()
    }

    private enum class Kind { ZIP, WHISPER }

    /** Tells the two file types apart by their first bytes: "PK" is a zip (Vosk); anything else is tried as a Whisper model. */
    private fun sniff(app: Context, uri: Uri): Kind {
        val head = ByteArray(4)
        val n = app.contentResolver.openInputStream(uri)?.use { it.read(head) } ?: throw IOException("can't open the file")
        return if (n >= 2 && head[0] == 0x50.toByte() && head[1] == 0x4B.toByte()) Kind.ZIP else Kind.WHISPER
    }

    private fun queryName(app: Context, uri: Uri): String =
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
        } ?: ""

    private fun querySize(app: Context, uri: Uri): Long =
        app.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
        } ?: -1L

    /**
     * Installs the user's own model for a language from a file they picked: a Vosk model as a .zip, or a Whisper model as
     * a ggml .bin (the type is read from the file itself). It replaces the language's current model only once the new
     * one is complete; on any failure the old model (if there was one) stays as it was.
     */
    fun importFile(context: Context, p: Pack, uri: Uri) {
        if (states[p.tag] is State.Downloading) return
        val app = context.applicationContext
        cancelled.remove(p.tag)
        states[p.tag] = State.Downloading(0)
        Thread {
            val name = VoskEngine.folder(p.tag) ?: return@Thread
            val tmp = File(app.filesDir, "$name.tmp")
            val tmpBin = File(WhisperEngine.file(app, p.tag).path + ".tmp")
            try {
                tmp.deleteRecursively()
                tmpBin.delete()
                val total = querySize(app, uri)
                when (sniff(app, uri)) {
                    Kind.ZIP -> importVoskZip(app, p, uri, name, tmp, total)
                    Kind.WHISPER -> importWhisper(app, p, uri, tmpBin, total)
                }
            } catch (e: Exception) {
                tmp.deleteRecursively()
                tmpBin.delete()
                states[p.tag] =
                    if (isInstalled(app, p.tag)) State.Installed(installedBytes(app, p.tag))
                    else if (cancelled.remove(p.tag)) State.Absent(known(p))
                    else State.Failed((e.message ?: "error").take(40), known(p))
                AppLogger.logError("VoskModels", "import ${p.tag}", e)
            }
        }.start()
    }

    private fun progress(tag: String, total: Long): (Long) -> Unit = { n: Long ->
        if (total > 0) {
            val pct = (n * 100 / total).toInt().coerceIn(0, 99)
            if ((states[tag] as? State.Downloading)?.percent != pct) states[tag] = State.Downloading(pct)
        }
    }

    private fun importVoskZip(app: Context, p: Pack, uri: Uri, name: String, tmp: File, total: Long) {
        if (total > 0 && app.filesDir.usableSpace < total * 2) throw IOException("not enough space")
        tmp.mkdirs()
        val input = app.contentResolver.openInputStream(uri) ?: throw IOException("can't open the file")
        input.use { raw -> unzip(Counting(raw, progress(p.tag, total)), tmp, p.tag, stripTop = false) }
        val root = findModelRoot(tmp) ?: throw IOException("not a Vosk model zip")
        VoskEngine.unload(p.tag)
        WhisperEngine.remove(app, p.tag)
        val dir = File(app.filesDir, name)
        dir.deleteRecursively()
        if (!root.renameTo(dir)) throw IOException("could not save")
        tmp.deleteRecursively()
        File(dir, ".copied").writeText("1")
        states[p.tag] = State.Installed(diskSize(dir))
        VoskEngine.load(app, p.tag)
    }

    /** Downloads the language's Whisper model (its [Alt]) straight into the app, same safety as the zip install. */
    private fun installWhisper(context: Context, p: Pack, variant: Int) {
        val alt = p.variants[variant]
        if (states[p.tag] is State.Downloading) return
        val app = context.applicationContext
        cancelled.remove(p.tag)
        states[p.tag] = State.Downloading(0)
        Thread {
            val tmpBin = File(WhisperEngine.file(app, p.tag).path + ".tmp")
            try {
                if (!WhisperEngine.supported) throw IOException("this phone can't run Whisper")
                tmpBin.delete()
                client.newCall(Request.Builder().url(alt.url).build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    val body = resp.body ?: throw IOException("empty answer")
                    val total = body.contentLength()
                    if (total > 0) {
                        sizes[key(p, variant)] = total
                        if (app.filesDir.usableSpace < total + 100L * MB) throw IOException("not enough space")
                    }
                    val counting = Counting(body.byteStream(), progress(p.tag, total))
                    tmpBin.outputStream().use { o ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            val n = counting.read(buf)
                            if (n < 0) break
                            if (cancelled.contains(p.tag)) throw IOException("cancelled")
                            o.write(buf, 0, n)
                        }
                    }
                    if (total > 0 && tmpBin.length() != total) throw IOException("download cut off")
                }
                commitWhisper(app, p, tmpBin, alt.acft)
            } catch (e: Exception) {
                tmpBin.delete()
                states[p.tag] =
                    if (isInstalled(app, p.tag)) State.Installed(installedBytes(app, p.tag))
                    else if (cancelled.remove(p.tag)) State.Absent(known(p))
                    else State.Failed((e.message ?: "error").take(40), known(p))
                AppLogger.logError("VoskModels", "install whisper ${p.tag}", e)
            }
        }.start()
    }

    /** A complete Whisper file in [tmpBin]: check that it loads, then it replaces whatever model the language had. */
    private fun commitWhisper(app: Context, p: Pack, tmpBin: File, acft: Boolean) {
        val probe = WhisperNative.init(tmpBin.absolutePath)
        if (probe == 0L) throw IOException("not a Whisper model file")
        WhisperNative.release(probe)
        VoskEngine.unload(p.tag)
        dir(app, p.tag).deleteRecursively()
        WhisperEngine.remove(app, p.tag)
        val dest = WhisperEngine.file(app, p.tag)
        if (!tmpBin.renameTo(dest)) throw IOException("could not save")
        if (acft) WhisperEngine.acftMarker(app, p.tag).writeText("1")
        states[p.tag] = State.Installed(dest.length())
    }

    private fun importWhisper(app: Context, p: Pack, uri: Uri, tmpBin: File, total: Long) {
        if (!WhisperEngine.supported) throw IOException("this phone can't run Whisper")
        if (total > 0 && app.filesDir.usableSpace < total + 100L * MB) throw IOException("not enough space")
        val input = app.contentResolver.openInputStream(uri) ?: throw IOException("can't open the file")
        input.use { raw ->
            val counting = Counting(raw, progress(p.tag, total))
            tmpBin.outputStream().use { o ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = counting.read(buf)
                    if (n < 0) break
                    if (cancelled.contains(p.tag)) throw IOException("cancelled")
                    o.write(buf, 0, n)
                }
            }
        }
        commitWhisper(app, p, tmpBin, queryName(app, uri).contains("acft", ignoreCase = true))
    }

    private fun isModel(f: File) = File(f, "am").isDirectory && File(f, "conf").isDirectory

    /** The model folder inside an unpacked zip: the zip's root, or the folder (up to two levels down) that holds am/ and conf/. */
    private fun findModelRoot(dest: File): File? {
        if (isModel(dest)) return dest
        for (a in dest.listFiles().orEmpty().filter { it.isDirectory }) {
            if (isModel(a)) return a
            for (b in a.listFiles().orEmpty().filter { it.isDirectory }) if (isModel(b)) return b
        }
        return null
    }

    fun delete(context: Context, p: Pack) {
        val app = context.applicationContext
        Thread {
            VoskEngine.unload(p.tag)
            dir(app, p.tag).deleteRecursively()
            WhisperEngine.remove(app, p.tag)
            states[p.tag] = State.Absent(known(p))
        }.start()
    }

    /** Unpacks a model zip as it arrives, dropping its top folder ("vosk-model-.../am/..." becomes "am/..."). */
    private fun unzip(input: InputStream, dest: File, tag: String, stripTop: Boolean = true) {
        val root = dest.canonicalPath + File.separator
        ZipInputStream(input).use { zip ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val e = zip.nextEntry ?: break
                if (cancelled.contains(tag)) throw IOException("cancelled")
                val rel = if (stripTop) e.name.substringAfter('/', "") else e.name
                if (rel.isEmpty()) continue
                val out = File(dest, rel)
                if (!out.canonicalPath.startsWith(root)) throw IOException("bad zip")
                if (e.isDirectory) { out.mkdirs(); continue }
                out.parentFile?.mkdirs()
                out.outputStream().use { o ->
                    while (true) {
                        val n = zip.read(buf)
                        if (n < 0) break
                        if (cancelled.contains(tag)) throw IOException("cancelled")
                        o.write(buf, 0, n)
                    }
                }
            }
        }
    }

    /** Counts the compressed bytes that came in, for the percentage. */
    private class Counting(input: InputStream, private val onBytes: (Long) -> Unit) : FilterInputStream(input) {
        private var total = 0L
        override fun read(): Int {
            val b = super.read()
            if (b >= 0) { total++; onBytes(total) }
            return b
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) { total += n; onBytes(total) }
            return n
        }
    }
}
