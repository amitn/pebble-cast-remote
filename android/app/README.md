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
| `DeviceLink.kt` | Connects to one Cast device and **joins the application already running on it** (§13), launching nothing. Owns the `GoogleApiClient` + `RemoteMediaPlayer`. One per process. |
| `CastApiBridge.java` | Nine static one-liners. `Cast.CastApi` is both a nested interface and a static field of the same name, and Kotlin resolves the *type*, so the field is unreachable from Kotlin. |
| `CastController.kt` | The **only** class that touches the Cast control surface. Implements `CastCommands` (protocol.md §11), adds `loadMedia` (§10), and derives `ART_TOKEN` from the artwork URL (§12.1). |
| `PebbleListenerService.kt` | The exported bound service. UUID check, dictionary → `Map<Int, Any?>`, `CommandRouter.handleMessage`, send the reply, then start any art transfer it asked for. Glue only. Also hosts `WatchLink`. |
| `StatusPublisher.kt` | `Map<Int, Any>` → PebbleKit dictionary items → the wire. Owns the key→wire-type table from protocol.md §1, and measures a message's encoded size so `ArtTransfer` can size a chunk. |
| `ArtTransfer.kt` | One `CMD_GET_ART`, start to finish: current-token check, fetch, `ArtCodec.encode`, `ArtCodec.chunk`, send one chunk at a time (§12). Ordering only — no protocol decisions. |
| `ArtFetcher.kt` | HTTPS-only, time-bounded, size-bounded download and decode of one artwork URL, cached by token. Pure I/O; knows nothing about the wire format. |
| `BitmapArtSource.kt` | Three lines of adapter from an Android `Bitmap` to the protocol module's `ArtSource`. |
| `CastSessionObserver.kt` | `SessionManagerListener` + `RemoteMediaClient.Callback`, with the coalescing/rate-limit policy from §9. Owned by `StatusPushService` and by nothing else. |
| `StatusPushService.kt` | Foreground service that owns the observer, so status pushes survive the phone UI being closed. Runs only while the watch app is open. |
| `CastAvailability.kt` | The one Play-services probe. Both the UI and the service gate every Cast entry point on it. |
| `MainActivity.kt` | Cast button, `CastContext` init, test-media field, one-shot `POST_NOTIFICATIONS` request. |

**All decision logic lives in `android/protocol/`,** not here: version checks, dedup,
dispatch, error mapping and the "always a complete STATUS" rule are `CommandRouter`'s, and
they are unit-tested there against a fake `CastCommands` on a plain JDK (113 tests, green).
That is why this module has no tests worth writing — if you are about to add an `if` about a
command code to `PebbleListenerService`, it belongs in the router instead.

## Album art (protocol.md §12)

Artwork is **pulled by the watch**, so nothing here runs unless a `CMD_GET_ART` arrives.
`CommandRouter.handleMessage` answers that with an ordinary STATUS and hands back an
`ArtRequest` — edge already clamped to `ART_MAX_EDGE`, format already validated — and
`ArtTransfer` does the rest on the listener service's own coroutine scope, never on the thread
that delivered the message — and never on the main thread either, because that scope turns out
to be a `MainScope()` (see the javap section).

The split is the same one the rest of the module uses. `ArtCodec`, in `android/protocol/`,
owns every decision: the rendered size, the box-average downscale, the `GColor8` quantisation,
the 1-bit packing, the refusal of an oversized payload, and where the chunk boundaries fall.
This module contributes the two things a pure-JVM module cannot have — an HTTP client and a
`Bitmap` — plus the ordering.

### The token

`CastSnapshot.artToken` is a 32-bit FNV-1a hash of the artwork URL, never zero, `0` when there
is no artwork. It is a hash and not a counter because §12.1 makes it the watch's entire "do I
already have this?" test: **the same image must produce the same number every time**, including
across the several snapshots a single track produces and across a process restart. It reads
nothing but the URL, so a pause, a volume nudge, a seek and a position tick all leave it alone
— a token that moved with playback would put a fresh multi-message transfer on the link every
few seconds. `String.hashCode` was rejected for it: a weak 31× polynomial collides readily on
strings sharing a long prefix, which is what two cover-art URLs from one CDN are.

A non-HTTPS artwork URL is reported as **no artwork** (token `0`) rather than as artwork this
app will refuse to fetch. Otherwise the watch would spend `CMD_GET_ART` and its two retries
(§12.3) on an image that can never arrive.

### Treating the URL as hostile

An artwork URL is attacker-influenced in the general case — it comes from whatever loaded the
media, not from this app. `ArtFetcher` therefore fails closed on every axis:

| Bound | Value | Why that one |
|---|---|---|
| Scheme | HTTPS only | Checked on the parsed `URL` before a socket exists. `HttpURLConnection` never follows a cross-protocol redirect, so an `https` → `http` downgrade fails instead of going in the clear. |
| Connect / read timeout | 5 s each | Per socket operation. Nobody is waiting on a decorative image. |
| Whole-fetch timeout | 12 s | Covers what the per-socket timeouts do not: a server that holds the connection open and trickles bytes. |
| Download size | 2 MiB | Checked against `Content-Length` when present *and* enforced in the read loop, because a declared length is a claim. Over the cap the body is discarded, never truncated. |
| Decoded size | 16 Mpx | A separate cap. A highly compressible PNG is small on the wire and enormous in memory, so the header is decoded first (`inJustDecodeBounds`) and the dimensions are checked before any pixels are allocated. |
| Subsampling | ~256 px longest edge | `inSampleSize`, so a 3000×3000 cover never becomes a 36 MB bitmap. Well above the 64-pixel `ART_MAX_EDGE` so `ArtCodec`'s box average still has pixels to average. |

Nothing logs the URL, the host, or an exception *message* that might quote either — only
exception type names and short reasons (README_ARCH.md §13). Every failure is silent to the
user: artwork is decorative (§12.3), so a failed transfer sends no chunks and no `ERROR`, and
the watch renders a blank image. There is deliberately no path here that produces a
user-visible error for a picture.

The last decoded bitmap is cached by token, so the two retries §12.3 allows are answered from
memory. Exactly one entry: the current artwork is the only thing anyone can ask for.

### Sizing a chunk

`ART_CHUNK` carries nine keys besides the data, and what those cost on the wire is PebbleKit's
business, not this module's. So the overhead is **measured, not estimated**: `ArtTransfer`
builds a real chunk of the real payload with a one-byte `ART_DATA`, asks
`StatusPublisher.encodedSize` how large it encodes, and subtracts that byte. That leaves one
unknown — how much room the watch has — and it genuinely is unknown from here; see open item
10.

The arithmetic, for reference (the per-item sizes are `javap -c` on the api jar:
`UInt8.getSize()` returns 1, `UInt32.getSize()` returns 4, `Bytes.getSize()` returns the array
length): five `uint8` keys and four `uint32` keys are 21 bytes of values, ten tuple headers are
70, the dictionary's own count byte is 1 — so an `ART_CHUNK` envelope is **92 bytes**, leaving
356 for data out of 512 less the framing headroom. A full 64×64 8-bit image is then twelve
messages. If that arithmetic ever stops matching what the code computes, it is the code that is
right: it measures, this paragraph does not.

### Aborting

A transfer stops the moment its token is no longer current. The token is re-read before **every
chunk**, not once at the top, and a new `CMD_GET_ART` cancels whatever is in flight;
`onAppClosed` and `onDestroy` cancel it too. §12.3 already makes a stale chunk harmless — the
watch drops anything whose `ART_TOKEN` is not what it is assembling — but harmless is not free:
finishing a run of chunks for a track that has already changed spends the radio on bytes that
will be discarded and delays the image the watch actually wants.

Chunks go out in ascending offset order with **one in flight at a time**: `StatusPublisher.send`
suspends until PebbleKit reports a per-watch `TransmissionResult`, so awaiting each send *is*
the flow control.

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

### Album art — the §12 API, checked the same way

Both halves of the artwork path were verified with `javap` against the resolved artifacts
before a line of it was written.

**Cast (`play-services-cast:21.2.0`, pulled in by the framework AAR)** — the artwork accessors
are exactly as assumed:

```
public class com.google.android.gms.cast.MediaMetadata ...
  public java.util.List<com.google.android.gms.common.images.WebImage> getImages();

public final class com.google.android.gms.common.images.WebImage ...   // from play-services-base 18.0.1
  public android.net.Uri getUrl();
  public int getWidth();
  public int getHeight();
```

Two details worth knowing. There is **no `hasImages()`** — an empty list is the "no artwork"
signal, so `firstOrNull()` is the check. And `getImages()` is a Java method, so Kotlin sees a
platform type: the list itself is treated as nullable at the call site rather than trusted.
`MediaInfo` has no images of its own; artwork hangs off `MediaMetadata` only.

**PebbleKit (`io.rebble.pebblekit2:common:1.3.0`)** — two finds that changed the design:

* `PebbleDictionaryItem.Bytes(byte[])` exists with `getValue(): byte[]`, which is what
  `ART_DATA` needs. It is the only binary key in the protocol.
* `io.rebble.pebblekit2.common.util.DictionarySizeKt` declares
  `PEBBLE_DICTIONARY_TUPLE_HEADER_SIZE = 7` and an extension
  `Map<UInt, PebbleDictionaryItem>.sizeInBytes()`, whose bytecode reads
  `1 + Σ(7 + item.size)` — the one-byte tuple count plus each entry's 4-byte key, 1-byte type
  and 2-byte length. `StatusPublisher.encodedSize` calls it rather than re-deriving a number
  the library already owns.

A third find, from `javap -c` on `BasePebbleListenerService`: its `coroutineScope` is a
**`MainScope()`**, assigned in the constructor. Everything launched on it therefore starts on
`Dispatchers.Main`, which is fine for a snapshot read (the Cast SDK wants that thread anyway)
and is not fine for copying a bitmap's pixels and box-averaging them down to 64×64.
`ArtTransfer` moves the encode to `Dispatchers.Default` explicitly. This was not obvious from
the type — a scope says nothing about its dispatcher — and it is the kind of thing that shows
up as jank rather than as a failure.

What is **not** there is a size *budget*. `PebbleSender` exposes only `sendDataToPebble`,
`startAppOnTheWatch`, `stopAppOnTheWatch`, `insertTimelinePin` and `deleteTimelinePin`, and
`PebbleInfoRetriever` reports only a watch's id, name, platform, revision and firmware version.
Nothing negotiates or reports an inbox size, and protocol.md defines no key for the watch to
report one. That is open item 10.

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

10. **The AppMessage inbox budget is not negotiable from this side.** protocol.md §12.3 says the
    phone "must not assume a fixed inbox", but there is nothing here to assume *from*: PebbleKit
    1.3.0 exposes no size on `PebbleSender` or `PebbleInfoRetriever` (see the javap section
    above), and the protocol defines no key for the watch to report what it opened. So
    `ArtTransfer.INBOX_BYTES` is marked `// VERIFY:` and set to **512**, the floor the phone can
    rely on: it is what `watch/src/c/main.c` passes to `app_message_open` today, and §12.3 has
    the watch moving to `app_message_inbox_size_maximum()`, which is never smaller. The cost of
    being conservative is more chunks (a full 64×64 8-bit image is 4096 bytes, so roughly ten
    messages rather than one), which is the right direction to be wrong in. If a later PebbleKit
    exposes the real budget, or the protocol gains a key for it, that one constant is the only
    thing to change — the envelope around it is already measured exactly.
11. **`ArtTransfer.FRAMING_HEADROOM_BYTES` — 64 bytes of the inbox left unused,** also
    `// VERIFY:`. `sizeInBytes()` measures the *dictionary*; `app_message_open`'s argument sizes
    the whole receive buffer, which is the dictionary plus framing the SDK documents no formula
    for. Overshooting is not a graceful degradation — the watch's inbox-dropped handler fires
    and every chunk of every image is lost, which looks like a broken transfer rather than like
    a size problem. Deriving the exact overhead needs the firmware source, not `javap`.
12. **Which artwork `MediaMetadata.getImages()` offers, and in what order,** is up to whatever
    loaded the media. `CastController.artworkUrl` takes the **first** entry, deterministically:
    Cast convention is smallest-first, the watch renders at most 64 pixels, and "always the
    first" is what keeps `ART_TOKEN` stable for a track. A receiver that orders them differently
    would give a larger download than necessary, and one that reorders them *between* metadata
    updates for the same track would churn the token. Neither has been observed; both need a
    real receiver. If it turns out to matter, pick by `WebImage.getWidth()`/`getHeight()`
    instead — they exist (javap) but are frequently 0.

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

**Device enumeration (protocol.md §13)**

27. `devices()` returns the same set the Cast button's dialog shows, and nothing else — in
    particular no default/Bluetooth route leaking through the filter.
28. The order is stable across calls while the set is unchanged. The watch selects by index
    across several messages, so a reordering between two calls picks the wrong device.
29. `selectDevice` starts a session on the chosen receiver, and `CastSessionObserver` publishes
    a STATUS naming it.
30. Discovery actually stops: after the watch's picker closes, confirm no active scan remains
    (§13.3 rule 5). `MediaRouter` scanning is the battery cost this whole design is arranged
    around, and `DISCOVERY_IDLE_MS` is the only thing switching it off.
31. Selecting a device while a session is already running ends the old one cleanly, and a
    callback from that old session does not overwrite the new status (this is item 16 again,
    now reachable from the watch rather than only from the phone).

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

**Album art (protocol.md §12)**

29. Load media whose metadata carries artwork; the watch shows the image within a few seconds of
    the app opening, and every §5.3 state still renders correctly when it does not.
30. **The token does not churn.** Pause, change volume, seek, and let the position ticker run for
    a minute on one track: exactly one transfer happens, at the start. A second run of
    `ART_CHUNK`s during any of that means `artToken` is reading something it should not.
31. Change track mid-transfer: the chunks for the old image stop, and the new image arrives. Look
    for `Artwork changed mid-transfer` in logcat and confirm the old run did not finish.
32. Artwork that 404s, or media with no images at all: no error appears on the watch, playback
    control keeps working, and the artwork area is simply blank.
33. Nothing sensitive in logcat: **no artwork URL, no host, no query string**, on any failure
    path (this is item 21 again, for a new source of URLs).
34. `pebble logs` shows no dropped inbox messages during a transfer. If it does, open items 10
    and 11 — the inbox size and the framing headroom — are the first things to re-check, not the
    Bluetooth link.
35. A retry does not re-download: trigger a failed transfer, let the watch retry, and confirm no
    second network request (the cache is keyed by token).
