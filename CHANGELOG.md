# Changelog

## Unreleased

- **Upstream `muse-gadget-sdk` alignment & security/reliability improvements:**
  - **Live Call reliability (`#580`, `#587`):** omitted `device: "mcu-wearable"` from Live Voice (`/voice/realtime`) and Live Video (`/voice/calls/join`) call admissions so Muse uses its default call profile and stops dropping opening speech.
  - **Server host allowlist & same-origin redirects (`#507`, `#565`, `#570`, `#574`):** added `MuseServerHosts` (`https://api.muse.ai`, `https://hatch-api.meta.ai`, `hatch.metaaivm.com`) rejecting unknown hosts on BLE `provision_v2` with `error_invalid_host` before saving credentials, and added `MuseHttp` / `SameOriginRedirectInterceptor` enforcing at most 5 same-origin redirects (no cross-origin token leaks, no `POST`->`GET` downgrades, bracketed host spoof rejection).
  - **Muse name from Gadget API (`#501`):** fetches `GET /api/gadget/me` on `NoiseServiceType.GADGET` after registration (`BridgeRepository.museName`, `/health`, Settings Status, Live Call UI, and ASCII-safe pixel bubble labels).
  - **Privacy-safe crash reporting (`#506`, `#518`):** `MuseErrorReporter` records unhandled exception type and source `File:line in method` locally (never messages, logs, paths, or IDs; toggleable in **Settings → Muse**), sends one `link.error_report` after next registration, and wipes on unpair.
  - **Widget marker filtering & reachability UX (`#509`, `#577`, `#495`):** `WidgetMarkerFilter` strips `[[hatch_widget:...]]` markers across streaming chat, speech, display bubbles, and call transcripts; Home screen shows `CAN'T REACH MUSE` while paired link is in error and auto-clears stale failed-note captions once Muse reconnects.
  - **Full owner-data wipe on unpair/reset (`#589`, `#595`):** `OwnerDataWiper` clears Muse credentials, `History`, `Timers`, Muse-installed mini-apps, all `.state.json` files, and crash records on `link.unpaired` / `node.unpaired` or via **Unpair & Wipe Muse** in **Settings → Status**.
- **On-device "Hey Muse" wake word (hands-free):**
  - Runs Meta's official Apache-2.0 `hey_muse.pte` (23.5 KB streaming int8 MixedNet) locally on Android (`arm64-v8a` + `armeabi-v7a`) via ExecuTorch + ESP-NN + TFLite Microfrontend (`scripts/build-wakeword-android.sh`, `wakeword_jni.c`).
  - Opt-in toggle and **Low / Default / High** sensitivity selector in **Settings → Muse → Talk to Muse** (`WakeWordEngine`, `WakeWordStateMachine`). Zero audio leaves the Portal until "Hey Muse" is heard and speech follows within 2.5 s; captured 16 kHz WAV voice notes route directly to your configured Muse **side chat** (`museSessionId`).
  - Includes 500 ms pre-roll, 300 ms ack-chime blanking, 900 ms trailing-silence endpointing, TTS + 400 ms post-TTS suppression, tap-to-cancel hands-free robot bubble, and synchronous Android 9 mic handoff with hold-to-talk and Live Voice/Video Calls.
- **New Muse Portal commands — `portal.start_call` & `portal.screen_off`:**
  - `portal.start_call` (`mode`: `"voice"` | `"video"`, default `"voice"`): wakes the Portal, brings the app to foreground, and starts a Live Voice or Live Video call with Muse.
  - `portal.screen_off`: physically turns off the Portal display via `DevicePolicyManager.lockNow()` when Device Admin is enabled (`adb shell dpm set-active-admin com.portal.pebblebridge/.home.ScreenOffAdminReceiver`), or falls back to instant full-screen blackout + minimum brightness (tap/Back/timer/message/call wakes).
- **Muse reliability & verification workflow:** hardened TTS Vietnamese language detection (`Speaker`), stale-pairing & `RefreshGate` guards (`MuseDeliveryClient`), `MuseLinkClient` `TurnRouter` / stream-ID / backoff lifecycle, and added deterministic Stage 1 gates (`PortalInvariantsTest` + hard-failing `lintDebug` with baseline) plus `.review-workflow/`.
- **Portal Apps (OS Launcher & Muse-built Mini-Apps):**
  - Added bottom-left pixel **Call icon** (16×16 curved handset opening the **Voice / Video Call** picker) and bottom-right pixel **Apps icon** on the Home robot stage; moved the hint + **HISTORY** row to the top-right aligned with the robot stage (`36dp`).
  - Added OS-style **Portal Apps** launcher (`MiniAppHostOverlay`, `MiniAppStore`, `MiniAppManager`) with adaptive grid, **Manage** mode (uninstall apps + view console **Logs**), and built-in Android 9–compatible **Pomodoro** and **Flip Clock** apps.
  - Registered `portal.app_guide`, `portal.app_run`, `portal.app_install`, `portal.app_list`, `portal.app_remove`, and `portal.app_logs` so Muse can build, debug, and install custom HTML/CSS/JS apps with hardened per-app origin isolation and `window.PortalBridge`.
- **Draggable Floating PiP for Live Calls:** tap **PiP** (or Back) during any Voice or Video Call to shrink it into a draggable floating thumbnail over Home or Portal Apps; Muse launching a mini-app during a call automatically minimizes the call into PiP.
- **Live Voice & Video Calls with Muse:**
  - Start **CALL** (Voice) or **VIDEO** (Video) directly from the Home screen bottom bar or **Settings → Status**.
  - **Voice Call** (`/voice/realtime`): 2-way PCM16LE 24 kHz audio with hardware AEC/NS, turn-based **You / Muse** live transcript, mute, barge-in (**Interrupt**), and automatic hang-up on goodbye (`session_control: stop`).
  - **Video Call** (`/voice/calls/media-endpoint` + `/voice/calls/join`): pure-Kotlin ICE-lite (UDP/TCP), STUN, SRTP (`AES_CM_128_HMAC_SHA1_80`), Concentus Opus 48 kHz mono, and hardware `MediaCodec` H.264 decoding in a split-screen UI (rounded video card on the left, live transcript on the right via `/chat/subscribe`).
  - Automatically routes into your saved **Side Chat** (`museSessionId`) when configured, keeps the screen awake, suppresses Android TTS during calls, and registers `portal.end_call` so Muse can end calls on request.
- **Gadget API (`#515`):** migrated control stream to `POST /api/gadget/control` on `NoiseServiceType.GADGET` (`6`) and Noise WebSocket URL to `app_id=hatch-web`.
- **Zalo Bot bridge:** long-polling `getUpdates` → Muse → `sendMessage` integration configurable in **Settings → Muse**.
- **Token refresh reliability & CI:** fixed `HTTP 401 session_invalid` / `429` refresh storms (`RefreshGate`), and added GitHub Actions CI publishing signed rolling `dev-latest` debug APKs.
- **Muse now uses the Portal's commands.** The Portal registers with the identity Meta's SDK uses (`linux` platform and model) and the display name **Portal**, so "my Portal" maps to it. Verified: Muse set an alarm and a timer on the Portal.
- **Timers and alarms survive restarts** (saved to `files/timers.json`).
- **A ringing timer interrupts** whatever is playing instead of waiting in the queue.
- **Cleaner bubbles:** Markdown marks are removed, and answers longer than 8 pages end with "the rest is in History".
- **History:** every ring note, voice question, answer, message and timer is saved (last 200, across restarts). Tap an entry to replay it.
- **Auto play:** answers, messages and timers are shown and spoken one after another, with long answers split into pages. Tap the bubble to skip; switch auto play off in Settings → Muse.
- **Several questions at once:** the app now follows several open questions. When Muse answers queued notes in one reply (seen on a real Muse), the earlier ones are marked "answered with the next one" instead of waiting forever.
- Vietnamese answers are shown but not read aloud when the voice engine has no Vietnamese voice (the Portal's built-in engine doesn't), instead of an English voice mangling them.
- The note added to transcriptions is now general (not tied to the Pebble ring): *(Transcribed from speech, so some words may be misheard. Please go by what I most likely meant.)*
- **Muse's answers:** ring notes now show Muse's reply in the robot's bubble. Muse's answers are read from `/chat/subscribe`, matched to our message like hey-muse does.
- **Talk to Muse:** hold the robot to record a voice note; the robot shows what Muse heard and its answer.
- **Spoken answers:** answers and messages are read aloud with Android text-to-speech, in Vietnamese when the text is Vietnamese.
- **Portal commands for Muse:** `show_message`, timers and alarms, volume, theme, `celebrate`.
- **New Muse tab in Settings:** switches for each feature, voice engine and microphone status, running timers.
- **Android pairing fixes:** a single Wi-Fi entry (muse-gadget-sdk#79), notifications paced by `onNotificationSent`, and a readable TX characteristic.
- Notes sent to Muse now end with a short hint saying they are speech-to-text transcriptions that may contain misheard words, so Muse works out the intended meaning. The Portal still shows your original words.

## 1.1.0 — 2026-10-07

### Added
- **Pixel home screen** in Game Boy style:
  - An 8-bit robot that dances, blinks and smiles. Tap it to make it jump, throw hearts and switch routines.
  - A pixel clock, date and weather, and a month calendar.
- **Ring notes as dialog boxes:** each note is typed out letter by letter above the robot, with its delivery status. The robot "talks" while it types.
- **Seven color themes:** Classic, Pocket, Ice, Sunset, Sakura, Virtual Boy and Matcha. Tap empty space to switch.
- **Weather** from Open-Meteo. The city is detected from your IP (geojs.io), or you can set it yourself.
- **Portal screensaver** (`HomeDreamService`):
  - remembers and restores the previous screensaver;
  - re-applies itself on boot, every 5 minutes, and at once when another app changes it.
- **Settings page** with tabs:
  - **Status:** the original status screen, now showing the webhook and Tailscale URLs.
  - **Home screen:** weather, clock, calendar, robot, note bubbles, theme, night dimming, burn-in shift.
  - **Screensaver:** on/off, keep awake, permission status.
- Bundled Press Start 2P and VT323 fonts (OFL). VT323 covers Vietnamese.
- Unit tests for the month grid and weather parsing.

### Fixed
- The screensaver now survives launchers that switch screensavers off or wake the device right after a screensaver starts (seen with Immortal launcher).

## 1.0.0 — 2026-10-07

- First public release:
  - the Portal pairs as a Muse community gadget (pairing v5) and keeps a Noise XX link to the Muse cloud;
  - `/ingest` accepts the Pebble Index Webhook (multipart), JSON or plain text; `/api/mcp` serves MCP;
  - README covers the webhook setup and a Tailscale guide for using it away from home.
