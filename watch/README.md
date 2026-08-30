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
| UP (repeats) | `CMD_VOLUME_DELTA` +5 |
| DOWN (repeats) | `CMD_VOLUME_DELTA` -5 |
| SELECT | `CMD_TOGGLE_PLAY_PAUSE` |
| long SELECT (700 ms) | `CMD_TOGGLE_MUTE` |

Opening the app sends `CMD_GET_STATUS`.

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
clamping to ±20, unknown playback states, status-line precedence, request-id
wrap `0xFFFFFFFF → 1` (never 0), and the UUID literal — which it checks
against `package.json` itself, so the two cannot drift apart silently.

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
