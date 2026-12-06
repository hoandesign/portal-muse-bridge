# Portal Muse Bridge

Turn a **Meta Portal** (1st gen, Android 9, 1280×800) into an always-on **Muse AI desk companion** centered on **Live Voice & Video Calls** and **Muse-built Portal Apps**. It pairs over Bluetooth like an official community Muse gadget, maintains an encrypted Noise XX cloud link, runs full-screen Voice/Video calls with draggable Picture-in-Picture, hosts live mini-apps Muse builds for your screen, and doubles as a Game Boy–style pixel home screen and screensaver with optional hands-free `"Hey Muse"` wake word, Pebble Index 01 ring webhook, Zalo Bot, and MCP integrations.

![Pixel home screen: an 8-bit robot on a lit Game Boy screen next to a pixel clock, weather and the month calendar](docs/screenshots/home.png)

```mermaid
flowchart LR
    P["Meta Portal (Android 9, 1280x800)"]
    C["Live Voice and Video Calls (Noise + WebRTC + PiP)"]
    A["Portal Apps (Sandboxed HTML/CSS/JS Mini-Apps)"]
    M["Muse AI Cloud (Encrypted Noise XX Link)"]
    O["Optional Inputs (Hey Muse, Pebble Ring, Zalo, MCP)"]

    P --- C
    P --- A
    P <-->|"Noise XX / Commands / Media"| M
    O -->|":8787 / Mic / Bot"| P
```

> **Unofficial hobby project.** Not affiliated with Meta or Core Devices. Because the Portal reports no Bluetooth LE support, this app reaches the system GATT service directly and may break after a firmware update. Proceed at your own risk.

## Live Voice & Video Calls with Muse

Your Portal is a dedicated hands-free desk speaker and video screen for real-time conversations with Muse — launchable right from the **Call** icon (bottom-left of the robot frame on Home), **Settings → Status**, or by asking Muse anywhere (`portal.start_call`). Remote call requests even wake a blacked-out display and bring the Portal back to the foreground.

- **Live Video Calls:** Split-screen layout pairing hardware-decoded `MediaCodec` H.264 video in a rounded card on the left with separated **You / Muse** live transcript bubbles on the right, streamed over ICE-lite (UDP/TCP), STUN, SRTP, and Opus 48 kHz mono (`/voice/calls/media-endpoint` + `/voice/calls/join`).
- **Live Voice Calls:** Low-latency 2-way PCM16LE 24 kHz audio over the Noise link (`/voice/realtime`) with real-time **You / Muse** transcripts, **Mute**, **Interrupt** (barge-in), and natural hang-up when you say goodbye (`portal.end_call`).
- **Floating PiP Multitasking:** Tap **PiP** (or press Back) during any Voice or Video Call to shrink it into a **draggable floating thumbnail**. Keep talking while browsing the Home screen or opening **Portal Apps** — and if Muse launches a mini-app mid-call, an active call automatically shrinks into floating PiP so you never get cut off.
- **Smart Arbitration & Display Polish:** Routes calls to your configured **side chat** (`museSessionId`) or **Main Chat**, displays your Muse's synced display name (`GET /api/gadget/me`) with safe truncation, filters streaming `[[hatch_widget:...]]` markers cleanly from speech and captions, keeps the screen awake while connected, and coordinates Android 9 exclusive microphone ownership with `"Hey Muse"` wake word and hold-to-talk.

*(Microphone permission needs a one-time ADB grant: `adb shell pm grant com.portal.pebblebridge android.permission.RECORD_AUDIO`.)*

## Portal Apps (Muse-Built Mini-Apps)

Tap the **Apps** icon (bottom-right of the robot frame) to open the OS-style **Portal Apps** launcher and turn the 1280×800 Portal touchscreen into a live software canvas for interactive utilities Muse writes on demand.

- **Ask Muse to Build Anything:** Say *"Build a habit tracker / desk ticker / retro game and install it on my Portal."* Muse queries `portal.app_guide` for the Portal's exact viewport metrics, Android 9 Chromium CSS constraints, and JS bridge contract, generates a self-contained HTML/CSS/JS app, and opens or saves it immediately (`portal.app_run`, `portal.app_install`).
- **Build & Talk Simultaneously:** Talk to Muse in **Live Voice/Video Call (PiP)** while testing or iterating on an app full-screen — Muse can read JS console output (`portal.app_logs`) to debug and push fixes live.
- **Built-in Starters & Management:** Includes **Pomodoro** and **Flip Clock** out of the box, plus a **Manage** view to inspect console **Logs** and remove apps (`portal.app_list`, `portal.app_remove`). Apps store up to 24 installs (160 KB HTML, 64 KB persistent JSON state each via `window.PortalBridge`) with state/logs/send-to-Muse actions.
- **Isolated WebView Sandbox:** Each mini-app runs under its own deterministic hashed `.portal-app.local` origin with request interception blocking loopback, LAN, and `file://` access. Unpairing wipes Muse-installed apps, all `.state.json` files, and WebView storage while restoring clean built-in starters.

## Quick setup

### What you need

- A **Meta Portal** (1st gen, Android 9) with **ADB enabled**, on your home Wi-Fi
- JDK 17 and the Android SDK to build (plus Android NDK if compiling the optional native wake-word runner)
- An **SDK token** (`mgst_…`) from [gadgets.muse.ai](https://gadgets.muse.ai/settings/sdk-tokens)
- The **Muse app** (iOS or Android) with **Settings → Devices → Developer mode** on
- *Optional:* A **Pebble Index 01** ring, Zalo Bot token, Tailscale, or Portal Ani app for companion integrations

### 1. Build and install

```bash
cp .env.example .env                     # put your mgst_ token in MUSE_SDK_TOKEN
bash scripts/build-wakeword-android.sh   # optional: builds libmuse_wakeword_jni.so (arm64-v8a + armeabi-v7a)
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.portal.pebblebridge/.ui.MainActivity
```

`.env` values are only defaults for a fresh install. Once installed, edit tokens, side-chat ID, and endpoints directly in the app: long-press anywhere on Home to open **Settings**, then tap **⚙ Connection**.

**One-time Portal ADB grants:**

| Permission | Command | Used for |
|---|---|---|
| Microphone | `adb shell pm grant com.portal.pebblebridge android.permission.RECORD_AUDIO` | Live Voice & Video Calls, Hold-to-talk, `"Hey Muse"` wake word |
| Screensaver | `adb shell pm grant com.portal.pebblebridge android.permission.WRITE_SECURE_SETTINGS` | Setting Home screen as the Portal DreamService screensaver |
| Screen lock (optional) | `adb shell dpm set-active-admin com.portal.pebblebridge/.home.ScreenOffAdminReceiver` | Hardware screen off via `portal.screen_off` (falls back to blackout overlay without it) |

### 2. Pair with Muse

1. Open the app on the Portal; it advertises over BLE as `MuseGadgetXXXXXX`.
2. In the Muse app: **Settings → Devices → Add Device (+)**, select `MuseGadgetXXXXXX`, confirm pairing on the Portal prompt, and continue past the community-device warning.
3. When asked for Wi-Fi, pick the network shown (the Portal is already online).

After provisioning, the Portal connects to Muse's encrypted Noise link (`wss://<noise_host>/v1/noise?vm_id=…&app_id=hatch-web`). **Expect `403` errors in the log for a few minutes after pairing or an app restart** while the edge warms up (~2–7 minutes). If it never clears, generate a **new SDK token** and re-pair.

- **Side chat routing:** Set a **Muse Target Chat / Session ID** in **Settings → ⚙ Connection** so calls, wake-word voice notes, and ring notes land in a dedicated side chat instead of your main feed.
- **Security & clean unpair:** Provisioning enforces the `MuseServerHosts` allowlist (`api.muse.ai`, `hatch-api.meta.ai`, `hatch.metaaivm.com`), HTTP/WebSocket token clients block cross-origin redirects, and **Settings → Status → Unpair & Wipe Muse** (or remote `link.unpaired`) erases Muse tokens, `pairedNodeId`, synced name, notes, History, Timers, Playback, WebView storage, crash reports, and user mini-apps before returning to BLE pairing mode.

## Hands-free voice & Muse device controls

Beyond full Voice and Video Calls, you can trigger quick voice turns and ask Muse to control the Portal itself (`"set a 10 minute tea timer on my Portal"`):

- **"Hey Muse" wake word (opt-in, 100% on-device):** Enable in **Settings → Muse → Talk to Muse** (**Low / Default / High** sensitivity). Runs Meta's official Apache-2.0 `hey_muse.pte` streaming MixedNet (23.5 KB int8) locally via JNI — zero audio leaves the Portal until `"Hey Muse"` is detected and speech follows within 2.5 s, sending captured 16 kHz WAV voice notes to Muse. Automatically yields the mic to Live Calls and hold-to-talk, and stays suppressed while TTS speaks.
- **Hold-to-talk:** Hold the pixel robot on Home, speak, and release to send a voice note straight to Muse.
- **Spoken answers, Auto play & History:** Replies arrive over `/chat/subscribe`, read aloud via Android TTS (English, French, German, Italian, Spanish; non-spoken languages such as Vietnamese render in `TerminalFont`), queue one-by-one without interrupting, and stay saved in **HISTORY** (top-right on Home, last 200 entries). Tap a bubble to skip; tap a History entry to replay. Multiple rapid notes are grouped gracefully when Muse merges answers.
- **Opt-in crash telemetry:** **Settings → Muse** includes an opt-in **Report crashes to Muse** toggle (`link.error_report`), emitting privacy-sanitized crash summaries (exception class and top source line only; `<= 512 B`, no paths/secrets/logs) once after Noise registration.

### Commands exposed to Muse

The Portal registers these capabilities via `link.register` (`commands_v2`) so Muse can drive calls, mini-apps, timers, display, and media when you ask *"on my Portal"*:

| Command | What it does |
|---|---|
| `portal.start_call` | Starts a Live Voice (`voice`, default) or Live Video (`video`) call on the Portal, waking blackout and foregrounding the app |
| `portal.end_call` | Ends an active Live Voice or Live Video call (e.g. when you say goodbye) |
| `portal.app_guide` | Returns Portal viewport dimensions, Android 9 WebView CSS rules, and `window.PortalBridge` JS API reference |
| `portal.app_run`, `portal.app_install` | Runs inline or installs a self-contained HTML/CSS/JS mini-app in Portal Apps |
| `portal.app_list`, `portal.app_remove`, `portal.app_logs` | Lists installed apps, uninstalls an app, or reads JS console logs for live debugging |
| `portal.show_message` | Displays a message in the robot's speech bubble and reads it aloud |
| `portal.start_timer`, `portal.set_alarm` | Persistent timers and alarms shown live under the date that ring with beeps and bubbles |
| `portal.list_timers`, `portal.cancel_timers` | Lists or cancels active timers and alarms |
| `portal.set_volume` | Adjusts Portal media/TTS volume (0–100) |
| `portal.set_theme` | Switches the Game Boy home screen color palette |
| `portal.celebrate` | Makes the pixel robot jump and cheer |
| `portal.screen_off` | Turns off the display via Device Admin `lockNow()` or blackout + min brightness (tap to wake) |
| `portal.anilist_lists`, `portal.anilist_airing`, `portal.anilist_search`, `portal.anilist_update` | Reads airing schedules/lists, searches anime, and updates watch progress via Portal Ani |

Turn any capability group on or off in **Settings → Muse** (toggling re-registers commands cleanly with Muse).

## Pixel home screen & screensaver

The home screen renders in a strict four-shade Game Boy palette (`GB.*`) with Gestalt grouping: the 8-bit robot, live bubble, Call button, and Apps button on the left; pixel clock, date, Open-Meteo weather, live timers, and month calendar on the right; plus a latched `CAN'T REACH MUSE` indicator in the top bar that clears automatically when the cloud link recovers.

- **Interact:** Tap the robot to make it jump and dance; long-press the robot for hold-to-talk; tap empty background space to cycle all 7 themes (**Classic**, **Pocket**, **Ice**, **Sunset**, **Sakura**, **Virtual Boy**, **Matcha**); long-press anywhere to open **Settings**.
- **Fonts:** ASCII UI labels use **Press Start 2P** (`PixelFont`); user notes, Muse replies, and multi-script text render in **VT323** (`TerminalFont`).

| A note arrives | Tap the robot |
|---|---|
| ![A ring note typed out in a Game Boy dialog box above the robot, marked "Sent to Muse"](docs/screenshots/ring-note.png) | ![The robot jumping with happy eyes and hearts, saying "Let's dance!"](docs/screenshots/robot-tap.png) |

**Color themes:**

| Classic | Pocket | Ice | Sunset |
|---|---|---|---|
| ![Classic](docs/screenshots/theme-classic.png) | ![Pocket](docs/screenshots/theme-pocket.png) | ![Ice](docs/screenshots/theme-ice.png) | ![Sunset](docs/screenshots/theme-sunset.png) |
| **Sakura** | **Virtual Boy** | **Matcha** | |
| ![Sakura](docs/screenshots/theme-sakura.png) | ![Virtual Boy](docs/screenshots/theme-virtual-boy.png) | ![Matcha](docs/screenshots/theme-matcha.png) | |

### Settings

![Settings, Home screen tab: weather city, clock and calendar, robot and note options, color theme, display](docs/screenshots/settings.png)

| Tab | What's there |
|---|---|
| **Status** | Start Voice/Video Calls, inspect local & Tailscale webhook/MCP URLs, send a test note, check pairing & Noise link status (synced Muse name + **Unpair & Wipe Muse**), browse live note feed, and open **⚙ Connection** |
| **Home screen** | Weather city (or IP geolocation), °C/°F, 24-hour clock, seconds, week start, robot dancing, bubble timeout, color theme, night dimming, and burn-in pixel shift |
| **Muse** | Toggle spoken TTS answers & voice engine status, Auto play, **Talk to Muse** (`"Hey Muse"` wake word + sensitivity), device commands, crash reporting, and Zalo Bot token/allowed chats |
| **Screensaver** | Enable DreamService screensaver, keep screen awake, and check `WRITE_SECURE_SETTINGS` grant |

### Use as the Portal screensaver

Grant `WRITE_SECURE_SETTINGS` via ADB above, then turn on **Settings → Screensaver → Use as Portal screensaver**. The app stores and restores your previous screensaver if toggled off, watches system settings to survive launcher resets, and can be tested immediately without waiting for idle:

```bash
adb shell am start -n com.android.systemui/.Somnambulator
```

*Third-party launchers (e.g. Immortal launcher):* `HomeDreamService` launches the activity immediately in `onCreate` and guards `ScreensaverGuard` changes so the pixel home screen stays visible over photo-frame overrides.

## Optional integrations

### Pebble Index 01 ring (Index Webhook)

Use a Pebble Index 01 ring as a quick wrist-mounted capture trigger into the Portal:

1. In the Pebble app: **Index 01 Settings → Webhook**, choose a gesture (e.g. *Hold & talk*).
2. Configure:

| Field | Value |
|---|---|
| URL | `http://<portal-ip>:8787/ingest` (or `http://100.x.y.z:8787/ingest` over Tailscale) |
| What to send | **Transcription only** (audio isn't needed and may exceed the 1 MB limit) |

Each ring note appends a hidden speech-correction hint for Muse (`Please go by what I most likely meant`) while keeping only your clean words on screen.

### Use away from home (Tailscale)

To reach your Portal webhook and MCP server outside your home Wi-Fi without exposing ports to the public internet:

1. **Install Tailscale on the Portal:** Sideload the APK (`curl -LO https://pkgs.tailscale.com/stable/tailscale-android-universal-latest.apk && adb install tailscale-android-universal-latest.apk`), open Tailscale, and sign in.
2. **Install Tailscale on your phone** and sign in with the **same account** (disable any competing VPN).
3. Find your Portal's Tailscale IP (`100.x.y.z`) in the app or at [login.tailscale.com/admin/machines](https://login.tailscale.com/admin/machines).
4. Verify connectivity from your phone browser at `http://100.x.y.z:8787/health` (`{"ok":true,…}`).
5. Point the Pebble webhook URL to `http://100.x.y.z:8787/ingest` (works both at home and over cellular).
6. In the Tailscale admin console, choose **Disable key expiry** on the Portal machine.

**Troubleshooting:**
- *Webhook test fails:* confirm Tailscale is active on both the phone and Portal.
- *Laptop fails while phone works:* third-party desktop VPNs often intercept `100.x` routes — test from your phone.
- *After a power outage:* verify Tailscale reconnected on the Portal and wait 2–7 minutes for Muse's edge to accept the Noise link.

### Zalo Bot bridge

Add a Zalo Bot token (and optional allowed chat IDs) in **Settings → Muse** to poll `getUpdates` directly from the Portal and relay replies via `sendMessage` with no public webhook server needed.

### Local HTTP, MCP & Portal Ani endpoints

| Path | Use |
|---|---|
| `POST /ingest` | Pebble Index Webhook (multipart `transcription` field), JSON `{"text": …}`, or plain text |
| `POST /api/mcp` | MCP (Streamable HTTP) with `send_muse_note` and `anilist_*` tools |
| `GET /health` | Health, pairing, link state, and `museName` status JSON |
| `GET /anilist/status` | Portal Ani sign-in status, viewer profile, and settings |
| `GET /anilist/lists` | Your AniList lists (`?status=CURRENT,PLANNING&limit=50`) via Portal Ani |
| `GET /anilist/airing` | Upcoming airing schedule (`?days=7&onlyMyList=false`) via Portal Ani |
| `GET /anilist/search` | Search anime on AniList (`?q=Frieren&limit=10`) via Portal Ani |
| `GET /anilist/media` | Full anime metadata (`?id=154587&includeRelated=true`) via Portal Ani |
| `POST /anilist/list-entry` | Update list status, watched progress, or score (`{"mediaId": 154587, "status": "CURRENT", "progress": 5, "score": 9}`) |
| `POST /anilist/graphql` | Authenticated AniList GraphQL v2 proxy via Portal Ani |

Configure an **MCP token** in **Settings → ⚙ Connection** to require `Authorization: Bearer <token>` (or `X-Pebble-Token`) on `/ingest` and `/api/mcp`.

## How it works

- `call/`: **Live Voice Calls** (`/voice/realtime` NDJSON + 24 kHz PCM16LE audio) and **Live Video Calls** (`call/rtc/`: Thrift Compact JOIN, ICE-lite UDP/TCP, STUN, SRTP, Concentus Opus 48 kHz mono, and `MediaCodec` H.264 decoding).
- `apps/`: File-backed `MiniAppStore` (24-app cap, 160 KB HTML / 64 KB state, built-in starters) and `MiniAppManager` driving Muse-built HTML/CSS/JS apps.
- `muse/`: `fetch_vms`, token refresh (`RefreshGate`), bounded same-origin redirects (`MuseHttp`), Gadget API `GET /api/gadget/me` & control stream (`POST /api/gadget/control` on `ServiceType 6`), `/chat/stream`, `/chat/subscribe` (`MuseTurn`, `WidgetMarkerFilter`), and opt-in `MuseErrorReporter`.
- `ble/`: GATT server and community pairing v5 (ECDH, encrypted envelopes, `provision_v2` with `MuseServerHosts` allowlist).
- `home/` & `app/src/main/cpp/`: Wake-word JNI bridge (`hey_muse.pte`), `WakeWordEngine` / `WakeWordStateMachine`, Open-Meteo weather, calendar math, `History`, `Playback`, `Timers`, `ScreenController` / `ScreenOffAdminReceiver`, and `HomeDreamService` / `ScreensaverGuard`.
- `state/`: `BridgeRepository` state & persistence and `OwnerDataWiper` atomic cleanup.
- `server/` & `zalo/`: Built-in HTTP/MCP/AniList server (`:8787`) and Zalo Bot long-polling bridge.
- `ui/`: `LiveCallOverlay` (Voice/Video full screen + floating PiP), `MiniAppHostOverlay` (OS Launcher + isolated WebView host), `ui/home/` (`HomeScreen`, `PixelRobot`, `Pixel.kt`), and `ui/settings/`.

## Credits

This app builds directly on what these projects worked out — thank you to their authors.

| Project | What we learned or used |
|---|---|
| [facebookincubator/muse-gadget-sdk](https://github.com/facebookincubator/muse-gadget-sdk) (Apache-2.0) | Protocol reference for BLE community pairing v5, `provision_v2`, `/v1/noise`, `link.register` (`commands_v2`), `link.invoke`/`link.result`, `/chat/stream`, Live Calls, error reporting, and host/redirect hardening. |
| [wobsoriano/hey-muse](https://github.com/wobsoriano/hey-muse) (MIT) | Turning an Echo Show into a Muse voice gadget: `/chat/subscribe` event streaming, `MuseTurn` matching (`turn.go`), `client.invoke`, WAV voice notes, device commands, and spoken answers. |
| [hypery11/muse-gadget-everywhere](https://github.com/hypery11/muse-gadget-everywhere) | Android GATT transport fixes: awaiting `onNotificationSent`, readable TX characteristic, and Wi-Fi scan handling. |
| [hoandesign/portalani](https://github.com/hoandesign/portalani) | Meta Portal `DreamService` screensaver architecture, AniList proxy endpoints, and Open-Meteo weather client. |
| [ram-nat/portal-gphotos](https://github.com/ram-nat/portal-gphotos) | Original Meta Portal screensaver technique (`screensaver_components`). |
| [Press Start 2P](https://fonts.google.com/specimen/Press+Start+2P), [VT323](https://fonts.google.com/specimen/VT323) | Bundled pixel fonts (SIL OFL, see [FONTS-OFL.txt](FONTS-OFL.txt)). |

## License

MIT, see [LICENSE](LICENSE). Bundled pixel fonts [Press Start 2P](https://fonts.google.com/specimen/Press+Start+2P) and [VT323](https://fonts.google.com/specimen/VT323) are licensed under the SIL Open Font License; see [FONTS-OFL.txt](FONTS-OFL.txt).
