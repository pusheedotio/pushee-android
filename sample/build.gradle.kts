plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Put your Firebase project's google-services.json next to this file to receive pushes; without it
// the sample builds and runs, and the SDK logs that Firebase is not configured.
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

android {
    namespace = "io.pushee.sample"
    compileSdk = 35

    defaultConfig {
        // Must equal the Android app's application id in the Pushee project.
        applicationId = (project.findProperty("pusheeSampleApplicationId") as String?) ?: "io.pushee.sample"
        minSdk = 23
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        buildConfigField("String", "PUSHEE_APP_KEY", "\"${project.findProperty("pusheeAppKey") ?: "pk_replace_me"}\"")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation(project(":pushee"))
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
