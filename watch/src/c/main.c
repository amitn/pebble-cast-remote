/*
 * main.c — Cast Remote watch app.
 *
 * Everything that touches pebble.h lives here: window, layers, click handlers
 * and AppMessage dictionary read/write. Every *decision* (clamping, UTF-8
 * truncation, which line to show, the next request id) is delegated to
 * protocol.h so it can be tested on the host.
 *
 * Buttons (README_ARCH.md §1):
 *   UP           volume +5
 *   SELECT       play/pause
 *   DOWN         volume -5
 *   long SELECT  mute
 *   long UP/DOWN repeat the volume step
 *
 * The watch renders only what a STATUS told it (protocol.md §6.3); a button
 * press never optimistically paints a new state.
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

/* -------------------------------------------------------------- rendering */

static void format_clock(char *out, size_t out_size, uint32_t seconds) {
  const uint32_t hours = seconds / 3600u;
  const uint32_t minutes = (seconds / 60u) % 60u;
  const uint32_t secs = seconds % 60u;
  if (hours > 0u) {
    snprintf(out, out_size, "%u:%02u:%02u", (unsigned int)hours,
             (unsigned int)minutes, (unsigned int)secs);
  } else {
    snprintf(out, out_size, "%u:%02u", (unsigned int)minutes,
             (unsigned int)secs);
  }
}

static void render_time_line(void) {
  if (s_cast_state.duration_seconds > 0u) {
    char position[16];
    char duration[16];
    format_clock(position, sizeof(position), s_cast_state.position_seconds);
    format_clock(duration, sizeof(duration), s_cast_state.duration_seconds);
    snprintf(s_time_text, sizeof(s_time_text), "%s / %s", position, duration);
  } else if (s_cast_state.position_seconds > 0u) {
    format_clock(s_time_text, sizeof(s_time_text),
                 s_cast_state.position_seconds);
  } else {
    s_time_text[0] = '\0';
  }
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

  if (command == (uint8_t)CMD_VOLUME_DELTA ||
      command == (uint8_t)CMD_SEEK_DELTA) {
    argument = protocol_clamp_volume_delta(argument);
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

static void click_config_provider(void *context) {
  (void)context;
  /* Repeating clicks give a held UP/DOWN a volume ramp. */
  window_single_repeating_click_subscribe(BUTTON_ID_UP, 300, up_click);
  window_single_repeating_click_subscribe(BUTTON_ID_DOWN, 300, down_click);
  window_single_click_subscribe(BUTTON_ID_SELECT, select_click);
  window_long_click_subscribe(BUTTON_ID_SELECT, 700, select_long_click, NULL);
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

  s_cast_state = next;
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
