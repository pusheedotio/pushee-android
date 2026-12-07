plugins {
    id("com.android.application") version "8.13.0" apply false
    id("com.android.library") version "8.13.0" apply false
    id("org.jetbrains.kotlin.android") version "2.1.0" apply false
    id("org.jetbrains.kotlin.jvm") version "2.1.0" apply false
    id("com.google.gms.google-services") version "4.4.2" apply false
}

// One version for every artifact; also sent as `sdk_version` (PusheeSdk.VERSION, checked by a test).
allprojects {
    group = "io.pushee"
    version = providers.gradleProperty("VERSION_NAME").get()
}
