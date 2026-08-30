// android/settings.gradle.kts
//
// WRAPPER: android/gradlew is pinned to Gradle 9.5.0 — AGP 9.3.2 refuses anything older
// ("Minimum supported Gradle version is 9.5.0"). android/protocol/ has its OWN wrapper
// pinned to 8.10.2, so the pure-JVM protocol build keeps running on a plain JDK regardless
// of what the Android build needs. Use ./gradlew, not a `gradle` on PATH.

pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    // Modules must not declare their own repositories; everything resolves from here.
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // io.rebble.pebblekit2:client/common 1.3.0 resolve from Maven Central — checked, no
        // extra repository needed.
    }
}

rootProject.name = "pebblecast"

// The pure-JVM protocol logic is a SEPARATE standalone Gradle build (protocol/protocol.md
// §8: "A standalone pure-JVM Gradle build. No Android dependencies, so its tests run on a
// plain JDK with no Android SDK installed."). It is wired in as a composite build so
// `:app` compiles against its source, and `cd android/protocol && gradle test` still works
// on a bare JDK.
includeBuild("protocol") {
    dependencySubstitution {
        // Maps the coordinate :app declares onto the included build's ROOT project.
        // CHECKED against android/protocol/ as committed: it is a single-project build
        // (rootProject.name = "protocol") whose root applies kotlin("jvm") and sets
        // group = "com.example.pebblecast", so both the coordinate and `project(":")`
        // line up. If that build ever moves the library into a subproject, change this to
        // `project(":protocol")` — the failure mode is Gradle trying to fetch
        // com.example.pebblecast:protocol from a repository, where it does not exist.
        substitute(module("com.example.pebblecast:protocol")).using(project(":"))
    }
}

include(":app")
