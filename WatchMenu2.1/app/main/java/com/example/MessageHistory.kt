package com.example

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Saved messages of the chat apps Watch Replies handles (WhatsApp, Messenger, Telegram, Instagram, X, Discord). A
 * notification only holds the last few messages of a chat, so with "Save messages" on for an app every message it shows
 * is kept here, in the app's private storage, and the watch can be given more than the notification still has.
 * Off by default. Nothing leaves the phone.
 */
object MessageHistory {
    private const val PREFS = "replies_history"

    private class Db(c: Context) : SQLiteOpenHelper(c.applicationContext, "replies_history.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE m(app TEXT NOT NULL, chat TEXT NOT NULL, at INTEGER NOT NULL, line TEXT NOT NULL, UNIQUE(chat, at, line))")
            db.execSQL("CREATE INDEX m_chat ON m(chat, at)")
            db.execSQL("CREATE INDEX m_app ON m(app, at)")
        }
        override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {}
    }

    @Volatile private var db: Db? = null
    private fun db(c: Context): Db = db ?: synchronized(this) { db ?: Db(c).also { db = it } }

    /** The name of the app group a package belongs to ("WhatsApp", ...), null for any other app. */
    fun groupOf(pkg: String): String? = RepliesIgnoreConfig.groups.firstOrNull { pkg in it.packages }?.label

    fun enabled(c: Context, app: String): Boolean = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("save_$app", false)

    /** Turning it off keeps what is saved (it can be deleted from the same screen). */
    fun setEnabled(c: Context, app: String, on: Boolean) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("save_$app", on).apply()
    }

    /** Keeps these messages (line, time) of a chat; one already saved is not saved twice. */
    fun add(c: Context, app: String, chat: String, lines: List<Pair<String, Long>>) {
        if (lines.isEmpty()) return
        try {
            val w = db(c).writableDatabase
            w.beginTransaction()
            try {
                for ((line, at) in lines) {
                    // The message timestamp is the event identity. Do not merge two real messages
                    // merely because they contain the same text a few seconds apart.
                    val dup = w.rawQuery("SELECT 1 FROM m WHERE chat=? AND line=? AND at=? LIMIT 1", arrayOf(chat, line, at.toString())).use { it.moveToFirst() }
                    if (dup) continue
                    w.insertWithOnConflict("m", null, ContentValues().apply {
                        put("app", app); put("chat", chat); put("at", at); put("line", line)
                    }, SQLiteDatabase.CONFLICT_IGNORE)
                }
                w.setTransactionSuccessful()
            } finally { w.endTransaction() }
        } catch (e: Exception) { AppLogger.logError("History", "save", e) }
    }

    /** [limit] saved messages of a chat, newest first, skipping the newest [offset] (the watch pages back through these). */
    fun page(c: Context, chat: String, offset: Int, limit: Int): List<String> = try {
        db(c).readableDatabase.rawQuery("SELECT line FROM m WHERE chat=? ORDER BY at DESC, rowid DESC LIMIT ? OFFSET ?", arrayOf(chat, limit.toString(), offset.toString())).use { q ->
            val out = ArrayList<String>()
            while (q.moveToNext()) out.add(q.getString(0))
            out
        }
    } catch (e: Exception) { emptyList() }

    /** The last [n] saved messages of a chat, oldest first. */
    fun recent(c: Context, chat: String, n: Int): List<Pair<String, Long>> = try {
        db(c).readableDatabase.rawQuery("SELECT line, at FROM m WHERE chat=? ORDER BY at DESC LIMIT ?", arrayOf(chat, n.toString())).use { q ->
            val out = ArrayList<Pair<String, Long>>()
            while (q.moveToNext()) out.add(q.getString(0) to q.getLong(1))
            out.reversed()
        }
    } catch (e: Exception) { emptyList() }

    /** How many messages of an app are saved from the last [millis] ms (0 = all of them). */
    fun count(c: Context, app: String, millis: Long = 0L): Int = try {
        val since = if (millis > 0) System.currentTimeMillis() - millis else 0L
        db(c).readableDatabase.rawQuery("SELECT COUNT(*) FROM m WHERE app=? AND at>=?", arrayOf(app, since.toString())).use { q -> if (q.moveToFirst()) q.getInt(0) else 0 }
    } catch (e: Exception) { 0 }

    /** Deletes an app's saved messages from the last [millis] ms (0 = all of them); returns how many went. */
    fun delete(c: Context, app: String, millis: Long = 0L): Int = try {
        val since = if (millis > 0) System.currentTimeMillis() - millis else 0L
        db(c).writableDatabase.delete("m", "app=? AND at>=?", arrayOf(app, since.toString()))
    } catch (e: Exception) { AppLogger.logError("History", "delete", e); 0 }
}
