// android/protocol/settings.gradle.kts
//
// This is a STANDALONE Gradle build, deliberately separate from android/settings.gradle.kts.
// protocol/protocol.md §8: "A standalone pure-JVM Gradle build. No Android dependencies, so
// its tests run on a plain JDK with no Android SDK installed."
//
// Consequences of that decision, which must not be undone:
//   * this build declares NO Android plugin and NO Android dependency, so it configures and
//     runs `gradle test` on a machine with only a JDK;
//   * android/settings.gradle.kts pulls it in with `includeBuild("protocol")` and substitutes
//     `com.example.pebblecast:protocol` onto this build's ROOT project, so this build must
//     stay a SINGLE-project build whose root applies the kotlin("jvm") plugin. Do not move
//     the library into a subproject without updating that substitution.
//
// NO GRADLE WRAPPER IS COMMITTED HERE. gradle-wrapper.jar is a binary that only a real
// Gradle install can produce; it cannot be hand-written. Run once on a machine with Gradle:
//
//     cd android/protocol && gradle wrapper --gradle-version 8.10.2
//
// See README.md in this directory.

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    // Keep repository declarations here rather than in build.gradle.kts.
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
    }
}

rootProject.name = "protocol"
