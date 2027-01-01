package com.example

import android.app.Notification
import android.app.Person
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32

/** Sender pictures for Watch Replies. The phone keeps the compressed form in a small persistent cache. */
object Avatars {
    private const val SIDE = 64
    /** PhotoCodec's format and the watch decoder both accept at most 833 compressed bytes. */
    private const val LIMIT = PhotoCodec.MAX_BYTES
    private const val CACHE_MAGIC = 0x52415634 // RAV4: sender portraits + original package icon resources
    private const val PACKAGE_INDEX_PREFS = "replies_avatar_package_index"
    private const val CACHE_MAX_AGE_MS = 14L * 24L * 60L * 60L * 1000L
    private const val CACHE_MAX_FILES = 64

    class Picture(val hash: Int, val q: Int, val data: ByteArray)
    internal data class Source(val icon: Icon?, val appIcon: Drawable?, val cacheKey: String)
    private data class CachedAppIcon(val lastUpdateTime: Long, val drawable: Drawable)

    private val ready = ConcurrentHashMap<String, Picture>() // by conversation key, ready for the current watch session
    private val appIconCache = ConcurrentHashMap<String, CachedAppIcon>() // original package icons, invalidated on app update
    private val generations = ConcurrentHashMap<String, AtomicLong>()
    private val indexLock = Any()
    private val worker = Executors.newSingleThreadExecutor()

    fun get(key: String): Picture? = ready[key]

    /** Prepare the original package icon as soon as an app is added in Watch Replies settings. */
    fun preloadAppIcon(context: Context, packageName: String) {
        val appContext = context.applicationContext
        worker.execute {
            try {
                preloadAppIconNow(appContext, packageName)
            } catch (e: Exception) {
                AppLogger.logError("Replies", "preload app icon $packageName", e)
            }
        }
    }

    /**
     * Forget every phone-side sender/app image known for one package, then prepare its app icon again.
     * Current notification identities are registered first so this also clears caches made by earlier builds.
     */
    fun restartPackageIcons(
        context: Context,
        packageName: String,
        conversations: List<Pair<String, Notification?>>,
        completed: () -> Unit
    ) {
        val appContext = context.applicationContext
        worker.execute {
            try {
                conversations.forEach { (conversationKey, notification) ->
                    rememberPackageIdentity(appContext, packageName, conversationKey)
                    if (notification != null) {
                        try {
                            val source = sourceOf(appContext, packageName, conversationKey, notification)
                            rememberPackageIdentity(appContext, packageName, source.cacheKey)
                        } catch (e: Exception) {
                            AppLogger.log("Replies", "could not index one sender icon for $packageName: ${e.javaClass.simpleName}")
                        }
                    }
                }
                val prefs = appContext.getSharedPreferences(PACKAGE_INDEX_PREFS, Context.MODE_PRIVATE)
                val identities = synchronized(indexLock) {
                    (prefs.getStringSet(packageIndexKey(packageName), emptySet()) ?: emptySet()).toSet()
                } + appIconIdentity(appContext, packageName)
                identities.forEach { identity ->
                    cacheFile(appContext, identity).delete()
                    senderBaseFile(appContext, identity).delete()
                    // Remove sender bases created by older versions too.
                    legacySenderBaseFile(appContext, identity).delete()
                    ready.remove(identity)
                    generations.computeIfAbsent(identity) { AtomicLong() }.incrementAndGet()
                }
                synchronized(indexLock) {
                    prefs.edit().remove(packageIndexKey(packageName)).apply()
                }
                appIconCache.remove(packageName)
                preloadAppIconNow(appContext, packageName)
            } catch (e: Exception) {
                AppLogger.logError("Replies", "restart icons for $packageName", e)
            } finally {
                completed()
            }
        }
    }

    private fun preloadAppIconNow(context: Context, packageName: String) {
        val drawable = loadOriginalAppIcon(context, packageName) ?: return
        val identity = appIconIdentity(context, packageName)
        rememberPackageIdentity(context, packageName, identity)
        val picture = readCache(context, identity) ?: compressDrawables(null, drawable)?.also {
            writeCache(context, identity, it)
        } ?: return
        ready[identity] = picture
        AppLogger.log("Replies", "original app icon prepared for $packageName")
    }

    private fun packageIndexKey(packageName: String) = "package:$packageName"

    private fun rememberPackageIdentity(context: Context, packageName: String, identity: String) {
        val prefs = context.getSharedPreferences(PACKAGE_INDEX_PREFS, Context.MODE_PRIVATE)
        synchronized(indexLock) {
            val key = packageIndexKey(packageName)
            val identities = HashSet(prefs.getStringSet(key, emptySet()) ?: emptySet())
            if (identities.add(identity)) prefs.edit().putStringSet(key, identities).apply()
        }
    }

    private fun appIconIdentity(context: Context, packageName: String): String {
        @Suppress("DEPRECATION")
        val updated = context.packageManager.getPackageInfo(packageName, 0).lastUpdateTime
        return "$packageName:app-icon:$updated"
    }

    /**
     * Prepares one conversation's current sender picture. A successful lookup calls back even when no picture
     * exists; a decode/extraction error does not, because it must not be mistaken for a confirmed missing avatar.
     * Cached bytes are delivered first, then refreshed from the latest notification icon when one is available.
     */
    fun prepare(context: Context, conversationKey: String, packageName: String, n: Notification, completed: (Picture?, Long) -> Unit) {
        val appContext = context.applicationContext
        val request = generations.computeIfAbsent(conversationKey) { AtomicLong() }.incrementAndGet()
        worker.execute {
            var cached: Picture? = null
            try {
                val source = sourceOf(appContext, packageName, conversationKey, n)
                rememberPackageIdentity(appContext, packageName, conversationKey)
                rememberPackageIdentity(appContext, packageName, source.cacheKey)
                val appIconPicture = source.appIcon?.let { icon ->
                    val iconKey = appIconIdentity(appContext, packageName)
                    rememberPackageIdentity(appContext, packageName, iconKey)
                    readCache(appContext, iconKey) ?: compressDrawables(null, icon)?.also { writeCache(appContext, iconKey, it) }
                }
                cached = readCache(appContext, source.cacheKey)
                if (cached != null && isCurrent(conversationKey, request)) {
                    ready[conversationKey] = cached
                    completed(cached, request)
                }

                // Keep a tiny lossless 64x64 base portrait on the phone. Notifications often omit
                // Person.icon after the first message; the saved base lets us still composite the
                // current original app icon badge without replacing the sender's photo.
                val senderDrawable = try { source.icon?.loadDrawable(appContext)?.mutate() } catch (_: Exception) { null }
                if (senderDrawable != null) {
                    try { writeSenderBase(appContext, source.cacheKey, senderDrawable) }
                    catch (e: Exception) { AppLogger.logError("Replies", "sender portrait base cache", e) }
                }
                val senderBase = senderDrawable ?: readSenderBase(appContext, source.cacheKey)
                AppLogger.log("Replies", "app icon ${if (source.appIcon != null) "available" else "missing"} for $packageName; sender photo=${senderBase != null}")

                // A real sender portrait remains the main image, with the original package icon
                // composited as a visible corner badge. If no portrait has ever been seen, use the
                // app icon as the main fallback; otherwise keep the previous portrait untouched.
                val fresh = when {
                    senderBase != null -> compressDrawables(senderBase, source.appIcon)
                    cached == null -> appIconPicture
                    else -> null // never replace a previously known sender portrait with the generic app icon
                }
                val result = fresh ?: cached
                if (!isCurrent(conversationKey, request)) return@execute

                if (fresh != null) {
                    val sourceLabel = if (senderBase != null) "sender photo + app badge" else "app icon fallback"
                    AppLogger.log("Replies", "avatar prepared for $packageName: $sourceLabel (${fresh.data.size} bytes)")
                    try {
                        writeCache(appContext, source.cacheKey, fresh)
                    } catch (e: Exception) {
                        AppLogger.logError("Replies", "picture cache", e)
                    }
                    ready[conversationKey] = fresh
                } else if (source.icon != null && cached == null) {
                    // An icon was supplied but could not be decoded/compressed. This is not a confirmed
                    // "no avatar" result: do not tell Replies to delete the last good portrait on the watch.
                    AppLogger.log("Replies", "sender avatar could not be decoded for $packageName; keeping prior watch image")
                    return@execute
                } else if (result == null) {
                    AppLogger.log("Replies", "no sender avatar available in notification for $packageName")
                    ready.remove(conversationKey)
                } else {
                    ready[conversationKey] = result
                }
                pruneCache(appContext)
                // If the cache was sent first, send again only when the fresh notification image differs.
                if (cached == null || result?.hash != cached.hash) completed(result, request)
            } catch (e: Exception) {
                AppLogger.logError("Replies", "picture", e)
                if (isCurrent(conversationKey, request)) {
                    val fallback = cached
                    if (fallback != null) {
                        ready[conversationKey] = fallback
                        completed(fallback, request)
                    } else {
                        // Extraction failed, which is different from a successful lookup with no avatar.
                        // Leave the watch's current picture untouched and let the next notification retry.
                        ready.remove(conversationKey)
                    }
                }
            }
        }
    }

    internal fun isCurrent(key: String, request: Long) = generations[key]?.get() == request

    /**
     * Built-in messaging apps use Watch Replies' familiar brand badges. Other apps use their original
     * unbadged package icon as the small avatar badge (or the main fallback when there is no sender photo).
     * Launcher icon-pack substitutions are not consulted here.
     */
    internal fun sourceOf(context: Context, packageName: String, conversationKey: String, n: Notification): Source {
        val originalAppIcon = loadOriginalAppIcon(context, packageName)
        val appIcon = if (RepliesIgnoreConfig.groups.any { packageName in it.packages }) null else originalAppIcon
        val extras = n.extras
        val self = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            extras?.getParcelable<Person>("android.messagingUser")
        } else null
        val messages = extras?.getParcelableArray(Notification.EXTRA_MESSAGES)

        // For group chats, the newest incoming message is the person whose avatar belongs beside the newest text.
        // Do not walk back to an older sender just because that older sender happens to have an icon.
        var senderCacheKey: String? = null
        var latestSender: Person? = null
        if (messages != null) {
            for (raw in messages.reversed()) {
                val message = raw as? Bundle ?: continue
                val person = messagePerson(message) ?: continue
                if (isSelf(person, self) || (extras != null && Replies.isMine(message, extras))) continue
                latestSender = person
                senderCacheKey = personCacheKey(packageName, person) ?: conversationKey
                break
            }
        }
        latestSender?.icon?.takeUnless { looksLikeApplicationIcon(context, it, originalAppIcon, packageName) }?.let {
            AppLogger.log("Replies", "avatar source: MessagingStyle sender icon ($packageName)")
            return Source(it, appIcon, senderCacheKey ?: conversationKey)
        }

        // Some builders publish a people list separately. Use it only when the message list did not identify a sender;
        // otherwise a different group participant's icon could be mistaken for the latest sender's photo.
        if (senderCacheKey == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && extras != null) {
            val people = try { extras.get("android.people.list") as? ArrayList<*> } catch (_: Exception) { null }
            people?.asReversed()?.forEach { rawPerson ->
                val person = rawPerson as? Person ?: return@forEach
                if (isSelf(person, self)) return@forEach
                val identity = personCacheKey(packageName, person) ?: conversationKey
                if (senderCacheKey == null) senderCacheKey = identity
                person.icon?.takeUnless { looksLikeApplicationIcon(context, it, originalAppIcon, packageName) }?.let {
                    AppLogger.log("Replies", "avatar source: notification people list ($packageName)")
                    return Source(it, appIcon, identity)
                }
            }
        }

        // A notification's large icon is useful when it is a contact photo, but not when it is just the app logo.
        val large = try { n.getLargeIcon() } catch (_: Exception) { null }
        val bigBitmap = try { extras?.getParcelable<Bitmap>(Notification.EXTRA_LARGE_ICON_BIG) } catch (_: Exception) { null }
        val notificationIcons = listOfNotNull(bigBitmap?.let { Icon.createWithBitmap(it) }, large)
        // The conversation title is also populated for ordinary one-to-one chats, so it is not a reliable
        // group detector. Only suppress large-icon fallback when Android explicitly marks this as a group.
        val isGroup = extras?.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false) == true
        // In a group notification the large icon is normally the group image, not the person who sent the latest message.
        val contactIcon = if (isGroup) null else notificationIcons.firstOrNull {
            !looksLikeApplicationIcon(context, it, originalAppIcon, packageName)
        }
        if (contactIcon != null) {
            AppLogger.log("Replies", "avatar source: contact-style notification icon ($packageName)")
            return Source(contactIcon, appIcon, senderCacheKey ?: conversationKey)
        }

        return Source(null, appIcon, senderCacheKey ?: conversationKey)
    }

    @Suppress("DEPRECATION")
    private fun messagePerson(message: Bundle): Person? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return try { message.getParcelable<Person>("sender_person") ?: message.getParcelable("person") }
        catch (_: Exception) { null }
    }

    private fun isSelf(person: Person, self: Person?): Boolean {
        if (self == null) return false
        if (!person.key.isNullOrBlank() && !self.key.isNullOrBlank()) return person.key == self.key
        if (!person.uri.isNullOrBlank() && !self.uri.isNullOrBlank()) return person.uri == self.uri
        val personName = person.name?.toString()?.trim()
        val selfName = self.name?.toString()?.trim()
        return !personName.isNullOrBlank() && personName.equals(selfName, ignoreCase = true)
    }

    private fun personCacheKey(packageName: String, person: Person): String? {
        val identity = person.uri?.toString()?.takeIf { it.isNotBlank() }
            ?: person.key?.takeIf { it.isNotBlank() }
            ?: person.name?.toString()?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            ?: return null
        return "$packageName:sender:$identity"
    }

    /** Load the package's own icon resource, not the launcher's optional icon-pack rendering. */
    private fun loadOriginalAppIcon(context: Context, packageName: String): Drawable? {
        return try {
            val pm = context.packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            // ApplicationInfo has no lastUpdateTime; the installed package metadata does.
            @Suppress("DEPRECATION")
            val packageLastUpdateTime = pm.getPackageInfo(packageName, 0).lastUpdateTime
            val cached = appIconCache[packageName]
            val loaded = if (cached != null && cached.lastUpdateTime == packageLastUpdateTime) {
                cached.drawable.constantState?.newDrawable()?.mutate() ?: cached.drawable
            } else {
                // Load ApplicationInfo.icon directly from the target package's Resources. Launcher
                // activity icons may be replaced by icon packs or themed launcher presentation.
                val fresh = if (info.icon != 0) {
                    val packageResources = pm.getResourcesForApplication(info)
                    packageResources.getDrawable(info.icon, null).mutate()
                } else {
                    info.loadUnbadgedIcon(pm).mutate()
                }
                appIconCache[packageName] = CachedAppIcon(packageLastUpdateTime, fresh)
                if (appIconCache.size > 48) {
                    appIconCache.keys.firstOrNull { it != packageName }?.let(appIconCache::remove)
                }
                fresh.constantState?.newDrawable()?.mutate() ?: fresh
            }
            loaded
        } catch (e: Exception) {
            AppLogger.log("Replies", "application icon unavailable for $packageName: ${e.javaClass.simpleName}")
            null
        }
    }

    /** Avoids mistaking a repeated app logo for a person's sender portrait. */
    private fun looksLikeApplicationIcon(context: Context, candidate: Icon, appDrawable: Drawable?, packageName: String? = null): Boolean {
        if (packageName != null) {
            try {
                val appInfo = context.packageManager.getApplicationInfo(packageName, 0)
                if (candidate.type == Icon.TYPE_RESOURCE && candidate.resPackage == packageName && candidate.resId == appInfo.icon) {
                    return true
                }
            } catch (_: Exception) { }
        }
        if (appDrawable == null) return false
        return try {
            val candidatePixels = drawablePixels(candidate.loadDrawable(context) ?: return false)
            val appPixels = drawablePixels(appDrawable.constantState?.newDrawable()?.mutate() ?: appDrawable)
            var total = 0L
            for (i in candidatePixels.indices) {
                val a = candidatePixels[i]
                val b = appPixels[i]
                total += kotlin.math.abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF))
                total += kotlin.math.abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF))
                total += kotlin.math.abs((a and 0xFF) - (b and 0xFF))
            }
            total.toDouble() / (candidatePixels.size * 3) < 2.0
        } catch (_: Exception) {
            false
        }
    }

    private fun drawablePixels(drawable: Drawable): IntArray {
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.TRANSPARENT)
        val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: 32
        val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: 32
        val scale = 32f / minOf(w, h)
        val dw = (w * scale).toInt().coerceAtLeast(1)
        val dh = (h * scale).toInt().coerceAtLeast(1)
        drawable.bounds = Rect((32 - dw) / 2, (32 - dh) / 2, (32 + dw) / 2, (32 + dh) / 2)
        drawable.draw(canvas)
        val pixels = IntArray(32 * 32)
        bitmap.getPixels(pixels, 0, 32, 0, 0, 32, 32)
        bitmap.recycle()
        return pixels
    }

    private fun compressDrawables(senderDrawable: Drawable?, appIcon: Drawable?): Picture? {
        val base = senderDrawable ?: appIcon?.constantState?.newDrawable()?.mutate() ?: appIcon ?: return null
        val bitmap = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.BLACK)
        drawCover(canvas, base)
        // Keep the actual sender photo intact as the main image. The app identity is a separate,
        // compact corner badge; it never replaces a real contact portrait.
        if (senderDrawable != null && appIcon != null) drawAppBadge(canvas, appIcon)
        val pixels = IntArray(SIDE * SIDE)
        bitmap.getPixels(pixels, 0, SIDE, 0, 0, SIDE, SIDE)
        bitmap.recycle()
        val packed = PhotoCodec.packAvatar(pixels, SIDE, LIMIT) ?: return null
        val crc = fingerprint(packed.q, packed.data)
        return Picture(if (crc == 0) 1 else crc, packed.q, packed.data)
    }

    /** Lossless phone-side base portrait, used to refresh the app badge without re-reading notification extras. */
    private fun senderBaseFile(context: Context, identity: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        val name = digest.joinToString("") { "%02x".format(it) }
        return File(cacheDir(context), "$name.sender.v4.png")
    }

    private fun legacySenderBaseFile(context: Context, identity: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        val name = digest.joinToString("") { "%02x".format(it) }
        return File(cacheDir(context), "$name.sender.png")
    }

    private fun writeSenderBase(context: Context, identity: String, source: Drawable) {
        val dir = cacheDir(context)
        if (!dir.exists() && !dir.mkdirs()) return
        val bitmap = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.BLACK)
            drawCover(canvas, source)
            val target = senderBaseFile(context, identity)
            val temp = File(dir, target.name + ".tmp")
            FileOutputStream(temp).use { output ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) throw IllegalStateException("Could not encode sender portrait")
                output.flush()
            }
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            target.setLastModified(System.currentTimeMillis())
        } finally {
            bitmap.recycle()
        }
    }

    private fun readSenderBase(context: Context, identity: String): Drawable? {
        val file = senderBaseFile(context, identity)
        if (!file.isFile) return null
        if (System.currentTimeMillis() - file.lastModified() > CACHE_MAX_AGE_MS) {
            file.delete()
            return null
        }
        val bitmap = try { BitmapFactory.decodeFile(file.absolutePath) } catch (_: Exception) { null } ?: return null
        if (bitmap.width != SIDE || bitmap.height != SIDE) {
            bitmap.recycle()
            file.delete()
            return null
        }
        file.setLastModified(System.currentTimeMillis())
        return BitmapDrawable(context.resources, bitmap)
    }

    /** Fill the square, cutting the longer side evenly. Also handles adaptive-icon drawables. */
    private fun drawCover(canvas: Canvas, drawable: Drawable) {
        val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: SIDE
        val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: SIDE
        val scale = SIDE.toFloat() / minOf(w, h)
        val dw = Math.round(w * scale)
        val dh = Math.round(h * scale)
        drawable.bounds = Rect((SIDE - dw) / 2, (SIDE - dh) / 2, (SIDE + dw) / 2, (SIDE + dh) / 2)
        drawable.draw(canvas)
    }

    /** The badge stays inside the circular portrait so the existing compact avatar transfer remains unchanged. */
    private fun drawAppBadge(canvas: Canvas, source: Drawable) {
        // Matches the established lower-right package badge position inside the 64 px source portrait.
        val cx = 46f
        val cy = 46f
        val outer = 14.0f
        val inner = 11.8f
        val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(20, 22, 28); style = Paint.Style.FILL }
        canvas.drawCircle(cx, cy, outer, rim)

        val save = canvas.save()
        val clip = Path().apply { addCircle(cx, cy, inner, Path.Direction.CW) }
        canvas.clipPath(clip)
        val icon = source.constantState?.newDrawable()?.mutate() ?: source
        icon.bounds = Rect(34, 34, 58, 58)
        icon.draw(canvas)
        canvas.restoreToCount(save)

        val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(220, 224, 228, 236)
            style = Paint.Style.STROKE
            strokeWidth = 1f
        }
        canvas.drawCircle(cx, cy, inner, edge)
    }

    private fun fingerprint(q: Int, data: ByteArray): Int = CRC32().apply {
        update(q)
        update(q shr 8)
        update(data)
    }.value.toInt().let { if (it == 0) 1 else it }

    private fun cacheDir(context: Context) = File(context.filesDir, "replies-avatar-cache")

    private fun cacheFile(context: Context, identity: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        val name = digest.joinToString("") { "%02x".format(it) }
        return File(cacheDir(context), "$name.rav")
    }

    private fun readCache(context: Context, identity: String): Picture? {
        val file = cacheFile(context, identity)
        if (!file.isFile) return null
        if (System.currentTimeMillis() - file.lastModified() > CACHE_MAX_AGE_MS) {
            file.delete()
            return null
        }
        val cached = try {
            DataInputStream(FileInputStream(file)).use { input ->
                val magic = input.readInt()
                if (magic != CACHE_MAGIC) return@use null
                val hash = input.readInt()
                val q = input.readInt()
                val length = input.readInt()
                if (length !in 1..LIMIT || q !in 1..65535 || input.available() != length) return@use null
                val data = ByteArray(length)
                input.readFully(data)
                if (fingerprint(q, data) != hash) null
                else {
                    file.setLastModified(System.currentTimeMillis())
                    Picture(hash, q, data)
                }
            }
        } catch (_: Exception) {
            null
        }
        // Discard truncated or otherwise invalid files rather than re-reading them on every notification.
        if (cached == null) file.delete()
        return cached
    }

    private fun writeCache(context: Context, identity: String, picture: Picture) {
        val dir = cacheDir(context)
        if (!dir.exists() && !dir.mkdirs()) return
        val target = cacheFile(context, identity)
        val temp = File(dir, target.name + ".tmp")
        try {
            DataOutputStream(FileOutputStream(temp)).use { output ->
                output.writeInt(CACHE_MAGIC)
                output.writeInt(picture.hash)
                output.writeInt(picture.q)
                output.writeInt(picture.data.size)
                output.write(picture.data)
                output.flush()
            }
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            target.setLastModified(System.currentTimeMillis())
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }

    /** Keep at most 64 sender portraits and expire portraits that have not been used for two weeks. */
    private fun pruneCache(context: Context) {
        val files = cacheDir(context).listFiles()?.filter { it.isFile && it.extension == "rav" } ?: return
        val cutoff = System.currentTimeMillis() - CACHE_MAX_AGE_MS
        files.filter { it.lastModified() < cutoff }.forEach { file ->
            file.delete()
            File(file.parentFile, file.nameWithoutExtension + ".sender.v4.png").delete()
            File(file.parentFile, file.nameWithoutExtension + ".sender.png").delete()
        }
        val current = files.filter { it.exists() && it.extension == "rav" }.sortedByDescending { it.lastModified() }
        current.drop(CACHE_MAX_FILES).forEach { file ->
            file.delete()
            File(file.parentFile, file.nameWithoutExtension + ".sender.v4.png").delete()
            File(file.parentFile, file.nameWithoutExtension + ".sender.png").delete()
        }
    }

}
