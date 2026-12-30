pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("com.gradleup.nmcp.settings") version "1.6.2"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "tiledrive-android"
include(":tiledrive")
include(":example")

fun centralPortalSecret(name: String): String =
    providers.gradleProperty(name).orNull?.takeIf { it.isNotBlank() }.orEmpty()

nmcpSettings {
    centralPortal {
        username.set(centralPortalSecret("mavenCentralUsername"))
        password.set(centralPortalSecret("mavenCentralPassword"))
        publishingType.set("USER_MANAGED")
        publicationName.set("com.tiledrive:tiledrive-android:0.1.1")
    }
}
