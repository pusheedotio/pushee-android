package io.pushee.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import io.pushee.core.Payload
import io.pushee.core.PusheeNotificationOpened

/**
 * Owns FCM on Android. `onMessageReceived` runs for a Pushee push only while the app is in the
 * foreground (the push has a `notification` block; in the background the system shows it and the
 * tap arrives as launch-intent extras), and for every silent (data-only) push. Here the SDK shows
 * the notification itself (never for a silent push), reports `received` and calls the received
 * listeners.
 *
 * An app that needs its own FCM handling extends this class, declares the subclass instead (with
 * `tools:node="remove"` on this one) and overrides [onOtherMessage] / calls `super`.
 */
public open class PusheeMessagingService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        if (data["pushee_id"] == null && !Payload.isSilent(data)) {
            onOtherMessage(message)
            return
        }
        val n = message.notification
        Pushee.onPushMessage(applicationContext, data, n?.title, n?.body, n?.channelId, message.collapseKey)
    }

    /** A push that was not sent by Pushee. Does nothing by default. */
    public open fun onOtherMessage(message: RemoteMessage) {}

    /**
     * FCM rotated the token: the SDK registers again with the new token, the stored device id and
     * the stored secret (contract, sequence step 6). When the app is not running, the next launch
     * registers with `getToken()`, which already returns the new token.
     */
    // Deprecated in firebase-messaging 25.1 in favour of a registration API; still called.
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onNewToken(token: String) {
        Pushee.onNewToken(token)
    }
}

/**
 * Receives taps on notifications the SDK built (foreground pushes and their action buttons):
 * reports `clicked` (with the button id), dismisses the notification, opens the push's launch URL
 * (a body tap with `PusheeOptions.openLaunchUrl`) or else the app with the push's `data` as intent
 * extras, and finishes. Never visible.
 */
public class PusheeNotificationOpenActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val extras = intent?.extras
        if (savedInstanceState == null && extras != null) {
            val dataBundle = extras.getBundle(NotificationRenderer.EXTRA_DATA) ?: Bundle()
            val data = Pushee.bundleStrings(dataBundle)
            val action = extras.getString(NotificationRenderer.EXTRA_ACTION)
            NotificationRenderer.cancel(this, extras.getInt(NotificationRenderer.EXTRA_NOTIFICATION_ID))
            val event = PusheeNotificationOpened(
                Payload.parse(data, extras.getString(NotificationRenderer.EXTRA_TITLE), extras.getString(NotificationRenderer.EXTRA_BODY)),
                action,
            )
            Pushee.notificationOpened(event)
            val openedUrl = Pushee.openLaunchUrl(this, event)
            if (!openedUrl) packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                launch.putExtras(dataBundle)
                action?.let { launch.putExtra(EXTRA_ACTION_ID, it) }
                launch.putExtra(Pushee.EXTRA_CONSUMED, true)
                startActivity(launch)
            }
        }
        finish()
    }

    public companion object {
        /** Set on the app's launch intent when an action button (not the notification) was tapped. */
        public const val EXTRA_ACTION_ID: String = "io.pushee.action_id"
    }
}

/** Shows the Android 13+ POST_NOTIFICATIONS dialog for [Pushee.requestPermission] and finishes. */
public class PusheePermissionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return // the request is still showing after a recreate
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_CODE)
        } else {
            done()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE) done()
    }

    private fun done() {
        Pushee.onPermissionResult()
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private companion object {
        const val REQUEST_CODE = 0x5055
    }
}
