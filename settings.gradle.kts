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
        // Only the wireless debugging client and its key exchange come from JitPack.
        maven("https://jitpack.io") {
            content { includeGroupByRegex("com\\.github\\.MuntashirAkon.*") }
        }
    }
}

rootProject.name = "Freehands"
include(":app", ":probe")

providers.gradleProperty("agentRuntimeDir").orNull?.let {
    includeBuild(it)
    include(":runtime-check")
}
