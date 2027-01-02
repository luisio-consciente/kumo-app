pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google(); mavenCentral()
        maven(url = "https://www.jitpack.io") { content { includeGroupByRegex("com\\.github\\.zhanghai.*") } }
    }
}
rootProject.name = "Kumo"
include(":app")
