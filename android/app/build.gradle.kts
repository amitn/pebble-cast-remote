@file:OptIn(
    org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class,
    org.jetbrains.kotlin.buildtools.api.ExperimentalBuildToolsApi::class,
)

// android/app/build.gradle.kts
//
// Per README_ARCH.md §6.1. Identity values come from protocol/protocol.md §0 (namespace and
// applicationId com.example.pebblecast) — protocol.md wins over the prose where they differ.
//
// !! NONE OF THIS HAS BEEN BUILT. There is no JDK, Gradle or Android SDK on the machine
// !! this file was authored on. Every version below is a plausible published pin, not a
// !! verified-resolvable one. See app/README.md "Must verify before first build".

plugins {
    id("com.android.application")
}

android {
    namespace = "com.example.pebblecast"

    // 37, not the 35 README_ARCH.md §6.1 suggests: io.rebble.pebblekit2:common:1.3.0 declares
    // a compileSdk 37 floor, and the build fails outright below it. The installed platform
    // directory is `android-37.0` — Google now ships dotted minor platform versions, so
    // `platforms;android-37` does not exist as a package name.
    compileSdk = 37
    // Build-tools pinned rather than defaulted, because three versions are installed
    // (34.0.0, 35.0.0, 37.0.0) and the default should not silently decide which one runs.
    buildToolsVersion = "37.0.0"

    // A debug keystore committed to the repository, so every build of this app — yours, mine,
    // and each CI runner's — is signed by the same key.
    //
    // Without it AGP generates a fresh ~/.android/debug.keystore per machine, and a GitHub
    // runner is a fresh machine every time: two CI builds of the same commit are signed
    // differently. Installing one over the other fails with
    // INSTALL_FAILED_UPDATE_INCOMPATIBLE, so every user updating from a previous release has
    // to uninstall first and loses their settings.
    //
    // The password is the Android-standard "android" and the key is NOT a secret: it signs
    // debug builds, grants no capability, and is worthless to an attacker. A real release key
    // belongs outside the repository, supplied to CI as a secret — that is a separate job from
    // this one.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    defaultConfig {
        applicationId = "com.example.pebblecast"
        minSdk = 24      // README_ARCH.md §2: Google's Cast integration guide lists API 24
                         // as the Cast SDK minimum.

        // Deliberately still 35 while compileSdk is 37. Targeting 37 opts the app into
        // Android 17's ACCESS_LOCAL_NETWORK permission model (README_ARCH.md §6.2), and
        // whether Cast discovery through Play services needs that permission is exactly the
        // kind of thing that has to be tested on hardware first. Raise this only together
        // with that test.
        targetSdk = 35
        // Keep in step with watch/package.json's `version`/`versionLabel`. They are two halves
        // of one release and nothing enforces that they match: v0.4.0 shipped an APK that
        // reported 0.3.0 because only the watch side was bumped.
        versionCode = 4
        versionName = "0.4.0"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            // Left unminified for the MVP: R8 rules for the Cast framework and for the
            // PebbleKit reflection surface have not been worked out, and shipping a broken
            // release build is worse than shipping an unminified one. Revisit in Phase 4
            // (README_ARCH.md §14) together with release signing, which deliberately lives
            // outside this repository (§13).
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}

// Must stay at 17 to match android/protocol/, which the app compiles against through the
// composite build. `android { kotlinOptions { } }` is gone in AGP 9; this is the KGP DSL.
kotlin {
    // NOT cosmetic, and the single reason this build compiles at all:
    // io.rebble.pebblekit2:client/common 1.3.0 are built with Kotlin 2.4 and publish metadata
    // binary version 2.4.0 (they also drag in kotlin-stdlib 2.4.0). AGP 9.3.2's built-in
    // Kotlin is 2.2.x, which refuses to read that metadata — and because the *stdlib* becomes
    // unreadable too, the failure presents as ~200 bogus "unresolved reference: runCatching /
    // lazy / coerceIn" errors rather than as one dependency problem.
    //
    // `compilerVersion` is the supported knob for exactly this, hence the @file:OptIn above.
    // VERIFY: it is an EXPERIMENTAL Kotlin Gradle Plugin / Build Tools API and may be renamed
    // or removed. If a future AGP fails here, the alternatives are (a) an AGP whose built-in
    // Kotlin is already >= PebbleKit's, or (b) `android.newDsl=false` in gradle.properties
    // plus the standalone org.jetbrains.kotlin.android plugin at 2.4.10 — AGP's own error
    // message names that flag as the escape hatch, but calls it temporary.
    compilerVersion.set("2.4.10")
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // The pure-JVM protocol logic, supplied by the included build wired up in
    // settings.gradle.kts. No version: the dependency-substitution rule there replaces this
    // coordinate with the included build's project before resolution, so nothing is ever
    // fetched from a repository for it.
    implementation("com.example.pebblecast:protocol")

    // --- Third-party -------------------------------------------------------------------
    // Resolves from Maven Central. This one pin drives most of the toolchain above: it is
    // built with Kotlin 2.4 and declares a compileSdk 37 floor. RE-CHECK against
    // https://github.com/pebble-dev/PebbleKitAndroid2 before shipping.
    implementation("io.rebble.pebblekit2:client:1.3.0")

    // Google Cast Android Sender. Pin carried over from README_ARCH.md §6.1.
    // RE-CHECK before shipping: https://developers.google.com/cast/docs/release-notes
    implementation("com.google.android.gms:play-services-cast-framework:21.2.0")

    // --- AndroidX ----------------------------------------------------------------------
    // Resolved from the <current-version> placeholders in README_ARCH.md §6.1.
    // RE-CHECK all four before shipping; they move independently of this document.
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.mediarouter:mediarouter:1.7.0")   // MediaRouteActionProvider,
                                                               // used by res/menu/main.xml
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
