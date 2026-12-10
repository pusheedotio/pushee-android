plugins {
    id("com.android.application") version "9.5.3" apply false
    id("com.android.library") version "9.5.3" apply false
    id("org.jetbrains.kotlin.jvm") version "2.5.0" apply false
    id("com.google.gms.google-services") version "4.6.0" apply false
}

// One version for every artifact; also sent as `sdk_version` (PusheeSdk.VERSION, checked by a test).
allprojects {
    group = "io.pushee"
    version = providers.gradleProperty("VERSION_NAME").get()
}
