/*
 * protocol.c — implementation of protocol/protocol.md §7.
 *
 * Deliberately free-standing: only <stdbool.h>/<stddef.h>/<stdint.h> via
 * protocol.h. No string.h, no stdio.h, no pebble.h, no globals, no malloc.
 * The same translation unit is compiled by the Pebble ARM toolchain and by
 * the host compiler that runs watch/tests.
 */
#include "protocol.h"

/* README_ARCH.md §5.3 — the explicit UX states. */
static const char k_line_no_session[] = "Select a Cast device on phone";
static const char k_line_no_media[] = "Connected \xc2\xb7 no media"; /* U+00B7 MIDDLE DOT */
static const char k_line_playing[] = "Playing";
static const char k_line_paused[] = "Paused";
static const char k_line_buffering[] = "Buffering";
static const char k_line_unknown_state[] = "Unknown state";

/* Fallbacks for an error whose ERROR_TEXT was missing or empty (§6.4 says a
   STATUS is complete, but §6.6 says malformed input is answered, not fatal —
   so we still render something useful). */
static const char k_err_version[] = "Update phone app";
static const char k_err_command_failed[] = "Command failed";
static const char k_err_unsupported[] = "Not supported";
static const char k_err_malformed[] = "Bad message";
static const char k_err_generic[] = "Error";

static const char k_muted[] = "Muted";

/* protocol.md §7 — what a time field renders as when it is unknown. */
static const char k_time_unknown[] = "--:--";

void cast_state_init(CastState *state) {
  if (state == NULL) {
    return;
  }
  state->connected = false;
  state->playback_state = (uint8_t)PLAYBACK_IDLE;
  state->volume_percent = 0;
  state->muted = false;
  state->position_seconds = 0;
  state->duration_seconds = 0;
  state->error_code = (uint8_t)ERROR_NONE;
  for (size_t i = 0; i < (size_t)TITLE_MAX_BYTES; i++) {
    state->title[i] = '\0';
  }
  for (size_t i = 0; i < (size_t)DEVICE_NAME_MAX_BYTES; i++) {
    state->device_name[i] = '\0';
  }
  for (size_t i = 0; i < (size_t)ERROR_TEXT_MAX_BYTES; i++) {
    state->error_text[i] = '\0';
  }
}

/* A UTF-8 continuation byte is 10xxxxxx. Lead bytes and ASCII are not. */
static bool is_utf8_continuation(char c) {
  return ((unsigned char)c & 0xC0u) == 0x80u;
}

size_t protocol_copy_utf8(char *dst, size_t dst_size, const char *src) {
  if (dst == NULL || dst_size == 0) {
    return 0;
  }
  if (src == NULL) {
    dst[0] = '\0';
    return 0;
  }

  const size_t budget = dst_size - 1; /* bytes available for content */
  size_t len = 0;
  while (len < budget && src[len] != '\0') {
    len++;
  }

  if (src[len] != '\0') {
    /* We stopped short of the end, so src[len] is the first dropped byte. If
       it is a continuation byte we are standing in the middle of a code point;
       walk back to the lead byte and drop the whole sequence. A well-formed
       code point is at most 4 bytes, so at most 3 steps are ever needed; the
       bound also keeps malformed input from walking the whole string. */
    size_t steps = 0;
    while (len > 0 && steps < 4 && is_utf8_continuation(src[len])) {
      len--;
      steps++;
    }
  }

  for (size_t i = 0; i < len; i++) {
    dst[i] = src[i];
  }
  dst[len] = '\0';
  return len;
}

uint8_t protocol_clamp_volume(int32_t percent) {
  if (percent < 0) {
    return 0;
  }
  if (percent > PROTOCOL_VOLUME_MAX) {
    return (uint8_t)PROTOCOL_VOLUME_MAX;
  }
  return (uint8_t)percent;
}

int32_t protocol_clamp_volume_delta(int32_t delta) {
  if (delta < -PROTOCOL_VOLUME_DELTA_LIMIT) {
    return -PROTOCOL_VOLUME_DELTA_LIMIT;
  }
  if (delta > PROTOCOL_VOLUME_DELTA_LIMIT) {
    return PROTOCOL_VOLUME_DELTA_LIMIT;
  }
  return delta;
}

int32_t protocol_clamp_seek_delta(int32_t delta) {
  if (delta < -PROTOCOL_SEEK_DELTA_LIMIT) {
    return -PROTOCOL_SEEK_DELTA_LIMIT;
  }
  if (delta > PROTOCOL_SEEK_DELTA_LIMIT) {
    return PROTOCOL_SEEK_DELTA_LIMIT;
  }
  return delta;
}

uint32_t protocol_extrapolate_position(const CastState *state,
                                       uint32_t elapsed_seconds) {
  if (state == NULL) {
    return 0u;
  }

  const uint32_t base = state->position_seconds;

  /* protocol.md §6.3: the watch renders what a STATUS told it. Advancing the
     clock while paused, buffering or idle would be inventing state, so every
     non-playing state hands back the confirmed value untouched. */
  if (state->playback_state != (uint8_t)PLAYBACK_PLAYING) {
    return base;
  }

  uint32_t advanced = base + elapsed_seconds;
  if (advanced < base) {
    advanced = 0xFFFFFFFFu; /* unsigned wrap: saturate instead */
  }

  /* duration_seconds == 0 is live or unknown (§1), so there is nothing to
     saturate against and the clock just keeps counting up. */
  if (state->duration_seconds != 0u && advanced > state->duration_seconds) {
    return state->duration_seconds;
  }
  return advanced;
}

/* Write `value` in decimal, no padding, no leading zero except for 0 itself.
   Returns the number of bytes written. UINT32_MAX is 10 digits. */
static size_t write_decimal(char *dst, uint32_t value) {
  if (value == 0u) {
    dst[0] = '0';
    return 1;
  }
  char reversed[10];
  size_t digits = 0;
  while (value > 0u && digits < sizeof(reversed)) {
    reversed[digits++] = (char)('0' + (char)(value % 10u));
    value /= 10u;
  }
  for (size_t i = 0; i < digits; i++) {
    dst[i] = reversed[digits - 1u - i];
  }
  return digits;
}

static size_t write_two_digits(char *dst, uint32_t value) {
  dst[0] = (char)('0' + (char)((value / 10u) % 10u));
  dst[1] = (char)('0' + (char)(value % 10u));
  return 2;
}

void protocol_format_time(uint32_t seconds, char *out, size_t out_size) {
  if (out == NULL || out_size == 0) {
    return;
  }
  if (seconds == PROTOCOL_TIME_UNKNOWN) {
    (void)protocol_copy_utf8(out, out_size, k_time_unknown);
    return;
  }

  /* Worst case is UINT32_MAX - 1: "1193046:02:02" — 13 bytes plus the NUL. */
  char buffer[20];
  const uint32_t hours = seconds / 3600u;
  const uint32_t minutes = (seconds / 60u) % 60u;
  const uint32_t secs = seconds % 60u;

  size_t n = 0;
  if (hours > 0u) {
    n += write_decimal(buffer + n, hours);
    buffer[n++] = ':';
    n += write_two_digits(buffer + n, minutes);
  } else {
    n += write_decimal(buffer + n, minutes);
  }
  buffer[n++] = ':';
  n += write_two_digits(buffer + n, secs);
  buffer[n] = '\0';

  (void)protocol_copy_utf8(out, out_size, buffer);
}

bool protocol_is_known_playback_state(uint8_t value) {
  return value <= (uint8_t)PLAYBACK_UNKNOWN;
}

static const char *error_fallback_line(uint8_t error_code) {
  switch (error_code) {
    case (uint8_t)ERROR_VERSION_MISMATCH:
      return k_err_version;
    case (uint8_t)ERROR_NO_SESSION:
      return k_line_no_session;
    case (uint8_t)ERROR_NO_MEDIA:
      return k_line_no_media;
    case (uint8_t)ERROR_COMMAND_FAILED:
      return k_err_command_failed;
    case (uint8_t)ERROR_UNSUPPORTED:
      return k_err_unsupported;
    case (uint8_t)ERROR_MALFORMED:
      return k_err_malformed;
    default:
      return k_err_generic;
  }
}

const char *protocol_status_line(const CastState *state) {
  if (state == NULL) {
    return k_line_unknown_state;
  }

  /* 1. An error outranks everything: the phone told us what to say. */
  if (state->error_code != (uint8_t)ERROR_NONE) {
    if (state->error_text[0] != '\0') {
      return state->error_text;
    }
    return error_fallback_line(state->error_code);
  }

  /* 2. No Cast session — the user has to act on the phone. */
  if (!state->connected) {
    return k_line_no_session;
  }

  /* 3. Confirmed playback state. */
  switch (state->playback_state) {
    case (uint8_t)PLAYBACK_IDLE:
      return k_line_no_media;
    case (uint8_t)PLAYBACK_PLAYING:
      return k_line_playing;
    case (uint8_t)PLAYBACK_PAUSED:
      return k_line_paused;
    case (uint8_t)PLAYBACK_BUFFERING:
      return k_line_buffering;
    case (uint8_t)PLAYBACK_UNKNOWN:
    default:
      /* §4: UNKNOWN — and anything this revision does not model — is a
         display state, not an error. */
      return k_line_unknown_state;
  }
}

void protocol_volume_line(const CastState *state, char *out, size_t out_size) {
  if (out == NULL || out_size == 0) {
    return;
  }
  if (state == NULL) {
    out[0] = '\0';
    return;
  }
  if (state->muted) {
    (void)protocol_copy_utf8(out, out_size, k_muted);
    return;
  }

  /* "Volume " (7) + at most 3 digits + '%' + NUL = 12 bytes. */
  char buffer[16];
  size_t n = 0;
  const char *prefix = "Volume ";
  while (*prefix != '\0') {
    buffer[n++] = *prefix++;
  }

  const uint8_t volume = protocol_clamp_volume((int32_t)state->volume_percent);
  if (volume >= 100) {
    buffer[n++] = '1';
    buffer[n++] = '0';
    buffer[n++] = '0';
  } else if (volume >= 10) {
    buffer[n++] = (char)('0' + (volume / 10));
    buffer[n++] = (char)('0' + (volume % 10));
  } else {
    buffer[n++] = (char)('0' + volume);
  }
  buffer[n++] = '%';
  buffer[n] = '\0';

  (void)protocol_copy_utf8(out, out_size, buffer);
}

uint32_t protocol_next_request_id(uint32_t current) {
  if (current >= 0xFFFFFFFFu) {
    return 1u;
  }
  return current + 1u;
}

/* ===================================================================== */
/* protocol.md §12 — album art reassembly.                               */
/*                                                                       */
/* Still pure: no malloc, no string.h, no globals. The buffer belongs to  */
/* main.c and arrives as an argument, so the whole state machine can be   */
/* driven from the host test binary with a plain array.                   */
/* ===================================================================== */

void art_transfer_init(ArtTransfer *art) {
  if (art == NULL) {
    return;
  }
  art->token = 0u;
  art->total_bytes = 0u;
  art->received_bytes = 0u;
  art->width = 0u;
  art->height = 0u;
  art->format = (uint8_t)ART_FORMAT_NONE;
  art->attempts = 0u;
  art->active = false;
  art->complete = false;
  art->gave_up = false;
}

/* Forget the payload but keep the token and the retry budget: an abort must
   not hand the same token a fresh set of retries. */
static void art_reset_payload(ArtTransfer *art) {
  art->total_bytes = 0u;
  art->received_bytes = 0u;
  art->width = 0u;
  art->height = 0u;
  art->format = (uint8_t)ART_FORMAT_NONE;
  art->active = false;
  art->complete = false;
}

uint32_t art_bytes_per_row(uint8_t width, uint8_t format) {
  if (width == 0u) {
    return 0u;
  }
  switch (format) {
    case (uint8_t)ART_FORMAT_COLOR_8BIT:
      return (uint32_t)width;
    case (uint8_t)ART_FORMAT_BW_1BIT:
      /* §12.2: each row padded to a whole byte. */
      return ((uint32_t)width + 7u) / 8u;
    default:
      return 0u;
  }
}

uint32_t art_payload_size(uint8_t width, uint8_t height, uint8_t format) {
  if (height == 0u) {
    return 0u;
  }
  const uint32_t row = art_bytes_per_row(width, format);
  if (row == 0u) {
    return 0u;
  }
  /* width and height are uint8_t, so the largest product is 255 * 255 =
     65025 and the multiplication cannot overflow a uint32_t. */
  return row * (uint32_t)height;
}

uint8_t art_clamp_edge(int32_t edge) {
  if (edge < 1) {
    return 1u;
  }
  if (edge > ART_MAX_EDGE) {
    return (uint8_t)ART_MAX_EDGE;
  }
  return (uint8_t)edge;
}

uint8_t art_reverse_bits(uint8_t byte) {
  uint8_t out = 0u;
  for (uint8_t i = 0u; i < 8u; i++) {
    out = (uint8_t)((out << 1) | (uint8_t)((byte >> i) & 1u));
  }
  return out;
}

ArtTokenAction art_transfer_on_status_token(ArtTransfer *art, uint32_t token) {
  if (art == NULL) {
    return ART_TOKEN_UNCHANGED;
  }

  if (token == art->token) {
    /* §12.1/§12.3: equal token — nothing to do, whether we already hold the
       image, are still assembling it, or gave up on it. This is the clause
       that stops a pause or a volume change from re-fetching, and the one
       that stops a permanently failing image from looping forever. */
    return ART_TOKEN_UNCHANGED;
  }

  if (token == 0u) {
    /* §12.1: 0 means "no artwork for this media". Drop what we hold. */
    art_transfer_init(art);
    return ART_TOKEN_CLEARED;
  }

  /* A different, non-zero token: a new image, and a fresh retry budget. */
  art_transfer_init(art);
  art->token = token;
  return ART_TOKEN_FETCH;
}

bool art_transfer_request(ArtTransfer *art) {
  if (art == NULL || art->token == 0u) {
    return false;
  }
  if (art->complete) {
    return false; /* §12.1: never re-fetch an image we already have. */
  }
  if (art->gave_up) {
    return false;
  }
  if (art->attempts >= (uint8_t)ART_MAX_ATTEMPTS) {
    art->gave_up = true;
    return false;
  }
  art->attempts++;
  return true;
}

void art_transfer_discard(ArtTransfer *art) {
  if (art == NULL) {
    return;
  }
  art_reset_payload(art);
  art->gave_up = true;
}

ArtChunkResult art_transfer_receive(ArtTransfer *art, const ArtChunk *chunk,
                                    uint8_t *buffer, size_t buffer_size) {
  if (art == NULL || chunk == NULL) {
    return ART_CHUNK_DROPPED;
  }

  /* ------------------------------------------------------------------ 1.
     §12.3, first rule and first check: "a chunk whose ART_TOKEN is not the
     token the watch is currently assembling is dropped". It is deliberately
     ahead of every size and offset check, so a chunk left over from the
     previous track cannot abort the transfer that replaced it — that is the
     whole point of the rule. */
  if (chunk->token == 0u || chunk->token != art->token) {
    return ART_CHUNK_DROPPED;
  }

  /* Already rendered, or already given up on: further chunks are noise. */
  if (art->complete || art->gave_up) {
    return ART_CHUNK_DROPPED;
  }

  /* ------------------------------------------------------------------ 2.
     §12.2: the exact size is a function of the geometry, so it is known
     before a single byte is stored. An unusable geometry is not a transfer
     we can ever finish. */
  const uint32_t expected = art_payload_size(chunk->width, chunk->height,
                                             chunk->format);
  if (expected == 0u) {
    art_reset_payload(art);
    return ART_CHUNK_ABORTED;
  }

  /* §12.3/§12.4: too big is refused outright — never truncated, and never
     allocated for. */
  if (expected > (uint32_t)ART_MAX_BYTES ||
      chunk->total_bytes > (uint32_t)ART_MAX_BYTES) {
    art_reset_payload(art);
    art->gave_up = true; /* the size will not change; retrying is pointless */
    return ART_CHUNK_TOO_LARGE;
  }

  /* The declared total must agree with the geometry, or one of the two is
     lying and we cannot know when the image is finished. */
  if (chunk->total_bytes != expected) {
    art_reset_payload(art);
    return ART_CHUNK_ABORTED;
  }

  /* ------------------------------------------------------------------ 3.
     §12.3: a change of ART_TOTAL_BYTES / ART_WIDTH / ART_HEIGHT mid-transfer
     aborts. Format is in the list too: it determines the layout of every
     byte already stored. Checked before the buffer-capacity test below so
     that a geometry change is always reported as the abort it is, whichever
     direction the size moved in. */
  if (art->active &&
      (chunk->total_bytes != art->total_bytes || chunk->width != art->width ||
       chunk->height != art->height || chunk->format != art->format)) {
    art_reset_payload(art);
    return ART_CHUNK_ABORTED;
  }

  /* A buffer the caller could not provide counts as the same refusal as an
     oversized payload: we will not store a partial image. */
  if (buffer == NULL || (uint32_t)buffer_size < expected) {
    art_reset_payload(art);
    art->gave_up = true;
    return ART_CHUNK_TOO_LARGE;
  }

  if (!art->active) {
    /* §12.1 step 4: chunks arrive in ascending offset order, so a transfer
       that does not start at 0 has already lost bytes. */
    if (chunk->offset != 0u) {
      return ART_CHUNK_ABORTED;
    }
    art->total_bytes = chunk->total_bytes;
    art->width = chunk->width;
    art->height = chunk->height;
    art->format = chunk->format;
    art->received_bytes = 0u;
    art->active = true;
  }

  /* ------------------------------------------------------------------ 4. */
  if (chunk->data == NULL || chunk->length == 0u) {
    art_reset_payload(art);
    return ART_CHUNK_ABORTED;
  }

  /* §12.3: a gap in ART_OFFSET aborts. Contiguity is the whole invariant —
     received_bytes is both "how much we have" and "where the next chunk must
     start", which is only true while there are no holes. A re-sent chunk
     (offset < received) is a hole in the other direction and aborts too. */
  if (chunk->offset != art->received_bytes) {
    art_reset_payload(art);
    return ART_CHUNK_ABORTED;
  }

  /* §12.3: a chunk that would overrun ART_TOTAL_BYTES is rejected. Written
     as a subtraction so the sum cannot wrap. */
  if (chunk->length > art->total_bytes - chunk->offset) {
    art_reset_payload(art);
    return ART_CHUNK_ABORTED;
  }

  for (uint32_t i = 0u; i < chunk->length; i++) {
    buffer[chunk->offset + i] = chunk->data[i];
  }
  art->received_bytes += chunk->length;

  if (art->received_bytes == art->total_bytes) {
    art->active = false;
    art->complete = true;
    return ART_CHUNK_COMPLETE;
  }
  return ART_CHUNK_ACCEPTED;
}

/* ---- protocol.md §13 — device enumeration --------------------------------
 *
 * All of this is list bookkeeping, which is exactly the kind of thing that
 * looks obviously right and is not: the count moves under the walk, entries
 * arrive out of order, and a shrinking list has to drop names it already
 * holds. Keeping it here — pure, no pebble.h — is what lets the awkward cases
 * be tests instead of a picker screen that renders a device that is gone.
 */

void device_list_init(DeviceList *list) {
  if (list == NULL) {
    return;
  }
  list->count = 0;
  list->selected = 0;
  for (size_t i = 0; i < DEVICE_LIST_MAX; i++) {
    list->known[i] = false;
    list->names[i][0] = '\0';
  }
}

uint8_t device_list_clamp_index(int32_t index) {
  if (index <= 0) {
    return 0;
  }
  if (index >= (int32_t)DEVICE_LIST_MAX) {
    return (uint8_t)(DEVICE_LIST_MAX - 1);
  }
  return (uint8_t)index;
}

bool device_list_receive(DeviceList *list, uint8_t count, uint8_t index,
                         const char *name) {
  if (list == NULL) {
    return false;
  }

  /* §13.3 rule 1 — the phone should already have capped this, but the watch
     sizes a fixed array from it, so it is clamped here rather than trusted. */
  uint8_t capped = count > DEVICE_LIST_MAX ? (uint8_t)DEVICE_LIST_MAX : count;

  /* §13.3 rule 7 — a shrinking count is authoritative. Everything at or past
     the new end is forgotten now, so nothing can render a stale name later. */
  if (capped < list->count) {
    for (size_t i = capped; i < DEVICE_LIST_MAX; i++) {
      list->known[i] = false;
      list->names[i][0] = '\0';
    }
  }
  list->count = capped;

  /* Keep the selection inside the list it now describes. */
  if (list->count == 0) {
    list->selected = 0;
  } else if (list->selected >= list->count) {
    list->selected = (uint8_t)(list->count - 1);
  }

  if (index >= list->count) {
    return false;
  }
  if (name == NULL) {
    return false;
  }

  protocol_copy_utf8(list->names[index], DEVICE_NAME_MAX_BYTES, name);
  list->known[index] = true;
  return true;
}

uint8_t device_list_next_missing(const DeviceList *list) {
  if (list == NULL) {
    return DEVICE_LIST_NONE;
  }
  for (uint8_t i = 0; i < list->count; i++) {
    if (!list->known[i]) {
      return i;
    }
  }
  return DEVICE_LIST_NONE;
}

const char *device_list_name(const DeviceList *list, uint8_t index) {
  if (list == NULL || index >= list->count || !list->known[index]) {
    return NULL;
  }
  return list->names[index];
}

uint8_t device_list_move_selection(DeviceList *list, int32_t delta) {
  if (list == NULL) {
    return 0;
  }
  if (list->count == 0) {
    list->selected = 0;
    return 0;
  }

  /* Saturating, not wrapping. Done in int32_t so a big delta cannot overflow
     the uint8_t on the way to being clamped. */
  int32_t target = (int32_t)list->selected + delta;
  if (target < 0) {
    target = 0;
  }
  if (target > (int32_t)list->count - 1) {
    target = (int32_t)list->count - 1;
  }
  list->selected = (uint8_t)target;
  return list->selected;
}
