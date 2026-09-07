# Cast Remote — Pebble watch app

A one-screen remote for a Google Cast session owned by the Android companion
(`com.example.pebblecast`). The watch never talks to the Chromecast; it sends
`AppMessage` commands to the phone and renders only the status the phone
confirms back (`protocol/protocol.md` §6.3).

- **UUID** `0ebdd2a5-36fa-46c8-9bb5-f398e486a1be`
- **Protocol** version 1 — the contract is `../protocol/protocol.md`
- **Target** Pebble Time 2 (`emery`); also built for aplite, basalt, chalk,
  diorite, flint and gabbro.

## Buttons

| Button | Command |
|---|---|
| UP | `CMD_VOLUME_DELTA` +5 |
| DOWN | `CMD_VOLUME_DELTA` -5 |
| SELECT | `CMD_TOGGLE_PLAY_PAUSE` |
| long UP (500 ms) | `CMD_SEEK_DELTA` +30 s |
| long DOWN (500 ms) | `CMD_SEEK_DELTA` -30 s |
| long SELECT (700 ms) | `CMD_TOGGLE_MUTE` |
| long BACK (500 ms) | opens the device picker (§13) |

Opening the app sends `CMD_GET_STATUS`.

### The device picker is a second window, not another chord

Long BACK opens a `MenuLayer` listing the Cast devices the phone can see; UP/DOWN
scroll it, SELECT switches to that device, BACK returns to the remote.

It had to be a window of its own. The table above spends all six UP/DOWN/SELECT
gestures, and BACK's single click is how the user leaves the app — stealing it
strands them. A long hold on BACK is the one gesture left, and pushing a window
buys back *every* button: inside the picker the MenuLayer owns UP/DOWN/SELECT and
BACK pops, with no chord to learn and nothing taken from the remote screen.

The list is walked one entry per message (`protocol.md` §13.1 — the phone cannot
discover the watch's inbox size, so it must assume a 512-byte floor, and a dozen
32-byte names is not a safe fit under that). Entries arrive out of order and the
count moves while the picker is open, so the bookkeeping is `DeviceList` in
`protocol.c` — pure, and tested for the awkward cases: a list that shrinks mid-walk
discards the names past its new end rather than offering a device that has gone.

Selecting a device does **not** move what is playing (§13.3 rule 6): the old
session ends and an empty one starts on the chosen device.

### The seek trade-off: UP/DOWN no longer auto-repeat

> [!IMPORTANT]
> **Holding UP or DOWN no longer ramps the volume.** It used to; adding seek
> cost us that. To change the volume by more than 5 points, tap again.

There are three buttons and five commands, and Pebble's click recognizer will
not give one button both a *repeating* click and a *long* click: a repeating
subscription keeps firing its own handler for as long as the button is held, so
the long-click threshold is never reported. The combination that is supported
is single click + long click — what SELECT (play/pause + mute) already used.

Seek had to go somewhere. The options, and why the others lost:

| Option | Why not |
|---|---|
| Double-tap UP/DOWN to seek | `window_multi_click_subscribe()` replaces the single-click handler, so the first tap could no longer be a volume step — and every volume press would pay a ~300 ms recognition delay while the watch waits to see if a second tap is coming. |
| A volume/seek mode toggle | The only button free to host it is BACK, which is how the user leaves the app; stealing it strands them. Hanging it off SELECT would cost play/pause or mute, both used far more often than seek. |
| Keep the repeat, turn a long hold into a seek | Getting to the seek would change the volume several times on the way — a side effect the user never asked for, and one the phone cannot undo. |

So UP/DOWN are single click (volume) plus long click (seek). The cheap gesture
stays on the frequent action and seek costs a deliberate 500 ms hold. The cost
is the auto-repeat: a volume swing from 0 to 100 is now 20 taps rather than one
long press. If that turns out to hurt in daily use, the next thing to try is a
seek that repeats while held (a timer started in the long-click *down* handler
and cancelled in the *up* handler) so that one hold covers more than 30 seconds
— not resurrecting the repeat, which the recognizer will not allow.

The same reasoning is in a comment above `click_config_provider()` in
`src/c/main.c`, so it is not lost to whoever reads the code first.

## Position, ticking, and haptics

**Position extrapolation.** The phone sends a position at most every few
seconds (`protocol.md` §6, README_ARCH.md §9), so between snapshots the watch
advances the clock itself. `protocol_extrapolate_position()` is pure — `main.c`
hands it the seconds elapsed since the last message and it decides the rest:

- it advances **only** while `PLAYBACK_PLAYING`; pause, buffering, idle and
  unknown all freeze at the confirmed value,
- it saturates at `duration_seconds` when the duration is known,
- with `duration_seconds == 0` (live, or of unknown length) it just keeps
  counting, saturating only at `UINT32_MAX`.

Every inbound message resets the base (`s_status_time` in `main.c`), so the
local clock can never drift past a value the phone confirmed — when a `STATUS`
disagrees, the confirmed number wins immediately, even if that means stepping
backwards.

**The tick.** A 1-second `app_timer` runs *only* while a connected, error-free
session is playing; `render()` is the single place that decides, and it cancels
the timer the moment anything else is true (README_ARCH.md §9 — no timer, no
wakeups, no battery drain when nothing is moving). `deinit()` cancels it too.

**The time line** is `protocol_format_time()`, e.g. `1:23 / 4:56`, switching to
`1:02:03` past an hour. A duration of 0 renders as `--:--` (`0:42 / --:--` for
a live stream). Note that `protocol_format_time()` itself treats **0 as a real
time** (`0:00`) and reserves `PROTOCOL_TIME_UNKNOWN` for `--:--`; the caller
maps `duration_seconds == 0` onto the sentinel. Overloading 0 inside the
function would have made the first second of every track read `--:--`.

**Haptics** (README_ARCH.md §14 Phase 3) fire on a *change*, never on a
message. The phone re-sends a complete snapshot every few seconds, so vibrating
per `STATUS` would leave the watch humming:

| Pulse | When |
|---|---|
| short | a confirmed change of `PLAYBACK_STATE`, `CAST_CONNECTED` or `MUTED` |
| double | a new or different `ERROR_CODE` |
| none | the first snapshot after launch (initial sync, not a change), a repeat of the same error, and any change to volume, position or title |

Volume is excluded on purpose: it moves under the user's own finger, so it
needs no confirmation buzz. Position is excluded because it moves every second.

## Layout

```
src/c/protocol.h    the C API of protocol.md §7 — pure C, no pebble.h
src/c/protocol.c    its implementation: clamps, UTF-8 truncation, status line
src/c/main.c        the app: window, layers, clicks, AppMessage in/out
tests/test_harness.h  hand-rolled assert harness (no framework)
tests/test_protocol.c host unit tests for protocol.c
package.json        manifest: uuid, messageKeys, companionApp
```

`main.c` owns everything that touches `pebble.h` and delegates every decision
to `protocol.h`. That split is what lets the logic be unit-tested on a host
compiler with no Pebble SDK involved.

## Build

```sh
export PATH="$HOME/.local/bin:$PATH"   # where the pebble tool lives
cd watch
pebble build
```

The bundle lands at `build/watch.pbw` (the SDK names it after the project
 directory).

## Install

To an emulator (from the repository root):

```sh
scripts/pebble-emu emery          # boots qemu-pebble, listens on 12344
pebble install --qemu localhost:12344
pebble logs --qemu localhost:12344
```

Or, with the SDK's own emulator management:

```sh
pebble install --emulator emery
```

To a phone (wireless developer mode enabled in the Pebble/Core app):

```sh
pebble install --phone <PHONE_IP>
pebble logs --phone <PHONE_IP>
```

If wireless install is unavailable, copy `build/watch.pbw` to the phone
and open it with the Pebble/Core app.

## Tests

The protocol logic is plain C11 and is tested on the host, not on the watch:

```sh
scripts/test-watch          # from the repository root
CC=clang scripts/test-watch # or pick a compiler explicitly
```

The script finds `cc`/`gcc`/`clang`, compiles `src/c/protocol.c` together with
`tests/*.c` using `-Wall -Wextra -Werror -std=c11`, and runs the binary. With
no compiler installed it prints what to install (`sudo apt install
build-essential`) and exits non-zero.

The suite covers each C row of `protocol.md` §10: UTF-8 truncation on a code
point boundary at every string limit, volume clamping at 0 and 100, delta
clamping to ±20, seek-delta clamping to ±300, position extrapolation (only
while playing, saturating at the duration, unbounded when `duration == 0`, and
re-based from every confirmed value), time formatting including the hours case
and the unknown sentinel, unknown playback states, status-line precedence,
request-id wrap `0xFFFFFFFF → 1` (never 0), and the UUID literal — which it
checks against `package.json` itself, so the two cannot drift apart silently.

## UX states

Rendered by `protocol_status_line()` plus the two transport states `main.c`
knows about (README_ARCH.md §5.3):

| Line | When |
|---|---|
| `Phone unavailable` | the last outbox attempt failed |
| `Open Android app` | linked, but no `STATUS` has arrived yet |
| `Select a Cast device on phone` | connected app, no Cast session |
| `Connected · no media` | session exists, player idle |
| `Playing` / `Paused` / `Buffering` | confirmed media state |
| `Unknown state` | a player state this revision does not model |
| short error text | `ERROR_CODE != ERROR_NONE`; outranks everything |

Below them sits the time line: `1:23 / 4:56`, `0:42 / --:--` for live or
unknown-length media, and blank until the first snapshot arrives (or while an
idle session sits at 0:00 with no duration).
