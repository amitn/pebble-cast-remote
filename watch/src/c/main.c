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
 */
#include <pebble.h>

#include "protocol.h"

/* ------------------------------------------------------------------ state */

static Window *s_window;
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

static void render(void);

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

/* README_ARCH.md §5.2 leaves this unimplemented; this is the implementation.
   The layout is proportional so the same code is sane on 144x168 (aplite),
   180x180 round (chalk) and 200x228 (emery / Pebble Time 2). */
static void setup_layers(Window *window) {
  Layer *root = window_get_root_layer(window);
  const GRect bounds = layer_get_unobstructed_bounds(root);

  const int16_t inset = PBL_IF_ROUND_ELSE(18, 4);
  const int16_t x = (int16_t)(bounds.origin.x + inset);
  const int16_t w = (int16_t)(bounds.size.w - (2 * inset));
  const int16_t h = bounds.size.h;

  const int16_t device_h = (int16_t)((h * 13) / 100);
  const int16_t title_h = (int16_t)((h * 27) / 100);
  const int16_t state_h = (int16_t)((h * 17) / 100);
  const int16_t volume_h = (int16_t)((h * 16) / 100);
  const int16_t time_h = (int16_t)((h * 12) / 100);

  int16_t y = (int16_t)(bounds.origin.y + ((h * 5) / 100));

  const char *title_font = (bounds.size.w >= 180)
                               ? FONT_KEY_GOTHIC_24_BOLD
                               : FONT_KEY_GOTHIC_18_BOLD;

  s_device_layer = make_text_layer(root, GRect(x, y, w, device_h),
                                   FONT_KEY_GOTHIC_14,
                                   PBL_IF_COLOR_ELSE(GColorLightGray, GColorWhite));
  y = (int16_t)(y + device_h);

  s_title_layer = make_text_layer(root, GRect(x, y, w, title_h), title_font,
                                  GColorWhite);
  y = (int16_t)(y + title_h);

  s_state_layer = make_text_layer(root, GRect(x, y, w, state_h),
                                  FONT_KEY_GOTHIC_18,
                                  PBL_IF_COLOR_ELSE(GColorPictonBlue, GColorWhite));
  y = (int16_t)(y + state_h);

  s_volume_layer = make_text_layer(root, GRect(x, y, w, volume_h),
                                   FONT_KEY_GOTHIC_18_BOLD,
                                   PBL_IF_COLOR_ELSE(GColorYellow, GColorWhite));
  y = (int16_t)(y + volume_h);

  s_time_layer = make_text_layer(root, GRect(x, y, w, time_h),
                                 FONT_KEY_GOTHIC_14,
                                 PBL_IF_COLOR_ELSE(GColorLightGray, GColorWhite));
}

static void destroy_layers(void) {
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

static void inbox_received(DictionaryIterator *iter, void *context) {
  (void)context;
  s_link_failed = false;

  uint32_t scratch;

  /* A missing MESSAGE_TYPE is tolerated and read as a STATUS (§6.6). */
  uint32_t message_type = (uint32_t)MSG_STATUS;
  if (read_uint(dict_find(iter, (uint32_t)KEY_MESSAGE_TYPE), &scratch)) {
    message_type = scratch;
  }

  /* §7: version mismatch is terminal for the command, not for the link. */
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

  if (message_type != (uint32_t)MSG_STATUS &&
      message_type != (uint32_t)MSG_ERROR) {
    /* ACK, an echoed COMMAND, or a type from a future revision: ignore it
       rather than guess (§3). */
    return;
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
  app_message_open(512, 128);

  window_stack_push(s_window, true);

  /* README_ARCH.md §4 step 5: opening the watch app asks for a snapshot. */
  send_command((uint8_t)CMD_GET_STATUS, 0);
}

static void deinit(void) {
  cancel_tick();
  app_message_deregister_callbacks();
  destroy_layers(); /* idempotent: window_unload already ran on pop */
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
