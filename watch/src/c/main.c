/*
 * main.c — Cast Remote watch app.
 *
 * Everything that touches pebble.h lives here: window, layers, click handlers
 * and AppMessage dictionary read/write. Every *decision* (clamping, UTF-8
 * truncation, which line to show, the next request id) is delegated to
 * protocol.h so it can be tested on the host.
 *
 * Buttons (README_ARCH.md §1 and §14 Phase 3):
 *   UP           volume +5
 *   DOWN         volume -5
 *   SELECT       play/pause
 *   long SELECT  mute
 *   long UP      seek +30s   (CMD_SEEK_DELTA)
 *   long DOWN    seek -30s   (CMD_SEEK_DELTA)
 *
 * See click_config_provider() for the gesture trade-off that seek forced:
 * UP/DOWN no longer auto-repeat.
 *
 * The watch renders only what a STATUS told it (protocol.md §6.3); a button
 * press never optimistically paints a new state. The one thing it does compute
 * locally is the playback position, which protocol_extrapolate_position()
 * advances between snapshots from a base that every STATUS resets (§6).
 *
 * Album art (protocol.md §12) is pulled, never pushed: a STATUS carrying a
 * token we do not already hold makes us send CMD_GET_ART, and the run of
 * ART_CHUNK messages that comes back is reassembled by the pure state machine
 * in protocol.c. This file owns only the two things that cannot be pure: the
 * wire buffer (malloc'd on the first chunk, freed the moment the GBitmap owns
 * the pixels) and the GBitmap itself. Artwork is decorative — see
 * art_is_visible() for the rule that keeps it from ever covering an error.
 */
#include <pebble.h>

#include "protocol.h"

/* ------------------------------------------------------------------ state */

/*
 * ART_EDGE — the longest edge we ask the phone for, in pixels (§12.1 step 3).
 *
 * Two ceilings meet here. The protocol one is ART_MAX_BYTES = 4096, and a
 * format-1 (8-bit colour) square is exactly width * height bytes, so 64x64 is
 * 4096 on the nose: 64 is the hard ceiling for a colour platform, not a
 * comfortable default. The other ceiling is the layout — the art shares the
 * screen with five lines of text (device, title, state, volume, position) and
 * has to give all five of them room, so the right edge is the largest one
 * that still leaves the text legible rather than the largest one that fits in
 * the byte budget.
 *
 *   emery   200x228 rect  -> 64  (4096 B colour; 228px of height swallows a
 *                                 64px square and still leaves 150 for text)
 *   gabbro  260x260 round -> 64  (4096 B; by far the roomiest screen)
 *   chalk   180x180 round -> 40  (1600 B; a round 180 has perhaps 140px of
 *                                 full-width vertical band before the circle
 *                                 starts eating the ends of lines, and the
 *                                 five text lines want ~105 of it)
 *   144x168 rect          -> 48  (2304 B colour on basalt, 288 B 1-bit on
 *                                 aplite/diorite/flint; 48 leaves 104px for
 *                                 the text block, which is exactly what the
 *                                 compact line heights need)
 *
 * The phone preserves the aspect ratio (§12.5), so what comes back may be
 * narrower or shorter than ART_EDGE; the art layer reserves the square and
 * centres whatever actually arrives inside it.
 */
#if defined(PBL_ROUND)
#  if PBL_DISPLAY_WIDTH >= 240
#    define ART_EDGE 64
#  else
#    define ART_EDGE 40
#  endif
#elif PBL_DISPLAY_WIDTH >= 200
#  define ART_EDGE 64
#else
#  define ART_EDGE 48
#endif

/* A colour square of ART_EDGE must fit the §12.3 budget. This is the check
   that would have caught "let's try 72" at compile time rather than as a
   silent ERROR_ART_TOO_LARGE on the watch. */
typedef char art_edge_fits_the_byte_budget
    [((ART_EDGE) * (ART_EDGE) <= ART_MAX_BYTES) ? 1 : -1];

/* §12.2: format 1 is 8-bit GColor8, format 2 is 1-bit MSB-first. PBL_COLOR /
   PBL_BW rather than a platform list, so flint (144x168 and black-and-white,
   like aplite and diorite) lands on the 1-bit path without being named. */
#ifdef PBL_COLOR
#  define ART_WIRE_FORMAT ((uint8_t)ART_FORMAT_COLOR_8BIT)
#  define ART_GBITMAP_FORMAT GBitmapFormat8Bit
#else
#  define ART_WIRE_FORMAT ((uint8_t)ART_FORMAT_BW_1BIT)
#  define ART_GBITMAP_FORMAT GBitmapFormat1Bit
#endif

static Window *s_window;
static Layer *s_art_layer;
static TextLayer *s_device_layer;
static TextLayer *s_title_layer;
static TextLayer *s_state_layer;
static TextLayer *s_volume_layer;
static TextLayer *s_time_layer;

/* The last confirmed snapshot. Static storage, so protocol_status_line() may
   hand back a pointer into s_cast_state.error_text safely. */
static CastState s_cast_state;

static uint32_t s_request_id;
static bool s_have_status;   /* a STATUS (or ERROR) has arrived at least once */
static bool s_link_failed;   /* the last outbox attempt failed */

/* Position extrapolation (protocol.md §6, README_ARCH.md §9). s_status_time is
   the wall clock at which s_cast_state.position_seconds was confirmed; the
   displayed position is that base plus the seconds since. Every inbound
   message resets the base, so the local clock can never drift past a value
   the phone confirmed. s_tick_timer exists only while media is playing. */
static AppTimer *s_tick_timer;
static time_t s_status_time;

/* Album art (protocol.md §12). protocol.c owns the decisions in s_art; this
   file owns the two allocations, and every path that can invalidate them ends
   in free_art_buffer() / free_art_bitmap().

   s_art_buffer holds the raw wire payload only while it is being assembled:
   once the GBitmap has copied the rows out, the buffer is freed immediately,
   so the steady-state cost is one bitmap rather than a bitmap plus a copy of
   its pixels. s_layout_mode caches which of the two layouts the layers are
   currently arranged in, so render() is not resizing frames once a second. */
static ArtTransfer s_art;
static uint8_t *s_art_buffer;
static size_t s_art_buffer_size;
static GBitmap *s_art_bitmap;
static int s_layout_mode; /* -1 unknown, 0 text only, 1 text + art */

/* TextLayer keeps the pointer it is given, so every buffer below has static
   storage duration. Never pass a stack-local array to text_layer_set_text(). */
static char s_device_text[DEVICE_NAME_MAX_BYTES];
static char s_title_text[TITLE_MAX_BYTES];
static char s_state_text[ERROR_TEXT_MAX_BYTES];
static char s_volume_text[24];
static char s_time_text[40];

static const char k_line_phone_unavailable[] = "Phone unavailable";
static const char k_line_open_companion[] = "Open Android app";
static const char k_placeholder_device[] = "Cast Remote";
static const char k_placeholder_title[] = "No media";

/* ------------------------------------------------------- position + timer */

/* §13 — the device picker. A window of its own, created on first use, because
   the remote screen has no gestures left: all six UP/DOWN/SELECT slots are
   spent (see the trade-off note above click_config_provider). Inside this
   window a MenuLayer owns UP/DOWN/SELECT and BACK returns, which is the whole
   reason a second window is cheaper than another chord on the first. */
static DeviceList s_devices;
static Window *s_picker_window;
static MenuLayer *s_picker_menu;
static bool s_picker_open;
static AppTimer *s_picker_timer;

/* How often an open picker re-asks. Discovery warms up after the picker opens
   (§13.3 rule 5), so "no devices" is usually "not yet"; this is also what
   keeps a list that grows or shrinks in view, and what stops the phone
   scanning once the window closes and the timer is cancelled. */
#define PICKER_POLL_MS 2000

/* Does this platform actually have a touchscreen?
 *
 * There is no PBL_TOUCH capability define. What the SDK does instead is stub
 * the whole touch API as function-like macros on the watches without one:
 *
 *     #define touch_service_subscribe(...) (0)
 *
 * so testing for the macro is the question. It also has to be asked, rather
 * than ignored: with the calls preprocessed away the handler below becomes
 * unreferenced and the build warns.
 *
 * emery, flint and gabbro have the real API; aplite, basalt, chalk and
 * diorite are stubs.
 */
#ifdef touch_service_subscribe
#define CAST_REMOTE_HAS_TOUCH 0
#else
#define CAST_REMOTE_HAS_TOUCH 1
#endif

#if CAST_REMOTE_HAS_TOUCH
/* A tap on the remote screen's device row opens the picker, for the watches
   that have a touchscreen. Long BACK does the same thing and is the only way
   in on the ones that do not, so neither is load-bearing on its own. */
static int16_t s_touch_down_x;
static int16_t s_touch_down_y;
static bool s_touch_down_valid;

/* How far a finger may travel and still count as a tap rather than a swipe.
   Generous, because the target is a text row on a small screen and a missed
   tap is a worse outcome than an over-eager one — the picker costs one BACK
   press to leave. */
#define TOUCH_TAP_SLOP 12
#endif /* CAST_REMOTE_HAS_TOUCH */

static void render(void);
static void send_get_art(void);
static void send_command(uint8_t command, int32_t argument);
static void picker_schedule_poll(void);
static void picker_open(void);
static void apply_layout(bool with_art);

/* ---------------------------------------------------------------- art memory */

static void free_art_buffer(void) {
  if (s_art_buffer != NULL) {
    free(s_art_buffer);
    s_art_buffer = NULL;
  }
  s_art_buffer_size = 0;
}

static void free_art_bitmap(void) {
  if (s_art_bitmap != NULL) {
    gbitmap_destroy(s_art_bitmap);
    s_art_bitmap = NULL;
  }
}

/* Everything artwork owns, gone. Called on a token change, on a give-up and
   from deinit — the three places a leak would otherwise hide. */
static void free_art(void) {
  free_art_buffer();
  free_art_bitmap();
}

/* Turn the assembled wire payload into a GBitmap.
 *
 * ROW BY ROW, DELIBERATELY. §12.2 packs each wire row to the byte and stops:
 * a 40px 1-bit row is 5 bytes. A GBitmap row is whatever the firmware says it
 * is — GBitmapFormat1Bit rounds the stride up to 4 bytes, so that same row is
 * 8 bytes in the bitmap. A single memcpy of the whole payload would therefore
 * shear the image diagonally on every 1-bit platform, and would be right only
 * by luck on the 8-bit ones. gbitmap_get_bytes_per_row() is the only source
 * of truth for the destination stride.
 *
 * The 1-bit path also reverses each byte: §12.2 puts the leftmost pixel in
 * the MSB, and a Pebble 1-bit bitmap puts it in the LSB. Without the reversal
 * the image comes out mirrored in blocks of eight pixels.
 */
static bool build_art_bitmap(void) {
  free_art_bitmap();

  if (s_art_buffer == NULL || s_art.width == 0u || s_art.height == 0u) {
    return false;
  }
  /* We asked for one format (§12.1 step 3); anything else we cannot draw. */
  if (s_art.format != ART_WIRE_FORMAT) {
    APP_LOG(APP_LOG_LEVEL_ERROR, "art format %u", (unsigned int)s_art.format);
    return false;
  }

  const uint32_t wire_stride = art_bytes_per_row(s_art.width, s_art.format);
  if (wire_stride == 0u) {
    return false;
  }

  GBitmap *bitmap = gbitmap_create_blank(GSize(s_art.width, s_art.height),
                                         ART_GBITMAP_FORMAT);
  if (bitmap == NULL) {
    APP_LOG(APP_LOG_LEVEL_ERROR, "gbitmap_create_blank failed");
    return false;
  }

  uint8_t *dst = gbitmap_get_data(bitmap);
  const uint16_t dst_stride = gbitmap_get_bytes_per_row(bitmap);
  if (dst == NULL || dst_stride == 0u) {
    gbitmap_destroy(bitmap);
    return false;
  }

  const uint32_t copy =
      (wire_stride < (uint32_t)dst_stride) ? wire_stride : (uint32_t)dst_stride;
  for (uint32_t row = 0u; row < (uint32_t)s_art.height; row++) {
    const uint8_t *in = s_art_buffer + (row * wire_stride);
    uint8_t *out = dst + (row * (uint32_t)dst_stride);
    for (uint32_t i = 0u; i < copy; i++) {
#ifdef PBL_COLOR
      out[i] = in[i]; /* one GColor8 byte per pixel, already in argb order */
#else
      out[i] = art_reverse_bits(in[i]); /* MSB-first wire -> LSB-first bitmap */
#endif
    }
  }

  s_art_bitmap = bitmap;
  return true;
}

/* §12.3: "artwork is decorative ... every state in §5.3 must render correctly
   with no image". The strongest way to guarantee that is to not draw the art
   at all whenever the screen has something more important to say: an error,
   a dead link, a session that is not connected, or no snapshot yet. Those are
   exactly the states whose one line of text needs the whole screen, and they
   then get the identical layout the app shipped with before artwork existed.
   The bitmap is kept, not freed — the error passes, the art comes back. */
static bool art_is_visible(void) {
  return s_art_bitmap != NULL && s_have_status && !s_link_failed &&
         s_cast_state.error_code == (uint8_t)ERROR_NONE &&
         s_cast_state.connected;
}

static void art_update_proc(Layer *layer, GContext *ctx) {
  if (s_art_bitmap == NULL) {
    return;
  }
  const GRect bounds = layer_get_bounds(layer);
  const GRect image = gbitmap_get_bounds(s_art_bitmap);

  /* §12.5: the phone preserves the aspect ratio, so the image is at most
     ART_EDGE on its longest side but may be narrower. Centre it in the square
     we reserved rather than stretching it. */
  const GRect dest = GRect(
      (int16_t)(bounds.origin.x + ((bounds.size.w - image.size.w) / 2)),
      (int16_t)(bounds.origin.y + ((bounds.size.h - image.size.h) / 2)),
      image.size.w, image.size.h);

  graphics_context_set_compositing_mode(ctx, GCompOpAssign);
  graphics_draw_bitmap_in_rect(ctx, s_art_bitmap, dest);
}

/* The position to show right now: the last confirmed one, advanced locally by
   the seconds since it was confirmed. protocol_extrapolate_position() decides
   whether it may advance at all and where it saturates; all main.c supplies is
   the elapsed wall-clock time. */
static uint32_t displayed_position(void) {
  uint32_t elapsed = 0u;
  if (s_have_status) {
    const time_t now = time(NULL);
    /* A backwards clock (timezone change, NTP step) must not rewind the
       display, so a negative difference reads as zero elapsed. */
    if (now > s_status_time) {
      elapsed = (uint32_t)(now - s_status_time);
    }
  }
  return protocol_extrapolate_position(&s_cast_state, elapsed);
}

static void cancel_tick(void) {
  if (s_tick_timer != NULL) {
    app_timer_cancel(s_tick_timer);
    s_tick_timer = NULL;
  }
}

static void tick_callback(void *data) {
  (void)data;
  s_tick_timer = NULL;   /* it has fired; the handle is dead */
  render();              /* re-arms itself via schedule_tick() if still playing */
}

/* README_ARCH.md §9: no timer runs unless something is actually moving. The
   second hand is only meaningful while a connected, error-free session is
   PLAYING; every other state freezes the clock, so the timer is cancelled
   rather than left ticking against a value that cannot change. */
static void schedule_tick(void) {
  const bool advancing = s_have_status && !s_link_failed &&
                         s_cast_state.error_code == (uint8_t)ERROR_NONE &&
                         s_cast_state.connected &&
                         s_cast_state.playback_state == (uint8_t)PLAYBACK_PLAYING;
  if (!advancing) {
    cancel_tick();
    return;
  }
  if (s_tick_timer == NULL) {
    s_tick_timer = app_timer_register(1000, tick_callback, NULL);
  }
}

/* -------------------------------------------------------------- rendering */

static void render_time_line(void) {
  const uint32_t position = displayed_position();

  /* Nothing worth a clock: no snapshot yet, or an idle session at 0:00 with
     no duration. Better a blank line than "0:00 / --:--". */
  if (!s_have_status ||
      (s_cast_state.duration_seconds == 0u && position == 0u)) {
    s_time_text[0] = '\0';
    return;
  }

  char position_text[PROTOCOL_TIME_MAX_BYTES];
  char duration_text[PROTOCOL_TIME_MAX_BYTES];
  protocol_format_time(position, position_text, sizeof(position_text));
  /* §1: duration 0 is unknown or live — that is what "--:--" is for. */
  protocol_format_time((s_cast_state.duration_seconds > 0u)
                           ? s_cast_state.duration_seconds
                           : PROTOCOL_TIME_UNKNOWN,
                       duration_text, sizeof(duration_text));
  snprintf(s_time_text, sizeof(s_time_text), "%s / %s", position_text,
           duration_text);
}

/* Rebuild every static buffer from s_cast_state, then push them at the layers.
   text_layer_set_text() marks the layer dirty, which is what redraws us. */
static void render(void) {
  const char *device = (s_cast_state.device_name[0] != '\0')
                           ? s_cast_state.device_name
                           : k_placeholder_device;
  protocol_copy_utf8(s_device_text, sizeof(s_device_text), device);

  const char *title =
      (s_cast_state.title[0] != '\0') ? s_cast_state.title : k_placeholder_title;
  protocol_copy_utf8(s_title_text, sizeof(s_title_text), title);

  /* README_ARCH.md §5.3 — the two transport-level states are ours to know;
     everything else comes from the snapshot. */
  const char *status;
  if (s_link_failed) {
    status = k_line_phone_unavailable;
  } else if (!s_have_status) {
    status = k_line_open_companion;
  } else {
    status = protocol_status_line(&s_cast_state);
  }
  protocol_copy_utf8(s_state_text, sizeof(s_state_text), status);

  protocol_volume_line(&s_cast_state, s_volume_text, sizeof(s_volume_text));
  render_time_line();

  if (s_device_layer != NULL) {
    /* Only re-frame the layers when the artwork actually appears or goes
       away; render() runs once a second while playing and moving six frames
       every tick would be pure churn. */
    const bool with_art = art_is_visible();
    if (s_layout_mode != (with_art ? 1 : 0)) {
      apply_layout(with_art);
    }
    if (s_art_layer != NULL) {
      layer_mark_dirty(s_art_layer);
    }

    text_layer_set_text(s_device_layer, s_device_text);
    text_layer_set_text(s_title_layer, s_title_text);
    text_layer_set_text(s_state_layer, s_state_text);
    text_layer_set_text(s_volume_layer, s_volume_text);
    text_layer_set_text(s_time_layer, s_time_text);
  }

  /* Every path that can change what the clock is doing ends here, so this is
     the one place that has to decide whether the timer should be running. */
  schedule_tick();
}

/* ----------------------------------------------------------------- layers */

static TextLayer *make_text_layer(Layer *parent, GRect frame, const char *font,
                                  GColor colour) {
  TextLayer *layer = text_layer_create(frame);
  if (layer == NULL) {
    return NULL;
  }
  text_layer_set_background_color(layer, GColorClear);
  text_layer_set_text_color(layer, colour);
  text_layer_set_font(layer, fonts_get_system_font(font));
  text_layer_set_text_alignment(layer, GTextAlignmentCenter);
  text_layer_set_overflow_mode(layer, GTextOverflowModeTrailingEllipsis);
  layer_add_child(parent, text_layer_get_layer(layer));
  return layer;
}

/* Two layouts, and the one without artwork is the one the app shipped with.
 *
 * apply_layout(false) is byte-for-byte the proportional layout from before
 * §12 existed, so every README_ARCH.md §5.3 state — including the ones that
 * are nothing but one line of error text — renders exactly as it was already
 * verified to. Artwork can only ever ADD the second layout; it can never
 * degrade the first. That is what "art is decorative" has to mean in code.
 *
 * apply_layout(true) reserves a square of ART_EDGE at the top and hands the
 * five text lines fixed, font-sized heights below it instead of proportional
 * ones: with 40-64px gone from the height there is no longer slack to
 * distribute, so the lines are given exactly what their fonts need and the
 * whole block is centred in what is left. On a round display the horizontal
 * inset grows to ~22% of the width, because the bottom line now sits far
 * enough down the circle that a 4px inset would run its ends off the glass.
 */
static void apply_layout(bool with_art) {
  if (s_window == NULL || s_device_layer == NULL) {
    return;
  }

  Layer *root = window_get_root_layer(s_window);
  const GRect bounds = layer_get_unobstructed_bounds(root);
  const int16_t h = bounds.size.h;

  int16_t inset;
  int16_t device_h;
  int16_t title_h;
  int16_t state_h;
  int16_t volume_h;
  int16_t time_h;
  int16_t y;
  const char *title_font;

  if (!with_art) {
    inset = PBL_IF_ROUND_ELSE(18, 4);
    device_h = (int16_t)((h * 13) / 100);
    title_h = (int16_t)((h * 27) / 100);
    state_h = (int16_t)((h * 17) / 100);
    volume_h = (int16_t)((h * 16) / 100);
    time_h = (int16_t)((h * 12) / 100);
    y = (int16_t)(bounds.origin.y + ((h * 5) / 100));
    title_font = (bounds.size.w >= 180) ? FONT_KEY_GOTHIC_24_BOLD
                                        : FONT_KEY_GOTHIC_18_BOLD;
    if (s_art_layer != NULL) {
      layer_set_hidden(s_art_layer, true);
    }
  } else {
    /* "Tall" is decided on height, not width: chalk is 180 wide but only 180
       tall and round with it, so it belongs with the small screens here even
       though its no-art layout uses the big title font. */
    const bool tall = (h >= 200);
    inset = PBL_IF_ROUND_ELSE((int16_t)((bounds.size.w * 22) / 100), 4);
    device_h = tall ? 20 : 18;
    title_h = tall ? 30 : 24;
    state_h = tall ? 26 : 22;
    volume_h = tall ? 26 : 22;
    time_h = tall ? 20 : 18;
    title_font = tall ? FONT_KEY_GOTHIC_24_BOLD : FONT_KEY_GOTHIC_18_BOLD;

    const int16_t gap = tall ? 8 : 6;
    const int16_t text_h =
        (int16_t)(device_h + title_h + state_h + volume_h + time_h);
    const int16_t block = (int16_t)(ART_EDGE + gap + text_h);

    y = bounds.origin.y;
    if (h > block) {
      y = (int16_t)(y + ((h - block) / 2));
    }

    if (s_art_layer != NULL) {
      layer_set_frame(s_art_layer,
                      GRect(bounds.origin.x, y, bounds.size.w, ART_EDGE));
      layer_set_hidden(s_art_layer, false);
    }
    y = (int16_t)(y + ART_EDGE + gap);
  }

  const int16_t x = (int16_t)(bounds.origin.x + inset);
  const int16_t w = (int16_t)(bounds.size.w - (2 * inset));

  text_layer_set_font(s_title_layer, fonts_get_system_font(title_font));

  layer_set_frame(text_layer_get_layer(s_device_layer),
                  GRect(x, y, w, device_h));
  y = (int16_t)(y + device_h);
  layer_set_frame(text_layer_get_layer(s_title_layer), GRect(x, y, w, title_h));
  y = (int16_t)(y + title_h);
  layer_set_frame(text_layer_get_layer(s_state_layer), GRect(x, y, w, state_h));
  y = (int16_t)(y + state_h);
  layer_set_frame(text_layer_get_layer(s_volume_layer),
                  GRect(x, y, w, volume_h));
  y = (int16_t)(y + volume_h);
  layer_set_frame(text_layer_get_layer(s_time_layer), GRect(x, y, w, time_h));

  s_layout_mode = with_art ? 1 : 0;
}

/* README_ARCH.md §5.2 leaves this unimplemented; this is the implementation.
   The frames all come from apply_layout(), so this only has to create the
   layers once, in z-order, with the colours and fonts that never change. */
static void setup_layers(Window *window) {
  Layer *root = window_get_root_layer(window);
  const GRect bounds = layer_get_unobstructed_bounds(root);
  const GRect placeholder = GRect(bounds.origin.x, bounds.origin.y, 0, 0);

  s_art_layer = layer_create(placeholder);
  if (s_art_layer != NULL) {
    layer_set_update_proc(s_art_layer, art_update_proc);
    layer_set_hidden(s_art_layer, true);
    layer_add_child(root, s_art_layer);
  }

  s_device_layer = make_text_layer(root, placeholder, FONT_KEY_GOTHIC_14,
                                   PBL_IF_COLOR_ELSE(GColorLightGray, GColorWhite));
  s_title_layer = make_text_layer(root, placeholder, FONT_KEY_GOTHIC_18_BOLD,
                                  GColorWhite);
  s_state_layer = make_text_layer(root, placeholder, FONT_KEY_GOTHIC_18,
                                  PBL_IF_COLOR_ELSE(GColorPictonBlue, GColorWhite));
  s_volume_layer = make_text_layer(root, placeholder, FONT_KEY_GOTHIC_18_BOLD,
                                   PBL_IF_COLOR_ELSE(GColorYellow, GColorWhite));
  s_time_layer = make_text_layer(root, placeholder, FONT_KEY_GOTHIC_14,
                                 PBL_IF_COLOR_ELSE(GColorLightGray, GColorWhite));

  s_layout_mode = -1;
  apply_layout(art_is_visible());
}

static void destroy_layers(void) {
  if (s_art_layer != NULL) {
    layer_destroy(s_art_layer);
    s_art_layer = NULL;
  }
  if (s_time_layer != NULL) {
    text_layer_destroy(s_time_layer);
    s_time_layer = NULL;
  }
  if (s_volume_layer != NULL) {
    text_layer_destroy(s_volume_layer);
    s_volume_layer = NULL;
  }
  if (s_state_layer != NULL) {
    text_layer_destroy(s_state_layer);
    s_state_layer = NULL;
  }
  if (s_title_layer != NULL) {
    text_layer_destroy(s_title_layer);
    s_title_layer = NULL;
  }
  if (s_device_layer != NULL) {
    text_layer_destroy(s_device_layer);
    s_device_layer = NULL;
  }
  s_layout_mode = -1;
}

static void window_load(Window *window) {
  setup_layers(window);
  render();
}

static void window_unload(Window *window) {
  (void)window;
  destroy_layers();
}

/* ------------------------------------------------------------------ outbox */

static void send_command(uint8_t command, int32_t argument) {
  DictionaryIterator *out = NULL;
  AppMessageResult result = app_message_outbox_begin(&out);
  if (result != APP_MSG_OK || out == NULL) {
    APP_LOG(APP_LOG_LEVEL_ERROR, "outbox_begin: %d", (int)result);
    s_link_failed = true;
    render();
    return;
  }

  /* Only the two delta commands carry an argument, and each has its own
     limit (protocol.md §3): +/-20 points of volume, +/-300 seconds of seek. */
  if (command == (uint8_t)CMD_VOLUME_DELTA) {
    argument = protocol_clamp_volume_delta(argument);
  } else if (command == (uint8_t)CMD_SEEK_DELTA) {
    argument = protocol_clamp_seek_delta(argument);
  } else if (command == (uint8_t)CMD_LIST_DEVICES ||
             command == (uint8_t)CMD_SELECT_DEVICE) {
    /* §13 — a device index. Clamped to what this watch's fixed-size list can
       hold; the phone separately refuses an index outside its *live* count,
       because only it knows what is still on the network (§13.3 rule 4). */
    argument = (int32_t)device_list_clamp_index(argument);
  } else {
    argument = 0;
  }

  s_request_id = protocol_next_request_id(s_request_id);

  dict_write_uint8(out, (uint32_t)KEY_PROTOCOL_VERSION,
                   (uint8_t)PROTOCOL_VERSION_VALUE);
  dict_write_uint8(out, (uint32_t)KEY_MESSAGE_TYPE, (uint8_t)MSG_COMMAND);
  dict_write_uint32(out, (uint32_t)KEY_REQUEST_ID, s_request_id);
  dict_write_uint8(out, (uint32_t)KEY_COMMAND, command);
  dict_write_int32(out, (uint32_t)KEY_ARGUMENT, argument);

  result = app_message_outbox_send();
  if (result != APP_MSG_OK) {
    APP_LOG(APP_LOG_LEVEL_ERROR, "outbox_send: %d", (int)result);
    s_link_failed = true;
    render();
  }
}

/* §12.1 step 3 — ask for the artwork of the token we are holding.
 *
 * Not routed through send_command(): this is the only command that carries
 * keys beyond COMMAND/ARGUMENT, and — unlike every other command — a failure
 * to send it must stay invisible. §12.3 says a failed transfer is never an
 * error the user sees, so a dead outbox here leaves the artwork blank and the
 * status line alone rather than painting "Phone unavailable" over a session
 * that is working perfectly well.
 *
 * The attempt has already been counted by art_transfer_request() before we
 * get here, so even an outbox that fails every time is bounded by the §12.3
 * retry limit and cannot become a radio loop.
 */
static void send_get_art(void) {
  DictionaryIterator *out = NULL;
  const AppMessageResult result = app_message_outbox_begin(&out);
  if (result != APP_MSG_OK || out == NULL) {
    APP_LOG(APP_LOG_LEVEL_ERROR, "art outbox_begin: %d", (int)result);
    return;
  }

  s_request_id = protocol_next_request_id(s_request_id);

  dict_write_uint8(out, (uint32_t)KEY_PROTOCOL_VERSION,
                   (uint8_t)PROTOCOL_VERSION_VALUE);
  dict_write_uint8(out, (uint32_t)KEY_MESSAGE_TYPE, (uint8_t)MSG_COMMAND);
  dict_write_uint32(out, (uint32_t)KEY_REQUEST_ID, s_request_id);
  dict_write_uint8(out, (uint32_t)KEY_COMMAND, (uint8_t)CMD_GET_ART);
  /* ARGUMENT is the longest edge we want, clamped to 1..ART_MAX_EDGE (§12.3)
     even though ART_EDGE is a compile-time constant — the clamp is the
     protocol's, and it costs nothing to honour it at the one call site. */
  dict_write_int32(out, (uint32_t)KEY_ARGUMENT,
                   (int32_t)art_clamp_edge(ART_EDGE));
  dict_write_uint8(out, (uint32_t)KEY_ART_FORMAT, ART_WIRE_FORMAT);
  dict_write_uint32(out, (uint32_t)KEY_ART_TOKEN, s_art.token);

  if (app_message_outbox_send() != APP_MSG_OK) {
    APP_LOG(APP_LOG_LEVEL_ERROR, "art outbox_send failed");
  }
}

/* ------------------------------------------------------------------- touch */
#if CAST_REMOTE_HAS_TOUCH

/* The tap target for "change device": the device-name row, grown vertically so
   a finger aimed at a one-line text layer does not have to be precise. */
static bool touch_hits_device_row(int16_t x, int16_t y) {
  if (s_device_layer == NULL) {
    return false;
  }
  GRect frame = layer_get_frame(text_layer_get_layer(s_device_layer));
  frame.origin.y -= 6;
  frame.size.h += 12;
  const GPoint point = GPoint(x, y);
  return grect_contains_point(&frame, &point);
}

/* Raw touch on the remote screen. The picker's own window is left alone: its
   MenuLayer is driven by the system's touch-navigation bridge, which this app
   opts into in init() (third-party apps are opt-out by default). */
static void main_touch_handler(const TouchEvent *event, void *context) {
  (void)context;
  if (event == NULL || s_picker_open) {
    return;
  }
  /* Contact that arrived while the interaction session was inactive — the
     firmware has already decided it must not drive navigation. */
  if (event->non_navigational) {
    return;
  }

  switch (event->type) {
    case TouchEvent_Touchdown:
      s_touch_down_x = event->x;
      s_touch_down_y = event->y;
      s_touch_down_valid = touch_hits_device_row(event->x, event->y);
      break;

    case TouchEvent_Liftoff: {
      if (!s_touch_down_valid) {
        return;
      }
      s_touch_down_valid = false;
      /* A swipe is not a tap: require the finger to land near where it fell,
         and to lift inside the target it started in. */
      const int16_t dx = (int16_t)(event->x - s_touch_down_x);
      const int16_t dy = (int16_t)(event->y - s_touch_down_y);
      if (dx > TOUCH_TAP_SLOP || dx < -TOUCH_TAP_SLOP ||
          dy > TOUCH_TAP_SLOP || dy < -TOUCH_TAP_SLOP) {
        return;
      }
      if (!touch_hits_device_row(event->x, event->y)) {
        return;
      }
      picker_open();
      break;
    }

    case TouchEvent_PositionUpdate:
    default:
      break;
  }
}
#endif /* CAST_REMOTE_HAS_TOUCH */

/* ----------------------------------------------------------- device picker */

static uint16_t picker_num_rows(struct MenuLayer *menu, uint16_t section,
                                void *data) {
  (void)menu;
  (void)section;
  (void)data;
  /* One placeholder row while the phone is still scanning, so an open picker
     is never a blank rectangle with nothing to explain it. */
  return s_devices.count == 0 ? 1 : s_devices.count;
}

static void picker_draw_row(GContext *ctx, const Layer *cell_layer,
                            MenuIndex *cell_index, void *data) {
  (void)data;
  if (s_devices.count == 0) {
    menu_cell_basic_draw(ctx, cell_layer, "Scanning...", NULL, NULL);
    return;
  }
  const char *name = device_list_name(&s_devices, (uint8_t)cell_index->row);
  /* A row whose name has not arrived yet draws as a placeholder rather than
     blank: an empty cell reads as a device that has no name. */
  menu_cell_basic_draw(ctx, cell_layer, name != NULL ? name : "...", NULL,
                       NULL);
}

static void picker_select_click(struct MenuLayer *menu, MenuIndex *cell_index,
                                void *data) {
  (void)menu;
  (void)data;
  if (s_devices.count == 0) {
    return;
  }
  const uint8_t row = (uint8_t)cell_index->row;
  /* Selecting a row whose name has not arrived would be choosing blind: the
     index is real but nothing on screen says which device it is. */
  if (device_list_name(&s_devices, row) == NULL) {
    return;
  }
  send_command((uint8_t)CMD_SELECT_DEVICE, (int32_t)row);
  /* Straight back to the remote. Nothing is rendered optimistically: the new
     device name appears when a STATUS confirms it, like every other command
     (§6.3), and §13.3 rule 6 means the new session is empty until something
     is loaded on it. */
  window_stack_pop(true);
}

static void picker_poll(void *data) {
  (void)data;
  s_picker_timer = NULL;
  if (!s_picker_open) {
    return;
  }
  const uint8_t next = device_list_next_missing(&s_devices);
  /* A finished walk re-asks from the top rather than going quiet: the request
     is what keeps the phone's scan alive (§13.3 rule 5), and it is how a
     device that appeared after the walk finished gets into the list. */
  send_command((uint8_t)CMD_LIST_DEVICES,
               next == DEVICE_LIST_NONE ? 0 : (int32_t)next);
  picker_schedule_poll();
}

static void picker_schedule_poll(void) {
  if (!s_picker_open || s_picker_timer != NULL) {
    return;
  }
  s_picker_timer = app_timer_register(PICKER_POLL_MS, picker_poll, NULL);
}

static void picker_cancel_poll(void) {
  if (s_picker_timer != NULL) {
    app_timer_cancel(s_picker_timer);
    s_picker_timer = NULL;
  }
}

static void picker_window_load(Window *window) {
  Layer *root = window_get_root_layer(window);
  s_picker_menu = menu_layer_create(layer_get_bounds(root));
  if (s_picker_menu == NULL) {
    return;
  }
  menu_layer_set_callbacks(s_picker_menu, NULL,
                           (MenuLayerCallbacks){
                               .get_num_rows = picker_num_rows,
                               .draw_row = picker_draw_row,
                               .select_click = picker_select_click,
                           });
  menu_layer_set_normal_colors(s_picker_menu, GColorBlack, GColorWhite);
  menu_layer_set_highlight_colors(s_picker_menu, GColorWhite, GColorBlack);
  /* The MenuLayer takes UP/DOWN/SELECT for this window only; BACK keeps its
     default and pops back to the remote. */
  menu_layer_set_click_config_onto_window(s_picker_menu, window);
  layer_add_child(root, menu_layer_get_layer(s_picker_menu));
}

static void picker_window_unload(Window *window) {
  (void)window;
  s_picker_open = false;
  /* Cancelling the poll is what stops the phone scanning (§13.3 rule 5): no
     requests, no active discovery, no battery spent on a closed picker. */
  picker_cancel_poll();
  if (s_picker_menu != NULL) {
    menu_layer_destroy(s_picker_menu);
    s_picker_menu = NULL;
  }
  /* The Window itself outlives this and is destroyed in deinit(): freeing it
     from inside its own unload handler would pull the stack out from under
     the pop that called us. */
}

static void picker_open(void) {
  if (s_picker_window == NULL) {
    s_picker_window = window_create();
    if (s_picker_window == NULL) {
      return;
    }
    window_set_background_color(s_picker_window, GColorBlack);
    window_set_window_handlers(s_picker_window,
                               (WindowHandlers){
                                   .load = picker_window_load,
                                   .unload = picker_window_unload,
                               });
  }
  /* Start from nothing every time. A list cached from the last time the
     picker was open would show devices that may since have gone. */
  device_list_init(&s_devices);
  s_picker_open = true;
  window_stack_push(s_picker_window, true);
  /* Kick the walk off at the top; the reply carries the count (§13.1). */
  send_command((uint8_t)CMD_LIST_DEVICES, 0);
  picker_schedule_poll();
}

/* ------------------------------------------------------------------- input */

static void up_click(ClickRecognizerRef recognizer, void *context) {
  (void)recognizer;
  (void)context;
  send_command((uint8_t)CMD_VOLUME_DELTA, PROTOCOL_VOLUME_STEP);
}

static void down_click(ClickRecognizerRef recognizer, void *context) {
  (void)recognizer;
  (void)context;
  send_command((uint8_t)CMD_VOLUME_DELTA, -PROTOCOL_VOLUME_STEP);
}

static void select_click(ClickRecognizerRef recognizer, void *context) {
  (void)recognizer;
  (void)context;
  send_command((uint8_t)CMD_TOGGLE_PLAY_PAUSE, 0);
}

static void select_long_click(ClickRecognizerRef recognizer, void *context) {
  (void)recognizer;
  (void)context;
  send_command((uint8_t)CMD_TOGGLE_MUTE, 0);
}

static void up_long_click(ClickRecognizerRef recognizer, void *context) {
  (void)recognizer;
  (void)context;
  send_command((uint8_t)CMD_SEEK_DELTA, PROTOCOL_SEEK_STEP);
}

static void down_long_click(ClickRecognizerRef recognizer, void *context) {
  (void)recognizer;
  (void)context;
  send_command((uint8_t)CMD_SEEK_DELTA, -PROTOCOL_SEEK_STEP);
}

static void back_long_click(ClickRecognizerRef recognizer, void *context) {
  (void)recognizer;
  (void)context;
  picker_open();
}

/*
 * GESTURE TRADE-OFF — seek costs the volume auto-repeat. Read before changing.
 *
 * There are three buttons and now five commands, and Pebble's click recognizer
 * will not give one button both a *repeating* click and a *long* click: while
 * a repeating subscription is held down it keeps firing its own handler, so
 * the long-click threshold is never reported. The supported pairing is single
 * click + long click, which is what SELECT (play/pause + mute) already uses.
 *
 * The alternatives and why they lost:
 *
 *   - Multi-click (double-tap UP/DOWN to seek). window_multi_click_subscribe()
 *     replaces the single-click handler on that button, so the first tap of a
 *     double-tap can no longer be a volume step. Worse, it puts a ~300 ms
 *     recognition delay on *every* volume press.
 *   - A mode toggle flipping UP/DOWN between volume and seek. The only button
 *     free to host it is BACK, which is how the user leaves the app; stealing
 *     it strands them. Hanging it off SELECT would cost play/pause or mute,
 *     both of which are used far more than seek.
 *   - Keeping the repeat and deriving seek from the repeat count (hold long
 *     enough and it "becomes" a seek). It would change the volume several
 *     times on the way to a seek — a side effect the user did not ask for, and
 *     one the phone cannot take back.
 *
 * So: UP/DOWN are single click + long click. **The volume auto-repeat is gone**
 * — holding UP no longer ramps the volume, you tap it once per 5 points. That
 * is the deliberate cost of putting seek on the only gesture left. Volume is
 * still reachable with one tap and seek needs a 500 ms hold, so the common
 * action stays the cheap one. It is documented in watch/README.md too.
 *
 * 500 ms rather than SELECT's 700 ms: UP/DOWN have no destructive long press
 * to guard against, and a shorter hold makes seeking feel less sticky.
 */
static void click_config_provider(void *context) {
  (void)context;
  window_single_click_subscribe(BUTTON_ID_UP, up_click);
  window_long_click_subscribe(BUTTON_ID_UP, 500, up_long_click, NULL);
  window_single_click_subscribe(BUTTON_ID_DOWN, down_click);
  window_long_click_subscribe(BUTTON_ID_DOWN, 500, down_long_click, NULL);
  window_single_click_subscribe(BUTTON_ID_SELECT, select_click);
  window_long_click_subscribe(BUTTON_ID_SELECT, 700, select_long_click, NULL);
  /* §13 — BACK is the one gesture the remote screen had left. Its single
     click keeps the default (leave the app), which is the behaviour users
     expect and the reason the picker hangs off the long hold instead. */
  window_long_click_subscribe(BUTTON_ID_BACK, 500, back_long_click, NULL);
}

/* ----------------------------------------------------------------- haptics */

/* README_ARCH.md §14 Phase 3. The rule is "on a change", not "on a message":
   the phone re-sends a full snapshot every few seconds while playing (§9), so
   buzzing per STATUS would make the watch hum continuously. Only a transition
   the user did not already feel under their thumb is worth a pulse, and the
   very first snapshot after launch is initial sync rather than a change. */
static void vibrate_for_change(const CastState *next, bool first_status) {
  if (first_status) {
    return;
  }

  /* A new or different error outranks everything, and gets its own pattern so
     "it worked" and "it failed" are distinguishable without looking. */
  if (next->error_code != (uint8_t)ERROR_NONE &&
      next->error_code != s_cast_state.error_code) {
    vibes_double_pulse();
    return;
  }
  if (next->error_code != (uint8_t)ERROR_NONE) {
    return; /* the same error restated — already felt it */
  }

  /* A confirmed change of what the session is doing. Volume, position and
     title are deliberately not in this list: volume moves under the user's own
     finger, and position moves once a second. */
  if (next->playback_state != s_cast_state.playback_state ||
      next->connected != s_cast_state.connected ||
      next->muted != s_cast_state.muted) {
    vibes_short_pulse();
  }
}

/* ------------------------------------------------------------------- inbox */

/* Read an integer tuple of any width. Returns false for a missing tuple or a
   type/width this protocol does not use — protocol.md §6.6: tolerate, never
   crash. */
static bool read_uint(const Tuple *tuple, uint32_t *out) {
  if (tuple == NULL) {
    return false;
  }
  switch (tuple->type) {
    case TUPLE_UINT:
      switch (tuple->length) {
        case 1: *out = tuple->value->uint8; return true;
        case 2: *out = tuple->value->uint16; return true;
        case 4: *out = tuple->value->uint32; return true;
        default: return false;
      }
    case TUPLE_INT:
      switch (tuple->length) {
        case 1: *out = (uint32_t)(int32_t)tuple->value->int8; return true;
        case 2: *out = (uint32_t)(int32_t)tuple->value->int16; return true;
        case 4: *out = (uint32_t)tuple->value->int32; return true;
        default: return false;
      }
    default:
      return false;
  }
}

static const char *read_cstring(const Tuple *tuple) {
  if (tuple == NULL || tuple->type != TUPLE_CSTRING) {
    return NULL;
  }
  return tuple->value->cstring;
}

static uint8_t read_u8(const Tuple *tuple, uint8_t fallback) {
  uint32_t value;
  if (!read_uint(tuple, &value) || value > 0xFFu) {
    return fallback;
  }
  return (uint8_t)value;
}

/* A byte array tuple. Same tolerance as read_uint(): a missing or wrongly
   typed ART_DATA yields no bytes rather than a crash (§6.6). */
static const uint8_t *read_bytes(const Tuple *tuple, uint32_t *length) {
  if (tuple == NULL || tuple->type != TUPLE_BYTE_ARRAY) {
    *length = 0u;
    return NULL;
  }
  *length = tuple->length;
  return tuple->value->data;
}

/* protocol.md §12.1 step 2 — fold a STATUS's ART_TOKEN into the transfer.
   Every decision is protocol.c's; all this does is free what it is told to
   free and put the request on the wire when it is told to ask. */
static void handle_art_token(uint32_t token) {
  switch (art_transfer_on_status_token(&s_art, token)) {
    case ART_TOKEN_CLEARED:
      /* The media has no artwork any more: drop the picture on the screen. */
      free_art();
      break;
    case ART_TOKEN_FETCH:
      /* A different image. The old one is stale the moment the token moved,
         and a partially assembled buffer for the old token is dead weight. */
      free_art();
      if (art_transfer_request(&s_art)) {
        send_get_art();
      }
      break;
    case ART_TOKEN_UNCHANGED:
    default:
      /* §12.1: "it never re-fetches an image it already has, including across
         a pause or a volume change" — and §12.3's retry limit means a token
         we have given up on stays given up until the token itself changes.
         Both are this branch doing nothing. */
      break;
  }
}

/* protocol.md §12 — one ART_CHUNK. */
static void handle_art_chunk(DictionaryIterator *iter) {
  ArtChunk chunk;
  uint32_t scratch = 0u;

  chunk.token = 0u;
  if (read_uint(dict_find(iter, (uint32_t)KEY_ART_TOKEN), &scratch)) {
    chunk.token = scratch;
  }
  chunk.total_bytes = 0u;
  if (read_uint(dict_find(iter, (uint32_t)KEY_ART_TOTAL_BYTES), &scratch)) {
    chunk.total_bytes = scratch;
  }
  chunk.offset = 0u;
  if (read_uint(dict_find(iter, (uint32_t)KEY_ART_OFFSET), &scratch)) {
    chunk.offset = scratch;
  }
  chunk.width = read_u8(dict_find(iter, (uint32_t)KEY_ART_WIDTH), 0u);
  chunk.height = read_u8(dict_find(iter, (uint32_t)KEY_ART_HEIGHT), 0u);
  chunk.format = read_u8(dict_find(iter, (uint32_t)KEY_ART_FORMAT), 0u);
  chunk.data = read_bytes(dict_find(iter, (uint32_t)KEY_ART_DATA), &scratch);
  chunk.length = scratch;

  /* §12.2: the payload size is known from the geometry before a single byte
     is stored, which is the whole reason the wire format is raw pixels. So
     the buffer is sized exactly once, from the first chunk of a transfer, and
     an oversized image never gets an allocation at all — art_transfer_receive
     refuses it below with the buffer still NULL. */
  if (s_art_buffer == NULL && chunk.token != 0u && chunk.token == s_art.token &&
      !s_art.complete && !s_art.gave_up) {
    const uint32_t needed =
        art_payload_size(chunk.width, chunk.height, chunk.format);
    if (needed > 0u && needed <= (uint32_t)ART_MAX_BYTES) {
      s_art_buffer = (uint8_t *)malloc(needed);
      s_art_buffer_size = (s_art_buffer != NULL) ? (size_t)needed : 0u;
    }
  }

  switch (art_transfer_receive(&s_art, &chunk, s_art_buffer,
                               s_art_buffer_size)) {
    case ART_CHUNK_COMPLETE: {
      const bool built = build_art_bitmap();
      /* The GBitmap has its own copy of the rows now, so the wire buffer is
         dead weight the instant the copy finishes — free it before the
         redraw, not at the next token change. */
      free_art_buffer();
      if (!built) {
        /* Complete but unrenderable (no memory for the bitmap, or a format
           we did not ask for). Asking again would produce the same bytes, so
           stop rather than spend the retry budget on it. */
        art_transfer_discard(&s_art);
      }
      render();
      break;
    }
    case ART_CHUNK_ABORTED:
      /* §12.3: a gap, an overrun or a geometry change frees the buffer. The
         retry budget — first attempt plus at most two retries per token —
         lives in art_transfer_request(); when it is spent this simply stops. */
      APP_LOG(APP_LOG_LEVEL_ERROR, "art chunk aborted at offset %u",
              (unsigned int)chunk.offset);
      free_art_buffer();
      if (art_transfer_request(&s_art)) {
        send_get_art();
      }
      break;
    case ART_CHUNK_TOO_LARGE:
      /* §12.4 ERROR_ART_TOO_LARGE. Refused whole, never truncated, and never
           retried: the phone would send the same size again. */
      APP_LOG(APP_LOG_LEVEL_ERROR, "art too large: %ux%u fmt %u",
              (unsigned int)chunk.width, (unsigned int)chunk.height,
              (unsigned int)chunk.format);
      free_art_buffer();
      break;
    case ART_CHUNK_DROPPED:
    case ART_CHUNK_ACCEPTED:
    default:
      /* A stale token's chunk (§12.3) or a mid-transfer chunk: nothing on
         screen changes, so nothing is redrawn. */
      break;
  }
}

/* §13.1 — fold one device-list entry into s_devices and keep the walk moving.
 *
 * The count is applied even when the entry is not, because a count that came
 * back smaller is exactly how the watch learns the list shrank under it
 * (§13.3 rule 7) and must stop offering a device that has gone.
 */
static void handle_device_entry(DictionaryIterator *iter,
                                const Tuple *count_tuple) {
  uint32_t count = 0;
  if (!read_uint(count_tuple, &count)) {
    return;
  }

  uint32_t index = 0;
  const bool have_index =
      read_uint(dict_find(iter, (uint32_t)KEY_DEVICE_INDEX), &index);
  const Tuple *name_tuple = dict_find(iter, (uint32_t)KEY_DEVICE_LIST_NAME);

  /* An absent or absurd index is passed through as out-of-range on purpose:
     device_list_receive() then applies the count and stores nothing, which is
     what a reply that carries only a count means. */
  device_list_receive(&s_devices, count > 0xFFu ? 0xFFu : (uint8_t)count,
                      (have_index && index <= 0xFFu) ? (uint8_t)index : 0xFFu,
                      name_tuple != NULL ? read_cstring(name_tuple) : NULL);

  if (!s_picker_open) {
    return;
  }
  if (s_picker_menu != NULL) {
    menu_layer_reload_data(s_picker_menu);
  }
  /* Walk on immediately rather than waiting for the poll: one round trip per
     entry is already the cost of §13.1, and adding a 2 s wait per device on
     top of it would make a dozen devices take half a minute to appear. */
  const uint8_t next = device_list_next_missing(&s_devices);
  if (next != DEVICE_LIST_NONE) {
    send_command((uint8_t)CMD_LIST_DEVICES, (int32_t)next);
  }
}

static void inbox_received(DictionaryIterator *iter, void *context) {
  (void)context;
  s_link_failed = false;

  uint32_t scratch;

  /* A missing MESSAGE_TYPE is tolerated and read as a STATUS (§6.6). */
  uint32_t message_type = (uint32_t)MSG_STATUS;
  if (read_uint(dict_find(iter, (uint32_t)KEY_MESSAGE_TYPE), &scratch)) {
    message_type = scratch;
  }

  /* §7: version mismatch is terminal for the command, not for the link.
     ART_CHUNK is exempt: §12.3 says a failed transfer is never an error the
     user sees, so a chunk carrying the wrong version is dropped silently and
     the transfer aborted. Checking the version before dispatching on the
     message type - which is what this used to do - turned one bad chunk into
     "Update phone app" painted over a perfectly good session. */
  if (message_type == (uint32_t)MSG_ART_CHUNK &&
      read_uint(dict_find(iter, (uint32_t)KEY_PROTOCOL_VERSION), &scratch) &&
      scratch != (uint32_t)PROTOCOL_VERSION_VALUE) {
    APP_LOG(APP_LOG_LEVEL_ERROR, "art chunk protocol version %u",
            (unsigned int)scratch);
    art_transfer_discard(&s_art);
    free_art_buffer();
    return;
  }

  if (read_uint(dict_find(iter, (uint32_t)KEY_PROTOCOL_VERSION), &scratch) &&
      scratch != (uint32_t)PROTOCOL_VERSION_VALUE) {
    APP_LOG(APP_LOG_LEVEL_ERROR, "protocol version %u", (unsigned int)scratch);
    if (s_have_status &&
        s_cast_state.error_code != (uint8_t)ERROR_VERSION_MISMATCH) {
      vibes_double_pulse();
    }
    s_cast_state.error_code = (uint8_t)ERROR_VERSION_MISMATCH;
    s_cast_state.error_text[0] = '\0'; /* fall back to the canned line */
    s_have_status = true;
    render();
    return;
  }

  if (message_type == (uint32_t)MSG_ART_CHUNK) {
    handle_art_chunk(iter);
    return;
  }

  if (message_type != (uint32_t)MSG_STATUS &&
      message_type != (uint32_t)MSG_ERROR) {
    /* ACK, an echoed COMMAND, or a type from a future revision: ignore it
       rather than guess (§3). */
    return;
  }

  /* §13.1 — a device-list reply, which rides on an ordinary STATUS (§13.2).
     Handled before the status is folded in so the picker keeps walking even
     while the remote screen is updating underneath it.

     §13.3 rule 8: when the reply is an ERROR it is consumed here and goes no
     further. Walking off the end of a list that shrank is how a walk normally
     ends, and letting it through would reach vibrate_for_change() and buzz
     the wrist with the double pulse reserved for real failures — the same
     trap §12.3 already closes for a failed art transfer. */
  const Tuple *device_count_tuple = dict_find(iter, (uint32_t)KEY_DEVICE_COUNT);
  if (device_count_tuple != NULL) {
    handle_device_entry(iter, device_count_tuple);
    if (message_type == (uint32_t)MSG_ERROR) {
      return;
    }
  }

  /* §6.4: a STATUS is a complete snapshot, so start from a clean state and
     let absent keys fall back to the defaults — no stale field survives.
     An ERROR is an overlay on what we already knew (§2). */
  const bool is_status = (message_type == (uint32_t)MSG_STATUS);
  CastState next;
  if (is_status) {
    cast_state_init(&next);
  } else {
    next = s_cast_state;
    /* An ERROR carries no position, but it does reset the extrapolation base
       below. Freeze the currently displayed value into the base first, so the
       clock stops where the user last saw it instead of jumping back to the
       previous STATUS. */
    next.position_seconds = displayed_position();
  }

  const Tuple *tuple;

  tuple = dict_find(iter, (uint32_t)KEY_CAST_CONNECTED);
  if (read_uint(tuple, &scratch)) {
    next.connected = (scratch != 0u);
  }

  tuple = dict_find(iter, (uint32_t)KEY_PLAYBACK_STATE);
  if (tuple != NULL) {
    const uint8_t state = read_u8(tuple, (uint8_t)PLAYBACK_UNKNOWN);
    next.playback_state = protocol_is_known_playback_state(state)
                              ? state
                              : (uint8_t)PLAYBACK_UNKNOWN;
  }

  tuple = dict_find(iter, (uint32_t)KEY_VOLUME_PERCENT);
  if (read_uint(tuple, &scratch)) {
    const int32_t percent =
        (scratch > 0x7FFFFFFFu) ? 0x7FFFFFFF : (int32_t)scratch;
    next.volume_percent = protocol_clamp_volume(percent);
  }

  tuple = dict_find(iter, (uint32_t)KEY_MUTED);
  if (read_uint(tuple, &scratch)) {
    next.muted = (scratch != 0u);
  }

  tuple = dict_find(iter, (uint32_t)KEY_POSITION_SECONDS);
  if (read_uint(tuple, &scratch)) {
    next.position_seconds = scratch;
  }

  tuple = dict_find(iter, (uint32_t)KEY_DURATION_SECONDS);
  if (read_uint(tuple, &scratch)) {
    next.duration_seconds = scratch;
  }

  tuple = dict_find(iter, (uint32_t)KEY_ERROR_CODE);
  if (tuple != NULL) {
    next.error_code = read_u8(tuple, (uint8_t)ERROR_NONE);
  }

  tuple = dict_find(iter, (uint32_t)KEY_TITLE);
  if (tuple != NULL) {
    protocol_copy_utf8(next.title, sizeof(next.title), read_cstring(tuple));
  }

  tuple = dict_find(iter, (uint32_t)KEY_DEVICE_NAME);
  if (tuple != NULL) {
    protocol_copy_utf8(next.device_name, sizeof(next.device_name),
                       read_cstring(tuple));
  }

  tuple = dict_find(iter, (uint32_t)KEY_ERROR_TEXT);
  if (tuple != NULL) {
    protocol_copy_utf8(next.error_text, sizeof(next.error_text),
                       read_cstring(tuple));
  }

  /* An ERROR with no ERROR_CODE still has to read as an error. */
  if (!is_status && next.error_code == (uint8_t)ERROR_NONE) {
    next.error_code = (uint8_t)ERROR_COMMAND_FAILED;
  }

  vibrate_for_change(&next, !s_have_status);

  s_cast_state = next;
  /* protocol.md §6: the base is reset from every message, so extrapolation
     always runs forward from the newest confirmed value and can never drift
     past it. */
  s_status_time = time(NULL);
  s_have_status = true;

  /* §12.1: every STATUS carries ART_TOKEN. Only a STATUS — an ERROR is an
     overlay on what we already knew (§2) and says nothing about the media, so
     letting its absent token read as 0 would throw the artwork away every
     time a command failed.

     Before render(), because a token change frees the bitmap: the frame below
     then draws the no-art layout, which is correct until the CMD_GET_ART this
     sends brings a replacement. */
  if (is_status) {
    uint32_t token = 0u;
    (void)read_uint(dict_find(iter, (uint32_t)KEY_ART_TOKEN), &token);
    handle_art_token(token);
  }

  render();

  /* Unknown keys in `iter` are simply never looked up — §1: ignore them. */
}

static void inbox_dropped(AppMessageResult reason, void *context) {
  (void)context;
  APP_LOG(APP_LOG_LEVEL_ERROR, "inbox dropped: %d", (int)reason);
}

static void outbox_failed(DictionaryIterator *iter, AppMessageResult reason,
                          void *context) {
  (void)iter;
  (void)context;
  APP_LOG(APP_LOG_LEVEL_ERROR, "outbox failed: %d", (int)reason);
  s_link_failed = true;
  render();
}

static void outbox_sent(DictionaryIterator *iter, void *context) {
  (void)iter;
  (void)context;
  if (s_link_failed) {
    s_link_failed = false;
    render();
  }
}

/* ------------------------------------------------------------ app lifetime */

static void init(void) {
  cast_state_init(&s_cast_state);
  art_transfer_init(&s_art);
  device_list_init(&s_devices);
  s_picker_window = NULL;
  s_picker_menu = NULL;
  s_picker_open = false;
  s_picker_timer = NULL;
  s_art_buffer = NULL;
  s_art_buffer_size = 0;
  s_art_bitmap = NULL;
  s_layout_mode = -1;
  s_request_id = 0;
  s_have_status = false;
  s_link_failed = false;
  s_tick_timer = NULL;
  s_status_time = time(NULL);

  s_window = window_create();
  window_set_background_color(s_window, GColorBlack);
  window_set_click_config_provider(s_window, click_config_provider);
  window_set_window_handlers(s_window, (WindowHandlers){
                                           .load = window_load,
                                           .unload = window_unload,
                                       });

  app_message_register_inbox_received(inbox_received);
  app_message_register_inbox_dropped(inbox_dropped);
  app_message_register_outbox_failed(outbox_failed);
  app_message_register_outbox_sent(outbox_sent);
  /* §12.3: sized for one ART_CHUNK plus headroom, deliberately NOT for the
     firmware maximum. The inbox comes out of this app's heap, and on Aplite
     the maximum is a large fraction of everything we have — a buffer that
     only ever holds a ~450 byte message is not worth that. The phone sizes
     chunks against a 512-byte floor, so 2048 is roughly 4x headroom.
     The outbox stays small: CMD_GET_ART is seven tuples, about 70 bytes. */
  const uint32_t inbox_max = app_message_inbox_size_maximum();
  const uint32_t inbox = inbox_max < ART_INBOX_BYTES ? inbox_max : ART_INBOX_BYTES;
  app_message_open(inbox, 128);

  /* Opt into the system touch-navigation bridge so the picker's MenuLayer can
     be swiped and tapped. Third-party apps get no touch navigation at all
     without this, even when the user has enabled it system-wide. Harmless on
     a watch with no touchscreen. */
#if CAST_REMOTE_HAS_TOUCH
  app_touch_navigation_enable(true);
  touch_service_subscribe(main_touch_handler, NULL);
  s_touch_down_valid = false;
  /* Logged because "is there a touchscreen?" is otherwise unanswerable from
     here, and it decides whether tapping the device row is a real way in or
     whether long BACK is the only one. */
  APP_LOG(APP_LOG_LEVEL_INFO, "touch input %s",
          touch_service_is_enabled() ? "enabled" : "unavailable");
#else
  APP_LOG(APP_LOG_LEVEL_INFO, "no touchscreen on this platform");
#endif

  window_stack_push(s_window, true);

  /* README_ARCH.md §4 step 5: opening the watch app asks for a snapshot. */
  send_command((uint8_t)CMD_GET_STATUS, 0);
}

static void deinit(void) {
  cancel_tick();
  picker_cancel_poll();
#if CAST_REMOTE_HAS_TOUCH
  touch_service_unsubscribe();
#endif
  app_message_deregister_callbacks();
  /* The wire buffer and the GBitmap are the only heap this app owns. Freed
     here as well as on every abort and token change, so a quit mid-transfer
     leaves nothing behind. */
  free_art();
  destroy_layers(); /* idempotent: window_unload already ran on pop */
  /* The picker Window is created on first use and deliberately not freed in
     its own unload handler; this is the only place that owns it. */
  if (s_picker_window != NULL) {
    window_destroy(s_picker_window);
    s_picker_window = NULL;
  }
  if (s_window != NULL) {
    window_destroy(s_window);
    s_window = NULL;
  }
}

int main(void) {
  init();
  app_event_loop();
  deinit();
  return 0;
}
