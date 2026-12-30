plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("maven-publish")
    id("signing")
}

group = "com.tiledrive"
version = "0.1.0"

android {
    namespace = "com.tiledrive.sdk"
    compileSdk = 35
    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    publishing {
        singleVariant("release") {
            withSourcesJar()
            withJavadocJar()
        }
    }
}

dependencies {
    api("org.maplibre.gl:android-sdk:11.11.0")
    api("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.json:json:20240303")
}

fun secret(propertyName: String, envName: String): String? =
    (findProperty(propertyName) as String?)?.takeIf { it.isNotBlank() }
        ?: System.getenv(envName)?.takeIf { it.isNotBlank() }

val signingKey = secret("signingKey", "SIGNING_KEY")
    ?: secret("signingInMemoryKey", "ORG_GRADLE_PROJECT_signingInMemoryKey")
val signingPassword = secret("signingPassword", "SIGNING_PASSWORD")
    ?: secret("signingInMemoryKeyPassword", "ORG_GRADLE_PROJECT_signingInMemoryKeyPassword")
    ?: ""

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = "com.tiledrive"
            artifactId = "tiledrive-android"
            version = "0.1.0"
            afterEvaluate { from(components["release"]) }
            pom {
                name.set("TileDrive Android SDK")
                description.set("Official TileDrive SDK for Android with MapLibre Native")
                url.set("https://github.com/tiledrive/tiledrive-android")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                    }
                }
                developers {
                    developer {
                        id.set("acugis")
                        name.set("AcuGIS")
                        organization.set("AcuGIS")
                        organizationUrl.set("https://www.acugis.com")
                    }
                }
                scm {
                    connection.set("scm:git:https://github.com/tiledrive/tiledrive-android.git")
                    developerConnection.set("scm:git:ssh://git@github.com/tiledrive/tiledrive-android.git")
                    url.set("https://github.com/tiledrive/tiledrive-android")
                }
            }
        }
    }
}

signing {
    if (!signingKey.isNullOrBlank()) {
        useInMemoryPgpKeys(signingKey, signingPassword)
        sign(publishing.publications["release"])
    }
}

gradle.taskGraph.whenReady {
    val publishingToCentral = allTasks.any { task ->
        task.name.contains("CentralPortal", ignoreCase = true)
    }
    if (publishingToCentral && signingKey.isNullOrBlank()) {
        throw GradleException(
            "GPG signing credentials are required to publish to Maven Central. " +
                "Set signingKey and signingPassword in the user Gradle properties file " +
                "or in the SIGNING_KEY and SIGNING_PASSWORD environment variables.",
        )
    }
}
