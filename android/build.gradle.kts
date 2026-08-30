// android/build.gradle.kts — root of the Android composite build.
//
// Nothing is built here; this file only declares the plugin versions the subprojects use.
//
// AGP FLOOR — three independent constraints, all discovered by running the build:
//   1. io.rebble.pebblekit2:common:1.3.0 requires compileSdk 37+.
//   2. API 37 support first appears in AGP 9.2.x (its bundled sdklib 32.2.1 raises
//      HIGHEST_KNOWN_API from 36 to 37; AGP 8.13.x / tools 31.13.2 still caps at 36).
//   3. androidx.core:core-ktx:1.17.0, pulled in transitively, requires AGP 8.9.1+.
// So AGP 8.x cannot build this app at all, whatever the wrapper says.
// KOTLIN: the app module uses AGP 9's BUILT-IN Kotlin support (the default), not the
// standalone org.jetbrains.kotlin.android plugin — which is why no Kotlin plugin appears
// below. Applying KGP on AGP 9 fails: "The 'org.jetbrains.kotlin.android' plugin is not
// compatible with AGP's 9.0 new DSL".
//
// The built-in compiler is 2.2.x, which is too old for this project's dependencies (see the
// `compilerVersion` note in app/build.gradle.kts), so the app overrides it to 2.4.10 there.
//
// android/protocol/ is a separate build and keeps its own kotlin("jvm") 2.0.21 plugin. The
// skew is deliberate and safe in this direction only: Kotlin metadata is forward-readable,
// so the app's 2.4.10 compiler reads the protocol module's 2.0 metadata. Its 113 tests run
// on its own Gradle 8.10.2 wrapper and are unaffected by anything in this build.
plugins {
    id("com.android.application") version "9.3.2" apply false
}
