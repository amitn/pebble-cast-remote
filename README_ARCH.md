# Pebble Time 2 Chromecast Remote — Architecture and Build Guide

This project turns a Pebble Time 2 into a small physical remote for a Google Cast session. A C watch app sends compact `AppMessage` commands over Bluetooth to a native Android companion. The companion uses PebbleKit Android and the Google Cast Android Sender SDK to discover a Cast device, own or rejoin a Cast session, control playback and volume, and send status back to the watch.

> [!IMPORTANT]
> The Google Cast SDK is not a universal remote API for arbitrary sessions started by Netflix, YouTube, or another unrelated sender app. A sender can reliably control a session for the receiver application it launched or joined. This guide therefore builds a remote for a session owned by this Android companion, using the Default Media Receiver for the MVP. It must not silently replace an unrelated active session. Test session ownership before sending commands.

## 1. Architecture

```text
┌───────────────────────────┐
│ Pebble Time 2 watch app   │
│ C + Pebble SDK            │
│                           │
│ UP      volume +          │
│ SELECT  play/pause        │
│ DOWN    volume -          │
│ long SELECT  mute         │
└─────────────┬─────────────┘
              │ Bluetooth / AppMessage
              ▼
┌───────────────────────────┐
│ Native Android companion  │
│ Kotlin                    │
│                           │
│ PebbleKit Android 2       │
│ Cast SessionManager       │
│ RemoteMediaClient         │
└─────────────┬─────────────┘
              │ Wi-Fi / Google Cast protocol
              ▼
┌───────────────────────────┐
│ Chromecast / Google TV    │
│ Default Media Receiver    │
└───────────────────────────┘
```

The phone is the source of truth. The watch never talks directly to the Chromecast and never assumes a button command succeeded. It displays the latest state confirmed by Android.

### Runtime flow

1. The user opens the Android app and taps the standard Cast button.
2. The Cast SDK discovers receivers and the user selects one.
3. Android establishes or rejoins a Cast session.
4. The user loads media from the Android app, or the app rejoins its own compatible session.
5. Opening the watch app sends `CMD_GET_STATUS`.
6. Android replies with connection, playback, volume, mute, title, position, and duration.
7. A watch button sends a command with a monotonically increasing request ID.
8. Android validates the session, performs the command, then publishes confirmed status.

Do device selection on the phone. A watch-side device picker is possible later, but the system Cast chooser is safer, clearer, and handles discovery and reconnection correctly.

## 2. Scope and prerequisites

### Hardware and accounts

- Pebble Time 2 (or a compatible Pebble emulator/watch).
- Android phone supported by the Pebble/Core app and Google Play services.
- Chromecast, Google TV, or Cast-enabled speaker/display on the same LAN as the phone.
- A development machine with USB access to the phone.
- A Google account is sufficient for the Default Media Receiver. A custom receiver and Cast Developer Console registration are only needed for custom receiver behavior.

### Software

- Pebble/Rebble SDK and CLI capable of building C watch apps for the target platform.
- Android Studio with a current Android SDK, JDK, and Gradle toolchain.
- Pebble/Core Android app with PebbleKit Android 2 support. PebbleKit Android 2 currently documents support for Pebble/Core from `1.0.7.7` and microPebble from `1.0.0-alpha35`; verify current releases before shipping.
- PebbleKit Android 2 (`io.rebble.pebblekit2:client`).
- Google Cast framework (`com.google.android.gms:play-services-cast-framework`).

Google's current integration guide lists API 24 as the Cast SDK minimum. Set `minSdk` to at least 24 and use the target SDK required by the current Play/Android toolchain.

### Compatibility checkpoint

Before writing application logic, prove these independently:

1. A minimal Pebble C app builds and sideloads.
2. The Android Pebble/Core app sees the watch.
3. The PebbleKit Android 2 sample exchanges one message with the watch.
4. Google's Cast sender sample discovers and connects to the target receiver.

Do not debug Bluetooth and Cast at the same time until both paths work independently.

## 3. Suggested project structure

```text
pebble-cast-remote/
├── README_ARCH.md
├── protocol/
│   └── protocol.md                 # canonical key/value definitions
├── watch/
│   ├── package.json
│   ├── appinfo.json                # older Pebble toolchains may use this
│   └── src/c/
│       └── main.c
└── android/
    ├── settings.gradle.kts
    ├── build.gradle.kts
    └── app/
        ├── build.gradle.kts
        └── src/main/
            ├── AndroidManifest.xml
            ├── java/com/example/pebblecast/
            │   ├── MainActivity.kt
            │   ├── CastOptionsProvider.kt
            │   ├── PebbleListenerService.kt
            │   ├── CastController.kt
            │   ├── StatusPublisher.kt
            │   └── Protocol.kt
            └── res/
                ├── menu/main.xml
                ├── layout/activity_main.xml
                └── values/strings.xml
```

Use one UUID everywhere. Generate it once and place the identical value in the watch manifest and Android `Protocol.APP_UUID`.

## 4. Message protocol

Pebble `AppMessage` is a small integer-keyed dictionary. Keep messages compact, versioned, idempotent where possible, and backwards compatible.

### Keys

| Key | Name | Direction | Type | Meaning |
|---:|---|---|---|---|
| 0 | `KEY_PROTOCOL_VERSION` | both | `uint8` | Protocol version, initially `1` |
| 1 | `KEY_MESSAGE_TYPE` | both | `uint8` | `COMMAND`, `STATUS`, `ACK`, or `ERROR` |
| 2 | `KEY_REQUEST_ID` | both | `uint32` | Correlates command and result |
| 3 | `KEY_COMMAND` | watch → phone | `uint8` | Command code |
| 4 | `KEY_ARGUMENT` | watch → phone | `int32` | Optional command argument |
| 10 | `KEY_CAST_CONNECTED` | phone → watch | `uint8` | Boolean |
| 11 | `KEY_PLAYBACK_STATE` | phone → watch | `uint8` | Idle, playing, paused, buffering |
| 12 | `KEY_VOLUME_PERCENT` | phone → watch | `uint8` | `0..100` |
| 13 | `KEY_MUTED` | phone → watch | `uint8` | Boolean |
| 14 | `KEY_TITLE` | phone → watch | string | Truncated UTF-8 title |
| 15 | `KEY_POSITION_SECONDS` | phone → watch | `uint32` | Approximate position |
| 16 | `KEY_DURATION_SECONDS` | phone → watch | `uint32` | Zero if unknown/live |
| 17 | `KEY_DEVICE_NAME` | phone → watch | string | Truncated receiver name |
| 20 | `KEY_ERROR_CODE` | phone → watch | `uint8` | Stable application error code |
| 21 | `KEY_ERROR_TEXT` | phone → watch | string | Short user-facing error |

### Command codes

| Code | Command | Argument |
|---:|---|---|
| 1 | `CMD_GET_STATUS` | none |
| 2 | `CMD_TOGGLE_PLAY_PAUSE` | none |
| 3 | `CMD_VOLUME_DELTA` | signed percentage points, e.g. `+5` or `-5` |
| 4 | `CMD_TOGGLE_MUTE` | none |
| 5 | `CMD_SEEK_DELTA` | signed seconds; phase 2 |

### Protocol rules

- Increment `request_id` for every command. Android may ignore a recently repeated ID to prevent a retry from applying volume twice.
- Treat watch commands as requests, not state changes. Update the watch only after a Cast callback or a fresh state read.
- Send a complete status snapshot after app open, session changes, media-status changes, successful commands, and recoverable errors.
- Coalesce rapid status events and publish at most a few updates per second. Position can be extrapolated on the watch between periodic snapshots.
- Truncate strings to fit the negotiated inbox/outbox budget. Prefer title over subtitle/artwork.
- Unknown keys and commands must be ignored or answered with `ERROR_UNSUPPORTED`; never crash.
- Reserve new key ranges and bump the protocol version only for incompatible semantics.

## 5. Create the Pebble C watch app

### 5.1 Configure the watch manifest

Use a fresh UUID and declare integer message keys. With a modern Pebble package manifest, also identify the Android companion package:

```json
{
  "name": "Cast Remote",
  "versionLabel": "0.1.0",
  "uuid": "8f2e6f60-5d77-4b34-94a8-4f0fc5c28d35",
  "appKeys": {
    "PROTOCOL_VERSION": 0,
    "MESSAGE_TYPE": 1,
    "REQUEST_ID": 2,
    "COMMAND": 3,
    "ARGUMENT": 4,
    "CAST_CONNECTED": 10,
    "PLAYBACK_STATE": 11,
    "VOLUME_PERCENT": 12,
    "MUTED": 13,
    "TITLE": 14,
    "POSITION_SECONDS": 15,
    "DURATION_SECONDS": 16,
    "DEVICE_NAME": 17,
    "ERROR_CODE": 20,
    "ERROR_TEXT": 21
  },
  "companionApp": {
    "android": {
      "url": "https://example.invalid/releases",
      "apps": [{ "package": "com.example.pebblecast" }]
    }
  }
}
```

Adapt the surrounding JSON to the manifest schema generated by the installed SDK. Replace the placeholder UUID, package name, and release URL.

### 5.2 Implement buttons and AppMessage

The following is a skeleton, not a complete generated Pebble project:

```c
#include <pebble.h>

enum MessageType { MSG_COMMAND = 1, MSG_STATUS = 2, MSG_ACK = 3, MSG_ERROR = 4 };
enum Command { CMD_GET_STATUS = 1, CMD_TOGGLE_PLAY_PAUSE = 2,
               CMD_VOLUME_DELTA = 3, CMD_TOGGLE_MUTE = 4 };

static Window *s_window;
static TextLayer *s_device_layer, *s_title_layer, *s_state_layer, *s_volume_layer;
static uint32_t s_request_id;

static void send_command(uint8_t command, int32_t argument) {
  DictionaryIterator *out;
  AppMessageResult result = app_message_outbox_begin(&out);
  if (result != APP_MSG_OK) {
    APP_LOG(APP_LOG_LEVEL_ERROR, "outbox_begin: %d", result);
    return;
  }

  dict_write_uint8(out, MESSAGE_TYPE, MSG_COMMAND);
  dict_write_uint8(out, PROTOCOL_VERSION, 1);
  dict_write_uint32(out, REQUEST_ID, ++s_request_id);
  dict_write_uint8(out, COMMAND, command);
  if (command == CMD_VOLUME_DELTA) {
    dict_write_int32(out, ARGUMENT, argument);
  }

  result = app_message_outbox_send();
  if (result != APP_MSG_OK) {
    APP_LOG(APP_LOG_LEVEL_ERROR, "outbox_send: %d", result);
  }
}

static void up_click(ClickRecognizerRef r, void *ctx) {
  send_command(CMD_VOLUME_DELTA, +5);
}

static void select_click(ClickRecognizerRef r, void *ctx) {
  send_command(CMD_TOGGLE_PLAY_PAUSE, 0);
}

static void select_long_click(ClickRecognizerRef r, void *ctx) {
  send_command(CMD_TOGGLE_MUTE, 0);
}

static void down_click(ClickRecognizerRef r, void *ctx) {
  send_command(CMD_VOLUME_DELTA, -5);
}

static void click_config_provider(void *ctx) {
  window_single_click_subscribe(BUTTON_ID_UP, up_click);
  window_single_click_subscribe(BUTTON_ID_SELECT, select_click);
  window_long_click_subscribe(BUTTON_ID_SELECT, 700, select_long_click, NULL);
  window_single_click_subscribe(BUTTON_ID_DOWN, down_click);
}

static void inbox_received(DictionaryIterator *iter, void *ctx) {
  Tuple *connected = dict_find(iter, CAST_CONNECTED);
  Tuple *state = dict_find(iter, PLAYBACK_STATE);
  Tuple *volume = dict_find(iter, VOLUME_PERCENT);
  Tuple *title = dict_find(iter, TITLE);
  Tuple *device = dict_find(iter, DEVICE_NAME);
  Tuple *error = dict_find(iter, ERROR_TEXT);

  if (device) text_layer_set_text(s_device_layer, device->value->cstring);
  if (title) text_layer_set_text(s_title_layer, title->value->cstring);
  if (connected && connected->value->uint8 == 0) {
    text_layer_set_text(s_state_layer, "Connect on phone");
  } else if (state) {
    text_layer_set_text(s_state_layer,
      state->value->uint8 == 1 ? "Playing" :
      state->value->uint8 == 2 ? "Paused" :
      state->value->uint8 == 3 ? "Buffering" : "Idle");
  }
  if (volume) {
    static char volume_text[16];
    snprintf(volume_text, sizeof(volume_text), "Volume %u%%", volume->value->uint8);
    text_layer_set_text(s_volume_layer, volume_text);
  }
  if (error) text_layer_set_text(s_state_layer, error->value->cstring);
}

static void inbox_dropped(AppMessageResult reason, void *ctx) {
  APP_LOG(APP_LOG_LEVEL_ERROR, "inbox dropped: %d", reason);
}

static void outbox_failed(DictionaryIterator *iter, AppMessageResult reason, void *ctx) {
  APP_LOG(APP_LOG_LEVEL_ERROR, "outbox failed: %d", reason);
  text_layer_set_text(s_state_layer, "Phone unavailable");
}

static void init(void) {
  // Create the window and text layers here; assign all four s_*_layer pointers.
  // Use fonts/layout appropriate for the PT2 display and enable text overflow safely.
  s_window = window_create();
  window_set_click_config_provider(s_window, click_config_provider);
  // setup_layers(s_window);  // implement this before running

  app_message_register_inbox_received(inbox_received);
  app_message_register_inbox_dropped(inbox_dropped);
  app_message_register_outbox_failed(outbox_failed);
  app_message_open(512, 128);
  window_stack_push(s_window, true);
  send_command(CMD_GET_STATUS, 0);
}

static void deinit(void) {
  // Destroy every created TextLayer before the window.
  window_destroy(s_window);
}

int main(void) {
  init();
  app_event_loop();
  deinit();
}
```

Complete `setup_layers()` before running. Static buffers used by `TextLayer` must outlive the call; do not pass stack-local character arrays to `text_layer_set_text()`.

### 5.3 Watch UX states

Render explicit states rather than leaving stale metadata visible:

- `Phone unavailable` — AppMessage delivery failed.
- `Open Android app` — Pebble link exists but companion has not initialized.
- `Select a Cast device on phone` — no Cast session.
- `Connected · no media` — session exists, `RemoteMediaClient` is idle or absent.
- `Playing`, `Paused`, or `Buffering` — confirmed media state.
- Short error text — command rejected, followed by a fresh status snapshot.

## 6. Create the Android companion

### 6.1 Create the project and dependencies

Create an Android Studio Kotlin application with `minSdk = 24`. Pin versions after checking the current PebbleKit Android 2 release and Google Cast release notes; the values below are illustrative current pins, not a promise of future compatibility.

```kotlin
// android/app/build.gradle.kts
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.pebblecast"
    compileSdk = 35 // or the SDK required by the current toolchain

    defaultConfig {
        applicationId = "com.example.pebblecast"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }
}

dependencies {
    implementation("io.rebble.pebblekit2:client:1.3.0")
    implementation("com.google.android.gms:play-services-cast-framework:21.2.0")
    implementation("androidx.appcompat:appcompat:<current-version>")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:<current-version>")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:<current-version>")
}
```

Resolve `<current-version>` placeholders before building. Prefer a Gradle version catalog and commit the resolved lock/version state.

### 6.2 Manifest, permissions, and services

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
    <uses-permission android:name="android.permission.ACCESS_WIFI_STATE" />

    <application
        android:allowBackup="true"
        android:label="Pebble Cast Remote"
        android:theme="@style/Theme.AppCompat.DayNight">

        <meta-data
            android:name="com.google.android.gms.cast.framework.OPTIONS_PROVIDER_CLASS_NAME"
            android:value="com.example.pebblecast.CastOptionsProvider" />

        <service
            android:name=".PebbleListenerService"
            android:exported="true"
            tools:ignore="ExportedService">
            <intent-filter>
                <action android:name="io.rebble.pebblekit2.RECEIVE_DATA_FROM_WATCH" />
            </intent-filter>
        </service>

        <activity
            android:name=".MainActivity"
            android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>
</manifest>
```

Mirror the exact service declaration from the PebbleKit Android 2 sample for the version you pin. If that release adds a library-defined service permission through manifest merging, retain it; do not invent a permission name or remove one merely to make binding work.

The Cast framework normally handles discovery through Google Play services/MediaRouter; do not add broad Wi-Fi scanning or location permissions pre-emptively. If a future target SDK or a direct Wi-Fi/NSD feature requires `NEARBY_WIFI_DEVICES`, request it only when that feature is used and explain why. Android 17/API 37 introduces an `ACCESS_LOCAL_NETWORK` permission for apps targeting 37+, so re-check Android's local-network guidance when upgrading the target SDK.

### 6.3 Configure Cast

```kotlin
// CastOptionsProvider.kt
package com.example.pebblecast

import android.content.Context
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider

class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions =
        CastOptions.Builder()
            .setReceiverApplicationId(
                CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID
            )
            .setEnableReconnectionService(true)
            .build()

    override fun getAdditionalSessionProviders(
        context: Context
    ): List<SessionProvider>? = null
}
```

The Default Media Receiver is enough to load standard media URLs and use the media namespace. If you later need authentication, custom UI, DRM integration, or application-specific messages, register and build a custom Web Receiver and replace the application ID.

### 6.4 Add the standard Cast chooser

```xml
<!-- res/menu/main.xml -->
<menu xmlns:android="http://schemas.android.com/apk/res/android"
      xmlns:app="http://schemas.android.com/apk/res-auto">
    <item
        android:id="@+id/media_route_menu_item"
        android:title="Cast"
        app:actionProviderClass="androidx.mediarouter.app.MediaRouteActionProvider"
        app:showAsAction="always" />
</menu>
```

```kotlin
// MainActivity.kt (relevant parts)
class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        CastContext.getSharedInstance(this) // initialize early
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main, menu)
        CastButtonFactory.setUpMediaRouteButton(
            applicationContext, menu, R.id.media_route_menu_item
        )
        return true
    }
}
```

Keep this UI even if the watch later shows remembered devices. Google's Cast button/dialog communicates availability, connection, and session ownership to the user.

## 7. Device discovery and session handling

Let `CastContext` and `SessionManager` own discovery and reconnection. Register a `SessionManagerListener<CastSession>` while the Android UI is active, and keep command execution in a process-wide controller that always reads the current session.

```kotlin
// CastController.kt
package com.example.pebblecast

class CastController(private val context: Context) {
    private val castContext by lazy { CastContext.getSharedInstance(context) }

    private val session: CastSession?
        get() = castContext.sessionManager.currentCastSession

    private val client: RemoteMediaClient?
        get() = session?.remoteMediaClient

    fun togglePlayPause(): Result<Unit> = runCatching {
        val media = client ?: error("No controllable Cast media session")
        when (media.playerState) {
            MediaStatus.PLAYER_STATE_PLAYING,
            MediaStatus.PLAYER_STATE_BUFFERING -> media.pause()
            MediaStatus.PLAYER_STATE_PAUSED -> media.play()
            else -> error("No playable media")
        }
        Unit
    }

    fun changeVolume(deltaPercent: Int): Result<Unit> = runCatching {
        val active = session ?: error("No Cast session")
        val current = active.volume.coerceIn(0.0, 1.0)
        active.volume = (current + deltaPercent / 100.0).coerceIn(0.0, 1.0)
    }

    fun toggleMute(): Result<Unit> = runCatching {
        val active = session ?: error("No Cast session")
        active.isMute = !active.isMute
    }

    fun snapshot(): CastSnapshot {
        val active = session
        val media = active?.remoteMediaClient
        val info = media?.mediaInfo
        return CastSnapshot(
            connected = active?.isConnected == true,
            deviceName = active?.castDevice?.friendlyName.orEmpty(),
            playerState = media?.playerState ?: MediaStatus.PLAYER_STATE_IDLE,
            volumePercent = ((active?.volume ?: 0.0) * 100).roundToInt()
                .coerceIn(0, 100),
            muted = active?.isMute ?: false,
            title = info?.metadata?.getString(MediaMetadata.KEY_TITLE).orEmpty(),
            positionSeconds = ((media?.approximateStreamPosition ?: 0L) / 1000L)
                .coerceAtLeast(0),
            durationSeconds = ((info?.streamDuration ?: 0L) / 1000L)
                .coerceAtLeast(0)
        )
    }
}

data class CastSnapshot(
    val connected: Boolean,
    val deviceName: String,
    val playerState: Int,
    val volumePercent: Int,
    val muted: Boolean,
    val title: String,
    val positionSeconds: Long,
    val durationSeconds: Long
)
```

Depending on the exact Cast SDK version, volume/mute setters may be methods or Kotlin properties. Follow the current API signatures and handle the returned asynchronous result where available. A request being queued is not confirmation that the receiver applied it.

### Session listener skeleton

```kotlin
private val sessionListener = object : SessionManagerListener<CastSession> {
    override fun onSessionStarted(s: CastSession, id: String) = publishStatus()
    override fun onSessionResumed(s: CastSession, wasSuspended: Boolean) = publishStatus()
    override fun onSessionEnded(s: CastSession, error: Int) = publishStatus()
    override fun onSessionStartFailed(s: CastSession, error: Int) = publishError(error)
    override fun onSessionResumeFailed(s: CastSession, error: Int) = publishError(error)
    override fun onSessionSuspended(s: CastSession, reason: Int) = publishStatus()
    override fun onSessionStarting(s: CastSession) = Unit
    override fun onSessionEnding(s: CastSession) = Unit
    override fun onSessionResuming(s: CastSession, id: String) = Unit
}

override fun onStart() {
    super.onStart()
    CastContext.getSharedInstance(this).sessionManager
        .addSessionManagerListener(sessionListener, CastSession::class.java)
}

override fun onStop() {
    CastContext.getSharedInstance(this).sessionManager
        .removeSessionManagerListener(sessionListener, CastSession::class.java)
    super.onStop()
}
```

Register a `RemoteMediaClient.Callback` whenever a session becomes active, unregister it when the session ends or changes, and publish a snapshot from `onStatusUpdated()`, `onMetadataUpdated()`, `onQueueStatusUpdated()`, and `onPreloadStatusUpdated()` as needed. Avoid retaining a client from an old session.

## 8. Receive watch commands with PebbleKit Android 2

Centralize protocol constants:

```kotlin
object Protocol {
    val APP_UUID: UUID = UUID.fromString("8f2e6f60-5d77-4b34-94a8-4f0fc5c28d35")
    const val VERSION = 1u
    const val KEY_PROTOCOL_VERSION = 0u
    const val KEY_MESSAGE_TYPE = 1u
    const val KEY_REQUEST_ID = 2u
    const val KEY_COMMAND = 3u
    const val KEY_ARGUMENT = 4u
    const val KEY_CAST_CONNECTED = 10u
    const val KEY_PLAYBACK_STATE = 11u
    const val KEY_VOLUME_PERCENT = 12u
    const val KEY_MUTED = 13u
    const val KEY_TITLE = 14u
    const val KEY_POSITION_SECONDS = 15u
    const val KEY_DURATION_SECONDS = 16u
    const val KEY_DEVICE_NAME = 17u
    const val KEY_ERROR_CODE = 20u
    const val KEY_ERROR_TEXT = 21u
}
```

Implement the bound listener service documented by PebbleKit Android 2:

```kotlin
class PebbleListenerService : BasePebbleListenerService() {
    private val controller by lazy { CastController(applicationContext) }
    private val publisher by lazy { StatusPublisher(applicationContext, controller) }

    override suspend fun onMessageReceived(
        watchappUUID: UUID,
        data: PebbleDictionary,
        watch: WatchIdentifier
    ): ReceiveResult {
        if (watchappUUID != Protocol.APP_UUID) return ReceiveResult.Nack

        val version = data.uint8(Protocol.KEY_PROTOCOL_VERSION) ?: return ReceiveResult.Nack
        val command = data.uint8(Protocol.KEY_COMMAND) ?: return ReceiveResult.Nack
        val requestId = data.uint32(Protocol.KEY_REQUEST_ID) ?: 0u
        if (version.toUInt() != Protocol.VERSION) {
            publisher.sendError(watch, requestId, 1, "Update phone/watch app")
            return ReceiveResult.Ack
        }

        val result = when (command.toInt()) {
            1 -> Result.success(Unit)
            2 -> controller.togglePlayPause()
            3 -> controller.changeVolume(
                (data.int32(Protocol.KEY_ARGUMENT) ?: 0).coerceIn(-20, 20)
            )
            4 -> controller.toggleMute()
            else -> Result.failure(IllegalArgumentException("Unsupported command"))
        }

        if (result.isFailure) {
            publisher.sendError(watch, requestId, 2,
                result.exceptionOrNull()?.message ?: "Command failed")
        }
        publisher.sendSnapshot(watch, requestId)
        return ReceiveResult.Ack
    }

    override fun onAppOpened(watchappUUID: UUID, watch: WatchIdentifier) {
        if (watchappUUID == Protocol.APP_UUID) publisher.sendSnapshotAsync(watch, 0u)
    }
}
```

The helper accessors (`uint8`, `uint32`, `int32`) and `ReceiveResult` enum spelling above are intentionally illustrative: implement them against the exact `PebbleDictionaryItem`/`PebbleDictionary` API in the selected release. Use the library's sample as the compile-time authority. Keep Cast work off the main thread where the current API permits, and serialize commands so two volume changes cannot race.

## 9. Publish status to the watch

PebbleKit Android 2 sends dictionaries from a coroutine and requires the sender to be closed:

```kotlin
class StatusPublisher(
    private val context: Context,
    private val controller: CastController
) {
    suspend fun sendSnapshot(watch: WatchIdentifier?, requestId: UInt) {
        val s = controller.snapshot()
        val payload = mapOf(
            Protocol.KEY_PROTOCOL_VERSION to PebbleDictionaryItem.UInt8(1u),
            Protocol.KEY_MESSAGE_TYPE to PebbleDictionaryItem.UInt8(2u),
            Protocol.KEY_REQUEST_ID to PebbleDictionaryItem.UInt32(requestId),
            Protocol.KEY_CAST_CONNECTED to PebbleDictionaryItem.UInt8(if (s.connected) 1u else 0u),
            Protocol.KEY_PLAYBACK_STATE to PebbleDictionaryItem.UInt8(mapState(s.playerState)),
            Protocol.KEY_VOLUME_PERCENT to PebbleDictionaryItem.UInt8(s.volumePercent.toUByte()),
            Protocol.KEY_MUTED to PebbleDictionaryItem.UInt8(if (s.muted) 1u else 0u),
            Protocol.KEY_TITLE to PebbleDictionaryItem.Text(s.title.take(60)),
            Protocol.KEY_POSITION_SECONDS to PebbleDictionaryItem.UInt32(s.positionSeconds.toUInt()),
            Protocol.KEY_DURATION_SECONDS to PebbleDictionaryItem.UInt32(s.durationSeconds.toUInt()),
            Protocol.KEY_DEVICE_NAME to PebbleDictionaryItem.Text(s.deviceName.take(32))
        )

        DefaultPebbleSender().use { sender ->
            sender.sendDataToPebble(
                Protocol.APP_UUID,
                payload
                // Add the selected watch target here if supported by this release.
            )
        }
    }
}
```

Check constructor names and whether `PebbleSender` implements `Closeable` in the pinned release; otherwise use `try/finally { sender.close() }`. Clamp `Long` values before converting to `UInt`. `sendSnapshotAsync` should launch in a lifecycle/service-owned `CoroutineScope`, not `GlobalScope`.

### State synchronization policy

- Immediately publish after session start/resume/end.
- Publish on `RemoteMediaClient.Callback` changes.
- After a command, await its Cast result if exposed, then read and publish the new snapshot.
- While playing and the watch app is open, send position every 5–10 seconds at most; let the watch extrapolate each second.
- On watch open/reconnect, always send a full snapshot.
- Debounce volume button bursts (for example, collect deltas for 100–200 ms) and clamp to `0.0..1.0`.
- Stop periodic updates when the watch app closes to preserve phone and watch battery.

## 10. Loading media for the MVP

Because the companion must own a compatible receiver session, give the phone app a test-media URL field/button or a small fixed demo catalog:

```kotlin
fun loadMedia(url: String, title: String): Result<Unit> = runCatching {
    val client = CastContext.getSharedInstance(context)
        .sessionManager.currentCastSession
        ?.remoteMediaClient ?: error("Select a Cast device first")

    val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
        putString(MediaMetadata.KEY_TITLE, title)
    }
    val mediaInfo = MediaInfo.Builder(url)
        .setContentType("video/mp4") // derive this from trusted media metadata
        .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
        .setMetadata(metadata)
        .build()
    client.load(MediaLoadRequestData.Builder().setMediaInfo(mediaInfo).build())
}
```

Use HTTPS media URLs reachable by the Chromecast itself. A URL reachable only from the phone, `localhost`, or an authenticated endpoint without receiver-compatible credentials will fail. Do not log signed media URLs or tokens.

## 11. Build, run, and sideload

### Watch app

Commands vary slightly by Pebble SDK distribution; use the equivalents supplied by the installed SDK:

```bash
cd watch
pebble build
pebble install --phone <PHONE_IP>
pebble logs --phone <PHONE_IP>
```

If wireless developer mode is unavailable, build the `.pbw`, transfer it to the phone, and open it with the Pebble/Core app. Confirm the generated bundle advertises the same UUID as Android.

### Android companion

1. Enable Android developer options and USB debugging.
2. Pair the watch in the compatible Pebble/Core app and grant its requested Bluetooth/notification permissions.
3. Connect the phone over USB and confirm it appears in Android Studio.
4. Build and run the `debug` variant from Android Studio, or run:

```bash
cd android
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

On Windows use `gradlew.bat`. Open the companion at least once, select the trusted Pebble host app if prompted, and use the Cast button to choose a receiver.

### First end-to-end test

1. Phone and Chromecast are on the same non-guest Wi-Fi network.
2. Pebble is connected to the phone in the Pebble/Core app.
3. Open Android companion and select the Chromecast.
4. Load a known-good HTTPS test media URL from the companion.
5. Open the watch app; verify device, title, playback, and volume arrive.
6. Press Select and verify pause, then status confirmation.
7. Press Up/Down and verify bounded volume changes.
8. Long-press Select and verify mute toggles.
9. Turn Wi-Fi off/on and verify session/status recovery.
10. Close the watch app and verify periodic publishing stops.

## 12. Debugging

### Observe all three links separately

- Watch: use Pebble logs for AppMessage open/send/drop results and request IDs.
- Pebble ↔ Android: enable PebbleKit logging and filter Android logs for the companion and PebbleKit tags.
- Android ↔ Cast: log session lifecycle, Cast status codes, player state, and command request IDs. Do not log secrets or full signed URLs.

### Common failures

| Symptom | Likely cause | Check |
|---|---|---|
| No Cast devices | Different/guest VLAN, AP isolation, VPN, Play services issue | Same LAN, disable VPN temporarily, test Google's sample |
| Cast button works but watch does not | UUID/package mismatch or incompatible Pebble host | Manifest UUID, package, PebbleKit sample, service binding logs |
| Watch command is ACKed but nothing changes | No compatible session/media client | Current `CastSession`, `RemoteMediaClient`, player state |
| App controls wrong/old session | Cached client retained after session change | Resolve current session for every command; unregister callbacks |
| Volume jumps twice | retried/duplicate request | Deduplicate recent request IDs and serialize commands |
| Metadata is stale | status sent optimistically | Publish from Cast callbacks/fresh snapshot |
| Media load fails | URL inaccessible to receiver, MIME/DRM/auth issue | Test public HTTPS media and inspect Cast status code |
| Works foreground only | service/lifecycle integration incomplete | PebbleKit 2 bound service, Cast reconnection, battery restrictions |
| Message drops | dictionary too large or buffers too small | Truncate strings, inspect AppMessage result, reduce update rate |

Test on physical hardware early. Emulators are useful for UI/protocol work but do not reproduce every Bluetooth, background-execution, multicast discovery, or Cast receiver condition.

## 13. Security and privacy notes

- Explicitly let the user choose the Cast receiver through the standard Cast UI. Never auto-connect to the first device discovered.
- Do not replace or terminate an unrelated Cast session without an explicit user action and clear warning.
- Use PebbleKit Android 2's trusted Pebble-app picker. Disable automatic selection for sensitive data and let the user grant access to the intended Pebble/Core app.
- Keep the exported Pebble listener service configured exactly as required by the pinned library, restrict the selected Pebble host app, and validate the watch-app UUID, protocol version, types, ranges, and command allowlist.
- Treat every incoming dictionary as untrusted. Clamp volume/seek values and reject malformed payloads.
- Do not expose an HTTP server or raw LAN control port; none is needed in this architecture.
- Do not place Cast credentials, API secrets, tokens, or signed media URLs in watch messages, logs, source control, or crash reports.
- Use HTTPS media. Remember that the receiver fetches media independently of the phone.
- Store only the minimum remembered state. A receiver ID/device name and last media title may reveal household behavior; document retention and provide a clear-data action.
- Rate-limit commands and status updates to avoid battery drain or denial-of-service behavior.
- Sign release APKs securely, keep release keys outside the repository, and distribute `.pbw`/APK hashes with sideload releases.
- Review exported components and merged manifest before release: `./gradlew :app:processReleaseMainManifest` or Android Studio's Merged Manifest view.

## 14. Phased MVP roadmap

### Phase 0 — feasibility spikes

- Build/sideload a one-screen Pebble C app.
- Exchange `PING`/`PONG` through PebbleKit Android 2.
- Run a minimal Cast sender with the standard Cast button.
- Record exact phone, Pebble/Core, firmware, SDK, and Cast-device versions.

**Exit:** both transport paths work independently on target hardware.

### Phase 1 — thin vertical slice

- Connect on phone with Default Media Receiver.
- Load one known-good public test clip from the companion.
- Watch Select toggles play/pause.
- Android returns connected/player state.
- Show explicit disconnected/error states.

**Exit:** one watch button controls a companion-owned Cast session and confirmed state returns.

### Phase 2 — useful remote

- Up/Down volume in 5-point increments.
- Long Select mute.
- Title, device name, volume, and playback state.
- Command request IDs, duplicate suppression, range validation.
- Correct session/media callback registration and reconnection.

**Exit:** daily-use controls survive watch-app and phone-app reopen.

### Phase 3 — polish and resilience

- Position/duration with rate-limited sync.
- Optional long Up/Down seek ±30 seconds.
- Haptics for success/error and accessible watch layout.
- Android mini/expanded controller and Cast-compliant notification UI.
- Tests for protocol parsing, state mapping, deduplication, and controller behavior.
- Network-loss, phone-sleep, receiver-reboot, and multiple-watch tests.

**Exit:** predictable recovery, good battery behavior, and no stale UI.

### Phase 4 — productization

- User-provided media library or supported service integration.
- Custom Web Receiver only if product requirements demand it.
- Onboarding, privacy disclosure, trusted Pebble host selection, and clear data.
- Signed releases, reproducible builds, version compatibility matrix, and rollback plan.

**Exit:** documented distribution and support path.

### Explicit non-goals for the MVP

- Universal control of sessions owned by unrelated streaming apps.
- Watch-side Cast discovery or silently choosing a receiver.
- Direct watch-to-Chromecast networking.
- A LAN bridge/server or cloud relay.
- Sending arbitrary URLs or unvalidated commands from the watch.

## 15. Recommended tests

- C protocol serialization and missing-tuple handling.
- Kotlin dictionary parsing with missing, wrong-type, oversized, and unknown keys.
- State mapping for idle/playing/paused/buffering/unknown.
- Volume clamping at 0% and 100%.
- Duplicate request ID does not apply a second delta.
- No session, session without media, session suspended, and session ended.
- Callback from an old session cannot overwrite the current status.
- UTF-8 title truncation does not split a code point.
- Watch closes while an update is queued.
- Pebble/Core app, phone, Wi-Fi, and Chromecast reconnect in different orders.

## 16. Source references

- [Google Cast: Integrate Cast Into Your Android App](https://developers.google.com/cast/docs/android_sender/integrate)
- [Google Cast Android Sender API reference](https://developers.google.com/android/reference/com/google/android/gms/cast/framework/package-summary)
- [Google Cast Android sender sample](https://github.com/googlecast/CastVideos-android)
- [PebbleKit Android 2 README and sample](https://github.com/pebble-dev/PebbleKitAndroid2)
- [Pebble AppMessage guide](https://developer.rebble.io/developer.pebble.com/guides/communication/using-pebblekit-android/index.html)
- [Android local network permission guidance](https://developer.android.com/privacy-and-security/local-network-permission)

Re-check dependency versions, minimum/target SDK requirements, manifest permissions, and Pebble host compatibility when implementing. Those details evolve faster than the protocol and architecture described here.

