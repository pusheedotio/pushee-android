package io.pushee.sample

import android.app.Application
import io.pushee.android.Pushee
import io.pushee.android.PusheeOptions
import io.pushee.core.PusheeLogLevel

class SampleApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // In Application.onCreate, so the tap that launched the app is reported.
        // Pass -PpusheeAppKey=pk_... to Gradle.
        Pushee.init(
            this,
            PusheeOptions(
                appKey = BuildConfig.PUSHEE_APP_KEY,
                logLevel = PusheeLogLevel.DEBUG,
            ),
        )
    }
}
