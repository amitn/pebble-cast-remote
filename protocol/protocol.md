# Cast Remote wire protocol — canonical definition

This file is the contract. The C watch app and the Kotlin companion are each written
against it independently; anything not pinned here is an implementation detail.

Derived from `README_ARCH.md` §4. Where this file and the architecture prose disagree on a
name or a number, **this file wins** — it is the one both sides compile against.

## 0. Identity

| Thing | Value |
|---|---|
| Watch app UUID | `0ebdd2a5-36fa-46c8-9bb5-f398e486a1be` |
| Android package | `com.example.pebblecast` |
| Protocol version | `1` |

The UUID appears verbatim in exactly two places: `watch/package.json` (`uuid`) and
`android/protocol/src/main/kotlin/.../Protocol.kt` (`APP_UUID`). A test on each side
asserts the literal, so a drift shows up as a failing test rather than a silent no-op.

## 1. Keys

Pebble `AppMessage` is an integer-keyed dictionary. Every message carries
`PROTOCOL_VERSION`, `MESSAGE_TYPE`, and `REQUEST_ID`; everything else is optional and a
receiver must tolerate its absence.

| Key | Name | Direction | Type | Meaning |
|---:|---|---|---|---|
| 0 | `PROTOCOL_VERSION` | both | `uint8` | Always `1` for this revision |
| 1 | `MESSAGE_TYPE` | both | `uint8` | See §2 |
| 2 | `REQUEST_ID` | both | `uint32` | Correlates a command with its result |
| 3 | `COMMAND` | watch → phone | `uint8` | See §3 |
| 4 | `ARGUMENT` | watch → phone | `int32` | Command argument; absent means 0 |
| 10 | `CAST_CONNECTED` | phone → watch | `uint8` | 0 / 1 |
| 11 | `PLAYBACK_STATE` | phone → watch | `uint8` | See §4 |
| 12 | `VOLUME_PERCENT` | phone → watch | `uint8` | `0..100`, clamped by the sender |
| 13 | `MUTED` | phone → watch | `uint8` | 0 / 1 |
| 14 | `TITLE` | phone → watch | string | UTF-8, ≤ 60 bytes incl. NUL |
| 15 | `POSITION_SECONDS` | phone → watch | `uint32` | Approximate |
| 16 | `DURATION_SECONDS` | phone → watch | `uint32` | 0 = unknown or live |
| 17 | `DEVICE_NAME` | phone → watch | string | UTF-8, ≤ 32 bytes incl. NUL |
| 20 | `ERROR_CODE` | phone → watch | `uint8` | See §5 |
| 21 | `ERROR_TEXT` | phone → watch | string | UTF-8, ≤ 48 bytes incl. NUL |

Keys 5–9, 18–19, and 22+ are reserved. A receiver **ignores** unknown keys.

## 2. Message types

| Value | Name | Direction |
|---:|---|---|
| 1 | `COMMAND` | watch → phone |
| 2 | `STATUS` | phone → watch |
| 3 | `ACK` | phone → watch |
| 4 | `ERROR` | phone → watch |

An `ERROR` is always followed by a fresh `STATUS`, so the watch never sits on an error
screen with no way back.

## 3. Commands

| Code | Name | Argument | Notes |
|---:|---|---|---|
| 1 | `CMD_GET_STATUS` | — | Never fails; always answered with `STATUS` |
| 2 | `CMD_TOGGLE_PLAY_PAUSE` | — | |
| 3 | `CMD_VOLUME_DELTA` | signed percentage points | Sender emits ±5; receiver clamps to `[-20, +20]` |
| 4 | `CMD_TOGGLE_MUTE` | — | |
| 5 | `CMD_SEEK_DELTA` | signed seconds | Sender emits ±30; receiver clamps to `[-300, +300]` |

Unknown command codes → `ERROR_UNSUPPORTED`. Never crash, never guess.

**Seeking.** The receiver clamps the resulting position into `[0, duration]` rather than
rejecting an overshoot, so holding the button near either end saturates instead of erroring.
Media with `duration_seconds == 0` is live or of unknown length and cannot be seeked: answer
`ERROR_COMMAND_FAILED` with a short reason. Seek is state-changing, so it participates in
duplicate suppression like every other command except `CMD_GET_STATUS`.

## 4. Playback states

| Value | Name |
|---:|---|
| 0 | `IDLE` |
| 1 | `PLAYING` |
| 2 | `PAUSED` |
| 3 | `BUFFERING` |
| 4 | `UNKNOWN` |

`UNKNOWN` is for a Cast player state this protocol revision does not model. It is a
display state, not an error.

## 5. Error codes

| Value | Name | Meaning |
|---:|---|---|
| 0 | `ERROR_NONE` | No error (never sent explicitly) |
| 1 | `ERROR_VERSION_MISMATCH` | Watch and phone disagree on protocol version |
| 2 | `ERROR_NO_SESSION` | No Cast session; user must pick a device on the phone |
| 3 | `ERROR_NO_MEDIA` | Session exists but nothing controllable is loaded |
| 4 | `ERROR_COMMAND_FAILED` | Cast rejected or the request threw |
| 5 | `ERROR_UNSUPPORTED` | Unknown command, or a known one not implemented yet |
| 6 | `ERROR_MALFORMED` | Required key missing or wrong type |

## 6. Rules both sides implement

1. **Request IDs are monotonic.** The watch increments before every send, starting at 1.
2. **Duplicate suppression.** The phone remembers the last 8 `(request_id)` values it has
   *applied* and ignores a repeat of any of them for a state-changing command — a retried
   `CMD_VOLUME_DELTA` must not move volume twice. `CMD_GET_STATUS` is exempt: it is
   idempotent and always answered.
3. **Commands are requests, not state changes.** The watch renders only what a `STATUS`
   told it. It never optimistically paints a button press.
4. **A `STATUS` is a complete snapshot.** Every phone → watch key in §1 is present in it.
   No partial updates, so the watch never merges stale fields.
5. **Strings are truncated on a UTF-8 code point boundary,** never mid-sequence, and are
   measured in bytes including the terminating NUL.
6. **Malformed input is answered, not fatal.** A missing or wrong-typed required key gets
   `ERROR_MALFORMED`; the connection stays up.
7. **Version mismatch is terminal for the command** but not for the link: answer
   `ERROR_VERSION_MISMATCH`, still send a `STATUS`.

## 7. C API — `watch/src/c/protocol.h`

Pure logic, no `pebble.h`, no globals, no allocation. This is what the host test binary
compiles against.

```c
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

/* Keys, message types, commands, playback states, error codes: one enum each,
   named exactly as in §1–§5, e.g. KEY_PROTOCOL_VERSION, MSG_STATUS, CMD_TOGGLE_MUTE,
   PLAYBACK_PLAYING, ERROR_NO_SESSION. */

#define PROTOCOL_VERSION_VALUE 1
#define TITLE_MAX_BYTES 60
#define DEVICE_NAME_MAX_BYTES 32
#define ERROR_TEXT_MAX_BYTES 48

/* The watch's view of the world: exactly the phone → watch keys of a STATUS. */
typedef struct {
  bool connected;
  uint8_t playback_state;
  uint8_t volume_percent;
  bool muted;
  uint32_t position_seconds;
  uint32_t duration_seconds;
  uint8_t error_code;
  char title[TITLE_MAX_BYTES];
  char device_name[DEVICE_NAME_MAX_BYTES];
  char error_text[ERROR_TEXT_MAX_BYTES];
} CastState;

/* Zeroed state with playback_state = PLAYBACK_IDLE and empty strings. */
void cast_state_init(CastState *state);

/* Copy src into dst (dst_size bytes incl. NUL), truncating on a UTF-8 code point
   boundary. Always NUL-terminates. Returns bytes written, excluding the NUL.
   A NULL src yields an empty string. */
size_t protocol_copy_utf8(char *dst, size_t dst_size, const char *src);

/* Clamp to 0..100. */
uint8_t protocol_clamp_volume(int32_t percent);

/* Clamp a volume delta to -20..+20 (§3). */
int32_t protocol_clamp_volume_delta(int32_t delta);

/* Clamp a seek delta to -300..+300 seconds (§3). */
int32_t protocol_clamp_seek_delta(int32_t delta);

/* Position the watch shows between snapshots. A STATUS arrives every few seconds at
   most (§6), so the watch advances the last confirmed position locally while playing.
   Returns base_seconds + elapsed_seconds, saturated at duration_seconds when duration
   is known (non-zero). Only advances when playback_state is PLAYBACK_PLAYING; any other
   state returns base_seconds unchanged. Pure: the caller supplies elapsed time. */
uint32_t protocol_extrapolate_position(const CastState *state, uint32_t elapsed_seconds);

/* "1:23" or "1:02:03" into out. Writes "--:--" when seconds are unknown. */
void protocol_format_time(uint32_t seconds, char *out, size_t out_size);

/* True if the byte is a playback state this revision models (0..4). */
bool protocol_is_known_playback_state(uint8_t value);

/* The line the watch shows for the current state, per README_ARCH.md §5.3.
   Returns a pointer to a static string; never NULL. Precedence:
   error_text (if error_code != ERROR_NONE) > !connected > playback state. */
const char *protocol_status_line(const CastState *state);

/* Volume line, e.g. "Volume 40%" or "Muted". Writes into out (out_size incl. NUL). */
void protocol_volume_line(const CastState *state, char *out, size_t out_size);

/* Next request ID. Wraps 0xFFFFFFFF -> 1, because 0 means "unsolicited". */
uint32_t protocol_next_request_id(uint32_t current);
```

`main.c` owns everything that touches `pebble.h`: windows, layers, click handlers,
`AppMessage` dictionary read/write. It calls into `protocol.h` for every decision.

## 8. Kotlin API — `android/protocol/`

A standalone pure-JVM Gradle build. **No Android dependencies**, so its tests run on a
plain JDK with no Android SDK installed. The Android app module consumes it as an included
build.

```kotlin
package com.example.pebblecast.protocol

object Protocol {
    val APP_UUID: UUID
    const val VERSION: Int = 1
    // KEY_*, MSG_*, CMD_*, ERROR_* as Int constants, named per §1–§5.
    const val TITLE_MAX_BYTES = 60
    const val DEVICE_NAME_MAX_BYTES = 32
    const val ERROR_TEXT_MAX_BYTES = 48
}

enum class PlaybackState(val code: Int) { IDLE(0), PLAYING(1), PAUSED(2), BUFFERING(3), UNKNOWN(4) }

/** A decoded watch → phone message. */
data class CommandMessage(val version: Int, val requestId: Long, val command: Int, val argument: Int)

/** Why a decode failed, mapped to an ERROR_* code. */
sealed interface DecodeResult {
    data class Ok(val message: CommandMessage) : DecodeResult
    data class Invalid(val errorCode: Int, val reason: String) : DecodeResult
}

/** Decodes the platform-neutral key→value map a PebbleDictionary reduces to.
 *  Values arrive as Int/Long/String; anything else is a type error. */
object CommandCodec {
    fun decode(fields: Map<Int, Any?>): DecodeResult
}

/** The phone's snapshot of the Cast world — the STATUS payload, pre-truncation. */
data class CastSnapshot(
    val connected: Boolean, val deviceName: String, val playbackState: PlaybackState,
    val volumePercent: Int, val muted: Boolean, val title: String,
    val positionSeconds: Long, val durationSeconds: Long,
    val errorCode: Int = Protocol.ERROR_NONE, val errorText: String = ""
)

/** Builds the phone → watch field map. Clamps, truncates, and always emits every key. */
object StatusCodec {
    fun encode(snapshot: CastSnapshot, requestId: Long): Map<Int, Any>
    fun encodeError(errorCode: Int, errorText: String, requestId: Long): Map<Int, Any>
}

/** Maps a Cast MediaStatus.PLAYER_STATE_* int without importing the Cast SDK. */
object PlayerStateMapper {
    fun fromCastPlayerState(castState: Int): PlaybackState
}

/** Truncate on a UTF-8 boundary; byte budget includes no NUL (JVM strings aren't NUL-terminated),
 *  so pass maxBytes = C limit - 1 at the call site. */
fun truncateUtf8(value: String, maxBytes: Int): String

/** Remembers the last N applied request IDs. Not thread-safe by itself; callers serialize. */
class RequestDeduplicator(capacity: Int = 8) {
    fun shouldApply(requestId: Long): Boolean   // false if already applied
    fun markApplied(requestId: Long)
}

/** Clamps per §3 / §1. */
object Clamp {
    fun volumePercent(value: Int): Int
    fun volumeDelta(value: Int): Int
    fun seekDelta(value: Int): Int
    /** Absolute seek target in ms saturated into `[0, durationMs]`; null when unseekable. */
    fun seekTargetMs(positionMs: Long, durationMs: Long, deltaSeconds: Int): Long?
}
```

Cast `PLAYER_STATE_*` integers, for `PlayerStateMapper` (hardcode; do not import the SDK):
`UNKNOWN=0`, `IDLE=1`, `PLAYING=2`, `PAUSED=3`, `BUFFERING=4`, `LOADING=5`.
Map `LOADING` → `BUFFERING`, `UNKNOWN` → `UNKNOWN`, and anything unrecognized → `UNKNOWN`.

## 9. Ownership

| Path | Owner |
|---|---|
| `protocol/protocol.md` | this file — the contract |
| `watch/` | Pebble C app + host C tests |
| `android/protocol/` | pure-JVM logic + JUnit tests |
| `android/app/`, `android/settings.gradle.kts`, `android/build.gradle.kts` | Android module |
| `scripts/`, `TESTING.md` | build/test tooling and docs |

## 10. Required test coverage

From `README_ARCH.md` §15, assigned to the side that can actually assert it:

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
| Seek delta clamped to ±300 | ✓ | ✓ |
| Seek clamps into `[0, duration]`, does not error | | ✓ |
| Seek on live media (`duration <= 0`) fails cleanly | | ✓ |
| Seek participates in duplicate suppression | | ✓ |
| Position extrapolates only while playing | ✓ | |
| Extrapolated position saturates at duration | ✓ | |
| Time formatting, incl. hours and unknown | ✓ | |

Those last two are the seek *policy*, which `CommandRouter` cannot assert because it never
sees a duration. Rather than leave them untested in the app module, the arithmetic lives in
`Clamp.seekTargetMs` — three integers, no SDK — which `CastController` calls. The router
never calls it. That keeps the app module glue while making the policy testable.

## 11. Command routing — the seam between logic and the Cast SDK

Everything interesting about handling a command (version check, dedup, dispatch, error
mapping) is pure. Only the four verbs actually touch Google's SDK, so they go behind an
interface and the router lives in `android/protocol/` where it can be tested with a fake.

```kotlin
/** Implemented by the app module against RemoteMediaClient / CastSession. */
interface CastCommands {
    fun togglePlayPause(): Result<Unit>
    fun changeVolume(deltaPercent: Int): Result<Unit>
    fun toggleMute(): Result<Unit>
    /** Relative seek in seconds. Fails on live/unknown-duration media (§3). */
    fun seek(deltaSeconds: Int): Result<Unit>
    fun snapshot(): CastSnapshot
}

/** Pure. Decides what a watch message means and what to send back. */
class CommandRouter(
    private val commands: CastCommands,
    private val deduplicator: RequestDeduplicator = RequestDeduplicator()
) {
    /** The phone → watch fields to send in reply to one watch message. */
    fun handle(fields: Map<Int, Any?>): Map<Int, Any>
}
```

`handle` never throws. Its contract, in order:

1. Decode via `CommandCodec`. On `Invalid`, return `StatusCodec.encodeError(...)` merged
   over a best-effort snapshot.
2. Version mismatch → `ERROR_VERSION_MISMATCH`, still a full `STATUS`.
3. `CMD_GET_STATUS` → snapshot, no dedup, no error.
4. A state-changing command whose request ID was already applied → a snapshot with no
   second side effect (§6.2). The volume must not move twice.
5. Otherwise dispatch, `markApplied`, and map a `Result.failure` to `ERROR_COMMAND_FAILED`
   — or `ERROR_UNSUPPORTED` for an unknown command code. `CMD_SEEK_DELTA` is now dispatched
   like any other command; it is no longer answered `ERROR_UNSUPPORTED`.
6. Always return a complete `STATUS` field map (§6.4).

`CastController` in the app module is then a thin `CastCommands` implementation with no
branching worth testing on a device.
