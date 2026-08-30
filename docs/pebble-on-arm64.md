# Pebble SDK on ARM64 Linux

How to get a working Pebble toolchain from an empty machine, and the two ARM64
problems that the official instructions do not cover. Written against WSL2 on
ARM Windows; everything applies to any aarch64 Linux.

For the project this repo actually builds, see the [README](../README.md).

Docs: [SDK install](https://developer.repebble.com/sdk/) ·
[tutorials](https://developer.repebble.com/tutorials/) ·
[`pebble` CLI reference](https://developer.repebble.com/guides/tools-and-resources/pebble-tool/)

> **ARM64 Linux (incl. WSL2 on ARM Windows):** the documented install does not work as
> published — see [ARM64 Linux](#arm64-linux) for the two workarounds. Everything else in
> this README applies unchanged. Verified working on this machine (aarch64 WSL2): build for
> all 7 platforms, emulator boot, install, screenshot.

---

## 1. System dependencies

**Ubuntu / WSL2**

```bash
sudo apt update
sudo apt install nodejs npm libsdl2-2.0-0 libglib2.0-0 libpixman-1-0 zlib1g libsndio7.0
```

If Node is already installed, drop `nodejs npm` from that list.

**macOS**

```bash
brew install node libpng
```

**Windows** — the SDK doesn't run natively; install Ubuntu under WSL and use the Ubuntu steps.

---

## 2. Install the `pebble` CLI

Needs **Python 3.10+**. On x86_64 / macOS:

```bash
curl -LsSf https://astral.sh/uv/install.sh | sh   # if you don't have uv
uv tool install pebble-tool
pebble --version
```

On ARM64 Linux this fails — run `scripts/install-pebble-tool` instead, and read
[ARM64 Linux](#arm64-linux) first.

Then fetch the SDK and its ARM toolchain (~240 MB):

```bash
pebble sdk install latest
```

---

## 3. Create a project

```bash
pebble new-project --simple my-app   # C, empty skeleton — matches the C tutorial
pebble new-project --alloy my-app    # JavaScript (Embedded JS + Poco graphics)
pebble new-project my-app            # C with sample code
```

Other flags: `--javascript` (PebbleKit JS), `--worker` (background worker), `--rocky`.

To make it a **watchface** rather than a watchapp, set the flag in `package.json` — a
watchface becomes the default display and reserves Up/Down for timeline navigation:

```json
"watchapp": {
  "watchface": true
}
```

### Layout

```
my-app/
├── package.json            # metadata, UUID, target platforms, resources
├── src/
│   ├── c/main.c            # C projects
│   └── embeddedjs/main.js  # Alloy projects
├── resources/              # images, fonts
└── build/                  # generated .pbw + per-platform binaries
```

Minimal C entry point:

```c
#include <pebble.h>

static void init() {
}

static void deinit() {
}

int main(void) {
  init();
  app_event_loop();   // blocks until the app is closed
  deinit();
}
```

---

## 4. Build and run

```bash
cd my-app
pebble build                        # -> build/my-app.pbw, one binary per platform
pebble install --emulator basalt    # boots QEMU and side-loads
```

| Platform  | Device            | Screen                |
|-----------|-------------------|-----------------------|
| `aplite`  | original Pebble   | B/W, 144×168          |
| `basalt`  | Pebble Time       | color, 144×168        |
| `chalk`   | Pebble Time Round | color, round 180×180  |
| `diorite` | Pebble 2          | B/W, 144×168          |
| `emery`   | Pebble Time 2     | color, 200×228        |
| `gabbro`  | Pebble Round 2    | color, round          |
| `flint`   | —                 | also present in 4.33.1|

Alloy projects target `emery` and `gabbro` only.

Day-to-day:

```bash
pebble logs                 # stream app logs
pebble screenshot out.png   # grab the screen
pebble clean                # when the build gets confused
pebble gdb                  # step-debug in the emulator
pebble emu-tap / emu-battery / emu-accel / emu-compass
```

`export PEBBLE_EMULATOR=basalt` saves typing `--emulator` every time.

---

## 5. Install on a real watch

1. In the Pebble mobile app: **Enable Dev Connect → Sign into GitHub**.
2. ```bash
   pebble login              # signs in via GitHub
   pebble install --cloudpebble
   ```

Or, if the phone is reachable on your LAN: `pebble install --phone <PHONE_IP>`.

---

## ARM64 Linux

Two things break, both fixable. The SDK itself is fine — `sdk.repebble.com` ships a native
`toolchain-linux-aarch64` bundle, and `qemu-pebble` in it is a native aarch64 binary.

### Problem 1 — `uv tool install pebble-tool` fails to build STPyV8

```
× Failed to build `stpyv8==13.1.201.22`
  ModuleNotFoundError: No module named 'settings'
```

`pebble-tool` → `pypkjs` → `stpyv8`, and STPyV8 publishes wheels only for
linux-x86_64, macOS (x86_64 + arm64) and win-amd64 — **no linux-aarch64 wheel in any
version**. pip falls back to a source build, and the sdist's `setup.py` is broken.

`pypkjs` simulates the *phone-side* JS runtime. Skip it:

```bash
scripts/install-pebble-tool
```

That creates a venv at `~/.local/share/pebble-tool-venv`, installs `pebble-tool` with
`--no-deps` plus every dependency except `pypkjs`, and symlinks `pebble` into
`~/.local/bin`. `pebble build` then works fully.

### Problem 2 — `pebble install --emulator` still wants pypkjs

QEMU boots fine, then:

```
INFO:pebble_tool.sdk.emulator:Firmware booted.
INFO:pebble_tool.sdk.emulator:Spawning pypkjs.
Couldn't launch pypkjs: No module named pypkjs
```

`--emulator` always routes through pypkjs. But `--qemu HOST:PORT` uses libpebble2's
**direct** QEMU transport, which doesn't. So boot QEMU yourself:

```bash
scripts/pebble-emu basalt              # boots, waits for the firmware, prints the port
pebble install    --qemu localhost:12344
pebble screenshot --qemu localhost:12344 shot.png
pebble logs       --qemu localhost:12344
scripts/pebble-emu --kill
```

`export PEBBLE_QEMU=localhost:12344` to drop the flag.

**What you lose:** PebbleKit JS / Rocky at runtime, `pebble emu-app-config`, and
`pebble emu-control`. C apps and watchfaces work end to end.

### If you need the JS runtime too

- Build STPyV8 from its **git repo** (not the sdist) — it compiles V8, so budget hours
  and tens of GB.
- Or run the whole toolchain in a `linux/amd64` container under qemu binfmt
  (`docker run --privileged tonistiigi/binfmt --install amd64`), where the STPyV8 wheel
  exists. Neither Docker nor x86_64 binfmt is set up on this machine today.

---

## Troubleshooting

| Symptom | Fix |
|---|---|
| `pebble: command not found` | `~/.local/bin` isn't on `PATH` |
| STPyV8 build error | ARM64 — see above |
| `No module named pypkjs` | ARM64 — use `scripts/pebble-emu` + `--qemu` |
| Emulator hangs at "Waiting for the firmware to boot" | stale QEMU holding the port: `pkill -f qemu-pebble` |
| Emulator won't start | missing SDL/pixman/sndio from step 1 |
| Odd build errors | `pebble clean` |

More: the [SDK FAQ](https://developer.repebble.com/sdk/), the Pebble Developer Forum, or
the Rebble Discord.
