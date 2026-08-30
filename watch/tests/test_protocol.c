/*
 * test_protocol.c — host unit tests for watch/src/c/protocol.c.
 *
 * Covers every row marked "C" in protocol/protocol.md §10:
 *   - missing tuple / missing key tolerated  (NULL and empty inputs)
 *   - unknown key ignored                    (key set is exactly §1)
 *   - state mapping incl. unknown -> UNKNOWN
 *   - volume clamped at 0 and 100
 *   - volume delta clamped to +/-20
 *   - UTF-8 truncation never splits a code point
 *   - status line precedence (error > disconnected > state)
 *   - request ID wraps to 1, never 0
 *   - seek delta clamped to +/-300
 *   - position extrapolates only while playing
 *   - extrapolated position saturates at duration (and does not, when the
 *     duration is 0 — live or unknown)
 *   - time formatting, incl. the hours case and unknown
 *   - UUID matches protocol.md (and watch/package.json, when the path is
 *     supplied via -DWATCH_PACKAGE_JSON)
 *
 * Build and run with scripts/test-watch.
 */
#define TEST_HARNESS_DEFINE_GLOBALS
#include "test_harness.h"

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "protocol.h"

/* The literal from protocol.md §0. Spelled out here on purpose: this test is
   the tripwire for drift, so it must not read the constant it is checking. */
#define EXPECTED_UUID "0ebdd2a5-36fa-46c8-9bb5-f398e486a1be"
#define EXPECTED_PACKAGE "com.example.pebblecast"

/* README_ARCH.md §5.3 lines, byte-for-byte. "Connected \xc2\xb7 no media"
   uses U+00B7 MIDDLE DOT. */
#define LINE_NO_SESSION "Select a Cast device on phone"
#define LINE_NO_MEDIA "Connected \xc2\xb7 no media"

/* ------------------------------------------------------------- utilities */

/* A strict UTF-8 validator, so "never splits a code point" is asserted
   directly rather than by comparing against a hand-computed byte count. */
static bool is_valid_utf8(const char *s) {
  const unsigned char *p = (const unsigned char *)s;
  while (*p != 0u) {
    const unsigned char lead = *p++;
    size_t continuation_bytes;
    if (lead < 0x80u) {
      continuation_bytes = 0;
    } else if ((lead & 0xE0u) == 0xC0u) {
      continuation_bytes = 1;
    } else if ((lead & 0xF0u) == 0xE0u) {
      continuation_bytes = 2;
    } else if ((lead & 0xF8u) == 0xF0u) {
      continuation_bytes = 3;
    } else {
      return false; /* a stray continuation byte or an invalid lead */
    }
    for (size_t i = 0; i < continuation_bytes; i++) {
      if ((*p & 0xC0u) != 0x80u) {
        return false; /* includes hitting the NUL mid-sequence */
      }
      p++;
    }
  }
  return true;
}

static bool key_is_defined(uint32_t key) {
  static const uint32_t defined_keys[] = {
      (uint32_t)KEY_PROTOCOL_VERSION,  (uint32_t)KEY_MESSAGE_TYPE,
      (uint32_t)KEY_REQUEST_ID,        (uint32_t)KEY_COMMAND,
      (uint32_t)KEY_ARGUMENT,          (uint32_t)KEY_CAST_CONNECTED,
      (uint32_t)KEY_PLAYBACK_STATE,    (uint32_t)KEY_VOLUME_PERCENT,
      (uint32_t)KEY_MUTED,             (uint32_t)KEY_TITLE,
      (uint32_t)KEY_POSITION_SECONDS,  (uint32_t)KEY_DURATION_SECONDS,
      (uint32_t)KEY_DEVICE_NAME,       (uint32_t)KEY_ERROR_CODE,
      (uint32_t)KEY_ERROR_TEXT};
  for (size_t i = 0; i < sizeof(defined_keys) / sizeof(defined_keys[0]); i++) {
    if (defined_keys[i] == key) {
      return true;
    }
  }
  return false;
}

/* ------------------------------------------------------------- §0 identity */

static void test_identity_constants(void) {
  TEST_STR_EQ(PROTOCOL_APP_UUID, EXPECTED_UUID);
  TEST_EQ(strlen(PROTOCOL_APP_UUID), 36);
  TEST_STR_EQ(PROTOCOL_ANDROID_PACKAGE, EXPECTED_PACKAGE);
  TEST_EQ(PROTOCOL_VERSION_VALUE, 1);
  TEST_EQ(TITLE_MAX_BYTES, 60);
  TEST_EQ(DEVICE_NAME_MAX_BYTES, 32);
  TEST_EQ(ERROR_TEXT_MAX_BYTES, 48);
}

/* Reads the real manifest so a UUID edit in one file and not the other fails
   here rather than silently shipping a no-op app. scripts/test-watch passes
   the path; without it the check is skipped. */
static void test_uuid_matches_manifest(void) {
#ifdef WATCH_PACKAGE_JSON
  FILE *file = fopen(WATCH_PACKAGE_JSON, "rb");
  if (!TEST_TRUE(file != NULL)) {
    return;
  }
  static char manifest[65536];
  const size_t read_bytes = fread(manifest, 1, sizeof(manifest) - 1, file);
  fclose(file);
  manifest[read_bytes] = '\0';
  TEST_TRUE(strstr(manifest, EXPECTED_UUID) != NULL);
  TEST_TRUE(strstr(manifest, EXPECTED_PACKAGE) != NULL);
#else
  printf("    (skipped: WATCH_PACKAGE_JSON not defined)\n");
#endif
}

/* ----------------------------------------------------------- §1..§5 tables */

static void test_key_values(void) {
  TEST_EQ(KEY_PROTOCOL_VERSION, 0);
  TEST_EQ(KEY_MESSAGE_TYPE, 1);
  TEST_EQ(KEY_REQUEST_ID, 2);
  TEST_EQ(KEY_COMMAND, 3);
  TEST_EQ(KEY_ARGUMENT, 4);
  TEST_EQ(KEY_CAST_CONNECTED, 10);
  TEST_EQ(KEY_PLAYBACK_STATE, 11);
  TEST_EQ(KEY_VOLUME_PERCENT, 12);
  TEST_EQ(KEY_MUTED, 13);
  TEST_EQ(KEY_TITLE, 14);
  TEST_EQ(KEY_POSITION_SECONDS, 15);
  TEST_EQ(KEY_DURATION_SECONDS, 16);
  TEST_EQ(KEY_DEVICE_NAME, 17);
  TEST_EQ(KEY_ERROR_CODE, 20);
  TEST_EQ(KEY_ERROR_TEXT, 21);
}

/* §1: "Keys 5-9, 18-19, and 22+ are reserved. A receiver ignores unknown
   keys." The watch ignores a key by never looking it up, so the assertion
   available to a pure-C test is that no reserved key is claimed. */
static void test_reserved_keys_unclaimed(void) {
  for (uint32_t key = 5; key <= 9; key++) {
    TEST_FALSE(key_is_defined(key));
  }
  TEST_FALSE(key_is_defined(18));
  TEST_FALSE(key_is_defined(19));
  for (uint32_t key = 22; key <= 64; key++) {
    TEST_FALSE(key_is_defined(key));
  }
  /* And every documented key really is claimed. */
  TEST_TRUE(key_is_defined(0));
  TEST_TRUE(key_is_defined(4));
  TEST_TRUE(key_is_defined(10));
  TEST_TRUE(key_is_defined(21));
}

static void test_message_type_values(void) {
  TEST_EQ(MSG_COMMAND, 1);
  TEST_EQ(MSG_STATUS, 2);
  TEST_EQ(MSG_ACK, 3);
  TEST_EQ(MSG_ERROR, 4);
}

static void test_command_values(void) {
  TEST_EQ(CMD_GET_STATUS, 1);
  TEST_EQ(CMD_TOGGLE_PLAY_PAUSE, 2);
  TEST_EQ(CMD_VOLUME_DELTA, 3);
  TEST_EQ(CMD_TOGGLE_MUTE, 4);
  TEST_EQ(CMD_SEEK_DELTA, 5);
  TEST_EQ(PROTOCOL_VOLUME_STEP, 5);
  TEST_EQ(PROTOCOL_VOLUME_DELTA_LIMIT, 20);
  /* §3: "Sender emits +/-30; receiver clamps to [-300, +300]". */
  TEST_EQ(PROTOCOL_SEEK_STEP, 30);
  TEST_EQ(PROTOCOL_SEEK_DELTA_LIMIT, 300);
}

static void test_playback_state_values(void) {
  TEST_EQ(PLAYBACK_IDLE, 0);
  TEST_EQ(PLAYBACK_PLAYING, 1);
  TEST_EQ(PLAYBACK_PAUSED, 2);
  TEST_EQ(PLAYBACK_BUFFERING, 3);
  TEST_EQ(PLAYBACK_UNKNOWN, 4);
}

static void test_error_code_values(void) {
  TEST_EQ(ERROR_NONE, 0);
  TEST_EQ(ERROR_VERSION_MISMATCH, 1);
  TEST_EQ(ERROR_NO_SESSION, 2);
  TEST_EQ(ERROR_NO_MEDIA, 3);
  TEST_EQ(ERROR_COMMAND_FAILED, 4);
  TEST_EQ(ERROR_UNSUPPORTED, 5);
  TEST_EQ(ERROR_MALFORMED, 6);
}

/* ------------------------------------------------------------ cast_state */

static void test_cast_state_init(void) {
  CastState state;
  /* Poison the struct so init() has something to clear. */
  memset(&state, 0x5A, sizeof(state));
  cast_state_init(&state);

  TEST_FALSE(state.connected);
  TEST_EQ(state.playback_state, PLAYBACK_IDLE);
  TEST_EQ(state.volume_percent, 0);
  TEST_FALSE(state.muted);
  TEST_EQ(state.position_seconds, 0);
  TEST_EQ(state.duration_seconds, 0);
  TEST_EQ(state.error_code, ERROR_NONE);

  static const char zeros[TITLE_MAX_BYTES] = {0};
  TEST_MEM_EQ(state.title, zeros, TITLE_MAX_BYTES);
  TEST_MEM_EQ(state.device_name, zeros, DEVICE_NAME_MAX_BYTES);
  TEST_MEM_EQ(state.error_text, zeros, ERROR_TEXT_MAX_BYTES);

  cast_state_init(NULL); /* must not crash */
  TEST_TRUE(true);
}

/* -------------------------------------------------------- protocol_copy_utf8 */

static void test_copy_utf8_basic(void) {
  char dst[16];

  memset(dst, 'Z', sizeof(dst));
  TEST_EQ(protocol_copy_utf8(dst, sizeof(dst), "hello"), 5);
  TEST_STR_EQ(dst, "hello");

  /* Exact fit: 5 bytes of content plus the NUL. */
  char tight[6];
  TEST_EQ(protocol_copy_utf8(tight, sizeof(tight), "hello"), 5);
  TEST_STR_EQ(tight, "hello");

  /* One byte short: the last character is dropped, never the NUL. */
  char snug[5];
  TEST_EQ(protocol_copy_utf8(snug, sizeof(snug), "hello"), 4);
  TEST_STR_EQ(snug, "hell");

  /* Empty string. */
  TEST_EQ(protocol_copy_utf8(dst, sizeof(dst), ""), 0);
  TEST_STR_EQ(dst, "");

  /* Room for the NUL only. */
  char one[1] = {'Z'};
  TEST_EQ(protocol_copy_utf8(one, sizeof(one), "hello"), 0);
  TEST_EQ(one[0], '\0');
}

/* protocol.md §10 "missing tuple / missing key tolerated": on the C side a
   missing string tuple reaches protocol_copy_utf8() as NULL. */
static void test_copy_utf8_missing_and_empty(void) {
  char dst[16];

  memset(dst, 'Z', sizeof(dst));
  TEST_EQ(protocol_copy_utf8(dst, sizeof(dst), NULL), 0);
  TEST_STR_EQ(dst, "");

  /* A zero-sized destination writes nothing at all. */
  char untouched[2] = {'Q', 'Q'};
  TEST_EQ(protocol_copy_utf8(untouched, 0, "hello"), 0);
  TEST_EQ(untouched[0], 'Q');

  /* A NULL destination is a no-op, not a crash. */
  TEST_EQ(protocol_copy_utf8(NULL, 16, "hello"), 0);
}

static void test_copy_utf8_two_byte_boundary(void) {
  /* "ab" U+00E9 "c" = 'a','b',0xC3,0xA9,'c' */
  static const char src[] = {'a', 'b', (char)0xC3, (char)0xA9, 'c', '\0'};
  char dst[8];

  /* Everything fits (5 content bytes + NUL). */
  TEST_EQ(protocol_copy_utf8(dst, 6, src), 5);
  TEST_TRUE(is_valid_utf8(dst));

  /* Budget 4: the two-byte sequence ends exactly at the budget, so it stays. */
  TEST_EQ(protocol_copy_utf8(dst, 5, src), 4);
  TEST_TRUE(is_valid_utf8(dst));
  TEST_EQ((unsigned char)dst[2], 0xC3u);
  TEST_EQ((unsigned char)dst[3], 0xA9u);

  /* Budget 3 would split the sequence, so the whole code point goes. */
  TEST_EQ(protocol_copy_utf8(dst, 4, src), 2);
  TEST_STR_EQ(dst, "ab");
  TEST_TRUE(is_valid_utf8(dst));

  /* Budget 2: nothing to walk back over. */
  TEST_EQ(protocol_copy_utf8(dst, 3, src), 2);
  TEST_STR_EQ(dst, "ab");
}

static void test_copy_utf8_three_byte_boundary(void) {
  /* "abc" U+20AC "xyz" = 'a','b','c',0xE2,0x82,0xAC,'x','y','z' */
  static const char src[] = {'a',        'b',        'c',  (char)0xE2,
                             (char)0x82, (char)0xAC, 'x',  'y',
                             'z',        '\0'};
  char dst[16];

  /* Budget 6: the sequence ends at byte 5, so it survives whole. */
  TEST_EQ(protocol_copy_utf8(dst, 7, src), 6);
  TEST_TRUE(is_valid_utf8(dst));
  TEST_EQ((unsigned char)dst[5], 0xACu);

  /* Budget 5 splits after two of three bytes. */
  TEST_EQ(protocol_copy_utf8(dst, 6, src), 3);
  TEST_STR_EQ(dst, "abc");
  TEST_TRUE(is_valid_utf8(dst));

  /* Budget 4 splits after one of three bytes. */
  TEST_EQ(protocol_copy_utf8(dst, 5, src), 3);
  TEST_STR_EQ(dst, "abc");
  TEST_TRUE(is_valid_utf8(dst));

  /* Budget 3 lands exactly on the lead byte. */
  TEST_EQ(protocol_copy_utf8(dst, 4, src), 3);
  TEST_STR_EQ(dst, "abc");
}

static void test_copy_utf8_four_byte_boundary(void) {
  /* "ab" U+1D11E "z" = 'a','b',0xF0,0x9D,0x84,0x9E,'z' */
  static const char src[] = {'a',        'b',        (char)0xF0, (char)0x9D,
                             (char)0x84, (char)0x9E, 'z',        '\0'};
  char dst[16];

  /* Budget 6: the whole four-byte sequence fits. */
  TEST_EQ(protocol_copy_utf8(dst, 7, src), 6);
  TEST_TRUE(is_valid_utf8(dst));
  TEST_EQ((unsigned char)dst[5], 0x9Eu);

  /* Every partial budget drops the entire code point (3 walk-back steps). */
  TEST_EQ(protocol_copy_utf8(dst, 6, src), 2);
  TEST_STR_EQ(dst, "ab");
  TEST_TRUE(is_valid_utf8(dst));

  TEST_EQ(protocol_copy_utf8(dst, 5, src), 2);
  TEST_STR_EQ(dst, "ab");

  TEST_EQ(protocol_copy_utf8(dst, 4, src), 2);
  TEST_STR_EQ(dst, "ab");

  TEST_EQ(protocol_copy_utf8(dst, 3, src), 2);
  TEST_STR_EQ(dst, "ab");
}

/* The case that actually bites in production: a title whose multi-byte
   character straddles TITLE_MAX_BYTES. */
static void test_copy_utf8_at_title_limit(void) {
  char src[128];
  char dst[TITLE_MAX_BYTES];
  size_t written;

  /* 58 ASCII bytes, then a two-byte code point occupying indices 58 and 59.
     The budget is TITLE_MAX_BYTES - 1 == 59, so a naive copy would keep the
     lead byte and drop the continuation byte. */
  memset(src, 'a', sizeof(src));
  src[58] = (char)0xC3;
  src[59] = (char)0xA9;
  src[60] = 'b';
  src[61] = '\0';

  written = protocol_copy_utf8(dst, sizeof(dst), src);
  TEST_EQ(written, 58);
  TEST_TRUE(is_valid_utf8(dst));
  TEST_EQ(dst[58], '\0');
  TEST_EQ((unsigned char)dst[57], (unsigned char)'a');

  /* 57 ASCII bytes then a three-byte code point at 57..59: also dropped
     whole, leaving 57 bytes. */
  memset(src, 'a', sizeof(src));
  src[57] = (char)0xE2;
  src[58] = (char)0x82;
  src[59] = (char)0xAC;
  src[60] = 'b';
  src[61] = '\0';

  written = protocol_copy_utf8(dst, sizeof(dst), src);
  TEST_EQ(written, 57);
  TEST_TRUE(is_valid_utf8(dst));
  TEST_EQ(dst[57], '\0');

  /* A three-byte code point ending exactly at the budget survives: bytes
     56..58 plus 'a' at 0..55 is 59 bytes. */
  memset(src, 'a', sizeof(src));
  src[56] = (char)0xE2;
  src[57] = (char)0x82;
  src[58] = (char)0xAC;
  src[59] = 'b';
  src[60] = '\0';

  written = protocol_copy_utf8(dst, sizeof(dst), src);
  TEST_EQ(written, 59);
  TEST_TRUE(is_valid_utf8(dst));
  TEST_EQ(dst[59], '\0');
}

static void test_copy_utf8_at_other_limits(void) {
  char src[64];
  size_t written;

  /* DEVICE_NAME_MAX_BYTES == 32, so the budget is 31. */
  char device[DEVICE_NAME_MAX_BYTES];
  memset(src, 'd', sizeof(src));
  src[30] = (char)0xC3;
  src[31] = (char)0xA9;
  src[32] = '\0';
  written = protocol_copy_utf8(device, sizeof(device), src);
  TEST_EQ(written, 30);
  TEST_TRUE(is_valid_utf8(device));

  /* ERROR_TEXT_MAX_BYTES == 48, so the budget is 47. */
  char error_text[ERROR_TEXT_MAX_BYTES];
  memset(src, 'e', sizeof(src));
  src[45] = (char)0xF0;
  src[46] = (char)0x9D;
  src[47] = (char)0x84;
  src[48] = (char)0x9E;
  src[49] = '\0';
  written = protocol_copy_utf8(error_text, sizeof(error_text), src);
  TEST_EQ(written, 45);
  TEST_TRUE(is_valid_utf8(error_text));
}

/* Malformed input must still terminate and stay in bounds. */
static void test_copy_utf8_malformed_input(void) {
  static const char stray[] = {(char)0x80, (char)0x80, (char)0x80,
                               (char)0x80, (char)0x80, (char)0x80, '\0'};
  char dst[4];
  const size_t written = protocol_copy_utf8(dst, sizeof(dst), stray);
  TEST_TRUE(written <= 3);
  TEST_EQ(dst[written], '\0');
}

/* ------------------------------------------------------------------ clamps */

static void test_clamp_volume(void) {
  TEST_EQ(protocol_clamp_volume(0), 0);
  TEST_EQ(protocol_clamp_volume(-1), 0);
  TEST_EQ(protocol_clamp_volume(-1000), 0);
  TEST_EQ(protocol_clamp_volume(INT32_MIN), 0);
  TEST_EQ(protocol_clamp_volume(1), 1);
  TEST_EQ(protocol_clamp_volume(50), 50);
  TEST_EQ(protocol_clamp_volume(99), 99);
  TEST_EQ(protocol_clamp_volume(100), 100);
  TEST_EQ(protocol_clamp_volume(101), 100);
  TEST_EQ(protocol_clamp_volume(255), 100);
  TEST_EQ(protocol_clamp_volume(INT32_MAX), 100);
}

static void test_clamp_volume_delta(void) {
  TEST_EQ(protocol_clamp_volume_delta(0), 0);
  TEST_EQ(protocol_clamp_volume_delta(5), 5);
  TEST_EQ(protocol_clamp_volume_delta(-5), -5);
  TEST_EQ(protocol_clamp_volume_delta(20), 20);
  TEST_EQ(protocol_clamp_volume_delta(-20), -20);
  TEST_EQ(protocol_clamp_volume_delta(21), 20);
  TEST_EQ(protocol_clamp_volume_delta(-21), -20);
  TEST_EQ(protocol_clamp_volume_delta(1000), 20);
  TEST_EQ(protocol_clamp_volume_delta(-1000), -20);
  TEST_EQ(protocol_clamp_volume_delta(INT32_MAX), 20);
  TEST_EQ(protocol_clamp_volume_delta(INT32_MIN), -20);
}

/* §10: "Seek delta clamped to +/-300". */
static void test_clamp_seek_delta(void) {
  TEST_EQ(protocol_clamp_seek_delta(0), 0);

  /* What the watch actually emits (§3) passes through untouched. */
  TEST_EQ(protocol_clamp_seek_delta(PROTOCOL_SEEK_STEP), 30);
  TEST_EQ(protocol_clamp_seek_delta(-PROTOCOL_SEEK_STEP), -30);
  TEST_EQ(protocol_clamp_seek_delta(1), 1);
  TEST_EQ(protocol_clamp_seek_delta(-1), -1);
  TEST_EQ(protocol_clamp_seek_delta(299), 299);
  TEST_EQ(protocol_clamp_seek_delta(-299), -299);

  /* The limits themselves are inside the range, not outside it. */
  TEST_EQ(protocol_clamp_seek_delta(300), 300);
  TEST_EQ(protocol_clamp_seek_delta(-300), -300);

  /* One past, and far past. */
  TEST_EQ(protocol_clamp_seek_delta(301), 300);
  TEST_EQ(protocol_clamp_seek_delta(-301), -300);
  TEST_EQ(protocol_clamp_seek_delta(100000), 300);
  TEST_EQ(protocol_clamp_seek_delta(-100000), -300);
  TEST_EQ(protocol_clamp_seek_delta(INT32_MAX), 300);
  TEST_EQ(protocol_clamp_seek_delta(INT32_MIN), -300);

  /* Seek and volume have different limits; a copy-paste of one into the other
     would make these agree. */
  TEST_TRUE(protocol_clamp_seek_delta(30) != protocol_clamp_volume_delta(30));
}

/* --------------------------------------------------------- extrapolation */

/* §10: "Position extrapolates only while playing". */
static void test_extrapolate_only_while_playing(void) {
  CastState state;
  cast_state_init(&state);
  state.connected = true;
  state.position_seconds = 100;
  state.duration_seconds = 600;

  state.playback_state = (uint8_t)PLAYBACK_PLAYING;
  TEST_EQ(protocol_extrapolate_position(&state, 0), 100);
  TEST_EQ(protocol_extrapolate_position(&state, 1), 101);
  TEST_EQ(protocol_extrapolate_position(&state, 5), 105);
  TEST_EQ(protocol_extrapolate_position(&state, 60), 160);

  /* Every other state freezes the clock at the confirmed value. */
  state.playback_state = (uint8_t)PLAYBACK_PAUSED;
  TEST_EQ(protocol_extrapolate_position(&state, 30), 100);

  state.playback_state = (uint8_t)PLAYBACK_BUFFERING;
  TEST_EQ(protocol_extrapolate_position(&state, 30), 100);

  state.playback_state = (uint8_t)PLAYBACK_IDLE;
  TEST_EQ(protocol_extrapolate_position(&state, 30), 100);

  state.playback_state = (uint8_t)PLAYBACK_UNKNOWN;
  TEST_EQ(protocol_extrapolate_position(&state, 30), 100);

  /* A state byte this revision does not model is not "playing" either. */
  state.playback_state = 42;
  TEST_EQ(protocol_extrapolate_position(&state, 30), 100);

  /* A NULL state is 0, not a crash. */
  TEST_EQ(protocol_extrapolate_position(NULL, 30), 0);
}

/* §10: "Extrapolated position saturates at duration". */
static void test_extrapolate_saturates_at_duration(void) {
  CastState state;
  cast_state_init(&state);
  state.connected = true;
  state.playback_state = (uint8_t)PLAYBACK_PLAYING;
  state.position_seconds = 290;
  state.duration_seconds = 300;

  TEST_EQ(protocol_extrapolate_position(&state, 9), 299);
  TEST_EQ(protocol_extrapolate_position(&state, 10), 300);  /* exactly the end */
  TEST_EQ(protocol_extrapolate_position(&state, 11), 300);  /* one past */
  TEST_EQ(protocol_extrapolate_position(&state, 5000), 300);
  TEST_EQ(protocol_extrapolate_position(&state, UINT32_MAX), 300);

  /* A confirmed position already past the duration still renders as the end
     rather than overshooting. */
  state.position_seconds = 400;
  TEST_EQ(protocol_extrapolate_position(&state, 0), 300);
  TEST_EQ(protocol_extrapolate_position(&state, 60), 300);

  /* Saturation is a playing-only concern: paused still reports the truth. */
  state.playback_state = (uint8_t)PLAYBACK_PAUSED;
  TEST_EQ(protocol_extrapolate_position(&state, 60), 400);
}

/* §10 / §1: duration 0 is live or of unknown length, so there is nothing to
   saturate against and the clock keeps counting. */
static void test_extrapolate_unknown_duration(void) {
  CastState state;
  cast_state_init(&state);
  state.connected = true;
  state.playback_state = (uint8_t)PLAYBACK_PLAYING;
  state.position_seconds = 10;
  state.duration_seconds = 0;

  TEST_EQ(protocol_extrapolate_position(&state, 0), 10);
  TEST_EQ(protocol_extrapolate_position(&state, 50), 60);
  TEST_EQ(protocol_extrapolate_position(&state, 100000), 100010);

  /* A live stream that has been playing for hours must not wrap to a small
     number; the sum saturates at UINT32_MAX instead. */
  state.position_seconds = UINT32_MAX - 5u;
  TEST_EQ(protocol_extrapolate_position(&state, 5), UINT32_MAX);
  TEST_EQ(protocol_extrapolate_position(&state, 6), UINT32_MAX);
  TEST_EQ(protocol_extrapolate_position(&state, UINT32_MAX), UINT32_MAX);

  /* Still frozen when not playing, duration or no duration. */
  state.position_seconds = 10;
  state.playback_state = (uint8_t)PLAYBACK_PAUSED;
  TEST_EQ(protocol_extrapolate_position(&state, 100), 10);
}

/* The invariant main.c relies on: resetting the base from every STATUS keeps
   the displayed value from ever running past a confirmed one. */
static void test_extrapolate_resets_from_confirmed_base(void) {
  CastState state;
  cast_state_init(&state);
  state.connected = true;
  state.playback_state = (uint8_t)PLAYBACK_PLAYING;
  state.duration_seconds = 600;

  /* Four seconds of local ticking off a base of 100... */
  state.position_seconds = 100;
  TEST_EQ(protocol_extrapolate_position(&state, 4), 104);

  /* ...then a STATUS says the phone is really at 102. The new base wins and
     elapsed restarts at 0 — the display steps back, it does not keep its own
     optimistic count. */
  state.position_seconds = 102;
  TEST_EQ(protocol_extrapolate_position(&state, 0), 102);
  TEST_EQ(protocol_extrapolate_position(&state, 1), 103);
}

/* ------------------------------------------------------------ format_time */

/* §10: "Time formatting, incl. hours and unknown". */
static void test_format_time_basic(void) {
  char out[PROTOCOL_TIME_MAX_BYTES];

  protocol_format_time(0, out, sizeof(out));
  TEST_STR_EQ(out, "0:00");

  protocol_format_time(1, out, sizeof(out));
  TEST_STR_EQ(out, "0:01");

  protocol_format_time(9, out, sizeof(out));
  TEST_STR_EQ(out, "0:09");

  protocol_format_time(59, out, sizeof(out));
  TEST_STR_EQ(out, "0:59");

  protocol_format_time(60, out, sizeof(out));
  TEST_STR_EQ(out, "1:00");

  /* The example from protocol.md §7. */
  protocol_format_time(83, out, sizeof(out));
  TEST_STR_EQ(out, "1:23");

  protocol_format_time(296, out, sizeof(out));
  TEST_STR_EQ(out, "4:56");

  /* Minutes are not zero-padded below an hour, seconds always are. */
  protocol_format_time(605, out, sizeof(out));
  TEST_STR_EQ(out, "10:05");

  protocol_format_time(3599, out, sizeof(out));
  TEST_STR_EQ(out, "59:59");
}

static void test_format_time_hours(void) {
  char out[PROTOCOL_TIME_MAX_BYTES];

  /* The switch to h:mm:ss happens exactly at one hour. */
  protocol_format_time(3600, out, sizeof(out));
  TEST_STR_EQ(out, "1:00:00");

  /* The other example from §7: 1h 2m 3s. */
  protocol_format_time(3723, out, sizeof(out));
  TEST_STR_EQ(out, "1:02:03");

  /* Minutes ARE zero-padded once hours are shown. */
  protocol_format_time(3660, out, sizeof(out));
  TEST_STR_EQ(out, "1:01:00");

  protocol_format_time(7325, out, sizeof(out));
  TEST_STR_EQ(out, "2:02:05");

  protocol_format_time(36000, out, sizeof(out));
  TEST_STR_EQ(out, "10:00:00");

  /* A long live stream: hours are never truncated to two digits. */
  protocol_format_time(360000, out, sizeof(out));
  TEST_STR_EQ(out, "100:00:00");

  /* The absolute worst case still fits in PROTOCOL_TIME_MAX_BYTES. */
  char widest[PROTOCOL_TIME_MAX_BYTES];
  protocol_format_time(UINT32_MAX - 1u, widest, sizeof(widest));
  TEST_STR_EQ(widest, "1193046:28:14");
  TEST_TRUE(strlen(widest) < PROTOCOL_TIME_MAX_BYTES);
}

static void test_format_time_unknown(void) {
  char out[PROTOCOL_TIME_MAX_BYTES];

  /* This is what main.c renders for duration_seconds == 0 (§1: live or of
     unknown length). */
  protocol_format_time(PROTOCOL_TIME_UNKNOWN, out, sizeof(out));
  TEST_STR_EQ(out, "--:--");

  /* 0 is a real time, not the unknown sentinel: a track at its start reads
     "0:00", never "--:--". */
  protocol_format_time(0, out, sizeof(out));
  TEST_STR_EQ(out, "0:00");
  TEST_TRUE(PROTOCOL_TIME_UNKNOWN != 0u);
}

static void test_format_time_edge_cases(void) {
  /* Too small a buffer truncates instead of overflowing. */
  char small[4];
  memset(small, 'Z', sizeof(small));
  protocol_format_time(83, small, sizeof(small));
  TEST_STR_EQ(small, "1:2");

  char tiny[3];
  protocol_format_time(PROTOCOL_TIME_UNKNOWN, tiny, sizeof(tiny));
  TEST_STR_EQ(tiny, "--");

  char one[1] = {'Z'};
  protocol_format_time(83, one, sizeof(one));
  TEST_EQ(one[0], '\0');

  /* out_size == 0 writes nothing at all. */
  char untouched[2] = {'Q', 'Q'};
  protocol_format_time(83, untouched, 0);
  TEST_EQ(untouched[0], 'Q');

  /* A NULL destination is a no-op, not a crash. */
  protocol_format_time(83, NULL, 16);
  TEST_TRUE(true);
}

/* ---------------------------------------------------------- state mapping */

static void test_known_playback_states(void) {
  TEST_TRUE(protocol_is_known_playback_state(PLAYBACK_IDLE));
  TEST_TRUE(protocol_is_known_playback_state(PLAYBACK_PLAYING));
  TEST_TRUE(protocol_is_known_playback_state(PLAYBACK_PAUSED));
  TEST_TRUE(protocol_is_known_playback_state(PLAYBACK_BUFFERING));
  TEST_TRUE(protocol_is_known_playback_state(PLAYBACK_UNKNOWN));
  TEST_FALSE(protocol_is_known_playback_state(5));
  TEST_FALSE(protocol_is_known_playback_state(6));
  TEST_FALSE(protocol_is_known_playback_state(42));
  TEST_FALSE(protocol_is_known_playback_state(255));
}

/* -------------------------------------------------------- status line */

static void test_status_line_states(void) {
  CastState state;
  cast_state_init(&state);

  /* A freshly initialised state is "disconnected". */
  TEST_STR_EQ(protocol_status_line(&state), LINE_NO_SESSION);

  state.connected = true;
  state.playback_state = (uint8_t)PLAYBACK_IDLE;
  TEST_STR_EQ(protocol_status_line(&state), LINE_NO_MEDIA);

  state.playback_state = (uint8_t)PLAYBACK_PLAYING;
  TEST_STR_EQ(protocol_status_line(&state), "Playing");

  state.playback_state = (uint8_t)PLAYBACK_PAUSED;
  TEST_STR_EQ(protocol_status_line(&state), "Paused");

  state.playback_state = (uint8_t)PLAYBACK_BUFFERING;
  TEST_STR_EQ(protocol_status_line(&state), "Buffering");

  /* §4: UNKNOWN is a display state, not an error. */
  state.playback_state = (uint8_t)PLAYBACK_UNKNOWN;
  TEST_STR_EQ(protocol_status_line(&state), "Unknown state");

  /* A state byte this revision does not model renders as UNKNOWN too. */
  state.playback_state = 42;
  TEST_STR_EQ(protocol_status_line(&state), "Unknown state");
  state.playback_state = 255;
  TEST_STR_EQ(protocol_status_line(&state), "Unknown state");

  /* Never NULL, even for a NULL state. */
  TEST_TRUE(protocol_status_line(NULL) != NULL);
}

static void test_status_line_precedence(void) {
  CastState state;
  cast_state_init(&state);

  /* Disconnected beats the playback state, even a "playing" one. */
  state.connected = false;
  state.playback_state = (uint8_t)PLAYBACK_PLAYING;
  protocol_copy_utf8(state.title, sizeof(state.title), "Big Buck Bunny");
  TEST_STR_EQ(protocol_status_line(&state), LINE_NO_SESSION);

  /* An error beats disconnected. */
  state.error_code = (uint8_t)ERROR_COMMAND_FAILED;
  protocol_copy_utf8(state.error_text, sizeof(state.error_text),
                     "Cast rejected it");
  TEST_STR_EQ(protocol_status_line(&state), "Cast rejected it");

  /* An error beats a perfectly healthy connected+playing state too. */
  state.connected = true;
  state.playback_state = (uint8_t)PLAYBACK_PLAYING;
  TEST_STR_EQ(protocol_status_line(&state), "Cast rejected it");

  /* Clearing the error falls back through the ladder. */
  state.error_code = (uint8_t)ERROR_NONE;
  TEST_STR_EQ(protocol_status_line(&state), "Playing");

  /* ERROR_NONE never shows error_text, even when the text is left over. */
  TEST_TRUE(state.error_text[0] != '\0');
  TEST_STR_EQ(protocol_status_line(&state), "Playing");
}

static void test_status_line_error_without_text(void) {
  CastState state;
  cast_state_init(&state);
  state.connected = true;
  state.playback_state = (uint8_t)PLAYBACK_PLAYING;

  /* §6.6: a missing ERROR_TEXT is tolerated — we still say something. */
  state.error_code = (uint8_t)ERROR_VERSION_MISMATCH;
  TEST_STR_EQ(protocol_status_line(&state), "Update phone app");

  state.error_code = (uint8_t)ERROR_NO_SESSION;
  TEST_STR_EQ(protocol_status_line(&state), LINE_NO_SESSION);

  state.error_code = (uint8_t)ERROR_NO_MEDIA;
  TEST_STR_EQ(protocol_status_line(&state), LINE_NO_MEDIA);

  state.error_code = (uint8_t)ERROR_COMMAND_FAILED;
  TEST_STR_EQ(protocol_status_line(&state), "Command failed");

  state.error_code = (uint8_t)ERROR_UNSUPPORTED;
  TEST_STR_EQ(protocol_status_line(&state), "Not supported");

  state.error_code = (uint8_t)ERROR_MALFORMED;
  TEST_STR_EQ(protocol_status_line(&state), "Bad message");

  /* An error code from a future revision still renders. */
  state.error_code = 99;
  TEST_STR_EQ(protocol_status_line(&state), "Error");
}

/* -------------------------------------------------------- volume line */

static void test_volume_line(void) {
  CastState state;
  char out[24];

  cast_state_init(&state);
  protocol_volume_line(&state, out, sizeof(out));
  TEST_STR_EQ(out, "Volume 0%");

  state.volume_percent = 7;
  protocol_volume_line(&state, out, sizeof(out));
  TEST_STR_EQ(out, "Volume 7%");

  state.volume_percent = 40;
  protocol_volume_line(&state, out, sizeof(out));
  TEST_STR_EQ(out, "Volume 40%");

  state.volume_percent = 99;
  protocol_volume_line(&state, out, sizeof(out));
  TEST_STR_EQ(out, "Volume 99%");

  state.volume_percent = 100;
  protocol_volume_line(&state, out, sizeof(out));
  TEST_STR_EQ(out, "Volume 100%");

  /* An out-of-range byte from the wire is clamped, not printed. */
  state.volume_percent = 250;
  protocol_volume_line(&state, out, sizeof(out));
  TEST_STR_EQ(out, "Volume 100%");

  /* Mute wins over the percentage. */
  state.muted = true;
  protocol_volume_line(&state, out, sizeof(out));
  TEST_STR_EQ(out, "Muted");
  state.muted = false;
}

static void test_volume_line_edge_cases(void) {
  CastState state;
  cast_state_init(&state);
  state.volume_percent = 40;

  /* Too small a buffer truncates instead of overflowing. */
  char small[5];
  memset(small, 'Z', sizeof(small));
  protocol_volume_line(&state, small, sizeof(small));
  TEST_STR_EQ(small, "Volu");

  char one[1] = {'Z'};
  protocol_volume_line(&state, one, sizeof(one));
  TEST_EQ(one[0], '\0');

  /* out_size == 0 writes nothing. */
  char untouched[2] = {'Q', 'Q'};
  protocol_volume_line(&state, untouched, 0);
  TEST_EQ(untouched[0], 'Q');

  /* A NULL state yields an empty line, not a crash. */
  char out[16];
  memset(out, 'Z', sizeof(out));
  protocol_volume_line(NULL, out, sizeof(out));
  TEST_STR_EQ(out, "");

  /* A NULL destination is a no-op. */
  protocol_volume_line(&state, NULL, 16);
  TEST_TRUE(true);
}

/* ---------------------------------------------------------- request IDs */

static void test_next_request_id(void) {
  /* §6.1: monotonic, starting at 1. */
  TEST_EQ(protocol_next_request_id(0u), 1u);
  TEST_EQ(protocol_next_request_id(1u), 2u);
  TEST_EQ(protocol_next_request_id(2u), 3u);
  TEST_EQ(protocol_next_request_id(0xFFFFFFFEu), 0xFFFFFFFFu);

  /* The wrap: 0xFFFFFFFF -> 1, because 0 means "unsolicited". */
  TEST_EQ(protocol_next_request_id(0xFFFFFFFFu), 1u);
  TEST_TRUE(protocol_next_request_id(0xFFFFFFFFu) != 0u);
}

static void test_request_id_never_zero(void) {
  /* Walk the interesting neighbourhoods rather than all 2^32 values. */
  static const uint32_t seeds[] = {0u,          1u,          2u,
                                   0x7FFFFFFEu, 0x7FFFFFFFu, 0x80000000u,
                                   0xFFFFFFFDu, 0xFFFFFFFEu, 0xFFFFFFFFu};
  for (size_t i = 0; i < sizeof(seeds) / sizeof(seeds[0]); i++) {
    TEST_TRUE(protocol_next_request_id(seeds[i]) != 0u);
  }

  /* And a run across the wrap: 8 consecutive steps from 0xFFFFFFFC never
     produce 0 and land back on 1. */
  uint32_t id = 0xFFFFFFFCu;
  bool saw_one = false;
  for (int i = 0; i < 8; i++) {
    id = protocol_next_request_id(id);
    TEST_TRUE(id != 0u);
    if (id == 1u) {
      saw_one = true;
    }
  }
  TEST_TRUE(saw_one);
}

/* -------------------------------------------------------------------- main */

int main(void) {
  printf("test_protocol\n");

  TEST_RUN(test_identity_constants);
  TEST_RUN(test_uuid_matches_manifest);
  TEST_RUN(test_key_values);
  TEST_RUN(test_reserved_keys_unclaimed);
  TEST_RUN(test_message_type_values);
  TEST_RUN(test_command_values);
  TEST_RUN(test_playback_state_values);
  TEST_RUN(test_error_code_values);
  TEST_RUN(test_cast_state_init);
  TEST_RUN(test_copy_utf8_basic);
  TEST_RUN(test_copy_utf8_missing_and_empty);
  TEST_RUN(test_copy_utf8_two_byte_boundary);
  TEST_RUN(test_copy_utf8_three_byte_boundary);
  TEST_RUN(test_copy_utf8_four_byte_boundary);
  TEST_RUN(test_copy_utf8_at_title_limit);
  TEST_RUN(test_copy_utf8_at_other_limits);
  TEST_RUN(test_copy_utf8_malformed_input);
  TEST_RUN(test_clamp_volume);
  TEST_RUN(test_clamp_volume_delta);
  TEST_RUN(test_clamp_seek_delta);
  TEST_RUN(test_extrapolate_only_while_playing);
  TEST_RUN(test_extrapolate_saturates_at_duration);
  TEST_RUN(test_extrapolate_unknown_duration);
  TEST_RUN(test_extrapolate_resets_from_confirmed_base);
  TEST_RUN(test_format_time_basic);
  TEST_RUN(test_format_time_hours);
  TEST_RUN(test_format_time_unknown);
  TEST_RUN(test_format_time_edge_cases);
  TEST_RUN(test_known_playback_states);
  TEST_RUN(test_status_line_states);
  TEST_RUN(test_status_line_precedence);
  TEST_RUN(test_status_line_error_without_text);
  TEST_RUN(test_volume_line);
  TEST_RUN(test_volume_line_edge_cases);
  TEST_RUN(test_next_request_id);
  TEST_RUN(test_request_id_never_zero);

  return TEST_REPORT();
}
