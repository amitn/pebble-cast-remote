# `android/protocol/` — the wire protocol as pure JVM code

This module is the Kotlin half of `protocol/protocol.md`. It contains every decision the
companion app makes about a watch message — decoding, version checking, duplicate suppression,
clamping, UTF-8 truncation, command dispatch and error mapping — and none of the plumbing that
delivers one.

There is no Android in here. No `androidx`, no `play-services-cast-framework`, no
`pebblekit2`, not even an `android.util.Log`. The Cast SDK's `PLAYER_STATE_*` integers are
hardcoded from protocol.md §8 rather than imported; the PebbleKit dictionary is reduced to a
plain `Map<Int, Any?>` before it gets here.

## Why it is a separate Gradle build

It has its own `settings.gradle.kts`, so it configures and runs **with no Android SDK
installed** — no `local.properties`, no `ANDROID_HOME`, no emulator, no `sdkmanager`. That is
the whole point (protocol.md §8): the protocol logic is the part most worth testing, and it
should be testable on a bare JDK, in CI, in seconds.

`android/settings.gradle.kts` wires it in as a composite build:

```kotlin
includeBuild("protocol") {
    dependencySubstitution {
        substitute(module("com.example.pebblecast:protocol")).using(project(":"))
    }
}
```

Two consequences to respect when editing this build:

* it must stay a **single-project** build whose **root** applies `kotlin("jvm")`, because the
  substitution above targets `project(":")`;
* its coordinate must stay `com.example.pebblecast:protocol` (`group` in `build.gradle.kts`,
  `rootProject.name` in `settings.gradle.kts`).

## Running the tests

There is deliberately **no Gradle wrapper committed here**. `gradle-wrapper.jar` is a binary
that only a real Gradle install can generate; a hand-written one would be broken or unsafe.
Run this once, on a machine that has Gradle and a JDK 17+:

```bash
cd android/protocol
gradle wrapper --gradle-version 8.10.2   # once: creates gradlew, gradlew.bat, gradle/wrapper/
```

After that:

```bash
cd android/protocol
./gradlew test          # or: gradle test
```

`gradle test` alone works too if you would rather not commit a wrapper. Test results land in
`build/reports/tests/test/index.html`.

Running the whole Android build (`cd android && ./gradlew build`) also builds and tests this
module, because it is an included build — but that path *does* need the Android SDK, which is
exactly what running it from here avoids.

### State of these files

**Nothing in this module has been compiled or run.** It was written on a machine with no JDK,
no Gradle, no Kotlin compiler and no Android SDK, and none could be installed. Treat the first
`gradle test` as the first real check, and expect to fix a typo. The version pins in
`build.gradle.kts` (Kotlin 2.0.21, JUnit 5.11.4) were real published versions when written and
should be re-checked; the Kotlin version deliberately matches the one
`android/build.gradle.kts` pins for the app.

## What is in here

| File | What it holds |
|---|---|
| `Protocol.kt` | `APP_UUID`, `VERSION`, and the `KEY_*` / `MSG_*` / `CMD_*` / `ERROR_*` constants of protocol.md §1–§5, plus the C buffer budgets from §7 |
| `PlaybackState.kt` | The five states of §4 and their wire codes |
| `PlayerStateMapper.kt` | Cast `PLAYER_STATE_*` int → `PlaybackState`, with `LOADING` → `BUFFERING` and anything unrecognised → `UNKNOWN` |
| `CommandCodec.kt` | `CommandMessage`, `DecodeResult`, and the watch → phone decoder |
| `StatusCodec.kt` | `CastSnapshot` and the phone → watch encoder |
| `TruncateUtf8.kt` | `truncateUtf8` — a **byte** budget, cut on a code point boundary |
| `Clamp.kt` | Volume `0..100`, volume delta `-20..+20` |
| `RequestDeduplicator.kt` | The last 8 applied request IDs, FIFO |
| `CommandRouter.kt` | `CastCommands` (the seam the app implements) and the router of protocol.md §11 |

### Two details that are easy to get wrong

**String budgets are C buffer sizes, so they include the terminating NUL.** A JVM string has
none, so every call site passes `Protocol.TITLE_MAX_BYTES - 1` and friends. `StatusCodec` does
this for you; do not double-apply it.

**An error reply is a complete snapshot too.** `StatusCodec.encodeError` returns only the
error overlay (version, message type, request id, error code, error text) — protocol.md §11.1
merges it *over* a full `encode(...)`, so the reply keeps the device name, title and volume the
watch is showing while adding the error. `CommandRouter.handle` therefore always returns every
phone → watch key of §1 (§6.4), and stamps `MESSAGE_TYPE` as `MSG_ERROR` when it carries an
error and `MSG_STATUS` otherwise. The watch is never left on an error screen with nothing to
render.

## The contract this module owes the app module

`CastController` in `android/app/` implements `CastCommands` — five methods, no branching worth
testing on a device — and the listener service does:

```kotlin
val reply: Map<Int, Any> = router.handle(fields)   // fields: the PebbleDictionary as Map<Int, Any?>
```

`handle` never throws. Values in the returned map are `Int` for every `uint8` key, `Long` for
every `uint32` key (already clamped to `0..4294967295`) and `String` for every text key
(already truncated on a UTF-8 boundary to fit the watch's buffer including its NUL). Mapping
those onto `PebbleDictionaryItem` is the app module's job; this module never learns about it.

## Tests

`src/test/kotlin/...` covers every Kotlin row of protocol.md §10 and the whole §11 `handle`
contract in order: malformed decode, version mismatch, `CMD_GET_STATUS` exempt from dedup, a
repeated request ID applying no second volume change or second seek, an unknown command →
`ERROR_UNSUPPORTED`, `Result.failure` → `ERROR_COMMAND_FAILED`, and that every reply is a
complete status. The two seek rows of §10 that need a duration — saturating into `[0, duration]`
and refusing live media — are asserted against the real `CastCommands` in the app module, since
the router never sees one. `ProtocolTest` asserts the UUID literal from protocol.md §0, which is the
tripwire against drift between this module and `watch/package.json`.
