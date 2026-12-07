package io.pushee.android

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import io.pushee.core.AndroidDisplay
import io.pushee.core.PusheeLargeIcon
import io.pushee.core.PusheeNotification
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Builds and shows a Pushee notification for a push that reached `onMessageReceived` (the app is in
 * the foreground; in the background FCM shows the `notification` block itself, without action
 * buttons; contract, "Android (FCM HTTP v1)"): title, body, image, up to 3 action buttons from
 * `pushee_actions`, the push's channel, the large icon (`pushee_large_icon`) and the group
 * (`pushee_group`, with a summary notification once the group has more than one).
 */
internal object NotificationRenderer {
    const val DEFAULT_CHANNEL_ID = "pushee_default"
    const val TAG = "pushee"

    // Extras of the intent that reaches PusheeNotificationOpenActivity.
    const val EXTRA_DATA = "io.pushee.data"
    const val EXTRA_TITLE = "io.pushee.title"
    const val EXTRA_BODY = "io.pushee.body"
    const val EXTRA_ACTION = "io.pushee.action"
    const val EXTRA_NOTIFICATION_ID = "io.pushee.notification_id"

    private const val META_CHANNEL = "com.google.firebase.messaging.default_notification_channel_id"
    private const val META_ICON = "com.google.firebase.messaging.default_notification_icon"
    private const val META_COLOR = "com.google.firebase.messaging.default_notification_color"
    private const val MAX_IMAGE_BYTES = 5 * 1024 * 1024
    private const val MAX_IMAGE_EDGE = 2048
    private const val MAX_ACTIONS = 3
    private const val MAX_SUMMARY_LINES = 5

    fun ensureDefaultChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(DEFAULT_CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(DEFAULT_CHANNEL_ID, context.getString(R.string.pushee_default_channel_name), NotificationManager.IMPORTANCE_HIGH),
        )
    }

    /** Runs on FCM's worker thread: the image download may block for a few seconds. */
    fun show(context: Context, notification: PusheeNotification, rawData: Map<String, String>, channelId: String?, collapseKey: String?) {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        if (notification.silent) return
        if (notification.title == null && notification.body == null) return

        ensureDefaultChannel(context)
        val meta = appMetaData(context)
        // The push's own channel (`android_channel_id`) when the app created it, else the
        // manifest default, else Pushee's.
        val channel = channelId?.takeIf { it.isNotEmpty() && channelExists(context, it) }
            ?: meta?.getString(META_CHANNEL)?.takeIf { channelExists(context, it) }
            ?: DEFAULT_CHANNEL_ID
        val notificationId = (collapseKey ?: notification.notificationId ?: System.nanoTime().toString()).hashCode()
        val display = AndroidDisplay.parse(rawData)
        val smallIcon = meta?.getInt(META_ICON, 0)?.takeIf { it != 0 } ?: R.drawable.pushee_ic_notification
        val color = meta?.getInt(META_COLOR, 0)?.takeIf { it != 0 }?.let { ContextCompat.getColor(context, it) }

        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(smallIcon)
            .setContentTitle(notification.title)
            .setContentText(notification.body)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openIntent(context, rawData, notification, notificationId, null, 0))
        color?.let { builder.setColor(it) }
        display.group?.let { builder.setGroup(it) }

        val largeIcon = display.largeIcon?.let { largeIcon(context, it) }
        largeIcon?.let { builder.setLargeIcon(it) }
        val image = notification.imageUrl?.let { downloadImage(it) }
        if (image != null) {
            if (largeIcon == null) builder.setLargeIcon(image)
            builder.setStyle(NotificationCompat.BigPictureStyle().bigPicture(image).bigLargeIcon(null as Bitmap?).setSummaryText(notification.body))
        } else if (notification.body != null) {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(notification.body))
        }

        notification.actions.take(MAX_ACTIONS).forEachIndexed { index, action ->
            builder.addAction(0, action.title, openIntent(context, rawData, notification, notificationId, action.id, index + 1))
        }

        try {
            manager.notify(TAG, notificationId, builder.build())
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS revoked between the check and the call.
            return
        }
        display.group?.let { postGroupSummary(context, manager, channel, smallIcon, color, it, display.groupSummary) }
    }

    /**
     * Posts (or updates) the group's summary notification once the group has more than one active
     * notification of the SDK. Its id is stable per group ([AndroidDisplay.summaryId]).
     */
    private fun postGroupSummary(
        context: Context,
        manager: NotificationManagerCompat,
        channel: String,
        smallIcon: Int,
        color: Int?,
        group: String,
        summary: String?,
    ) {
        val active = context.getSystemService(NotificationManager::class.java)?.activeNotifications ?: return
        val children = active.filter {
            it.tag == TAG && it.notification.group == group && it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0
        }
        if (!AndroidDisplay.needsSummary(children.size)) return
        val style = NotificationCompat.InboxStyle()
        children.take(MAX_SUMMARY_LINES).forEach { child ->
            child.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.let { style.addLine(it) }
        }
        summary?.let { style.setSummaryText(it) }
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(smallIcon)
            .setContentTitle(summary ?: children.first().notification.extras.getCharSequence(Notification.EXTRA_TITLE))
            .setContentText(summary)
            .setStyle(style)
            .setGroup(group)
            .setGroupSummary(true)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        color?.let { builder.setColor(it) }
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { launch ->
            val summaryId = AndroidDisplay.summaryId(group)
            builder.setContentIntent(PendingIntent.getActivity(context, summaryId, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        }
        try {
            manager.notify(TAG, AndroidDisplay.summaryId(group), builder.build())
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS revoked between the check and the call.
        }
    }

    /** A drawable of the app (by name) or an https image; `null` when it cannot be loaded. */
    // getIdentifier is the only way to resolve a resource name that arrives in a push.
    @SuppressLint("DiscouragedApi")
    private fun largeIcon(context: Context, icon: PusheeLargeIcon): Bitmap? = when (icon) {
        is PusheeLargeIcon.Remote -> downloadImage(icon.url)
        is PusheeLargeIcon.Resource -> try {
            val id = context.resources.getIdentifier(icon.name, "drawable", context.packageName)
            if (id == 0) null else ContextCompat.getDrawable(context, id)?.toBitmap()
        } catch (e: Exception) {
            null
        }
    }

    fun cancel(context: Context, notificationId: Int) {
        NotificationManagerCompat.from(context).cancel(TAG, notificationId)
    }

    private fun openIntent(
        context: Context,
        data: Map<String, String>,
        notification: PusheeNotification,
        notificationId: Int,
        actionId: String?,
        slot: Int,
    ): PendingIntent {
        val intent = Intent(context, PusheeNotificationOpenActivity::class.java).apply {
            putExtra(EXTRA_DATA, Bundle().apply { data.forEach { (k, v) -> putString(k, v) } })
            putExtra(EXTRA_NOTIFICATION_ID, notificationId)
            notification.title?.let { putExtra(EXTRA_TITLE, it) }
            notification.body?.let { putExtra(EXTRA_BODY, it) }
            actionId?.let { putExtra(EXTRA_ACTION, it) }
        }
        // Distinct request codes so the body tap and each button keep their own extras.
        return PendingIntent.getActivity(
            context,
            notificationId * 31 + slot,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** https only, at most 5 MB, downsampled to at most 2048 px on the long edge. */
    private fun downloadImage(url: String): Bitmap? {
        if (!url.startsWith("https://")) return null
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5_000
                readTimeout = 10_000
                instanceFollowRedirects = true
            }
            if (connection.responseCode !in 200..299) return null
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > MAX_IMAGE_BYTES) return null
                    out.write(buffer, 0, n)
                }
            }
            val bytes = out.toByteArray()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_IMAGE_EDGE) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (e: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun appMetaData(context: Context): Bundle? = try {
        context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData
    } catch (e: Exception) {
        null
    }

    private fun channelExists(context: Context, id: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return manager.getNotificationChannel(id) != null
    }
}
