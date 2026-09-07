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
| `protocol-emu` | The watch app's **protocol handling** on real firmware: STATUS, ERROR, version mismatch, and the whole album-art transfer, driven by a fake phone | `pebble` CLI + Pebble SDK | `scripts/protocol-test` |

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
| `protocol-emu` | **PASS** — 65 checks on basalt, 65 on diorite | `scripts/protocol-test`, ~1m45s per platform. Needs no phone and no hardware; see below. |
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

`scripts/emulator-smoke <platform>` is the cheaper of the two tests here that run real
firmware — the other is `scripts/protocol-test`, below — and it covers what a host build and
a JVM unit test structurally cannot: a crash in `init()`, a layout that throws, an allocation
the watch cannot afford. It drives the app with no phone attached at all. It proves nothing
about Bluetooth or Cast — no phone exists in CI.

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

#### The protocol suite

`scripts/protocol-test` is the only test that drives the watch app's **protocol
handling** — as opposed to its boot and its buttons — and it does it on real
emulated firmware with no phone and no hardware involved.

```bash
scripts/protocol-test                      # basalt: boot, install, assert, tear down
scripts/protocol-test --platform diorite   # the 1-bit album-art path
scripts/protocol-test --no-boot --keep     # reuse a running emulator (fast loop)
```

It works because QEMU exposes the Pebble protocol on a TCP serial port, and an
`AppMessage` arriving there is indistinguishable to the watch app from one arriving
over Bluetooth from the companion. `scripts/fake-phone` is therefore a phone: it holds
Cast state, answers every command in `protocol.md` §3, honours the §6 rules (monotonic
request ids, duplicate suppression, `CMD_GET_STATUS` and `CMD_GET_ART` exempt), and
serves album art as a run of `ART_CHUNK`s per §12. It is also usable on its own, which
is the fastest way to look at a state by hand:

```bash
scripts/pebble-emu basalt 12344 && (cd watch && pebble install --qemu localhost:12344)
scripts/fake-phone --list-scenarios
scripts/fake-phone --scenario art --screenshot /tmp/art.png
```

Everything is asserted against the framebuffer, over the same socket (QEMU's serial
port takes exactly one TCP client, so `pebble screenshot` cannot run alongside a
connected phone; screenshots come from `libpebble2.services.screenshot`). Every frame
is saved under `watch/build/protocol-test/<platform>/`.

What it covers:

- **A STATUS reaches the screen**, field by field. Each check pushes a snapshot that
  differs in exactly one key and requires the pixels to change **only** in that field's
  band — so "the title arrived" means "the title band repainted and the other four
  lines did not", not merely "something changed".
- **Every §4 playback state, plus disconnected**, renders a distinct status line.
- **An ERROR renders its text and the next STATUS clears it** — the recovered frame
  must be byte-identical to the frame before the error.
- **A protocol version that is not 1** is answered, not fatal (§6.7), and a version-1
  STATUS afterwards restores the screen.
- **Launch behaviour**: restarting the app makes it send `CMD_GET_STATUS` with request
  id 1 (§6.1, `README_ARCH.md` §4 step 5).
- **A real command round trip**: a button press becomes `CMD_VOLUME_DELTA`, the phone
  applies it, and only the confirmed STATUS repaints — an unanswered press must move
  nothing (§6.3).
- **Album art, end to end** (§12): the request's edge, format and token are checked
  against §12.1, the run is served as multiple ascending chunks, and the drawn image
  is then located in the framebuffer and compared **pixel for pixel** against the
  bytes that went on the wire. The test image is a two-axis gradient with a diagonal
  and an off-centre block precisely so that a stride, bit-order or orientation bug
  cannot hide; on failure the harness reports which transform the screen matches
  instead ("mirrored horizontally", "rows shifted, which is what a wrong row stride
  looks like").
- **A track change mid-transfer** (§12.3): half a run under one token, the rest under
  another. The watch must drop the stale chunks, show neither the old image nor a
  half-assembled one, and still fetch the next image rather than wedging.
- **An oversized payload** (§12.3/§12.4) draws nothing at all, is not retried, and
  does not stop the next well-sized image from working.
- **Survival**: the firmware NACKs an `AppMessage` addressed to an app that is not
  running, so an ACK at the end is proof the app is still the foreground app — and the
  final frame is compared against the stock watchface captured before installing.

##### What it does NOT cover — read this before trusting it

- **It is not Bluetooth.** The bytes go over a TCP socket into QEMU. No pairing, no
  reconnect, no radio, no real MTU or throughput. An album-art transfer that is
  instant here can still be unusably slow on a wrist.
- **It is not Cast, and it is not the companion.** No Chromecast, no Google Cast SDK,
  no `CastController`, no `StatusPushService`, no PebbleKit. Everything in §4 of this
  file is still untested.
- **The fake phone is our own code.** It was written from `protocol/protocol.md`, and
  so was the watch app. The suite therefore proves that the watch agrees with *this
  harness's reading of the contract* — **a misreading shared by both would pass
  silently**. It is a consistency check against a second implementation, not against
  the specification itself, and it is emphatically not a substitute for running the
  real Kotlin companion against the real watch app. Where the two disagree the suite
  is the weaker authority: `protocol.md` wins, and a check that contradicts it is a
  bug in the check.
- **It cannot read text.** There is no OCR. "`TITLE` reaches the screen" is really
  "the title band's pixels changed when `TITLE` changed and no other band moved". That
  catches a field wired to the wrong layer, a field dropped on the floor, and a layout
  that repaints the wrong region; it does **not** catch a wrong string, a truncation
  bug, or a spelling mistake. Album art is the exception — that one *is* compared pixel
  for pixel, because the expected pixels are known exactly.
- **One platform per run.** `--platform` picks it, and the two that matter for artwork
  are a colour one (basalt: `ART_FORMAT` 1) and a black-and-white one (diorite:
  `ART_FORMAT` 2, where the wire's 6-byte rows and MSB-first bits meet a `GBitmap`
  with a different stride and the opposite bit order). Running only one of them leaves
  half of §12.2 unexercised.
- **It is a screenshot test, so it is a timing test.** Each assertion sleeps for the
  redraw. A heavily loaded machine can produce a frame mid-repaint; a failure that does
  not reproduce is worth re-running once before believing it.

##### Known divergences from `protocol.md`, found by this suite

Recorded here rather than papered over in the tests. The suite is green with these
present; none of them is asserted, because `protocol.md` is the authority and the fix
belongs in the app or in the contract, not in a test that blesses the behaviour.

- **A bad `PROTOCOL_VERSION` on an `ART_CHUNK` paints an error at the user.**
  `main.c inbox_received()` checks the version *before* it dispatches on
  `MESSAGE_TYPE`, so one chunk of a run carrying version 2 is handled as a §6.7
  version mismatch: the status line becomes "Update phone app" over a session that is
  working perfectly, and the transfer dies. §12.3 says the opposite — "a failed
  transfer is never an error the user sees ... it just leaves the artwork blank".
  Repro: `scripts/fake-phone --scenario art-bad-version`.
- **`ERROR_ART_TOO_LARGE` (§12.4) cannot be sent by the side that detects it.** The
  watch is what computes the payload size and refuses it (§12.3), but `ERROR_CODE` is a
  phone → watch key and the watch has no error message type at all — its only outbound
  message is a `COMMAND`. So the code is only usable by a phone that catches the
  condition first, and the watch's refusal is necessarily silent.
- **§6.4's "every phone → watch key in §1 is present" cannot be meant literally.** §1
  lists `ART_TOTAL_BYTES`, `ART_OFFSET`, `ART_DATA`, `ART_WIDTH`, `ART_HEIGHT` and
  `ART_FORMAT` as phone → watch keys, and none of them belongs in a `STATUS`. The fake
  phone sends the eleven status keys; the watch is content with that.
- **An `ART_CHUNK` whose `ART_TOTAL_BYTES` disagrees with its geometry aborts the
  transfer.** Sensible, and what `protocol.c` does — but §12 never says so, and a phone
  written only from the document could ship that bug and see artwork silently never
  appear.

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

### The device picker (`protocol/protocol.md` §13)

16. Long-press BACK and verify the picker opens, and that a **short** BACK still leaves the
    app — the long-click subscription must not have eaten the exit.
17. Verify the list fills in: "Scanning..." first, then the same devices the phone's own Cast
    dialog offers, and no "Phone"/Bluetooth entries among them.
18. Verify entries appear one at a time and the walk finishes — a dozen devices should populate
    in a couple of seconds, not stall half-listed.
19. Select a device and verify the watch returns to the remote and shows the new device name
    **only once a STATUS confirms it**, with no media (§13.3 rule 6).
20. Power off a device while the picker is open and verify it disappears from the list rather
    than staying selectable, and that the wrist does **not** buzz when the list shrinks
    (§13.3 rule 8 — this is the case that would otherwise double-pulse for a normal event).
21. Select a device that has just gone and verify a clean error, not a session on the wrong
    device.
22. Close the picker and verify discovery stops: no active scan should outlive the window
    (§13.3 rule 5). Watch battery drain over a few minutes with the picker left open vs closed.
23. Two watches paired: confirm a device list requested by one does not go to the other.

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
