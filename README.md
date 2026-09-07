# Pebble Cast Remote

A Chromecast remote for the Pebble Time 2. A C watch app sends `AppMessage` commands over
Bluetooth to a native Android companion, which drives a Google Cast session with the Cast
Android Sender SDK and publishes confirmed state back to the watch.

```
UP            volume +5        ┌──────────┐  BT   ┌───────────┐  wifi  ┌────────────┐
SELECT        play / pause     │  watch   │──────▶│  Android  │───────▶│ Chromecast │
DOWN          volume -5        │   (C)    │◀──────│ companion │◀───────│            │
long SELECT   mute             └──────────┘status └───────────┘        └────────────┘
long BACK     pick a device
```

**The phone is the source of truth.** The watch never talks to the Chromecast directly and
never assumes a button press worked — it renders only what a status message confirmed.

Picking a device from the watch **joins whatever is already playing on it** rather than
taking it over: the companion connects and joins the running receiver application, launching
nothing and stopping nothing. Volume works on any Cast device, because volume is a
receiver-level operation; play/pause works on any receiver that speaks the standard Cast
media namespace, and a receiver with a proprietary protocol (Spotify Connect, YouTube's
lounge protocol) shows as connected-but-not-controllable rather than as an error.

That needs the older base Cast API — `Cast.CastApi.joinApplication()` — because the Cast
Application Framework can only drive a session the app owns. See
[`README_ARCH.md`](README_ARCH.md) for the full design and
[`protocol/protocol.md`](protocol/protocol.md) §13 for the contract.

## Layout

```
protocol/protocol.md   the wire contract — both sides are written against it
watch/                 Pebble C app + host C tests
android/protocol/      pure-JVM logic + JUnit tests (standalone build, no Android SDK)
android/app/           the Android companion module
scripts/               build and test tooling
docs/                  Pebble SDK on ARM64 Linux
```

Two design choices drive everything else:

- **`protocol/protocol.md` is the contract, not documentation.** It pins the keys, commands
  and error codes, plus the exact C and Kotlin APIs. Where it and the architecture prose
  disagree, it wins — it is what both sides compile against.
- **Pure logic sits behind a seam on both sides.** `watch/src/c/protocol.c` has no
  `pebble.h` dependency, so it compiles for the host and is unit-tested. `android/protocol/`
  is a standalone Gradle build with no Android dependencies, so its tests run on a bare JDK.
  `CommandRouter` puts version checking, deduplication and dispatch behind a `CastCommands`
  interface, which is why "a retried command must not move the volume twice" is a unit test
  rather than something you check by hand with a real Chromecast.

## Build and test

```bash
scripts/test-all               # every suite whose toolchain is present; skips the rest loudly
```

| Suite | Needs | Status |
|---|---|---|
| `watch-build` | Pebble SDK | **PASS** — all 7 platforms |
| `watch-c-tests` | a C compiler | **PASS** — 73 tests, 745 checks |
| `protocol-jvm` | JDK 17 | **PASS** — 211 tests |
| `emulator` | Pebble SDK | **PASS** — boots firmware, installs, drives buttons |
| `android-apk` | JDK 17 + Android SDK | **x86_64 only** — see below |

Individually:

```bash
cd watch && pebble build                  # -> build/watch.pbw, one binary per platform
scripts/test-watch                        # C protocol tests
cd android/protocol && ./gradlew test     # 211 JVM tests
scripts/emulator-smoke basalt             # boot firmware, install, press buttons
cd android && ./gradlew :app:assembleDebug
```

`scripts/bootstrap-toolchains` reports what is missing and how to install it. It installs
nothing unless you pass `--install-jdk`.

## ARM64 note

Four of the five suites run natively on aarch64, including the emulator. The APK does not, and cannot: packaging
shells out to `aapt2`, which Google publishes for linux-x86_64 only. Ubuntu builds an ARM64
`aapt2` from AOSP source, but it is 2.19 (AOSP 14) and rejects any platform jar from API 35
onward, while PebbleKit 2 requires `compileSdk 37` — so there is no overlap.

`.github/workflows/ci.yml` therefore builds the APK on x86_64 runners and uploads it. Local
development is unaffected: the watch app, both test suites, and `:app:compileDebugKotlin`
all work on ARM, and Ubuntu's `adb` **is** native aarch64, so a CI-built APK installs onto a
phone from an ARM machine.

Details, plus the STPyV8 problem that breaks the documented `pebble` CLI install on ARM64,
are in [`docs/pebble-on-arm64.md`](docs/pebble-on-arm64.md).

## Status

**This has run end to end on real hardware**: a Pebble Time 2 talking over Bluetooth to the
companion on a Pixel 10 Pro (Android 17, API 37), driving real Cast devices. Confirmed on
device: volume from the watch, the device picker listing the same devices the phone's Cast
dialog shows, and joining a device that is already playing **without interrupting it**.

Answered on hardware, having previously been open questions:

- Cast discovery works at `targetSdk = 35` on Android 17 with no `ACCESS_LOCAL_NETWORK`.
- `StatusPushService` starts from the background when the watch app opens, and holds a
  `connectedDevice` foreground service without a `SecurityException`.
- The exported `PebbleListenerService` really is bound by the Pebble/Core app.
- Three defects only hardware could find: the Cast SDK's own media notification crashed the
  app on every media load; `StatusPublisher` silently dropped the §13 keys; and passive
  discovery never resolves the receiver-availability that route matching depends on.

Still unverified on hardware: album art transfer, seek, mute, reconnection in different
orders, two paired watches, and battery over a long session. See [`TESTING.md`](TESTING.md) §4
for the full on-device plan and `android/app/README.md` for the API assumptions still open.

## Documents

| File | What |
|---|---|
| [`README_ARCH.md`](README_ARCH.md) | Architecture, Cast integration, security notes, phased roadmap |
| [`protocol/protocol.md`](protocol/protocol.md) | The wire contract — keys, commands, error codes, both APIs |
| [`TESTING.md`](TESTING.md) | What is tested where, what runs, and what only hardware can prove |
| [`docs/pebble-on-arm64.md`](docs/pebble-on-arm64.md) | Getting a Pebble toolchain working on aarch64 |
