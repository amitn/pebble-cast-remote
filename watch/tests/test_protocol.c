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
 * and every row marked "C" in protocol/protocol.md §12.5:
 *   - payload size computed correctly for both formats
 *   - oversized payload -> ERROR_ART_TOO_LARGE, not truncation
 *   - chunk with a stale token is dropped
 *   - offset gap aborts and frees the buffer
 *   - overrunning chunk is rejected
 *   - retry limit is honoured per token
 *   - token unchanged -> no refetch
 *   - every §5.3 state renders with no artwork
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
      (uint32_t)KEY_ERROR_TEXT,        (uint32_t)KEY_ART_TOKEN,
      (uint32_t)KEY_ART_TOTAL_BYTES,   (uint32_t)KEY_ART_OFFSET,
      (uint32_t)KEY_ART_DATA,          (uint32_t)KEY_ART_WIDTH,
      (uint32_t)KEY_ART_HEIGHT,        (uint32_t)KEY_ART_FORMAT};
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
  /* §1, album art. 18 is out of sequence in the table and in the enum; it is
     spelled out here so a "tidy-up" that renumbers it fails loudly. */
  TEST_EQ(KEY_ART_TOKEN, 18);
  TEST_EQ(KEY_ART_TOTAL_BYTES, 22);
  TEST_EQ(KEY_ART_OFFSET, 23);
  TEST_EQ(KEY_ART_DATA, 24);
  TEST_EQ(KEY_ART_WIDTH, 25);
  TEST_EQ(KEY_ART_HEIGHT, 26);
  TEST_EQ(KEY_ART_FORMAT, 27);
}

/* §1: "Keys 5-9, 19, and 28+ are reserved. A receiver ignores unknown keys."
   The watch ignores a key by never looking it up, so the assertion available
   to a pure-C test is that no reserved key is claimed. 18 and 22..27 left the
   reserved range when §12 claimed them for album art. */
static void test_reserved_keys_unclaimed(void) {
  for (uint32_t key = 5; key <= 9; key++) {
    TEST_FALSE(key_is_defined(key));
  }
  TEST_FALSE(key_is_defined(19));
  for (uint32_t key = 28; key <= 64; key++) {
    TEST_FALSE(key_is_defined(key));
  }
  /* And every documented key really is claimed. */
  TEST_TRUE(key_is_defined(0));
  TEST_TRUE(key_is_defined(4));
  TEST_TRUE(key_is_defined(10));
  TEST_TRUE(key_is_defined(21));
  TEST_TRUE(key_is_defined(18));
  for (uint32_t key = 22; key <= 27; key++) {
    TEST_TRUE(key_is_defined(key));
  }
}

static void test_message_type_values(void) {
  TEST_EQ(MSG_COMMAND, 1);
  TEST_EQ(MSG_STATUS, 2);
  TEST_EQ(MSG_ACK, 3);
  TEST_EQ(MSG_ERROR, 4);
  TEST_EQ(MSG_ART_CHUNK, 5);
}

static void test_command_values(void) {
  TEST_EQ(CMD_GET_STATUS, 1);
  TEST_EQ(CMD_TOGGLE_PLAY_PAUSE, 2);
  TEST_EQ(CMD_VOLUME_DELTA, 3);
  TEST_EQ(CMD_TOGGLE_MUTE, 4);
  TEST_EQ(CMD_SEEK_DELTA, 5);
  TEST_EQ(CMD_GET_ART, 6);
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
  /* §12.4. */
  TEST_EQ(ERROR_ART_TOO_LARGE, 7);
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


/* ===================================================================== */
/* protocol.md §12 — album art.                                          */
/*                                                                       */
/* §12.5 assigns seven rows to C, and each has a test named after it:    */
/*   payload size, both formats  -> test_art_payload_size_both_formats   */
/*   oversized -> TOO_LARGE      -> test_art_oversized_is_refused_*      */
/*   stale token dropped         -> test_art_stale_token_chunk_dropped   */
/*   offset gap aborts + frees   -> test_art_offset_gap_aborts           */
/*   overrunning chunk rejected  -> test_art_overrunning_chunk_rejected  */
/*   retry limit per token       -> test_art_retry_limit_*               */
/*   unchanged token, no refetch -> test_art_unchanged_token_*           */
/*   every §5.3 state with no art-> test_art_every_state_renders_*       */
/* ===================================================================== */

/* Deliberately larger than any payload the protocol permits. Two reasons:
   the slack past the end is filled with a known byte so an overrun has
   somewhere visible to land, and an oversized image is then refused by the
   ART_MAX_BYTES rule rather than incidentally by a short buffer. */
#define ART_TEST_BUFFER_BYTES (ART_MAX_BYTES + 512)

typedef struct {
  ArtTransfer art;
  uint8_t buffer[ART_TEST_BUFFER_BYTES];
} ArtFixture;

/* 0xA5 everywhere: any byte the state machine wrote is visibly not this. */
static void art_fixture_init(ArtFixture *fixture, uint32_t token) {
  art_transfer_init(&fixture->art);
  memset(fixture->buffer, 0xA5, sizeof(fixture->buffer));
  if (token != 0u) {
    TEST_EQ(art_transfer_on_status_token(&fixture->art, token),
            ART_TOKEN_FETCH);
    TEST_TRUE(art_transfer_request(&fixture->art)); /* the first attempt */
  }
}

static ArtChunk art_chunk(uint32_t token, uint8_t width, uint8_t height,
                          uint8_t format, uint32_t offset,
                          const uint8_t *data, uint32_t length) {
  ArtChunk chunk;
  chunk.token = token;
  chunk.total_bytes = art_payload_size(width, height, format);
  chunk.offset = offset;
  chunk.data = data;
  chunk.length = length;
  chunk.width = width;
  chunk.height = height;
  chunk.format = format;
  return chunk;
}

/* A byte array whose value at index i is a function of i, so a chunk landing
   at the wrong offset is visible rather than plausible. */
static void art_fill_pattern(uint8_t *out, size_t length, size_t base) {
  for (size_t i = 0; i < length; i++) {
    out[i] = (uint8_t)((base + i) * 7u + 3u);
  }
}

/* ------------------------------------------- §12.2 sizes and bit packing */

static void test_art_payload_size_both_formats(void) {
  /* Format 1: one byte per pixel, no row padding. */
  TEST_EQ(art_payload_size(1, 1, ART_FORMAT_COLOR_8BIT), 1u);
  TEST_EQ(art_payload_size(64, 64, ART_FORMAT_COLOR_8BIT), 4096u);
  TEST_EQ(art_payload_size(48, 48, ART_FORMAT_COLOR_8BIT), 2304u);
  TEST_EQ(art_payload_size(40, 30, ART_FORMAT_COLOR_8BIT), 1200u);
  /* Not square: the phone preserves the aspect ratio, so it need not be. */
  TEST_EQ(art_payload_size(64, 36, ART_FORMAT_COLOR_8BIT), 2304u);

  /* Format 2: height * ceil(width / 8) — every row padded to a whole byte. */
  TEST_EQ(art_payload_size(64, 64, ART_FORMAT_BW_1BIT), 512u);
  TEST_EQ(art_payload_size(48, 48, ART_FORMAT_BW_1BIT), 288u);
  TEST_EQ(art_payload_size(8, 8, ART_FORMAT_BW_1BIT), 8u);
  /* The padding rows: 1..8 px all cost one byte, 9 px costs two. */
  TEST_EQ(art_payload_size(1, 1, ART_FORMAT_BW_1BIT), 1u);
  TEST_EQ(art_payload_size(7, 1, ART_FORMAT_BW_1BIT), 1u);
  TEST_EQ(art_payload_size(9, 1, ART_FORMAT_BW_1BIT), 2u);
  TEST_EQ(art_payload_size(17, 3, ART_FORMAT_BW_1BIT), 9u);
  /* 33 px is 5 bytes a row, NOT 4.125 rounded down. */
  TEST_EQ(art_payload_size(33, 10, ART_FORMAT_BW_1BIT), 50u);

  /* Rows, on their own. */
  TEST_EQ(art_bytes_per_row(64, ART_FORMAT_COLOR_8BIT), 64u);
  TEST_EQ(art_bytes_per_row(64, ART_FORMAT_BW_1BIT), 8u);
  TEST_EQ(art_bytes_per_row(40, ART_FORMAT_BW_1BIT), 5u);
  TEST_EQ(art_bytes_per_row(41, ART_FORMAT_BW_1BIT), 6u);

  /* 0 means "cannot render this", never "zero bytes": a zero dimension and
     an undefined format are both unusable. */
  TEST_EQ(art_payload_size(0, 10, ART_FORMAT_COLOR_8BIT), 0u);
  TEST_EQ(art_payload_size(10, 0, ART_FORMAT_COLOR_8BIT), 0u);
  TEST_EQ(art_payload_size(10, 10, ART_FORMAT_NONE), 0u);
  TEST_EQ(art_payload_size(10, 10, 3), 0u);
  TEST_EQ(art_payload_size(10, 10, 255), 0u);
  TEST_EQ(art_bytes_per_row(0, ART_FORMAT_COLOR_8BIT), 0u);
  TEST_EQ(art_bytes_per_row(10, 99), 0u);

  /* uint8 dimensions cannot overflow the uint32 product. */
  TEST_EQ(art_payload_size(255, 255, ART_FORMAT_COLOR_8BIT), 65025u);
}

static void test_art_clamp_edge(void) {
  /* §12.3: "a request above the edge limit is clamped", not rejected. */
  TEST_EQ(ART_MAX_EDGE, 64);
  TEST_EQ(ART_MAX_BYTES, 4096);
  TEST_EQ(art_clamp_edge(64), 64u);
  TEST_EQ(art_clamp_edge(65), 64u);
  TEST_EQ(art_clamp_edge(1000), 64u);
  TEST_EQ(art_clamp_edge(0x7FFFFFFF), 64u);
  TEST_EQ(art_clamp_edge(48), 48u);
  TEST_EQ(art_clamp_edge(1), 1u);
  TEST_EQ(art_clamp_edge(0), 1u);
  TEST_EQ(art_clamp_edge(-1), 1u);
  TEST_EQ(art_clamp_edge(-1000000), 1u);

  /* The edge ceiling and the byte ceiling agree: a format-1 square at the
     maximum edge is exactly the maximum payload, so 64 really is the top. */
  TEST_EQ(art_payload_size(ART_MAX_EDGE, ART_MAX_EDGE, ART_FORMAT_COLOR_8BIT),
          (uint32_t)ART_MAX_BYTES);
}

static void test_art_reverse_bits(void) {
  /* §12.2 packs 1-bit rows MSB first; a Pebble 1-bit GBitmap is LSB first. */
  TEST_EQ(art_reverse_bits(0x00u), 0x00u);
  TEST_EQ(art_reverse_bits(0xFFu), 0xFFu);
  TEST_EQ(art_reverse_bits(0x80u), 0x01u);
  TEST_EQ(art_reverse_bits(0x01u), 0x80u);
  TEST_EQ(art_reverse_bits(0xC0u), 0x03u);
  TEST_EQ(art_reverse_bits(0x0Fu), 0xF0u);
  TEST_EQ(art_reverse_bits(0xA5u), 0xA5u); /* 10100101 is its own mirror */
  TEST_EQ(art_reverse_bits(0x12u), 0x48u);
  /* Reversing twice is the identity, for every byte there is. */
  for (unsigned int i = 0; i < 256u; i++) {
    if (art_reverse_bits(art_reverse_bits((uint8_t)i)) != (uint8_t)i) {
      TEST_EQ(art_reverse_bits(art_reverse_bits((uint8_t)i)), i);
    }
  }
  TEST_TRUE(true); /* the loop above only reports on a mismatch */
}

/* ------------------------------------------------- §12.1 the happy path */

static void test_art_assembles_in_order(void) {
  static ArtFixture fixture;
  art_fixture_init(&fixture, 0x1234u);

  uint8_t payload[288]; /* 48x48, 1-bit */
  art_fill_pattern(payload, sizeof(payload), 0);
  TEST_EQ(art_payload_size(48, 48, ART_FORMAT_BW_1BIT), sizeof(payload));

  /* Four chunks of 72 bytes, ascending, contiguous. */
  for (uint32_t offset = 0; offset < sizeof(payload); offset += 72u) {
    const ArtChunk chunk = art_chunk(0x1234u, 48, 48, ART_FORMAT_BW_1BIT,
                                     offset, payload + offset, 72u);
    const ArtChunkResult result = art_transfer_receive(
        &fixture.art, &chunk, fixture.buffer, sizeof(fixture.buffer));
    if (offset + 72u == sizeof(payload)) {
      TEST_EQ(result, ART_CHUNK_COMPLETE);
    } else {
      TEST_EQ(result, ART_CHUNK_ACCEPTED);
      TEST_FALSE(fixture.art.complete);
    }
  }

  TEST_TRUE(fixture.art.complete);
  TEST_FALSE(fixture.art.active);
  TEST_EQ(fixture.art.received_bytes, sizeof(payload));
  TEST_EQ(fixture.art.width, 48);
  TEST_EQ(fixture.art.height, 48);
  TEST_EQ(fixture.art.format, ART_FORMAT_BW_1BIT);
  TEST_MEM_EQ(fixture.buffer, payload, sizeof(payload));
  /* Nothing was written past the payload. */
  TEST_EQ(fixture.buffer[sizeof(payload)], 0xA5u);

  /* And a finished image is never re-requested (§12.1 step 2). */
  TEST_FALSE(art_transfer_request(&fixture.art));
}

static void test_art_single_chunk_transfer(void) {
  static ArtFixture fixture;
  art_fixture_init(&fixture, 7u);

  uint8_t payload[64]; /* 8x8, one byte per pixel */
  art_fill_pattern(payload, sizeof(payload), 11);

  const ArtChunk chunk =
      art_chunk(7u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, sizeof(payload));
  TEST_EQ(art_transfer_receive(&fixture.art, &chunk, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_COMPLETE);
  TEST_MEM_EQ(fixture.buffer, payload, sizeof(payload));

  /* A duplicate of the last chunk after completion is noise, not an abort. */
  TEST_EQ(art_transfer_receive(&fixture.art, &chunk, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_DROPPED);
  TEST_TRUE(fixture.art.complete);
}

/* --------------------------------- §12.5: chunk with a stale token dropped */

static void test_art_stale_token_chunk_dropped(void) {
  static ArtFixture fixture;
  art_fixture_init(&fixture, 100u);

  uint8_t payload[64];
  art_fill_pattern(payload, sizeof(payload), 0);

  /* Half of token 100 is in the buffer. */
  const ArtChunk first =
      art_chunk(100u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 32u);
  TEST_EQ(art_transfer_receive(&fixture.art, &first, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_ACCEPTED);
  TEST_EQ(fixture.art.received_bytes, 32u);

  /* Now a chunk for a DIFFERENT token arrives — the track changed on the
     phone mid-transfer. §12.3: dropped. Not merged, and above all not an
     abort: the transfer we care about must survive it untouched. */
  uint8_t other[64];
  art_fill_pattern(other, sizeof(other), 200);
  const ArtChunk stale =
      art_chunk(101u, 8, 8, ART_FORMAT_COLOR_8BIT, 32u, other, 32u);
  TEST_EQ(art_transfer_receive(&fixture.art, &stale, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_DROPPED);
  TEST_EQ(fixture.art.received_bytes, 32u);
  TEST_TRUE(fixture.art.active);
  TEST_EQ(fixture.art.token, 100u);

  /* A stale chunk that WOULD have been a fatal violation for our token — a
     wild offset, a different geometry, an oversized payload — is still just
     dropped, because the token is checked before any of that. */
  const ArtChunk stale_gap =
      art_chunk(101u, 8, 8, ART_FORMAT_COLOR_8BIT, 900u, other, 32u);
  TEST_EQ(art_transfer_receive(&fixture.art, &stale_gap, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_DROPPED);
  const ArtChunk stale_huge =
      art_chunk(101u, 255, 255, ART_FORMAT_COLOR_8BIT, 0u, other, 32u);
  TEST_EQ(art_transfer_receive(&fixture.art, &stale_huge, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_DROPPED);
  TEST_EQ(fixture.art.received_bytes, 32u);
  TEST_TRUE(fixture.art.active);
  TEST_FALSE(fixture.art.gave_up);

  /* A token of 0 is "no artwork" (§12.1), never a chunk identity. */
  const ArtChunk zero =
      art_chunk(0u, 8, 8, ART_FORMAT_COLOR_8BIT, 32u, other, 32u);
  TEST_EQ(art_transfer_receive(&fixture.art, &zero, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_DROPPED);

  /* The real transfer then finishes as if none of that had happened. */
  const ArtChunk second =
      art_chunk(100u, 8, 8, ART_FORMAT_COLOR_8BIT, 32u, payload + 32, 32u);
  TEST_EQ(art_transfer_receive(&fixture.art, &second, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_COMPLETE);
  TEST_MEM_EQ(fixture.buffer, payload, sizeof(payload));
}

static void test_art_chunk_before_any_request_dropped(void) {
  /* Nothing in flight: an unsolicited chunk is not ours. */
  static ArtFixture fixture;
  art_fixture_init(&fixture, 0u);
  TEST_EQ(fixture.art.token, 0u);

  uint8_t payload[64];
  art_fill_pattern(payload, sizeof(payload), 0);
  const ArtChunk chunk =
      art_chunk(5u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 64u);
  TEST_EQ(art_transfer_receive(&fixture.art, &chunk, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_DROPPED);
  TEST_FALSE(fixture.art.active);
  TEST_FALSE(fixture.art.complete);

  /* NULL arguments are dropped too, never dereferenced. */
  TEST_EQ(art_transfer_receive(NULL, &chunk, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_DROPPED);
  TEST_EQ(art_transfer_receive(&fixture.art, NULL, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_DROPPED);
}

/* ----------------------------------- §12.5: offset gap aborts and frees */

static void test_art_offset_gap_aborts(void) {
  static ArtFixture fixture;
  art_fixture_init(&fixture, 42u);

  uint8_t payload[64];
  art_fill_pattern(payload, sizeof(payload), 0);

  const ArtChunk first =
      art_chunk(42u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 16u);
  TEST_EQ(art_transfer_receive(&fixture.art, &first, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_ACCEPTED);

  /* 16 bytes are in; the next chunk claims to start at 32. Byte 16..31 would
     be whatever was in the buffer, so the image is unrecoverable. */
  const ArtChunk gap =
      art_chunk(42u, 8, 8, ART_FORMAT_COLOR_8BIT, 32u, payload + 32, 16u);
  TEST_EQ(art_transfer_receive(&fixture.art, &gap, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_ABORTED);

  /* Aborted means the partial payload is disowned — this is what tells
     main.c to free the buffer — while the token and its retry budget stay,
     so the abort cannot buy itself an unlimited number of fresh attempts. */
  TEST_FALSE(fixture.art.active);
  TEST_FALSE(fixture.art.complete);
  TEST_EQ(fixture.art.received_bytes, 0u);
  TEST_EQ(fixture.art.total_bytes, 0u);
  TEST_EQ(fixture.art.token, 42u);
  TEST_EQ(fixture.art.attempts, 1);

  /* A retry starts over from offset 0 and succeeds. */
  TEST_TRUE(art_transfer_request(&fixture.art));
  TEST_EQ(fixture.art.attempts, 2);
  const ArtChunk retry =
      art_chunk(42u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 64u);
  TEST_EQ(art_transfer_receive(&fixture.art, &retry, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_COMPLETE);
  TEST_MEM_EQ(fixture.buffer, payload, sizeof(payload));
}

static void test_art_backwards_offset_aborts(void) {
  /* A re-sent chunk is a hole in the other direction: accepting it would
     leave received_bytes lying about how much is contiguous. */
  static ArtFixture fixture;
  art_fixture_init(&fixture, 42u);

  uint8_t payload[64];
  art_fill_pattern(payload, sizeof(payload), 0);

  const ArtChunk first =
      art_chunk(42u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 32u);
  TEST_EQ(art_transfer_receive(&fixture.art, &first, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_ACCEPTED);
  TEST_EQ(art_transfer_receive(&fixture.art, &first, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_ABORTED);
  TEST_EQ(fixture.art.received_bytes, 0u);
}

static void test_art_first_chunk_must_start_at_zero(void) {
  static ArtFixture fixture;
  art_fixture_init(&fixture, 9u);

  uint8_t payload[64];
  art_fill_pattern(payload, sizeof(payload), 0);

  /* §12.1 step 4: chunks come in ascending offset order, so a transfer whose
     first chunk is not at 0 has already dropped its opening bytes. */
  const ArtChunk late =
      art_chunk(9u, 8, 8, ART_FORMAT_COLOR_8BIT, 16u, payload + 16, 16u);
  TEST_EQ(art_transfer_receive(&fixture.art, &late, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_ABORTED);
  TEST_FALSE(fixture.art.active);
  TEST_EQ(fixture.art.received_bytes, 0u);
}

static void test_art_geometry_change_aborts(void) {
  /* §12.3: a change of ART_TOTAL_BYTES / ART_WIDTH / ART_HEIGHT mid-transfer
     aborts. Every one of the three, plus the format, is checked. */
  static const struct {
    const char *what;
    uint8_t width;
    uint8_t height;
    uint8_t format;
  } cases[] = {
      {"width", 16, 8, ART_FORMAT_COLOR_8BIT},
      {"height", 8, 16, ART_FORMAT_COLOR_8BIT},
      {"format", 8, 8, ART_FORMAT_BW_1BIT},
      {"smaller", 4, 4, ART_FORMAT_COLOR_8BIT},
  };

  uint8_t payload[256];
  art_fill_pattern(payload, sizeof(payload), 0);

  for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); i++) {
    static ArtFixture fixture;
    art_fixture_init(&fixture, 77u);

    const ArtChunk first =
        art_chunk(77u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 16u);
    TEST_EQ(art_transfer_receive(&fixture.art, &first, fixture.buffer,
                                 sizeof(fixture.buffer)),
            ART_CHUNK_ACCEPTED);

    const ArtChunk changed =
        art_chunk(77u, cases[i].width, cases[i].height, cases[i].format, 16u,
                  payload + 16, 16u);
    TEST_EQ(art_transfer_receive(&fixture.art, &changed, fixture.buffer,
                                 sizeof(fixture.buffer)),
            ART_CHUNK_ABORTED);
    TEST_EQ(fixture.art.received_bytes, 0u);
    TEST_FALSE(fixture.art.active);
    /* An abort, never a refusal: the token is still worth retrying. */
    TEST_FALSE(fixture.art.gave_up);
  }
}

static void test_art_total_bytes_must_match_geometry(void) {
  /* §12.2 makes the size a function of the geometry. A total that disagrees
     means we could never know when the image was finished. */
  static ArtFixture fixture;
  art_fixture_init(&fixture, 3u);

  uint8_t payload[64];
  art_fill_pattern(payload, sizeof(payload), 0);

  ArtChunk chunk =
      art_chunk(3u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 16u);
  chunk.total_bytes = 100u; /* not 8 * 8 */
  TEST_EQ(art_transfer_receive(&fixture.art, &chunk, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_ABORTED);
  TEST_FALSE(fixture.art.active);

  /* An unrenderable geometry aborts rather than being stored. */
  const ArtChunk zero_width =
      art_chunk(3u, 0, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 16u);
  TEST_EQ(art_transfer_receive(&fixture.art, &zero_width, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_ABORTED);
  const ArtChunk bad_format = art_chunk(3u, 8, 8, 9, 0u, payload, 16u);
  TEST_EQ(art_transfer_receive(&fixture.art, &bad_format, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_ABORTED);

  /* No data, or a zero-length chunk, cannot advance the transfer either. */
  ArtChunk empty =
      art_chunk(3u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 0u);
  TEST_EQ(art_transfer_receive(&fixture.art, &empty, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_ABORTED);
  empty = art_chunk(3u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, NULL, 16u);
  TEST_EQ(art_transfer_receive(&fixture.art, &empty, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_ABORTED);
}

/* ------------------------------- §12.5: overrunning chunk is rejected */

static void test_art_overrunning_chunk_rejected(void) {
  static ArtFixture fixture;
  art_fixture_init(&fixture, 55u);

  uint8_t payload[128];
  art_fill_pattern(payload, sizeof(payload), 0);
  TEST_EQ(art_payload_size(8, 8, ART_FORMAT_COLOR_8BIT), 64u);

  const ArtChunk first =
      art_chunk(55u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 48u);
  TEST_EQ(art_transfer_receive(&fixture.art, &first, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_ACCEPTED);

  /* 48 of 64 bytes are in; this chunk claims 32 more, which is 16 past the
     end. Rejected outright — never clipped to the 16 that would have fitted,
     because the remaining 16 bytes would then be somebody else's pixels. */
  const ArtChunk overrun =
      art_chunk(55u, 8, 8, ART_FORMAT_COLOR_8BIT, 48u, payload + 48, 32u);
  TEST_EQ(art_transfer_receive(&fixture.art, &overrun, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_ABORTED);
  TEST_EQ(fixture.art.received_bytes, 0u);
  TEST_FALSE(fixture.art.complete);

  /* And the bytes past the end of the payload were never touched. */
  for (size_t i = 64; i < sizeof(fixture.buffer); i++) {
    if (fixture.buffer[i] != 0xA5u) {
      TEST_EQ(fixture.buffer[i], 0xA5u);
      break;
    }
  }
  TEST_TRUE(true);

  /* A single chunk that overruns from the very start is rejected the same
     way, and a chunk that lands exactly on the end is not an overrun. */
  art_fixture_init(&fixture, 56u);
  const ArtChunk too_long =
      art_chunk(56u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 65u);
  TEST_EQ(art_transfer_receive(&fixture.art, &too_long, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_ABORTED);

  art_fixture_init(&fixture, 57u);
  const ArtChunk exact =
      art_chunk(57u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 64u);
  TEST_EQ(art_transfer_receive(&fixture.art, &exact, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_COMPLETE);
}

/* ------------------------ §12.5: oversized payload -> ERROR_ART_TOO_LARGE */

static void test_art_oversized_is_refused_not_truncated(void) {
  static ArtFixture fixture;
  art_fixture_init(&fixture, 8u);

  uint8_t payload[256];
  art_fill_pattern(payload, sizeof(payload), 0);

  /* 65x65 in 8-bit is 4225 bytes: 129 over the §12.3 budget. The buffer we
     pass is deliberately big enough to hold it, so the only thing that can
     refuse it is the protocol limit — not a short buffer. */
  TEST_EQ(art_payload_size(65, 65, ART_FORMAT_COLOR_8BIT), 4225u);
  TEST_TRUE(sizeof(fixture.buffer) > 4225u);
  const ArtChunk huge =
      art_chunk(8u, 65, 65, ART_FORMAT_COLOR_8BIT, 0u, payload, 128u);
  TEST_EQ(art_transfer_receive(&fixture.art, &huge, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_TOO_LARGE);

  /* "Refused rather than truncated": not one byte was stored, and nothing is
     in flight that a later chunk could complete. */
  TEST_EQ(fixture.art.received_bytes, 0u);
  TEST_EQ(fixture.art.total_bytes, 0u);
  TEST_FALSE(fixture.art.active);
  TEST_FALSE(fixture.art.complete);
  for (size_t i = 0; i < sizeof(fixture.buffer); i++) {
    if (fixture.buffer[i] != 0xA5u) {
      TEST_EQ(fixture.buffer[i], 0xA5u);
      break;
    }
  }
  TEST_TRUE(true);

  /* And it is not retried: the phone would answer with the same size, so a
     retry is a guaranteed-useless radio round trip. */
  TEST_TRUE(fixture.art.gave_up);
  TEST_FALSE(art_transfer_request(&fixture.art));

  /* Exactly at the limit is fine — the boundary is <=, not <. */
  art_fixture_init(&fixture, 9u);
  static uint8_t max_payload[ART_MAX_BYTES];
  art_fill_pattern(max_payload, sizeof(max_payload), 0);
  const ArtChunk at_limit = art_chunk(9u, 64, 64, ART_FORMAT_COLOR_8BIT, 0u,
                                      max_payload, sizeof(max_payload));
  TEST_EQ(at_limit.total_bytes, (uint32_t)ART_MAX_BYTES);
  TEST_EQ(art_transfer_receive(&fixture.art, &at_limit, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_COMPLETE);
  TEST_MEM_EQ(fixture.buffer, max_payload, sizeof(max_payload));
}

static void test_art_oversized_total_is_refused(void) {
  /* A sender whose ART_TOTAL_BYTES alone is over the budget is refused even
     before the geometry is compared against it. */
  static ArtFixture fixture;
  art_fixture_init(&fixture, 11u);

  uint8_t payload[64];
  art_fill_pattern(payload, sizeof(payload), 0);

  ArtChunk chunk =
      art_chunk(11u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 64u);
  chunk.total_bytes = (uint32_t)ART_MAX_BYTES + 1u;
  TEST_EQ(art_transfer_receive(&fixture.art, &chunk, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_TOO_LARGE);
  TEST_TRUE(fixture.art.gave_up);
  TEST_EQ(fixture.art.received_bytes, 0u);
}

static void test_art_buffer_too_small_is_refused(void) {
  /* main.c allocates the buffer from the size the first chunk implies, so a
     buffer that cannot hold the payload means the malloc failed. Same answer
     as an oversized image: refuse the whole thing rather than store part of
     one. */
  static ArtFixture fixture;
  art_fixture_init(&fixture, 12u);

  uint8_t payload[64];
  art_fill_pattern(payload, sizeof(payload), 0);
  uint8_t tiny[16];
  memset(tiny, 0x5Au, sizeof(tiny));

  const ArtChunk chunk =
      art_chunk(12u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 16u);
  TEST_EQ(art_transfer_receive(&fixture.art, &chunk, tiny, sizeof(tiny)),
          ART_CHUNK_TOO_LARGE);
  TEST_EQ(tiny[0], 0x5Au); /* nothing written */
  TEST_FALSE(fixture.art.active);

  /* No buffer at all is the same refusal, and is not a crash. */
  art_fixture_init(&fixture, 13u);
  const ArtChunk none =
      art_chunk(13u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 16u);
  TEST_EQ(art_transfer_receive(&fixture.art, &none, NULL, 0),
          ART_CHUNK_TOO_LARGE);
}

/* --------------------------------- §12.5: retry limit honoured per token */

static void test_art_retry_limit_per_token(void) {
  /* §12.3: "at most twice per token, then gives up until the token changes."
     Two retries on top of the first attempt is three CMD_GET_ART messages,
     and never a fourth. */
  TEST_EQ(ART_MAX_RETRIES, 2);
  TEST_EQ(ART_MAX_ATTEMPTS, 3);

  static ArtFixture fixture;
  art_transfer_init(&fixture.art);
  memset(fixture.buffer, 0xA5, sizeof(fixture.buffer));

  TEST_EQ(art_transfer_on_status_token(&fixture.art, 500u), ART_TOKEN_FETCH);

  uint8_t payload[64];
  art_fill_pattern(payload, sizeof(payload), 0);
  const ArtChunk good =
      art_chunk(500u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 16u);
  const ArtChunk gap =
      art_chunk(500u, 8, 8, ART_FORMAT_COLOR_8BIT, 48u, payload + 48, 16u);

  /* Attempt 1, then retries 1 and 2, each broken by the same offset gap. */
  for (int attempt = 1; attempt <= ART_MAX_ATTEMPTS; attempt++) {
    TEST_TRUE(art_transfer_request(&fixture.art));
    TEST_EQ(fixture.art.attempts, attempt);
    TEST_EQ(art_transfer_receive(&fixture.art, &good, fixture.buffer,
                                 sizeof(fixture.buffer)),
            ART_CHUNK_ACCEPTED);
    TEST_EQ(art_transfer_receive(&fixture.art, &gap, fixture.buffer,
                                 sizeof(fixture.buffer)),
            ART_CHUNK_ABORTED);
  }

  /* The budget is spent. Asking again is refused, and stays refused however
     many times it is asked — a permanently failing image must not become a
     permanent radio loop. */
  TEST_FALSE(art_transfer_request(&fixture.art));
  TEST_TRUE(fixture.art.gave_up);
  for (int i = 0; i < 10; i++) {
    TEST_FALSE(art_transfer_request(&fixture.art));
  }
  TEST_EQ(fixture.art.attempts, ART_MAX_ATTEMPTS);

  /* Even a well-formed chunk for the abandoned token is now ignored. */
  TEST_EQ(art_transfer_receive(&fixture.art, &good, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_DROPPED);

  /* "...until the token changes." A new token is a new budget. */
  TEST_EQ(art_transfer_on_status_token(&fixture.art, 501u), ART_TOKEN_FETCH);
  TEST_FALSE(fixture.art.gave_up);
  TEST_EQ(fixture.art.attempts, 0);
  TEST_TRUE(art_transfer_request(&fixture.art));
}

static void test_art_retry_budget_survives_abort(void) {
  /* An abort must not silently reset the counter — that is exactly how a
     retry limit turns into an infinite loop. */
  static ArtFixture fixture;
  art_fixture_init(&fixture, 600u); /* attempt 1 spent */

  uint8_t payload[64];
  art_fill_pattern(payload, sizeof(payload), 0);
  const ArtChunk gap =
      art_chunk(600u, 8, 8, ART_FORMAT_COLOR_8BIT, 32u, payload + 32, 16u);

  TEST_EQ(art_transfer_receive(&fixture.art, &gap, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_ABORTED);
  TEST_EQ(fixture.art.attempts, 1);
  TEST_TRUE(art_transfer_request(&fixture.art));
  TEST_EQ(fixture.art.attempts, 2);
  TEST_EQ(art_transfer_receive(&fixture.art, &gap, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_ABORTED);
  TEST_TRUE(art_transfer_request(&fixture.art));
  TEST_EQ(fixture.art.attempts, 3);
  TEST_FALSE(art_transfer_request(&fixture.art));
}

static void test_art_discard_stops_requesting(void) {
  /* main.c calls this when a complete payload cannot be turned into a
     GBitmap: the bytes are fine, we simply cannot draw them, so asking for
     them again is pointless. */
  static ArtFixture fixture;
  art_fixture_init(&fixture, 700u);

  uint8_t payload[64];
  art_fill_pattern(payload, sizeof(payload), 0);
  const ArtChunk whole =
      art_chunk(700u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 64u);
  TEST_EQ(art_transfer_receive(&fixture.art, &whole, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_COMPLETE);

  art_transfer_discard(&fixture.art);
  TEST_FALSE(fixture.art.complete);
  TEST_TRUE(fixture.art.gave_up);
  TEST_FALSE(art_transfer_request(&fixture.art));
  /* Still no refetch, and still the same token. */
  TEST_EQ(art_transfer_on_status_token(&fixture.art, 700u),
          ART_TOKEN_UNCHANGED);
  art_transfer_discard(NULL); /* a NULL is a no-op, not a crash */
  TEST_TRUE(true);
}

/* ------------------------------- §12.5: token unchanged -> no refetch */

static void test_art_unchanged_token_never_refetches(void) {
  static ArtFixture fixture;
  art_transfer_init(&fixture.art);
  memset(fixture.buffer, 0xA5, sizeof(fixture.buffer));

  /* No token, and a STATUS that still says no token: nothing to do. */
  TEST_EQ(art_transfer_on_status_token(&fixture.art, 0u), ART_TOKEN_UNCHANGED);
  TEST_FALSE(art_transfer_request(&fixture.art));

  /* First real token: fetch. */
  TEST_EQ(art_transfer_on_status_token(&fixture.art, 900u), ART_TOKEN_FETCH);
  TEST_TRUE(art_transfer_request(&fixture.art));

  /* §12.1 step 2: "it never re-fetches an image it already has, including
     across a pause or a volume change" — which on the wire is a stream of
     STATUS messages all carrying the same token. */
  for (int i = 0; i < 20; i++) {
    TEST_EQ(art_transfer_on_status_token(&fixture.art, 900u),
            ART_TOKEN_UNCHANGED);
  }
  TEST_EQ(fixture.art.attempts, 1);

  /* Not even once the image is complete. */
  uint8_t payload[64];
  art_fill_pattern(payload, sizeof(payload), 0);
  const ArtChunk whole =
      art_chunk(900u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 64u);
  TEST_EQ(art_transfer_receive(&fixture.art, &whole, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_COMPLETE);
  TEST_EQ(art_transfer_on_status_token(&fixture.art, 900u),
          ART_TOKEN_UNCHANGED);
  TEST_FALSE(art_transfer_request(&fixture.art));
  TEST_EQ(fixture.art.attempts, 1);

  /* A NULL transfer answers UNCHANGED rather than dereferencing. */
  TEST_EQ(art_transfer_on_status_token(NULL, 900u), ART_TOKEN_UNCHANGED);
  TEST_FALSE(art_transfer_request(NULL));
}

static void test_art_token_change_and_clear(void) {
  static ArtFixture fixture;
  art_fixture_init(&fixture, 1000u);

  uint8_t payload[64];
  art_fill_pattern(payload, sizeof(payload), 0);
  const ArtChunk whole =
      art_chunk(1000u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 64u);
  TEST_EQ(art_transfer_receive(&fixture.art, &whole, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_COMPLETE);

  /* A new track: fetch, and the previous image is no longer held. */
  TEST_EQ(art_transfer_on_status_token(&fixture.art, 1001u), ART_TOKEN_FETCH);
  TEST_EQ(fixture.art.token, 1001u);
  TEST_FALSE(fixture.art.complete);
  TEST_EQ(fixture.art.attempts, 0);
  TEST_EQ(fixture.art.total_bytes, 0u);

  /* A chunk for the token we just left is now the stale one. */
  TEST_EQ(art_transfer_receive(&fixture.art, &whole, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_DROPPED);

  /* §12.1: token 0 means the media has no artwork. Clear everything. */
  TEST_EQ(art_transfer_on_status_token(&fixture.art, 0u), ART_TOKEN_CLEARED);
  TEST_EQ(fixture.art.token, 0u);
  TEST_FALSE(fixture.art.complete);
  TEST_FALSE(fixture.art.active);
  TEST_FALSE(art_transfer_request(&fixture.art));

  /* And a second 0 is not a second clear — nothing changed. */
  TEST_EQ(art_transfer_on_status_token(&fixture.art, 0u), ART_TOKEN_UNCHANGED);

  /* A mid-transfer token change abandons the partial buffer. */
  TEST_EQ(art_transfer_on_status_token(&fixture.art, 1002u), ART_TOKEN_FETCH);
  TEST_TRUE(art_transfer_request(&fixture.art));
  const ArtChunk partial =
      art_chunk(1002u, 8, 8, ART_FORMAT_COLOR_8BIT, 0u, payload, 32u);
  TEST_EQ(art_transfer_receive(&fixture.art, &partial, fixture.buffer,
                               sizeof(fixture.buffer)),
          ART_CHUNK_ACCEPTED);
  TEST_TRUE(fixture.art.active);
  TEST_EQ(art_transfer_on_status_token(&fixture.art, 1003u), ART_TOKEN_FETCH);
  TEST_FALSE(fixture.art.active);
  TEST_EQ(fixture.art.received_bytes, 0u);
}

static void test_art_transfer_init_is_idle(void) {
  ArtTransfer art;
  memset(&art, 0x5A, sizeof(art));
  art_transfer_init(&art);
  TEST_EQ(art.token, 0u);
  TEST_EQ(art.total_bytes, 0u);
  TEST_EQ(art.received_bytes, 0u);
  TEST_EQ(art.width, 0);
  TEST_EQ(art.height, 0);
  TEST_EQ(art.format, ART_FORMAT_NONE);
  TEST_EQ(art.attempts, 0);
  TEST_FALSE(art.active);
  TEST_FALSE(art.complete);
  TEST_FALSE(art.gave_up);
  art_transfer_init(NULL); /* not a crash */
  TEST_TRUE(true);
}

/* ------------------- §12.5: every §5.3 state renders with no artwork */

static void test_art_every_state_renders_without_artwork(void) {
  /* §12.3: "artwork is decorative. Every state in §5.3 must render correctly
     with no image." The status line is the whole of what §5.3 specifies, and
     it is computed from CastState alone — no ArtTransfer, no GBitmap, no
     token is an input to it. This test pins that: with an ArtTransfer that
     has no image and never will, every §5.3 state still produces its own
     non-empty line, and the art state cannot reach it to change one. */
  ArtTransfer art;
  art_transfer_init(&art);
  TEST_FALSE(art.complete);

  CastState state;
  cast_state_init(&state);

  /* Disconnected. */
  TEST_STR_EQ(protocol_status_line(&state), LINE_NO_SESSION);

  /* Connected, every playback state this revision models. */
  state.connected = true;
  static const struct {
    uint8_t playback_state;
    const char *line;
  } playback[] = {
      {PLAYBACK_IDLE, LINE_NO_MEDIA},
      {PLAYBACK_PLAYING, "Playing"},
      {PLAYBACK_PAUSED, "Paused"},
      {PLAYBACK_BUFFERING, "Buffering"},
      {PLAYBACK_UNKNOWN, "Unknown state"},
  };
  for (size_t i = 0; i < sizeof(playback) / sizeof(playback[0]); i++) {
    state.playback_state = playback[i].playback_state;
    TEST_STR_EQ(protocol_status_line(&state), playback[i].line);
  }

  /* Every error code, including the one §12.4 added, with and without text.
     An error line must never be crowded out by artwork, which on the watch
     is enforced by not drawing the art in an error state at all — here the
     assertion available to a pure test is that the line is still whole. */
  for (uint8_t code = ERROR_VERSION_MISMATCH; code <= ERROR_ART_TOO_LARGE;
       code++) {
    state.error_code = code;
    state.error_text[0] = '\0';
    const char *fallback = protocol_status_line(&state);
    TEST_TRUE(fallback != NULL);
    TEST_TRUE(fallback[0] != '\0');

    protocol_copy_utf8(state.error_text, sizeof(state.error_text),
                       "Cast device went away");
    TEST_STR_EQ(protocol_status_line(&state), "Cast device went away");
  }

  /* And the volume line, which shares the screen with the art, is likewise a
     pure function of CastState. */
  state.error_code = ERROR_NONE;
  state.error_text[0] = '\0';
  state.volume_percent = 40;
  char volume[24];
  protocol_volume_line(&state, volume, sizeof(volume));
  TEST_STR_EQ(volume, "Volume 40%");
}

/* -------------------------------------------------------------------- main */


/* ---- protocol.md §13 — device enumeration -------------------------------- */

static void test_device_list_starts_empty(void) {
  DeviceList list;
  device_list_init(&list);

  TEST_EQ(list.count, 0);
  TEST_EQ(list.selected, 0);
  /* Nothing known means the picker draws placeholders, not empty names. */
  TEST_TRUE(device_list_name(&list, 0) == NULL);
  TEST_EQ(device_list_next_missing(&list), DEVICE_LIST_NONE);
}

static void test_device_list_clamps_index(void) {
  TEST_EQ(device_list_clamp_index(0), 0);
  TEST_EQ(device_list_clamp_index(5), 5);
  TEST_EQ(device_list_clamp_index(-1), 0);
  TEST_EQ(device_list_clamp_index(-99999), 0);
  TEST_EQ(device_list_clamp_index(DEVICE_LIST_MAX), DEVICE_LIST_MAX - 1);
  TEST_EQ(device_list_clamp_index(99999), DEVICE_LIST_MAX - 1);
}

static void test_device_list_records_an_entry(void) {
  DeviceList list;
  device_list_init(&list);

  TEST_TRUE(device_list_receive(&list, 3, 1, "Living Room TV"));
  TEST_EQ(list.count, 3);
  TEST_STR_EQ(device_list_name(&list, 1), "Living Room TV");
  /* The other two slots are still unknown, not empty strings. */
  TEST_TRUE(device_list_name(&list, 0) == NULL);
  TEST_TRUE(device_list_name(&list, 2) == NULL);
}

static void test_device_list_finds_the_next_gap(void) {
  DeviceList list;
  device_list_init(&list);

  device_list_receive(&list, 3, 0, "Kitchen Speakers");
  TEST_EQ(device_list_next_missing(&list), 1);

  device_list_receive(&list, 3, 1, "Living Room TV");
  TEST_EQ(device_list_next_missing(&list), 2);

  device_list_receive(&list, 3, 2, "Bedroom Group");
  /* Walk finished. */
  TEST_EQ(device_list_next_missing(&list), DEVICE_LIST_NONE);
}

static void test_device_list_out_of_order_entries(void) {
  DeviceList list;
  device_list_init(&list);

  /* Replies can arrive in any order; the walk must still close every gap. */
  device_list_receive(&list, 3, 2, "Bedroom Group");
  TEST_EQ(device_list_next_missing(&list), 0);
  device_list_receive(&list, 3, 0, "Kitchen Speakers");
  TEST_EQ(device_list_next_missing(&list), 1);
  device_list_receive(&list, 3, 1, "Living Room TV");
  TEST_EQ(device_list_next_missing(&list), DEVICE_LIST_NONE);
  TEST_STR_EQ(device_list_name(&list, 2), "Bedroom Group");
}

static void test_device_list_growing_count_reopens_the_walk(void) {
  DeviceList list;
  device_list_init(&list);

  device_list_receive(&list, 1, 0, "Kitchen Speakers");
  TEST_EQ(device_list_next_missing(&list), DEVICE_LIST_NONE);

  /* A device appeared while the picker was open. */
  device_list_receive(&list, 2, 1, "Living Room TV");
  TEST_EQ(list.count, 2);
  TEST_STR_EQ(device_list_name(&list, 0), "Kitchen Speakers");
  TEST_STR_EQ(device_list_name(&list, 1), "Living Room TV");
}

static void test_device_list_shrinking_count_discards_stale_entries(void) {
  DeviceList list;
  device_list_init(&list);

  device_list_receive(&list, 3, 0, "Kitchen Speakers");
  device_list_receive(&list, 3, 1, "Living Room TV");
  device_list_receive(&list, 3, 2, "Bedroom Group");

  /* §13.3 rule 7 — two devices dropped off the network. Their names must go
     with them, or the picker offers a device that is no longer there. */
  device_list_receive(&list, 1, 0, "Kitchen Speakers");

  TEST_EQ(list.count, 1);
  TEST_STR_EQ(device_list_name(&list, 0), "Kitchen Speakers");
  TEST_TRUE(device_list_name(&list, 1) == NULL);
  TEST_TRUE(device_list_name(&list, 2) == NULL);
  TEST_EQ(device_list_next_missing(&list), DEVICE_LIST_NONE);
}

static void test_device_list_shrinking_pulls_the_selection_back(void) {
  DeviceList list;
  device_list_init(&list);

  device_list_receive(&list, 4, 0, "A");
  device_list_move_selection(&list, 3);
  TEST_EQ(list.selected, 3);

  /* The selected row no longer exists; the cursor must land on a real one. */
  device_list_receive(&list, 2, 0, "A");
  TEST_EQ(list.selected, 1);

  device_list_receive(&list, 0, 0, NULL);
  TEST_EQ(list.selected, 0);
}

static void test_device_list_rejects_an_out_of_range_entry(void) {
  DeviceList list;
  device_list_init(&list);

  /* Count applies, the entry does not: index 5 is past a list of 2. */
  TEST_FALSE(device_list_receive(&list, 2, 5, "Ghost"));
  TEST_EQ(list.count, 2);
  TEST_TRUE(device_list_name(&list, 0) == NULL);
}

static void test_device_list_caps_the_count(void) {
  DeviceList list;
  device_list_init(&list);

  /* §13.3 rule 1 — the phone should cap this, but the watch indexes a fixed
     array with it, so it clamps rather than trusts. */
  device_list_receive(&list, 200, 0, "Kitchen Speakers");
  TEST_EQ(list.count, DEVICE_LIST_MAX);
}

static void test_device_list_truncates_a_long_name(void) {
  DeviceList list;
  device_list_init(&list);

  /* Four-byte code points: a naive cut lands mid-sequence. */
  device_list_receive(&list, 1, 0, "\xF0\x9F\x93\xBA\xF0\x9F\x93\xBA\xF0\x9F\x93\xBA"
                                   "\xF0\x9F\x93\xBA\xF0\x9F\x93\xBA\xF0\x9F\x93\xBA"
                                   "\xF0\x9F\x93\xBA\xF0\x9F\x93\xBA\xF0\x9F\x93\xBA"
                                   "\xF0\x9F\x93\xBA\xF0\x9F\x93\xBA\xF0\x9F\x93\xBA");
  const char *name = device_list_name(&list, 0);
  TEST_TRUE(name != NULL);

  size_t len = strlen(name);
  TEST_TRUE(len < DEVICE_NAME_MAX_BYTES);
  /* Whole code points only: every 4-byte lead byte kept all its continuations. */
  TEST_EQ(len % 4, 0);
}

static void test_device_list_selection_saturates(void) {
  DeviceList list;
  device_list_init(&list);
  device_list_receive(&list, 3, 0, "A");

  TEST_EQ(device_list_move_selection(&list, 1), 1);
  TEST_EQ(device_list_move_selection(&list, 1), 2);
  /* No wrap at the bottom — holding DOWN must not loop back to the top. */
  TEST_EQ(device_list_move_selection(&list, 1), 2);
  TEST_EQ(device_list_move_selection(&list, 99), 2);

  TEST_EQ(device_list_move_selection(&list, -1), 1);
  TEST_EQ(device_list_move_selection(&list, -1), 0);
  TEST_EQ(device_list_move_selection(&list, -1), 0);
  TEST_EQ(device_list_move_selection(&list, -99999), 0);
}

static void test_device_list_selection_on_an_empty_list(void) {
  DeviceList list;
  device_list_init(&list);

  TEST_EQ(device_list_move_selection(&list, 1), 0);
  TEST_EQ(device_list_move_selection(&list, -1), 0);
  TEST_EQ(list.count, 0);
}

static void test_device_list_null_is_a_no_op(void) {
  /* Every other entry point in this file tolerates NULL; these must too. */
  device_list_init(NULL);
  TEST_FALSE(device_list_receive(NULL, 1, 0, "x"));
  TEST_EQ(device_list_next_missing(NULL), DEVICE_LIST_NONE);
  TEST_TRUE(device_list_name(NULL, 0) == NULL);
  TEST_EQ(device_list_move_selection(NULL, 1), 0);
}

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

  /* protocol.md §12 — album art. */
  TEST_RUN(test_art_transfer_init_is_idle);
  TEST_RUN(test_art_payload_size_both_formats);
  TEST_RUN(test_art_clamp_edge);
  TEST_RUN(test_art_reverse_bits);
  TEST_RUN(test_art_assembles_in_order);
  TEST_RUN(test_art_single_chunk_transfer);
  TEST_RUN(test_art_stale_token_chunk_dropped);
  TEST_RUN(test_art_chunk_before_any_request_dropped);
  TEST_RUN(test_art_offset_gap_aborts);
  TEST_RUN(test_art_backwards_offset_aborts);
  TEST_RUN(test_art_first_chunk_must_start_at_zero);
  TEST_RUN(test_art_geometry_change_aborts);
  TEST_RUN(test_art_total_bytes_must_match_geometry);
  TEST_RUN(test_art_overrunning_chunk_rejected);
  TEST_RUN(test_art_oversized_is_refused_not_truncated);
  TEST_RUN(test_art_oversized_total_is_refused);
  TEST_RUN(test_art_buffer_too_small_is_refused);
  TEST_RUN(test_art_retry_limit_per_token);
  TEST_RUN(test_art_retry_budget_survives_abort);
  TEST_RUN(test_art_discard_stops_requesting);
  TEST_RUN(test_art_unchanged_token_never_refetches);
  TEST_RUN(test_art_token_change_and_clear);
  TEST_RUN(test_art_every_state_renders_without_artwork);

  TEST_RUN(test_device_list_starts_empty);
  TEST_RUN(test_device_list_clamps_index);
  TEST_RUN(test_device_list_records_an_entry);
  TEST_RUN(test_device_list_finds_the_next_gap);
  TEST_RUN(test_device_list_out_of_order_entries);
  TEST_RUN(test_device_list_growing_count_reopens_the_walk);
  TEST_RUN(test_device_list_shrinking_count_discards_stale_entries);
  TEST_RUN(test_device_list_shrinking_pulls_the_selection_back);
  TEST_RUN(test_device_list_rejects_an_out_of_range_entry);
  TEST_RUN(test_device_list_caps_the_count);
  TEST_RUN(test_device_list_truncates_a_long_name);
  TEST_RUN(test_device_list_selection_saturates);
  TEST_RUN(test_device_list_selection_on_an_empty_list);
  TEST_RUN(test_device_list_null_is_a_no_op);

  return TEST_REPORT();
}
