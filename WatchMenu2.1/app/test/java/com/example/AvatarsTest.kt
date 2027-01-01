package com.example

import android.app.Notification
import android.app.Person
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Icon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AvatarsTest {
    @Test
    fun senderPersonIconWinsOverTheNotificationLargeIcon() {
        val context = RuntimeEnvironment.getApplication()
        val senderBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val appBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        val senderIcon = Icon.createWithBitmap(senderBitmap)
        val sender = Person.Builder().setName("Alice").setKey("contact-alice").setIcon(senderIcon).build()
        val me = Person.Builder().setName("Me").build()
        val style = Notification.MessagingStyle(me)
            .addMessage(Notification.MessagingStyle.Message("Hello", 1L, sender))
        val notification = Notification.Builder(context, "avatar-test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setLargeIcon(appBitmap)
            .setStyle(style)
            .build()

        val selected = Avatars.sourceOf(context, "com.whatsapp", "conversation-alice", notification)

        assertSame("The actual sender photo must win over the app/notification icon", senderIcon, selected.icon)
        assertEquals("com.whatsapp:sender:contact-alice", selected.cacheKey)
    }

    @Test
    fun senderPersonWithoutAnIconStillProvidesAStableCacheIdentity() {
        val context = RuntimeEnvironment.getApplication()
        val sender = Person.Builder().setName("Alice").setUri("mailto:alice@example.test").build()
        val me = Person.Builder().setName("Me").build()
        val style = Notification.MessagingStyle(me)
            .addMessage(Notification.MessagingStyle.Message("Hello", 1L, sender))
        val notification = Notification.Builder(context, "avatar-test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setStyle(style)
            .build()

        val selected = Avatars.sourceOf(context, "org.telegram.messenger", "conversation-alice", notification)

        assertEquals("org.telegram.messenger:sender:mailto:alice@example.test", selected.cacheKey)
        assertTrue(selected.icon == null)
    }

    @Test
    fun senderPersonPropertyFallbackIsRecognized() {
        val context = RuntimeEnvironment.getApplication()
        val senderIcon = Icon.createWithBitmap(Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888))
        val sender = Person.Builder().setName("Bob").setKey("bob").setIcon(senderIcon).build()
        val notification = Notification.Builder(context, "avatar-test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
        notification.extras.putParcelableArray(Notification.EXTRA_MESSAGES, arrayOf(
            android.os.Bundle().apply { putParcelable("person", sender) }
        ))

        val selected = Avatars.sourceOf(context, "com.facebook.orca", "conversation-bob", notification)

        assertSame(senderIcon, selected.icon)
        assertEquals("com.facebook.orca:sender:bob", selected.cacheKey)
    }
    @Test
    fun latestIncomingGroupSenderWinsEvenWhenAnOlderSenderHasAnIcon() {
        val context = RuntimeEnvironment.getApplication()
        val oldIcon = Icon.createWithBitmap(Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) })
        val oldSender = Person.Builder().setName("Alice").setKey("alice").setIcon(oldIcon).build()
        val latestSender = Person.Builder().setName("Bob").setKey("bob").build()
        val me = Person.Builder().setName("Me").build()
        val style = Notification.MessagingStyle(me)
            .setGroupConversation(true)
            .addMessage(Notification.MessagingStyle.Message("Old message", 1L, oldSender))
            .addMessage(Notification.MessagingStyle.Message("Newest message", 2L, latestSender))
        val groupIcon = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val notification = Notification.Builder(context, "avatar-test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setLargeIcon(groupIcon)
            .setStyle(style)
            .build()

        val selected = Avatars.sourceOf(context, "org.telegram.messenger", "group-chat", notification)

        assertEquals("org.telegram.messenger:sender:bob", selected.cacheKey)
        assertTrue("Do not show an older group participant's photo beside the newest message", selected.icon == null)
    }

    @Test
    fun installedApplicationIconIsAvailableWhenThereIsNoSenderPhoto() {
        val context = RuntimeEnvironment.getApplication()
        val notification = Notification.Builder(context, "avatar-test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()

        val selected = Avatars.sourceOf(context, context.packageName, "conversation-no-photo", notification)

        assertTrue("The app's own unbadged package icon should be available as a fallback", selected.appIcon != null)
        assertTrue("No contact portrait should be invented when no sender icon exists", selected.icon == null)
    }

    @Test
    fun unknownAppsAreAcceptedForGenericReplyHandling() {
        assertTrue("Unknown applications are eligible for the generic RemoteInput path", Replies.handles("com.example.futurechat"))
    }

}
