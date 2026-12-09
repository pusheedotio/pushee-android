package io.pushee.android

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import com.google.firebase.messaging.FirebaseMessaging
import io.pushee.core.DeviceInfo
import io.pushee.core.PusheeLogger
import io.pushee.core.PusheePlatform
import java.util.Locale
import java.util.TimeZone

/** Firebase Cloud Messaging and the system settings behind the engine. */
internal class AndroidPlatform(context: Context, private val log: PusheeLogger) : PusheePlatform {
    private val context = context.applicationContext

    override fun deviceInfo(): DeviceInfo {
        val locale = Locale.getDefault()
        return DeviceInfo(
            appIdentifier = context.packageName,
            // Rule 10: the CURRENT IANA timezone at every registration.
            timezone = TimeZone.getDefault().id,
            language = locale.toLanguageTag().takeIf { it.isNotEmpty() && it != "und" },
            country = locale.country.takeIf { it.length == 2 },
            appVersion = try {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0).versionName
            } catch (e: Exception) {
                null
            },
            osVersion = android.os.Build.VERSION.RELEASE,
            deviceModel = android.os.Build.MODEL,
        )
    }

    /**
     * Rule 13: `areNotificationsEnabled()` is false before POST_NOTIFICATIONS is granted on Android
     * 13+, and whenever the user turned the app's notifications off in system settings.
     */
    override fun notificationsPermitted(): Boolean = NotificationManagerCompat.from(context).areNotificationsEnabled()

    // getToken()/deleteToken() are deprecated in firebase-messaging 25.1 in favour of a new
    // registration API but still work; the Expo SDK uses them the same way.
    @Suppress("DEPRECATION")
    override fun fetchPushToken(callback: (String?) -> Unit) {
        try {
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                // The failure reason is not passed on: it only ever says Firebase is misconfigured.
                callback(if (task.isSuccessful) task.result else null)
            }
        } catch (e: IllegalStateException) {
            log.error("Firebase is not configured: add the project's google-services.json and apply the com.google.gms.google-services Gradle plugin.")
            callback(null)
        }
    }

    @Suppress("DEPRECATION")
    override fun deletePushToken(callback: () -> Unit) {
        try {
            FirebaseMessaging.getInstance().deleteToken().addOnCompleteListener { callback() }
        } catch (e: IllegalStateException) {
            callback()
        }
    }
}
