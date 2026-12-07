// Maven Central metadata and signing, shared by :pushee-core and :pushee.
//
// No credentials live in this repository. Publishing writes a signed Maven layout to
// build/staging-deploy (`./gradlew publishAllPublicationsToStagingRepository`), which is zipped and
// uploaded to the Central Portal. Signing uses the in-memory key from
// the environment: ORG_GRADLE_PROJECT_signingInMemoryKey / ORG_GRADLE_PROJECT_signingInMemoryKeyPassword.

apply(plugin = "maven-publish")
apply(plugin = "signing")

val artifactIdValue = extra["pusheeArtifactId"] as String
val descriptionValue = extra["pusheeDescription"] as String
val componentName = extra["pusheeComponent"] as String

fun prop(name: String): String = providers.gradleProperty(name).get()

afterEvaluate {
    extensions.configure<PublishingExtension> {
        publications {
            create<MavenPublication>("release") {
                from(components.getByName(componentName))
                (extra.properties["pusheeJavadocJar"] as TaskProvider<*>?)?.let { artifact(it) }
                groupId = "io.pushee"
                artifactId = artifactIdValue
                version = project.version.toString()
                pom {
                    name.set(artifactIdValue)
                    description.set(descriptionValue)
                    url.set(prop("POM_URL"))
                    licenses {
                        license {
                            name.set(prop("POM_LICENSE_NAME"))
                            url.set(prop("POM_LICENSE_URL"))
                        }
                    }
                    developers {
                        developer {
                            id.set(prop("POM_DEVELOPER_ID"))
                            name.set(prop("POM_DEVELOPER_NAME"))
                            email.set(prop("POM_DEVELOPER_EMAIL"))
                            organization.set(prop("POM_DEVELOPER_NAME"))
                            organizationUrl.set(prop("POM_DEVELOPER_ORGANIZATION_URL"))
                        }
                    }
                    scm {
                        url.set(prop("POM_SCM_URL"))
                        connection.set(prop("POM_SCM_CONNECTION"))
                        developerConnection.set(prop("POM_SCM_CONNECTION"))
                    }
                }
            }
        }
        repositories {
            maven {
                name = "staging"
                url = uri(rootProject.layout.buildDirectory.dir("staging-deploy"))
            }
        }
    }

    extensions.configure<SigningExtension> {
        val key = providers.gradleProperty("signingInMemoryKey").orNull
        if (key != null) {
            useInMemoryPgpKeys(key, providers.gradleProperty("signingInMemoryKeyPassword").orNull)
            sign(extensions.getByType<PublishingExtension>().publications)
        }
    }
}
