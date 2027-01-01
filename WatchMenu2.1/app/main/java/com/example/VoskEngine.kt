package com.example

import android.content.Context
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Offline speech to text (Vosk). A model is a folder in the app's files: model-en-us for English, model-ar for Arabic,
 * model-hi for Hindi. The user installs and deletes them in Watch Replies settings (VoskModels.kt). A model that is
 * bundled in app/src/main/assets (see assets/README.txt) is still copied out once, as before. A language without a
 * model (or not loaded yet) uses the other recognizers.
 */
object VoskEngine {
    internal fun folder(tag: String) = when (tag) { "en-US" -> "model-en-us"; "ar-EG" -> "model-ar"; "hi-IN" -> "model-hi"; "it-IT" -> "model-it"; "de-DE" -> "model-de"; "ru-RU" -> "model-ru"; else -> null }
    private val models = ConcurrentHashMap<String, Model>()
    private val loading = ConcurrentHashMap.newKeySet<String>()

    fun ready(tag: String) = models.containsKey(tag)

    /** True when the model's folder is complete on the phone (installed by the user, or copied from assets). */
    fun installed(context: Context, tag: String): Boolean {
        val name = folder(tag) ?: return false
        return File(File(context.applicationContext.filesDir, name), ".copied").exists()
    }

    /** Starts loading the model of [tag] in the background; does nothing when it is loaded, loading, or not installed. */
    fun load(context: Context, tag: String) {
        val name = folder(tag) ?: return
        if (ready(tag) || !loading.add(tag)) return
        val app = context.applicationContext
        Thread {
            try {
                val dir = File(app.filesDir, name)
                val done = File(dir, ".copied")
                if (!done.exists()) {
                    if (app.assets.list(name).isNullOrEmpty()) {
                        AppLogger.log("Vosk", "no $name installed or in assets: another recognizer stays in use")
                        return@Thread
                    }
                    dir.deleteRecursively()
                    copy(app, name, dir)
                    done.writeText("1")
                }
                models[tag] = Model(dir.absolutePath)
                AppLogger.log("Vosk", "$name loaded")
            } catch (e: Throwable) {
                AppLogger.logError("Vosk", "load $name", e)
            } finally {
                loading.remove(tag)
            }
        }.start()
    }

    /** Frees the loaded model of [tag] (call before deleting its folder). */
    fun unload(tag: String) {
        models.remove(tag)?.let { try { it.close() } catch (_: Throwable) { } }
    }

    fun recognizer(tag: String): Recognizer? = models[tag]?.let { Recognizer(it, 16000f) }

    private fun copy(context: Context, from: String, to: File) {
        val names = context.assets.list(from).orEmpty()
        if (names.isEmpty()) {
            to.parentFile?.mkdirs()
            context.assets.open(from).use { i -> to.outputStream().use { o -> i.copyTo(o) } }
        } else {
            to.mkdirs()
            for (n in names) copy(context, "$from/$n", File(to, n))
        }
    }
}
