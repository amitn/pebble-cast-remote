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
