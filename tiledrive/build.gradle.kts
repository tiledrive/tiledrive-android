plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("maven-publish")
    id("signing")
}

group = "com.tiledrive"
version = "0.1.2"

android {
    namespace = "com.tiledrive.sdk"
    compileSdk = 35
    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    testOptions {
        targetSdk = 35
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
    // Consumers call suspend functions, so coroutines must be on their compile classpath.
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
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
    // Local staging area for reviewing release artifacts. Nothing is uploaded.
    repositories {
        maven {
            name = "staging"
            url = uri(layout.buildDirectory.dir("staging"))
        }
    }
    publications {
        register<MavenPublication>("release") {
            groupId = "com.tiledrive"
            artifactId = "tiledrive-android"
            version = project.version.toString()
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
    if (project.hasProperty("requireSigning") && signingKey.isNullOrBlank()) {
        throw GradleException("Signing was required but no signing key is configured.")
    }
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

// Fails the build when a dependency consumers compile against is missing from the published metadata.
val verifyPublishedDependencies by tasks.registering {
    group = "verification"
    description = "Checks that required dependencies are published for consumers."
    dependsOn("generatePomFileForReleasePublication", "generateMetadataFileForReleasePublication")
    val pom = layout.buildDirectory.file("publications/release/pom-default.xml")
    val module = layout.buildDirectory.file("publications/release/module.json")
    inputs.files(pom, module)
    doLast {
        val required = listOf("android-sdk", "okhttp", "kotlinx-coroutines-android")
        val pomText = pom.get().asFile.readText()
        val dependencies = Regex("<dependency>(.*?)</dependency>", RegexOption.DOT_MATCHES_ALL)
            .findAll(pomText).map { it.groupValues[1] }.toList()
        @Suppress("UNCHECKED_CAST")
        val metadata = groovy.json.JsonSlurper().parse(module.get().asFile) as Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        val apiVariant = (metadata["variants"] as List<Map<String, Any>>).first {
            (it["attributes"] as Map<String, Any>)["org.gradle.usage"] == "java-api"
        }
        @Suppress("UNCHECKED_CAST")
        val apiModules = (apiVariant["dependencies"] as List<Map<String, Any>>).map { it["module"] }
        for (name in required) {
            val entry = dependencies.firstOrNull { "<artifactId>$name</artifactId>" in it }
            check(entry != null && "<scope>compile</scope>" in entry) { "$name must have compile scope in the POM" }
            check(name in apiModules) { "$name must be in the Gradle API variant" }
        }
    }
}

tasks.named("check") { dependsOn(verifyPublishedDependencies) }
tasks.withType<AbstractPublishToMaven>().configureEach { dependsOn(verifyPublishedDependencies) }
