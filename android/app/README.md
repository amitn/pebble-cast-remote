# `android/app` — the Pebble ↔ Cast companion

The Android half of the remote described in `../../README_ARCH.md`, implementing the
contract in `../../protocol/protocol.md`.

## Build status, honestly

`:app:compileDebugKotlin` **succeeds** — every source file here has been compiled by the real
Kotlin 2.4.10 compiler against the real `io.rebble.pebblekit2:client:1.3.0` and
`play-services-cast-framework:21.2.0`, with zero errors and zero warnings. So the API usage
below is checked, not guessed.

`:app:assembleDebug` **does not produce an APK on this machine**, and cannot:

```
Execution failed for task ':app:processDebugResources'
   > AAPT2 aapt2-9.3.2-15703166-linux Daemon #0: Daemon startup failed
     .../aapt2: 1: Syntax error: word unexpected (expecting ")")
```

That is an x86-64 ELF binary being fed to `/bin/sh` on an `aarch64` host. Every `aapt2`
available here is x86-64 — the three installed build-tools (34.0.0, 35.0.0, 37.0.0) and the
one AGP downloads itself — and there is no qemu binfmt. Everything up to and including
`compileDebugKotlin`, `processDebugMainManifest`, `mergeDebugResources` and
`generateDebugRFile` passes; `processDebugResources` is the first and only failure. On an
x86-64 Linux host, a mac, or Windows, this should go all the way through — but that has not
been observed, so treat "produces an installable APK" as unverified.

Nothing has run on a device or an emulator. Every runtime claim in this file is theory.

## What is where

| File | Job |
|---|---|
| `CastOptionsProvider.kt` | Cast config: Default Media Receiver, reconnection on. Found by name from the manifest. |
| `CastController.kt` | The **only** class that touches the Cast control surface. Implements `CastCommands` (protocol.md §11) and adds `loadMedia` (§10). |
| `PebbleListenerService.kt` | The exported bound service. UUID check, dictionary → `Map<Int, Any?>`, `CommandRouter.handle`, send the reply. Glue only. Also hosts `WatchLink`. |
| `StatusPublisher.kt` | `Map<Int, Any>` → PebbleKit dictionary items → the wire. Owns the key→wire-type table from protocol.md §1. |
| `CastSessionObserver.kt` | `SessionManagerListener` + `RemoteMediaClient.Callback`, with the coalescing/rate-limit policy from §9. Owned by `StatusPushService` and by nothing else. |
| `StatusPushService.kt` | Foreground service that owns the observer, so status pushes survive the phone UI being closed. Runs only while the watch app is open. |
| `CastAvailability.kt` | The one Play-services probe. Both the UI and the service gate every Cast entry point on it. |
| `MainActivity.kt` | Cast button, `CastContext` init, test-media field, one-shot `POST_NOTIFICATIONS` request. |

**All decision logic lives in `android/protocol/`,** not here: version checks, dedup,
dispatch, error mapping and the "always a complete STATUS" rule are `CommandRouter`'s, and
they are unit-tested there against a fake `CastCommands` on a plain JDK (113 tests, green).
That is why this module has no tests worth writing — if you are about to add an `if` about a
command code to `PebbleListenerService`, it belongs in the router instead.

## Background status pushes

Inbound commands never needed this: the Pebble/Core host app *binds* `PebbleListenerService`, so
a button press reaches this process whether or not anyone is looking at the phone. The **push**
side was the gap — `CastSessionObserver` was registered between `MainActivity.onStart` and
`onStop`, so a track change, a pause from another remote, or a session ending on the receiver
stopped reaching the watch the moment the phone went in a pocket, leaving the watch showing
confidently stale metadata (README_ARCH.md §12's named failure mode).

`StatusPushService` now owns the observer. Its lifecycle is tied to the **watch** app, not to the
phone app, per README_ARCH.md §9:

| Event | Action |
|---|---|
| `PebbleListenerService.onAppOpened` | `StatusPushService.start` — the watch is listening, so push. |
| `MainActivity.onStart` | Fallback start, **only** if the watch app is open and the service is not already running (see the API 31+ note below). |
| `PebbleListenerService.onAppClosed` | `stopService` — not "mute it", stop it. An ongoing notification and a live Cast listener outliving the watch app is a battery complaint. |
| `PebbleListenerService.onDestroy` | `stopService`, for the path where the host unbinds without an `onAppClosed`. |
| System kills the process | `START_NOT_STICKY`. The watch app opening again is what should restart this, not the service reappearing into a world with no listener. |

Decisions worth knowing before changing any of it:

* **One owner, never two.** `MainActivity` no longer constructs an observer or a publisher. Two
  observers would register two `SessionManagerListener`s and two `RemoteMediaClient.Callback`s and
  put two AppMessages on the wire per Cast event, on a link whose whole budget is a few hundred
  bytes. `MainActivity`'s "publish now" after a media load goes through
  `StatusPushService.requestPublish()`, which is a no-op when the service is not running — the
  honest answer, because with the watch app closed there is nobody to tell.
* **`foregroundServiceType="connectedDevice"`**, not `dataSync`. `dataSync` foreground services on
  Android 15 (this app targets 35) are capped at roughly six hours per day and are then stopped by
  the system, which would silently kill the push side mid-session. `connectedDevice` is also the
  honest description: continuing an action the user started on an external device.
* **The `castAvailable` guard survives into the service.** `StatusPushService.start` and its
  `onStartCommand` both go through `CastAvailability`, so a phone without usable Play services
  starts no Cast work from the background either — it stops itself instead of throwing out of
  `CastContext.getSharedInstance`.
* **`POST_NOTIFICATIONS` denial is cosmetic, by construction.** It is requested once from
  `MainActivity`, with no result callback and no retry, and nothing anywhere checks whether it was
  granted. A denial hides the ongoing notification; Android still runs the foreground service, so
  the pushes keep working.
* **Every failure path degrades instead of crashing.** `startForeground` is wrapped and, if it is
  refused, the service stops itself immediately — which is also what keeps the
  "`startForegroundService` must be followed by `startForeground`" promise instead of taking a
  `RemoteServiceException` five seconds later.

## Build and run

```bash
cd android
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Use `./gradlew` (Windows: `gradlew.bat`), never a bare `gradle`: this build is pinned to
**Gradle 9.5.0**, and `android/protocol/` has its own wrapper pinned to **8.10.2** so the
pure-JVM protocol build still runs on a plain JDK with no Android SDK:

```bash
cd android/protocol && ./gradlew test    # 113 tests, no Android SDK required
```

`android/protocol/` is wired in as a composite build (`includeBuild("protocol")`), so it
compiles from source as part of the app build while remaining independently testable.

### The toolchain is pinned tightly, and why

Each of these is forced by something, not chosen for taste. Change one and read this list.

| Pin | Forced by |
|---|---|
| `compileSdk = 37`, platform `android-37.0` | `io.rebble.pebblekit2:common:1.3.0` declares a compileSdk 37 floor. Note the SDK package is `platforms;android-37.0` — Google ships dotted platform minors now, and `platforms;android-37` does not exist. |
| AGP **9.3.2** | API 37 support first appears in AGP 9.2 (sdklib 32.2.1 raises `HIGHEST_KNOWN_API` 36→37; AGP 8.13 / sdklib 31.13.2 still caps at 36). Independently, `androidx.core:core-ktx:1.17.0` — pulled in transitively — requires AGP 8.9.1+. No AGP 8.x can build this app. |
| Gradle **9.5.0** | AGP 9.3.2: "Minimum supported Gradle version is 9.5.0". (AGP 9.2.x would accept 9.4.1.) |
| AGP built-in Kotlin, no KGP | Applying `org.jetbrains.kotlin.android` on AGP 9 fails: "not compatible with AGP's 9.0 new DSL". AGP names `android.newDsl=false` as an escape hatch and calls it temporary. |
| `kotlin { compilerVersion.set("2.4.10") }` | **The single reason this compiles.** PebbleKit 1.3.0 is built with Kotlin 2.4 and publishes metadata binary version 2.4.0 (and drags in kotlin-stdlib 2.4.0). AGP 9.3.2's built-in Kotlin is 2.2.x and refuses to read it. Because the *stdlib* becomes unreadable too, the failure presents as ~200 bogus `unresolved reference: runCatching / lazy / coerceIn` errors rather than as one dependency problem — do not go rewriting sources when you see that. |
| `kotlin.compiler.runViaBuildToolsApi=true` | Required companion to the line above; otherwise classpath snapshotting fails with "Build Tools API Version Mismatch Detected". |
| `targetSdk = 35` (not 37) | Deliberate. Targeting 37 opts into Android 17's `ACCESS_LOCAL_NETWORK` model (README_ARCH.md §6.2), and whether Cast discovery through Play services needs it must be tested on hardware first. |
| `minSdk = 24` | Cast SDK minimum (README_ARCH.md §2). |

`compilerVersion` is an **experimental** Kotlin Gradle Plugin / Build Tools API — hence the
`@file:OptIn` at the top of `build.gradle.kts`. It may be renamed or removed. See open item 1.

### Prerequisites on the phone

1. Developer options + USB debugging.
2. The Pebble/Core app installed, the watch paired, its Bluetooth/notification permissions
   granted.
3. Phone and Chromecast on the **same non-guest** Wi-Fi (no AP isolation, no VPN).
4. Open this companion once and, if prompted, pick the trusted Pebble host app
   (README_ARCH.md §13 — do not enable automatic selection).

## Resolved: what the earlier `// VERIFY:` markers turned into

The first draft of this module carried 22 `// VERIFY:` markers, because README_ARCH.md §7–§9
warns that its PebbleKit and Cast snippets are illustrative. All but three are now settled by
`javap` on the resolved artifacts plus a successful `compileDebugKotlin`. Several guesses were
**wrong** and the code changed:

### PebbleKit Android 2 1.3.0 — was mostly wrong

| Guess | Reality |
|---|---|
| One package `io.rebble.pebblekit2.*` | **Split.** `io.rebble.pebblekit2.client.*` for `BasePebbleListenerService`, `DefaultPebbleSender`, `PebbleSender`; `io.rebble.pebblekit2.common.model.*` for `PebbleDictionaryItem`, `ReceiveResult`, `WatchIdentifier`, `TransmissionResult`. |
| `PebbleDictionary` as a class | It is a **typealias**: `typealias PebbleDictionary = Map<UInt, PebbleDictionaryItem>` (which is why `javap` shows no class file for it). The name and import are right; the keys are **UInt** while the protocol module keys by `Int`, so `PebbleListenerService.reduce` and `StatusPublisher.toDictionary` convert at the edge and nowhere else. |
| `onAppClosed` might not exist | **Exists**: `open fun onAppClosed(UUID, WatchIdentifier)`, not suspending. The position ticker's stop condition is real. |
| Base service may expose a scope | **It does**: `protected val coroutineScope`. The module's own `SupervisorJob` scope was deleted. |
| `DefaultPebbleSender()` no-arg | **Takes a `Context`.** |
| Sender may not be `Closeable` | `PebbleSender : AutoCloseable` — `use {}` is correct. |
| Watch targeting "if supported" | **Supported**: `sendDataToPebble(uuid, data, watches = …)`, returning `Map<WatchIdentifier, TransmissionResult>`. Replies now target the watch that sent the command, and per-watch failures are logged. |
| `PebbleDictionaryItem.UInt8/UInt32/Text` | Correct — and each of `UInt8`/`UInt32` has a convenience constructor taking `Int`/`Long`, exactly what `StatusCodec.encode` emits. |
| `ReceiveResult.Ack/Nack` | Correct; they are objects. (`Unknown` also exists.) |
| The manifest intent action | **Correct**, confirmed twice over. The official sample's `AndroidManifest.xml` declares the service with exactly this action and no `android:permission`, and the library defines `PebbleKitIntents.RECEIVE_DATA = "io.rebble.pebblekit2.RECEIVE_DATA_FROM_WATCH"`, mirroring the `SEND_DATA` action its own AAR manifest uses in `<queries>`. Do not confuse it with the Bundle extra keyed `"ACTION"` whose value is `"ACTION_RECEIVE_DATA_FROM_WATCH"` — that is intra-bundle routing inside `BasePebbleListenerService$Binder`, not an intent action. |

### Google Cast 21.2.0 — the guesses held

`CastSession.getVolume()/setVolume(double)/isMute()/setMute(boolean)` all exist, so the Kotlin
property syntax is right. Two details the compiler surfaced that the docs did not:

* `getVolume()` and `isMute()` are declared `throws IllegalStateException` — a session that
  exists but is not connected **throws** rather than returning a default. `snapshot()` now
  reads both defensively so one throw cannot collapse the whole snapshot into
  `CommandRouter`'s unreadable-state fallback.
* `CastContext.getSharedInstance(Context)` is **deprecated** in 21.2.0 in favour of the
  `(Context, Executor)` overload that returns a `Task`. Suppressed for now; see open item 3.

The listener service's override signatures were also matched against the official sample:
`onMessageReceived(UUID, PebbleDictionary, WatchIdentifier): ReceiveResult` suspending,
`onAppOpened`/`onAppClosed` not suspending, `ReceiveResult.Ack` referenced as an object.

`RemoteMediaClient.seek(MediaSeekOptions)` exists alongside the deprecated `seek(long)` (javap
shows all four overloads: `seek(long)`, `seek(MediaSeekOptions)`, `seek(long, int)`,
`seek(long, int, JSONObject)`), so `CastController.seek` uses the non-deprecated options form with
`RESUME_STATE_UNCHANGED`. `MediaSeekOptions.Builder` has `setPosition`/`setResumeState`/`build`.

`RemoteMediaClient.getPlayerState()` exists (the code no longer goes via `mediaStatus`),
`load(MediaLoadRequestData)` exists, `MediaMetadata.KEY_TITLE`/`getString` exist,
`SessionManagerListener` has exactly the nine implemented methods, and
`RemoteMediaClient.Callback` is an abstract class with the four overridden names.

## Still open

1. **`compilerVersion` is experimental.** If a future AGP breaks the `@file:OptIn` in
   `build.gradle.kts`, the alternatives are (a) an AGP whose built-in Kotlin is already ≥ the
   version PebbleKit is built with, or (b) `android.newDsl=false` plus the standalone
   `org.jetbrains.kotlin.android` plugin at 2.4.10.
2. **`BasePebbleListenerService` has no `onDestroy` override** (per `javap`), so it is not
   obvious that it ever cancels the `coroutineScope` it hands out. This module uses that scope
   as instructed and does not cancel a scope it does not own. If a leak shows up in testing,
   raise it upstream.
3. ~~`CastContext.getSharedInstance(Context)` is called unguarded~~ — **fixed.** `MainActivity`
   now checks `GoogleApiAvailability.isGooglePlayServicesAvailable` first, offers the
   resolution dialog when the error is user-resolvable, and gates every Cast entry point
   (`CastButtonFactory`, the observer, the load button) on a `castAvailable` flag. A phone
   without usable Play services gets an inert app and a message instead of a crash at launch.
   Untested on such a device.
4. **`sendDataToPebble` resolves as returning a nullable map** even though the Kotlin signature
   reads non-null; `logOutcomes` treats null as "no per-watch outcome reported".
5. ~~The default test clip URL still resolving~~ — **was in fact broken, now fixed.** The
   `commondatastorage.googleapis.com/gtv-videos-bucket` clip that the Cast docs long used
   returns **403**. Replaced with an archive.org copy of Big Buck Bunny, checked for HTTPS,
   `Content-Type: video/mp4`, and a `206` response to a range request so the receiver can
   seek. Re-check it before a first end-to-end run: this is exactly the failure that
   masquerades as broken Cast discovery.
6. **Starting a foreground service from the background.** `onAppOpened` can arrive while this
   process is fully backgrounded, and API 31+ refuses `startForegroundService` from the background
   without an exemption. Being bound by the Pebble/Core host app may or may not qualify — the
   companion-device exemption belongs to the *companion manager* app, which is Pebble/Core, not
   this one. Marked `// VERIFY:` in `StatusPushService`. Both the start and the `startForeground`
   are wrapped: a refusal is logged, the service stops itself, and opening the phone app (a
   visible app may always start one) repairs it. If devices refuse it routinely, the options are
   an explicit user-facing "keep the watch updated" toggle started from the UI, or asking upstream
   whether the host app can start us.
7. **The API 34+ prerequisite permission for `connectedDevice`.** Android additionally requires a
   `connectedDevice` foreground service to hold one of `CHANGE_NETWORK_STATE`, `CHANGE_WIFI_STATE`,
   `CHANGE_WIFI_MULTICAST_STATE`, `NFC`, `TRANSMIT_IR`, `UWB_RANGING`, a granted `BLUETOOTH_*`
   runtime permission, or an attached USB device. `ACCESS_WIFI_STATE`, which this app already had,
   is **not** on that list, so `CHANGE_NETWORK_STATE` is declared solely to satisfy it (install
   time, no prompt, nothing in this app calls it). Marked `// VERIFY:` in the manifest, because the
   exact list has moved between releases. Getting it wrong is a `SecurityException` from
   `startForeground()` on API 34+, which the service catches — so that exception in logcat means
   re-read this list rather than debugging Cast.
8. **`android.R.drawable.stat_notify_sync` as the notification icon.** Compile-checked, but it is a
   framework drawable standing in for an app icon this module does not have. Replace with a real
   monochrome icon before any release.
9. **The two seek rows protocol.md §10 hands to this module** — "seek clamps into `[0, duration]`,
   does not error" and "seek on live media fails cleanly" — are **enforced in code but verified by
   inspection only**, because this module has no test suite and the arithmetic sits between two
   Cast SDK calls (`approximateStreamPosition`, `mediaInfo.streamDuration`) that cannot be faked
   without one. The code does both: a non-positive `durationMs` fails with
   `"Live media cannot be seeked"` before any seek is attempted, and the target is
   `(position + delta*1000).coerceIn(0L, durationMs)`. Making it genuinely testable means either
   adding a JVM test framework here (which the module has deliberately avoided) or lifting the
   three-argument clamp into the protocol module as a pure function the router does not call.
   Prefer the second if it is ever worth doing. Until then, items 22-24 below are the real check.

## Must be verified on real hardware

Emulators do not reproduce Bluetooth, background execution, multicast discovery, or real
receiver behaviour (README_ARCH.md §12). In rough order:

**Transports, separately first** — do not debug Bluetooth and Cast at the same time.

1. The PebbleKit sample exchanges one message with the watch.
2. Google's Cast sample discovers and connects to the target receiver.

**This app**

3. It builds to an APK at all, on an x86-64 host (see the build-status section).
4. The service actually binds. The declaration matches the official sample, but nothing
   enforces it at build time and a wrong filter would fail silently — check for a bind log,
   do not infer it.
5. The watch UUID is the one in protocol.md §0 (`0ebdd2a5-36fa-46c8-9bb5-f398e486a1be`) on
   both sides; a mismatch looks identical to a broken link.
6. Cast button → pick receiver → load the test clip → it plays.
7. Opening the watch app produces a full snapshot: device name, title, state, volume.
8. Select toggles play/pause and the watch updates **from the confirmed status**, not
   optimistically.
9. Up/Down move volume by 5 points and stop at 0 % and 100 %.
10. Long-press Select toggles mute.
11. **Volume does not move twice** on a retried command (protocol.md §6.2 dedup) — hold a
    button so the burst overlaps.
12. Rate limiting holds: a burst of Cast events produces at most a few messages per second,
    and no AppMessage drops appear in `pebble logs`.
13. Position updates arrive every 5–10 s while playing and **stop** when the watch app closes.
14. Wi-Fi off/on: session and status recover, and the watch shows an explicit state throughout
    rather than stale metadata.
15. Session ended on the receiver → the watch shows "select a device", not the old title.
16. A callback from an old session never overwrites current status (switch receivers).
17. Reconnect in different orders: Pebble/Core, phone, Wi-Fi, Chromecast.
18. **Two paired watches** — replies are now targeted at the sending watch; confirm the other
    watch stays silent.
19. A session that exists but is not connected: confirm the defensive volume/mute reads keep
    device name and title in the snapshot instead of blanking it.
20. Merged manifest review before any release: `./gradlew :app:processReleaseMainManifest`, or
    Android Studio's Merged Manifest view. Confirm no permission and no exported component
    arrived unnoticed through manifest merging.
21. Nothing sensitive in logcat: no signed media URLs, no tokens, no media titles from a
    private library.

**Seek (protocol.md §3) — the two rows §10 assigns to this module**

22. Long Up/Down moves position by 30 s and the watch updates from the returned STATUS.
23. Holding the button near either end **saturates** at 0 and at the duration rather than showing
    an error.
24. Seeking a live stream (`duration == 0`) shows "Live media cannot be seeked" and does not move.

**Background pushes**

25. With the watch app open, background the phone app, then change playback from another remote or
    the receiver itself: the watch updates, and the ongoing notification is visible in the shade.
26. Close the watch app: the notification disappears within a second or two and no further
    AppMessages are sent. Confirm with `adb shell dumpsys activity services com.example.pebblecast`
    that no service is left running.
27. Deny `POST_NOTIFICATIONS` and repeat 25: pushes must still arrive, with no notification and no
    crash.
28. Check logcat for `Could not enter the foreground` (open item 7) and
    `Could not start the push service` (open item 6) — both are silent degradations by design and
    only logcat shows them.
