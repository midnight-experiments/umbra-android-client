pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "umbra-android-client"
// `wallet`: the library (the Rust library's bindings, UmbraDB's private-sync client and the wallet); `app`: the app.
include(":wallet", ":app")
