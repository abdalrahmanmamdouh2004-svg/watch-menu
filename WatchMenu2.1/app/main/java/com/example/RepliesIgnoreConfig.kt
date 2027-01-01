package com.example

import android.content.Context

/** Separate ignore list used only by Watch Replies; it never changes the media Ignore list. */
object RepliesIgnoreConfig {
    data class AppGroup(val label: String, val packages: Set<String>)

    val groups = listOf(
        AppGroup("WhatsApp", setOf("com.whatsapp", "com.whatsapp.w4b")),
        AppGroup("Messenger", setOf("com.facebook.orca", "com.facebook.mlite")),
        AppGroup("Telegram", setOf("org.telegram.messenger", "org.telegram.messenger.web", "org.telegram.plus")),
        AppGroup("Instagram", setOf("com.instagram.android", "com.instagram.barcelona")),
        AppGroup("X", setOf("com.twitter.android", "com.twitter.android.lite")),
        AppGroup("Discord", setOf("com.discord"))
    )

    private const val PREFS = "watch_replies_ignore"
    private const val KEY_PACKAGES = "packages"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun ignored(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_PACKAGES, emptySet()).orEmpty().toSet()

    @Volatile var lookText = 100
    @Volatile var lookBubble = 100
    fun loadLook(context: Context) {
        val p = prefs(context); lookText = p.getInt("look_text", 100); lookBubble = p.getInt("look_bubble", 100)
    }
    fun setLook(context: Context, text: Int, bubble: Int) {
        lookText = text; lookBubble = bubble
        prefs(context).edit().putInt("look_text", text).putInt("look_bubble", bubble).apply()
        Replies.sendLook()
    }

    /** The watch keyboard's two languages (hold Space to switch): 0 English, 1 Arabic, 2 Hindi, 4 Italian, 5 German, 6 Russian; the second can be 3 = none. */
    val keyboardNames = listOf("English", "Arabic", "Hindi", "None", "Italian", "German", "Russian")
    /** The languages in the order Keyboard 1 steps through them. */
    val languages = listOf(0, 1, 2, 4, 5, 6)
    @Volatile var kb1 = 0
    @Volatile var kb2 = 1
    fun loadKeyboards(context: Context) {
        val p = prefs(context)
        kb1 = p.getInt("kb1", 0).coerceIn(0, 6).let { if (it == 3) 0 else it }
        kb2 = p.getInt("kb2", 1).coerceIn(0, 6)
        if (kb2 == kb1) kb2 = 3
    }
    /** What the second keyboard can be: none, or a language other than the first. */
    fun secondChoices(first: Int): List<Int> = listOf(3) + languages.filter { it != first }
    fun setKeyboards(context: Context, first: Int, second: Int) {
        kb1 = if (first in languages) first else 0
        kb2 = if (second == kb1) 3 else second.coerceIn(0, 6)
        prefs(context).edit().putInt("kb1", kb1).putInt("kb2", kb2).apply()
        Replies.sendKeyboards()
        LangPacks.sync(context.applicationContext) // show preparation progress and install the newly selected language resources
    }

    private const val KEY_CUSTOM = "custom"
    @Volatile var customCache: Set<String> = emptySet()

    /** Apps the user added with the + button (they get the generic grey icon). */
    fun customs(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_CUSTOM, emptySet()).orEmpty().toSet().also { customCache = it }

    fun setCustoms(context: Context, packages: Set<String>) {
        customCache = packages.toSet()
        prefs(context).edit().putStringSet(KEY_CUSTOM, packages.toSet()).apply()
        Replies.refreshIgnored(context.applicationContext)
    }

    fun isIgnored(context: Context, packageName: String): Boolean =
        packageName in ignored(context)

    fun setIgnored(context: Context, packages: Set<String>) {
        prefs(context).edit().putStringSet(KEY_PACKAGES, packages.toSet()).apply()
        Replies.refreshIgnored(context.applicationContext)
    }
}
