pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "Hamsafar"

include(":domain")
include(":engine")
// :app needs the Android SDK to even *configure*. Local JVM-only sessions
// (rule-engine tests on a machine without SDK) pass -Phamsafar.skipApp=true.
// CI never sets the flag, so the app module is always part of real builds.
if (providers.gradleProperty("hamsafar.skipApp").orNull != "true") {
    include(":app")
}
// :desktop is Compose Desktop + Windows packaging; same story, local
// sessions pass -Phamsafar.skipDesktop=true.
if (providers.gradleProperty("hamsafar.skipDesktop").orNull != "true") {
    include(":desktop")
}