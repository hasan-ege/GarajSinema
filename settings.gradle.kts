pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // YouTube arama/oynatma için NewPipeExtractor buradan gelir.
        maven { url = uri("https://jitpack.io") }
    }
}
rootProject.name = "GarajSinema"
include(":app")
