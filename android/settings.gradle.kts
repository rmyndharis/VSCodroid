pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

@Suppress("UnstableApiUsage")
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "VSCodroid"
include(":app")

// On-demand toolchain asset packs (Play Asset Delivery)
include(":toolchain_ruby")
include(":toolchain_java")
include(":toolchain_cpp")
include(":toolchain_codex")
include(":toolchain_copilot")
