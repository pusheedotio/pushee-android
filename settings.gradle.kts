pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "pushee-android"

// The wire logic (HTTP, retries, queue, validation, payload parsing) is a plain JVM module, so
// `./gradlew :pushee-core:test` runs on any machine with a JDK. The Android library and the
// sample app need the Android SDK and are left out when none is configured.
include(":pushee-core")

fun androidSdkConfigured(): Boolean {
    if (!System.getenv("ANDROID_HOME").isNullOrBlank() || !System.getenv("ANDROID_SDK_ROOT").isNullOrBlank()) return true
    val local = file("local.properties")
    return local.exists() && local.readLines().any { it.trim().startsWith("sdk.dir=") }
}

if (androidSdkConfigured()) {
    include(":pushee", ":sample")
} else {
    logger.lifecycle("pushee-android: no Android SDK (ANDROID_HOME or local.properties sdk.dir); building :pushee-core only.")
}
