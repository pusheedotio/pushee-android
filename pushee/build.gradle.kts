plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.pushee.android"
    compileSdk = 35

    defaultConfig {
        // AndroidKeyStore AES-GCM keys need API 23; current firebase-messaging needs 23 as well.
        minSdk = 23
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf("-opt-in=io.pushee.core.InternalPusheeApi")
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    publishing {
        // No withJavadocJar(): AGP's bundled Dokka cannot read pushee-core's JDK 17 class files
        // (sealed classes, "PermittedSubclasses requires ASM9"). Maven Central needs a javadoc jar,
        // so the publication gets one with the README (see pusheeJavadocJar below).
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

kotlin {
    explicitApi()
}

dependencies {
    api(project(":pushee-core"))
    // The SDK owns FCM handling (PusheeMessagingService). The app supplies google-services.json
    // and applies the com.google.gms.google-services plugin. Override the version with a newer
    // firebase-messaging (or the Firebase BoM) in the app when another library needs one.
    implementation("com.google.firebase:firebase-messaging:25.1.3")
    implementation("androidx.core:core-ktx:1.15.0")
    // PusheeInboxView (the drop-in Message Center). R8 removes them from apps that do not use it.
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")

    testImplementation("junit:junit:4.13.2")
}

extra["pusheeArtifactId"] = "pushee-android"
extra["pusheeDescription"] = "Pushee push notifications for native Android apps (Kotlin, Firebase Cloud Messaging)."
extra["pusheeComponent"] = "release"
extra["pusheeJavadocJar"] = tasks.register<Jar>("pusheeJavadocJar") {
    archiveClassifier.set("javadoc")
    from(rootProject.file("README.md"))
}
apply(from = rootProject.file("gradle/publish.gradle.kts"))
