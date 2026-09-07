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

/* protocol.md §1 — Keys. 5..9, 19 and 31+ are reserved; a receiver ignores
   every key it does not know. */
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
  KEY_ERROR_TEXT = 21,
  /* protocol.md §12 — album art. */
  KEY_ART_TOKEN = 18,
  KEY_ART_TOTAL_BYTES = 22,
  KEY_ART_OFFSET = 23,
  KEY_ART_DATA = 24,
  KEY_ART_WIDTH = 25,
  KEY_ART_HEIGHT = 26,
  KEY_ART_FORMAT = 27,
  /* protocol.md §13 — device enumeration. KEY_DEVICE_LIST_NAME is deliberately
     not KEY_DEVICE_NAME: in one STATUS, 17 is the device this session is on and
     30 is the name of the device at KEY_DEVICE_INDEX (§13.2). */
  KEY_DEVICE_COUNT = 28,
  KEY_DEVICE_INDEX = 29,
  KEY_DEVICE_LIST_NAME = 30
} ProtocolKey;

/* protocol.md §2 — Message types. */
typedef enum {
  MSG_COMMAND = 1,
  MSG_STATUS = 2,
  MSG_ACK = 3,
  MSG_ERROR = 4,
  MSG_ART_CHUNK = 5
} ProtocolMessageType;

/* protocol.md §3 — Commands. */
typedef enum {
  CMD_GET_STATUS = 1,
  CMD_TOGGLE_PLAY_PAUSE = 2,
  CMD_VOLUME_DELTA = 3,
  CMD_TOGGLE_MUTE = 4,
  CMD_SEEK_DELTA = 5,
  CMD_GET_ART = 6,
  /* protocol.md §13. LIST is idempotent; SELECT changes state. */
  CMD_LIST_DEVICES = 7,
  CMD_SELECT_DEVICE = 8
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
  ERROR_MALFORMED = 6,
  ERROR_ART_TOO_LARGE = 7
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

/* =====================================================================
   protocol.md §12 — Album art.

   Artwork is pulled by the watch, never pushed: a STATUS carries a token,
   and a token the watch does not already hold makes it send CMD_GET_ART.
   The phone answers with a run of ART_CHUNK messages that this module
   reassembles into a caller-owned buffer.

   Everything here is pure. main.c owns the buffer and the GBitmap; this
   module owns the *decisions*: which chunk belongs to the transfer, when a
   transfer is broken, when we are allowed to ask again, and when we must
   refuse an allocation outright. That is what makes §12.3 testable on the
   host without a watch.
   ===================================================================== */

/* §12.3 — the two hard limits. A request above the edge limit is clamped; a
   payload above the byte limit is REFUSED, never truncated, because a
   truncated image is worse than no image. */
#define ART_MAX_EDGE 64
/* AppMessage inbox the watch asks for: one ART_CHUNK plus headroom (§12.3).
   Not the firmware maximum — that is allocated from this app's heap. */
#define ART_INBOX_BYTES 2048

#define ART_MAX_BYTES 4096

/* §12.3 — "at most twice per token, then gives up until the token changes".
   Retries are counted on top of the first attempt, so a token is worth at
   most ART_MAX_ATTEMPTS CMD_GET_ART messages, ever. */
#define ART_MAX_RETRIES 2
#define ART_MAX_ATTEMPTS (ART_MAX_RETRIES + 1)

/* §12.2 — wire formats. Format 1 is one GColor8 byte per pixel; format 2 is
   one bit per pixel, MSB first, each row padded to a whole byte. */
typedef enum {
  ART_FORMAT_NONE = 0,
  ART_FORMAT_COLOR_8BIT = 1,
  ART_FORMAT_BW_1BIT = 2
} ProtocolArtFormat;

/* One ART_CHUNK, already lifted out of the AppMessage dictionary by main.c.
   `data` points at the message's own bytes and is only valid for the
   duration of the call. */
typedef struct {
  uint32_t token;
  uint32_t total_bytes;
  uint32_t offset;
  const uint8_t *data;
  uint32_t length;
  uint8_t width;
  uint8_t height;
  uint8_t format;
} ArtChunk;

/* The reassembly state machine. main.c keeps exactly one of these next to
   the buffer it owns; this struct never points at that buffer. */
typedef struct {
  uint32_t token;           /* token we want / are assembling / hold; 0 = none */
  uint32_t total_bytes;     /* ART_TOTAL_BYTES of the transfer in flight */
  uint32_t received_bytes;  /* contiguous bytes written to the buffer so far */
  uint8_t width;
  uint8_t height;
  uint8_t format;
  uint8_t attempts;         /* CMD_GET_ART messages spent on `token` */
  bool active;              /* the buffer holds a partial transfer */
  bool complete;            /* the buffer holds the whole image for `token` */
  bool gave_up;             /* no more requests for `token`, ever */
} ArtTransfer;

/* What a STATUS's ART_TOKEN means for the transfer state. */
typedef enum {
  ART_TOKEN_UNCHANGED = 0, /* same token (or still none): do nothing at all */
  ART_TOKEN_CLEARED = 1,   /* token went to 0: drop the image, free the buffer */
  ART_TOKEN_FETCH = 2      /* a new token: free the old image, send CMD_GET_ART */
} ArtTokenAction;

/* What a chunk did to the transfer. main.c only has to act on three of them:
   COMPLETE builds the bitmap, ABORTED and TOO_LARGE free the buffer. */
typedef enum {
  ART_CHUNK_DROPPED = 0,   /* not ours (stale token, or nothing in flight) */
  ART_CHUNK_ACCEPTED = 1,  /* stored; more bytes expected */
  ART_CHUNK_COMPLETE = 2,  /* stored; the buffer now holds the whole image */
  ART_CHUNK_ABORTED = 3,   /* gap / overrun / geometry changed: free and maybe retry */
  ART_CHUNK_TOO_LARGE = 4  /* §12.4 ERROR_ART_TOO_LARGE: refused, not truncated */
} ArtChunkResult;

/* Idle state: no token, no image, no attempts. A NULL art is a no-op. */
void art_transfer_init(ArtTransfer *art);

/* §12.2 — bytes one row of `width` pixels occupies on the wire:
   `width` for format 1, `(width + 7) / 8` for format 2. Returns 0 for a zero
   width or a format this revision does not define. */
uint32_t art_bytes_per_row(uint8_t width, uint8_t format);

/* §12.2 — the exact payload size, known before the first chunk arrives:
   `width * height` for format 1, `height * ((width + 7) / 8)` for format 2.
   Returns 0 when the geometry or the format is unusable, which the caller
   must treat as "cannot render this", not as "zero bytes". */
uint32_t art_payload_size(uint8_t width, uint8_t height, uint8_t format);

/* §12.3 — a requested edge is clamped into 1..ART_MAX_EDGE rather than
   rejected. */
uint8_t art_clamp_edge(int32_t edge);

/* §12.2 — the wire packs 1-bit rows MSB first (bit 7 = leftmost pixel) but a
   Pebble GBitmapFormat1Bit row is LSB first (bit 0 = leftmost pixel), so
   every byte is reversed on the way into the bitmap. Pure and testable here
   so the one bit of pixel twiddling in main.c is not the untested kind. */
uint8_t art_reverse_bits(uint8_t byte);

/* §12.1 — fold a STATUS's ART_TOKEN into the transfer state and say what
   main.c must do about it. An unchanged token is ART_TOKEN_UNCHANGED even
   when the last attempt failed: §12.3 forbids re-fetching until the token
   itself changes, so a permanently broken image cannot become a radio loop.
   A NULL art returns ART_TOKEN_UNCHANGED. */
ArtTokenAction art_transfer_on_status_token(ArtTransfer *art, uint32_t token);

/* §12.3 — may we put a CMD_GET_ART on the wire for the current token? Records
   the attempt and returns true, or returns false and latches `gave_up` once
   the first attempt plus ART_MAX_RETRIES retries are spent. Also false with
   no token, with the image already in hand, or after a refusal. */
bool art_transfer_request(ArtTransfer *art);

/* §12.3 — feed one chunk in. `buffer` (of `buffer_size` bytes) belongs to the
   caller; this function never allocates and never writes past buffer_size.

   In order: a chunk for another token is DROPPED before anything else is even
   looked at — that is what makes a track change mid-transfer safe. Then an
   unusable geometry, a payload over ART_MAX_BYTES, or a buffer too small to
   hold it is refused with ART_CHUNK_TOO_LARGE. Then an offset gap, a chunk
   that would overrun ART_TOTAL_BYTES, or a mid-transfer change of
   total/width/height/format aborts the transfer and resets the state so the
   caller can free. Anything else is copied in.

   After ART_CHUNK_ABORTED the caller may call art_transfer_request() again;
   the retry budget decides whether it actually gets to. */
ArtChunkResult art_transfer_receive(ArtTransfer *art, const ArtChunk *chunk,
                                    uint8_t *buffer, size_t buffer_size);

/* Give up on the current token without touching the retry budget of a future
   one: used when main.c cannot build a bitmap out of an otherwise complete
   payload. A NULL art is a no-op. */
void art_transfer_discard(ArtTransfer *art);

/* ---- protocol.md §13 — device enumeration -------------------------------- */

/* §13.3 rule 1 — the most devices the watch will ever hold. The list is a
   fixed-size array inside DeviceList, so this is a hard cap, not a hint: the
   watch app has no allocator and 24 * 32 bytes is already 768 bytes of a
   123 KB heap. A phone that discovers more reports only the first 24. */
#define DEVICE_LIST_MAX 24

/* One walk through the phone's device list (§13.1).

   The watch asks for one entry at a time and folds each reply in here. `count`
   is whatever the last reply said, so it tracks a list that grows or shrinks
   while the picker is open; `known` says which slots actually hold a name, so
   a half-walked list renders as names plus placeholders rather than as blanks
   that look like real devices with empty names. */
typedef struct {
  uint8_t count;                                   /* DEVICE_COUNT from the last reply */
  uint8_t selected;                                /* row the user is on */
  bool known[DEVICE_LIST_MAX];                     /* slot i holds a name */
  char names[DEVICE_LIST_MAX][DEVICE_NAME_MAX_BYTES];
} DeviceList;

/* Empty list, nothing known, selection at the top. A NULL list is a no-op. */
void device_list_init(DeviceList *list);

/* §13.3 — clamp an index into 0..DEVICE_LIST_MAX-1. The watch clamps what it
   *sends*; the phone separately refuses an index outside its live count, since
   only it knows what is still on the network (§13.3 rule 4). */
uint8_t device_list_clamp_index(int32_t index);

/* Fold one STATUS entry (§13.1) into the list: DEVICE_COUNT, DEVICE_INDEX and
   DEVICE_LIST_NAME. `name` is copied, truncated on a UTF-8 boundary to fit
   DEVICE_NAME_MAX_BYTES, and may be NULL for "no name in this message".

   A count smaller than the last one discards every entry past the new end
   (§13.3 rule 7) so the picker never renders a device that has gone. Returns
   true when the entry was stored, false when it was out of range and only the
   count was applied. A NULL list is false. */
bool device_list_receive(DeviceList *list, uint8_t count, uint8_t index,
                         const char *name);

/* The next index the watch should ask for, or DEVICE_LIST_NONE when the walk
   is finished. Scans upward from 0, so a list that grew mid-walk is filled in
   order and a reply that never arrived is retried on the next pass. */
#define DEVICE_LIST_NONE 0xFFu
uint8_t device_list_next_missing(const DeviceList *list);

/* The name at `index`, or NULL when that slot has no name yet. The pointer is
   into `list` and lives exactly as long as it does. */
const char *device_list_name(const DeviceList *list, uint8_t index);

/* Move the selection by `delta` rows without wrapping, and return where it
   landed. Saturates at both ends: the picker's first row is the top of the
   list, not a wrap target, so holding DOWN cannot silently loop past the end.
   A NULL or empty list stays at 0. */
uint8_t device_list_move_selection(DeviceList *list, int32_t delta);

#endif /* PROTOCOL_H */
