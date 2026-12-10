plugins {
    id("org.jetbrains.kotlin.jvm")
    `java-library`
}

// Pure JVM: no Android classes, so the contract behaviour is tested with plain JUnit anywhere.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
    withJavadocJar()
}

kotlin {
    explicitApi()
    // Built with a current Kotlin, published for apps on Kotlin 2.1 and newer: metadata, API level
    // and the kotlin-stdlib dependency stay at 2.2 (the oldest level Kotlin 2.5 emits; Kotlin 2.1 compilers read it).
    coreLibrariesVersion = "2.2.0"
    compilerOptions {
        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        optIn.add("io.pushee.core.InternalPusheeApi")
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    // The contract-sync test compares the fixture with docs/sdk-contract.md when the SDK is
    // checked out inside the monorepo. UPDATE_CONTRACT_FIXTURES=1 rewrites the fixture.
    systemProperty("pushee.contract", rootProject.file("../../docs/sdk-contract.md").absolutePath)
    systemProperty("pushee.fixture", file("src/test/resources/contract-examples.json").absolutePath)
    // contract-rules.json: copy of sdks/contract/fixtures (node sdks/contract/sync.mjs in the monorepo).
    systemProperty("pushee.rules", file("src/test/resources/contract-rules.json").absolutePath)
    systemProperty("pushee.version", project.version.toString())
    environment("UPDATE_CONTRACT_FIXTURES", System.getenv("UPDATE_CONTRACT_FIXTURES") ?: "")
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

extra["pusheeArtifactId"] = "pushee-core"
extra["pusheeDescription"] = "Platform-independent core of the Pushee Android SDK: the device API client, retries and offline queue."
extra["pusheeComponent"] = "java"
apply(from = rootProject.file("gradle/publish.gradle.kts"))
