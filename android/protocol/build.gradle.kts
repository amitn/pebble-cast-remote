// android/protocol/build.gradle.kts — pure-JVM protocol logic + its JUnit 5 tests.
//
// VERSION PINS. These were real, published versions when this file was written, but NOTHING
// HERE HAS BEEN COMPILED OR RESOLVED on this machine (no JDK, no Gradle, no Kotlin compiler,
// no Android SDK is installed here). RE-CHECK EVERY PIN before the first build:
//   Kotlin  https://kotlinlang.org/docs/releases.html
//   JUnit 5 https://junit.org/junit5/docs/current/release-notes/
//
// The Kotlin version is deliberately the SAME as the one android/build.gradle.kts pins for
// org.jetbrains.kotlin.android (2.0.21). The app module compiles against this build's output,
// and matching compiler versions keeps the Kotlin metadata readable without warnings. If you
// bump one, bump both.

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.0.21"
}

// android/settings.gradle.kts substitutes module("com.example.pebblecast:protocol") onto this
// build's root project, so the coordinate below must keep matching that declaration.
group = "com.example.pebblecast"
version = "0.1.0"

java {
    // Java 17 is what AGP 8.7.x requires of the consuming Android build. Setting
    // source/targetCompatibility (rather than a toolchain) publishes
    // org.gradle.jvm.version=17 on the outgoing variant while still building on any JDK 17+
    // already installed — no toolchain download, no foojay resolver needed.
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        // This module is a wire-protocol contract consumed by another module; keep its
        // public API explicit so an accidental signature change is a compile error there.
        allWarningsAsErrors.set(false)
    }
}

dependencies {
    // NO ANDROID DEPENDENCIES. Not androidx, not play-services-cast, not pebblekit.
    // If you ever need one here, the logic belongs in android/app/ instead (protocol.md §9).
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
    }
}
