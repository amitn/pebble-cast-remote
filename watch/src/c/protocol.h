/*
 * protocol.h — the watch-side Cast Remote protocol logic.
 *
 * This header is the C half of protocol/protocol.md §7. It is PURE C:
 * no <pebble.h>, no globals, no allocation, no stdio, no string.h. Every
 * decision the watch app makes lives here so that the host test binary in
 * watch/tests/ can assert it without a Pebble toolchain.
 *
 * main.c owns everything that touches pebble.h — windows, layers, click
 * handlers, AppMessage dictionary read/write — and calls in here for the
 * answer to every question.
 */
#ifndef PROTOCOL_H
#define PROTOCOL_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

/* protocol.md §0 — Identity. The literal also appears in watch/package.json
   ("uuid"); tests/test_protocol.c asserts the two agree. */
#define PROTOCOL_APP_UUID "0ebdd2a5-36fa-46c8-9bb5-f398e486a1be"
#define PROTOCOL_ANDROID_PACKAGE "com.example.pebblecast"

#define PROTOCOL_VERSION_VALUE 1
#define TITLE_MAX_BYTES 60
#define DEVICE_NAME_MAX_BYTES 32
#define ERROR_TEXT_MAX_BYTES 48

/* protocol.md §1 — Keys. 5..9, 18..19 and 22+ are reserved; a receiver
   ignores every key it does not know. */
typedef enum {
  KEY_PROTOCOL_VERSION = 0,
  KEY_MESSAGE_TYPE = 1,
  KEY_REQUEST_ID = 2,
  KEY_COMMAND = 3,
  KEY_ARGUMENT = 4,
  KEY_CAST_CONNECTED = 10,
  KEY_PLAYBACK_STATE = 11,
  KEY_VOLUME_PERCENT = 12,
  KEY_MUTED = 13,
  KEY_TITLE = 14,
  KEY_POSITION_SECONDS = 15,
  KEY_DURATION_SECONDS = 16,
  KEY_DEVICE_NAME = 17,
  KEY_ERROR_CODE = 20,
  KEY_ERROR_TEXT = 21
} ProtocolKey;

/* protocol.md §2 — Message types. */
typedef enum {
  MSG_COMMAND = 1,
  MSG_STATUS = 2,
  MSG_ACK = 3,
  MSG_ERROR = 4
} ProtocolMessageType;

/* protocol.md §3 — Commands. */
typedef enum {
  CMD_GET_STATUS = 1,
  CMD_TOGGLE_PLAY_PAUSE = 2,
  CMD_VOLUME_DELTA = 3,
  CMD_TOGGLE_MUTE = 4,
  CMD_SEEK_DELTA = 5
} ProtocolCommand;

/* protocol.md §4 — Playback states. UNKNOWN is a display state, not an error. */
typedef enum {
  PLAYBACK_IDLE = 0,
  PLAYBACK_PLAYING = 1,
  PLAYBACK_PAUSED = 2,
  PLAYBACK_BUFFERING = 3,
  PLAYBACK_UNKNOWN = 4
} ProtocolPlaybackState;

/* protocol.md §5 — Error codes. */
typedef enum {
  ERROR_NONE = 0,
  ERROR_VERSION_MISMATCH = 1,
  ERROR_NO_SESSION = 2,
  ERROR_NO_MEDIA = 3,
  ERROR_COMMAND_FAILED = 4,
  ERROR_UNSUPPORTED = 5,
  ERROR_MALFORMED = 6
} ProtocolErrorCode;

/* protocol.md §3 — the volume step the watch buttons emit. The phone clamps
   to +/- PROTOCOL_VOLUME_DELTA_LIMIT. */
#define PROTOCOL_VOLUME_STEP 5
#define PROTOCOL_VOLUME_DELTA_LIMIT 20
#define PROTOCOL_VOLUME_MAX 100

/* protocol.md §3 — the seek step a watch button emits, and the limit the
   phone clamps a seek delta to. */
#define PROTOCOL_SEEK_STEP 30
#define PROTOCOL_SEEK_DELTA_LIMIT 300

/* The sentinel protocol_format_time() renders as "--:--".

   The wire has no "unknown" encoding for a *position*, and only DURATION
   uses 0 for "unknown or live" (§1). Overloading 0 inside this function
   would make a legitimate position of 0 render as "--:--" for the first
   second of every track, so the sentinel is explicit and out of band, and
   the caller maps `duration_seconds == 0` onto it. */
#define PROTOCOL_TIME_UNKNOWN 0xFFFFFFFFu

/* Bytes a protocol_format_time() output buffer needs to never truncate:
   "1193046:02:03" (UINT32_MAX seconds) plus the NUL. */
#define PROTOCOL_TIME_MAX_BYTES 16

/* The watch's view of the world: exactly the phone -> watch keys of a STATUS. */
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

/* Zeroed state with playback_state = PLAYBACK_IDLE and empty strings.
   A NULL state is a no-op. */
void cast_state_init(CastState *state);

/* Copy src into dst (dst_size bytes incl. NUL), truncating on a UTF-8 code
   point boundary. Always NUL-terminates. Returns bytes written, excluding the
   NUL. A NULL src yields an empty string. dst_size == 0 (or dst == NULL)
   writes nothing and returns 0. */
size_t protocol_copy_utf8(char *dst, size_t dst_size, const char *src);

/* Clamp to 0..100. */
uint8_t protocol_clamp_volume(int32_t percent);

/* Clamp a volume delta to -20..+20 (protocol.md §3). */
int32_t protocol_clamp_volume_delta(int32_t delta);

/* Clamp a seek delta to -300..+300 seconds (protocol.md §3). The phone
   clamps too; doing it here as well keeps a bad watch build from ever
   putting an out-of-range ARGUMENT on the wire. */
int32_t protocol_clamp_seek_delta(int32_t delta);

/* Position the watch shows between snapshots. A STATUS arrives every few
   seconds at most (protocol.md §6), so the watch advances the last confirmed
   position locally while playing.

   Returns position_seconds + elapsed_seconds, saturated at duration_seconds
   when the duration is known (non-zero). A duration of 0 is live or of
   unknown length, so the sum is returned unbounded (it saturates only at
   UINT32_MAX). Advances only when playback_state is PLAYBACK_PLAYING; every
   other state returns position_seconds unchanged, so a pause freezes the
   clock. A NULL state yields 0.

   Pure: the caller supplies the elapsed time and resets the base from every
   STATUS, so the extrapolation can never drift past a confirmed value. */
uint32_t protocol_extrapolate_position(const CastState *state,
                                       uint32_t elapsed_seconds);

/* Writes "1:23", or "1:02:03" once the value reaches an hour, into out
   (out_size incl. NUL). PROTOCOL_TIME_UNKNOWN writes "--:--". Truncates on a
   UTF-8 boundary rather than overflowing; out == NULL or out_size == 0 writes
   nothing. Give it PROTOCOL_TIME_MAX_BYTES to never truncate. */
void protocol_format_time(uint32_t seconds, char *out, size_t out_size);

/* True if the byte is a playback state this revision models (0..4). */
bool protocol_is_known_playback_state(uint8_t value);

/* The line the watch shows for the current state, per README_ARCH.md §5.3.
   Never NULL. Precedence:
     error_text (if error_code != ERROR_NONE) > !connected > playback state.

   When error_code != ERROR_NONE the returned pointer is state->error_text
   itself (that is the string the phone asked us to show); when error_text is
   empty, or for every non-error branch, the pointer is to a string literal
   with static storage duration. Either way it is valid for as long as *state
   is — main.c keeps its CastState in static storage. */
const char *protocol_status_line(const CastState *state);

/* Volume line, e.g. "Volume 40%" or "Muted". Writes into out (out_size incl.
   NUL), truncating on a UTF-8 boundary if out is too small. A NULL state
   yields an empty string. */
void protocol_volume_line(const CastState *state, char *out, size_t out_size);

/* Next request ID. Wraps 0xFFFFFFFF -> 1, because 0 means "unsolicited". */
uint32_t protocol_next_request_id(uint32_t current);

#endif /* PROTOCOL_H */
