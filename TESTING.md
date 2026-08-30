# Testing

One entry point:

```bash
scripts/test-all              # runs what it can, skips what it can't
scripts/test-all --verbose    # stream each suite's output
scripts/bootstrap-toolchains  # what's missing, and the exact command to install it
```

`test-all` exits non-zero only when a suite that actually ran failed. A missing
toolchain is a **SKIP**, never a pass and never a failure. Read the summary table it
prints; do not read "no failures" as "everything is tested".

---

## 1. Why the code is shaped this way

Neither of the two runtimes in this project can be tested where it runs. The watch app
is ARM firmware inside a QEMU image; the companion is an Android app that needs a phone,
a paired Pebble, and a Chromecast on the LAN. So all the logic worth asserting is pushed
out of those runtimes into three seams that a plain host process can exercise:

**`watch/src/c/protocol.c` — pure C, no `pebble.h`.** Clamping, UTF-8 truncation, status
line precedence, request-ID wrapping. It includes only `<stdint.h>` and friends, so the
host compiler builds it for the host and links it against a test main. `main.c` keeps
everything that touches `pebble.h` — windows, layers, click handlers, `AppMessage`
dictionary read/write — and calls into `protocol.h` for every decision. Nothing in
`main.c` is unit tested; that is the deal, and it is why `main.c` must stay decision-free.

**`android/protocol/` — a standalone pure-JVM Gradle build.** It has no Android
dependencies at all, so `gradle test` there runs on a bare JDK with **no Android SDK
installed**. Codecs, clamps, truncation, the request deduplicator, and the Cast
`PLAYER_STATE_*` mapping all live here. The Android app module consumes it as an included
build. Anything that imports `android.*` or the Cast SDK is, by construction, untestable
without a device — so as little as possible does.

**`CommandRouter` — the seam that keeps command handling off the device.** Version
checking, deduplication, dispatch and error mapping are all pure; only four verbs
(`togglePlayPause`, `changeVolume`, `toggleMute`, `snapshot`) touch Google's SDK, and they
sit behind the `CastCommands` interface (`protocol.md` §11). Tests drive the router with a
fake `CastCommands` and assert the returned field map — including that a replayed request
ID moves the volume exactly once. `CastController` in the app module is then a thin
implementation with no branching worth testing on hardware.

The wire contract itself is `protocol/protocol.md`. Both sides are written against that
file independently, and each asserts the app UUID literal, so a drift shows up as a
failing test rather than a silent no-op.

---

## 2. Required coverage

From `protocol/protocol.md` §10, each case assigned to the side that can actually assert
it. A blank cell means that side cannot meaningfully test the case, not that it is
optional.

| Case | C | Kotlin |
|---|:-:|:-:|
| Missing tuple / missing key tolerated | ✓ | ✓ |
| Wrong-typed key rejected as `ERROR_MALFORMED` | | ✓ |
| Unknown key ignored | ✓ | ✓ |
| Unknown command → `ERROR_UNSUPPORTED` | | ✓ |
| Version mismatch → `ERROR_VERSION_MISMATCH` | | ✓ |
| State mapping incl. unknown → `UNKNOWN` | ✓ | ✓ |
| Volume clamped at 0 and 100 | ✓ | ✓ |
| Volume delta clamped to ±20 | ✓ | ✓ |
| Duplicate request ID applies no second delta | | ✓ |
| `CMD_GET_STATUS` exempt from dedup | | ✓ |
| UTF-8 truncation never splits a code point | ✓ | ✓ |
| Status line precedence (error > disconnected > state) | ✓ | |
| Request ID wraps to 1, never 0 | ✓ | |
| UUID matches this document | ✓ | ✓ |

---

## 3. The suites

| Suite | What it covers | Needs | How to run |
|---|---|---|---|
| `watch-build` | The watch app compiles for all target platforms and produces a `.pbw` | `pebble` CLI + Pebble SDK | `cd watch && pebble build` |
| `watch-c-tests` | The C column of §2, against `watch/src/c/protocol.c` compiled for the host | a host C compiler (`cc`/`gcc`/`clang`) | `scripts/test-watch` |
| `protocol-jvm` | The Kotlin column of §2, plus `CommandRouter` against a fake `CastCommands` | JDK + Gradle. **No Android SDK** | `cd android/protocol && gradle test` |
| `android-apk` | The companion module compiles and links against PebbleKit and the Cast SDK | JDK 17+, Gradle, Android SDK (platform 35) | `cd android && ./gradlew :app:assembleDebug` |

`android-apk` is a compile check, not a test. Nothing about Cast behaviour is asserted by
it; it only catches the class of error where the app module and `android/protocol/` have
drifted apart.

### Current status on this machine

The development box is **aarch64 (ARM64) WSL2**. Three of the four suites now run green
here; the fourth cannot run on this architecture at all.

| Suite | Status here | Notes |
|---|---|---|
| `watch-build` | **PASS** | Pebble SDK 4.33.1, all 7 platforms. The SDK ships native aarch64 `arm-none-eabi-gcc` and `qemu-pebble`. |
| `watch-c-tests` | **PASS** — 27 tests, 267 checks, 0 failures | Needs `build-essential`. Compiles `watch/src/c/protocol.c` for the host, which is why that file has no `pebble.h` dependency. |
| `protocol-jvm` | **PASS** — 113 tests, 0 failures | JDK 17 + the committed `android/protocol/gradlew` (Gradle 8.10.2). No Android SDK needed, by design. |
| `emulator` | **PASS** — runs here too, and in CI across 7 platforms | Boots real firmware, installs the `.pbw`, drives the buttons, screenshots it. Uses `--emulator` where pypkjs exists and `--qemu` where it does not, so ARM64 runs it as well. |
| `android-apk` | **Cannot run here.** Built in CI instead. | See below. `:app:compileDebugKotlin` *does* succeed locally, so the sources are compiler-checked; only packaging is blocked. |

#### Why the APK cannot be built on ARM64

Everything up to and including Kotlin compilation is JVM or Python work and runs natively.
Packaging is not: it shells out to `aapt2`, a prebuilt native binary.

- Google publishes `aapt2` for **linux-x86_64 only** — no `linux-aarch64` variant exists.
  This is true of the `build-tools` copies *and* of the one AGP downloads for itself from
  Maven, which is the one it actually uses. On aarch64 every daemon dies at startup with
  `Syntax error: word unexpected` — the shell failing to exec an x86-64 ELF.
- Ubuntu **does** build an ARM64 `aapt2` from AOSP source (`sudo apt install aapt`), and it
  executes. But it is **2.19, from the AOSP 14 line**, and Android 15 (API 35) changed the
  compiled resource-table format. It rejects every modern platform jar:
  `RES_TABLE_TYPE_TYPE entry offsets overlap actual entry data`. Verified against both
  `android-35` and `android-37.0`. Since PebbleKit 2 requires `compileSdk 37`, there is no
  overlap between what that binary can read and what this project needs.

So: **package on x86_64, install from here.** `/usr/bin/adb` from Ubuntu's `adb` package
*is* native aarch64, so this machine can `adb install` a CI-built APK onto a real phone and
run `adb logcat` against it.

#### The emulator suite

`scripts/emulator-smoke <platform>` is the only test here that runs real firmware, and it
covers what a host build and a JVM unit test structurally cannot: a crash in `init()`, a
layout that throws, an allocation the watch cannot afford. It proves nothing about Bluetooth
or Cast — no phone exists in CI.

It also presses the buttons — `select`, `up`, `down`, long `select`, long `up` — through
`scripts/emu-button`. pebble-tool has no button command (`emu-control` puts it behind a
browser page), but the `QemuButton` packet is a plain bitmask, so the script sends it
directly. With no phone attached the watch answers a press with the §5.3 "Phone unavailable"
state rather than a volume change, which is exactly the assertion: the click handler ran and
the outbox-failure path rendered instead of the app dying.

Three traps, all of which produced a green tick over a broken test:

- pebble-tool's `screenshot` hardcodes `vnc_enabled=False`, so installing with `--vnc` and
  screenshotting without it address **different emulator instances**. Run it under `xvfb`
  instead, so both commands share one emulator.
- "the screen has more than one colour" passes comfortably on the stock watchface. The test
  captures the screen *before* installing and requires the post-install screen to differ, so
  an app that never reaches the foreground fails instead of quietly passing.
- `scripts/pebble-emu` used `pebble ping` as its readiness probe, which draws a "Ping" modal
  that never times out. It sat on top of the running app and made every screenshot a picture
  of the modal — which is what led to the false conclusion that `pebble install --qemu`
  side-loads without launching. It launches; the modal was hiding it. The probe now clears
  the modal with a BACK press before handing the emulator over.

#### CI

`.github/workflows/ci.yml` runs every suite on x86_64 runners —
`watch` (build + C tests, uploads the `.pbw`), `protocol` (the 113 JVM tests), and
`android` (uploads `app-debug.apk`). The Pebble SDK is cached across runs.

Two things there differ from local and are commented in the workflow: on x86_64 the
documented `uv tool install pebble-tool` works, because STPyV8 publishes manylinux x86_64
wheels — `scripts/install-pebble-tool` exists only for ARM64, where it does not. And the
SDK package is `platforms;android-37.0`; plain `android-37` does not exist.

---
## 4. What unit tests cannot reach

Every case below needs real hardware. None of them is covered by anything in §3, and no
amount of host-side testing substitutes.

### First end-to-end test (`README_ARCH.md` §11)

1. Phone and Chromecast are on the same non-guest Wi-Fi network.
2. Pebble is connected to the phone in the Pebble/Core app.
3. Open the Android companion and select the Chromecast.
4. Load a known-good HTTPS test media URL from the companion.
5. Open the watch app; verify device, title, playback and volume arrive.
6. Press Select and verify pause, then status confirmation.
7. Press Up/Down and verify bounded volume changes. Note these are single clicks now —
   there is no auto-repeat; see `watch/README.md` for why.
8. Long-press Select and verify mute toggles.
9. Long-press Up/Down and verify a ±30 s seek, and that holding near either end **saturates**
   rather than erroring.
10. Play live/unknown-duration media and verify a seek fails with a message, not a crash.
11. Verify the displayed position advances between status messages, and snaps back to the
    confirmed value when one arrives — it must never run ahead of the phone.
12. Turn Wi-Fi off/on and verify session/status recovery.
13. Background the phone app while playing and verify the watch **still** receives status
    changes — this is what `StatusPushService` exists for.
14. Deny the notification permission and verify the push service still works.
15. Close the watch app and verify periodic publishing stops *and* the foreground service
    goes away — it must not outlive the watch app.

### Device-level cases (`README_ARCH.md` §15)

- No session, session without media, session suspended, and session ended.
- A callback from an old session cannot overwrite the current status.
- The watch closes while an update is queued.
- Pebble/Core app, phone, Wi-Fi and Chromecast reconnect in **different orders**.
- Session ownership: the companion must not silently replace an unrelated active Cast
  session started by another sender.

### Debugging the three links separately (`README_ARCH.md` §12)

- Watch: `pebble logs` — AppMessage open/send/drop results and request IDs.
- Pebble ↔ Android: PebbleKit logging, filtered on the companion's tags.
- Android ↔ Cast: session lifecycle, Cast status codes, player state, request IDs. Do not
  log secrets or full signed URLs.

### Emulator caveat

On ARM64 the emulator runs only via `scripts/pebble-emu` plus `--qemu host:port`, because
`pebble install --emulator` routes through pypkjs, which cannot be installed here
(`docs/pebble-on-arm64.md`):

```bash
scripts/pebble-emu emery                    # Pebble Time 2 platform
pebble install --qemu localhost:12344
pebble logs    --qemu localhost:12344
scripts/pebble-emu --kill
```

The emulator exercises watch UI and button handling with no phone attached. It cannot
exercise AppMessage against the real companion, Bluetooth, or Cast, so it verifies at most
half of one of the three links. Test on physical hardware early.
