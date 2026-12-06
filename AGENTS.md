# Notes for coding agents

An Android app (Kotlin, Jetpack Compose) for a **Meta Portal 1st gen** (Android 9 / API 28, 1280×800 landscape, density 160 so 1 dp = 1 px). It pretends to be a Muse community gadget, forwards Pebble Index ring notes to Muse, and shows a Game Boy–style home screen and screensaver.

## Build and test

```bash
bash scripts/build-wakeword-android.sh   # compiles libmuse_wakeword_jni.so (arm64-v8a + armeabi-v7a)
./gradlew assembleDebug testDebugUnitTest lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

- Before pushing or opening a PR, follow the two-stage verification review workflow in [`.review-workflow/README.md`](.review-workflow/README.md) (Stage 1 deterministic gates including `PortalInvariantsTest` + `lintDebug`, then Stage 2 multi-role subagent review on `.review/<pr-id>/board.md`).

- `local.properties` (with `sdk.dir`) is git-ignored. A fresh clone needs one.
- **Rolling `dev-latest` sideload**: `.github/workflows/build-debug-apk.yml` intentionally publishes signed `dev-latest` pre-release APKs on `main`, `feat/**`, and `fix/**` (using `DEBUG_KEYSTORE_BASE64` so `adb install -r` preserves Portal data) so branches can be tested on Portal before merging:
  ```bash
  gh release download dev-latest -R hoandesign/portal-muse-bridge -p app-debug.apk --clobber -D /tmp && adb install -r /tmp/app-debug.apk
  ```
- **One-time Portal ADB grants**:
  - Screensaver: `adb shell pm grant com.portal.pebblebridge android.permission.WRITE_SECURE_SETTINGS`
  - Mic (hold-to-talk / calls / wake word): `adb shell pm grant com.portal.pebblebridge android.permission.RECORD_AUDIO`
  - Hardware display sleep (`portal.screen_off`): `adb shell dpm set-active-admin com.portal.pebblebridge/.home.ScreenOffAdminReceiver`
- **Cloud VM Maven Central 429**: if a fresh cloud VM hits `HTTP 429` from `repo.maven.apache.org`, pass a temporary Gradle init script rewriting Maven Central to `https://maven-central.storage-download.googleapis.com/maven2/` in `gradle.settingsEvaluated` (`pluginManagement` + `dependencyResolutionManagement`) and delete the temp script afterward.
- `McpHttpServerTest` binds port **18787** on the host. An `adb forward tcp:18787 …` left running makes those tests talk to the real Portal and fail. Use another port for forwards.
- Test the screensaver without waiting for idle: `adb shell am start -n com.android.systemui/.Somnambulator`.

## Muse protocol rules (mirror the SDK)

The reference is [facebookincubator/muse-gadget-sdk](https://github.com/facebookincubator/muse-gadget-sdk) `linux/src/musegadget`. Match it before inventing anything.

- Connect the Noise link to `wss://<noise_host>/v1/noise?vm_id=…&app_id=hatch-web`, where `noise_host` comes from `provision_v2` (default `hatch.metaaivm.com`). **Never use `vm_ws_url`**: its per-VM hostname doesn't resolve. `app_id=hatch-web` is required by Muse VM for Live Voice/Video calls; do **not** inject `x-app-id: musegadget` on `/voice/*` requests, and omit `device: "mcu-wearable"` on Live Voice/Video call admissions (upstream `#580`/`#587`).
- **Server host allowlist & same-origin redirects** (`MuseServerHosts`, `MuseHttp`): `provision_v2` rejects unknown `api_url` / `api_url_v2` / `noise_host` with `error_invalid_host` before saving (`#507`); HTTP/WS clients carrying Muse tokens disable automatic cross-origin redirects and allow at most 5 same-origin hops, never downgrading `POST` to `GET` on 301/302/303 (`#565`/`#570`/`#574`).
- A 403 on the `/v1/noise` upgrade is normal for a few minutes after pairing or any app restart. It's not a code bug. If it never clears, the fix is a new SDK token and re-pairing.
- Muse's answers come on `/chat/subscribe` (NDJSON events), not on the `/chat/stream` response (only an ack with `message_id`). `MuseTurn` matches answers to our message (port of hey-muse `turn.go`) and strips `[[hatch_widget:...]]` markers across chunks (`WidgetMarkerFilter`, `#509`). Register the turn **before** sending; events can beat the ack. Subscribe with `{"session_id": …}` when notes go to a side chat: the default feed only has the main chat's messages (a side chat sends just `sessions.updated`).
- Commands: announce them in `link.register` → `commands_v2` (SDK executor shape) over the Gadget API control stream (`POST /api/gadget/control` on `NoiseServiceType.GADGET = 6`, upstream `#515`). After registration, fetch `GET /api/gadget/me` on `NoiseServiceType.GADGET` for `muse_name` (`#501`, guard ASCII when shown in `PixelFont`), and emit any pending privacy-safe `link.error_report` (`MuseErrorReporter`, `#506`, no `id`, <=512 B, no messages/logs/paths). They arrive as `link.invoke` on that control stream (length-prefixed) **or** `client.invoke` on `/chat/subscribe` (for turns this device started); answer both with `link.result`.
- **Owner-data wipe on unpair/reset** (`OwnerDataWiper`, `#589`/`#595`/`#518`): `link.unpaired` / `node.unpaired` and **Unpair & Wipe Muse** clear Muse tokens, `pairedNodeId`, `museName`, notes, `History`, `Timers`, Muse-installed mini-apps, all `.state.json` files, and `error_report.json` while keeping starter built-in apps.
- Live Video Call RTC (`call/rtc/RtcMediaSession.kt`): on Android API 28, use an unconnected `DatagramSocket()` with `DatagramPacket(data, size, addr, port)` (calling `DatagramSocket.connect()` fails on Portal), and render `MediaCodec` H.264 onto a `TextureView` for native rounded-corner clipping.
- Portal Mini-Apps (`apps/`, `ui/MiniAppHostOverlay.kt`): always set `ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT)` on Compose `AndroidView` WebViews (otherwise Android wraps them to ~100px), tear down in `onRelease`, isolate each app on its own hashed `.portal-app.local` origin with `shouldInterceptRequest` blocking loopback/LAN/file requests, and avoid CSS `clamp()` and flexbox `gap` (unsupported on Android 9 Chromium WebView).
- On-device "Hey Muse" wake word (`home/WakeWordEngine.kt`, `WakeWordStateMachine.kt`, `app/src/main/cpp/`): runs Meta's official `hey_muse.pte` locally via JNI (`libmuse_wakeword_jni.so`). Because Android 9 permits only one active `AudioRecord`, any feature opening the mic (`Assistant`, `LiveCallManager`) must bracket with `WakeWordEngine.acquireExternalMic(uniqueOwner)` / `releaseExternalMic(uniqueOwner)`. Keep the 300 ms ack-chime blanking window (`armBlankChunks`), 400 ms post-TTS tail (`POST_TTS_TAIL_CHUNKS`), and `suppressed` cancellation in `ARMED`/`CAPTURING`. Voice notes posted to `/chat/stream` are always transcribed server-side by Muse.
- Screen off & remote calls (`home/ScreenController.kt`, `PortalCommands.kt`): `portal.screen_off` uses `DevicePolicyManager.lockNow()` when Device Admin is active, or falls back to blackout + `BRIGHTNESS_OVERRIDE_OFF` (must clear both `window` `FLAG_KEEP_SCREEN_ON` and `LocalView.current.keepScreenOn`, and `HomeDreamService` must skip relaunch while `ScreenController.isBlackout.value` is true). `portal.screen_off` rejects active Live Calls; `portal.start_call` wakes blackout and brings `MainActivity` to foreground.
- All encrypt-and-send goes through `sendLock`: the Noise nonce order must match the send order.
- Never log decrypted BLE payloads: `provision_v2` carries access and refresh tokens.
- App settings live in SharedPreferences and override `.env` (which is only a build-time default).

## Home screen rules

- **Four shades only.** Every color comes from `GB.Darkest/Dark/Light/Lightest` (`ui/home/Pixel.kt`), which follow the active `PixelTheme`. Don't hard-code colors on the home screen, or themes break.
- The robot (`PixelRobot.kt`) is drawn in code, in "virtual pixels", through `PixelPen`. Keep shapes on the pixel grid. Motion may use fractional offsets.
- Don't change state while drawing or during composition. The robot's blink is derived from time for this reason.
- Fonts: `PixelFont` (Press Start 2P) is ASCII only, so use it for the clock and labels. Any user text, such as notes, must use `TerminalFont` (VT323), which covers Vietnamese.
- Gestalt layout: group related items (robot with its bubble; time with date and weather), give each area its own Game Boy frame, and keep the clock the largest item.
- Gestures: tap the robot to react, tap the bubble to close it, tap empty space to change theme, long-press anywhere for Settings.

## Screensaver

- Needs `adb shell pm grant com.portal.pebblebridge android.permission.WRITE_SECURE_SETTINGS`.
- `ScreensaverGuard` stores the previous `screensaver_components` and restores it when the user turns ours off. It watches `screensaver_components` and `screensaver_enabled`, rate-limited to avoid ping-pong with other apps.
- `HomeDreamService` launches the activity from **`onCreate`**: some launchers wake the device about 20 ms after a dream starts, before `onDreamingStarted`.

## Privacy

This repo is public. Don't commit tokens, Wi-Fi names, device serials, home or Tailscale IPs, or the user's city. Use placeholders (`<portal-ip>`, `100.x.y.z`). Before taking screenshots for docs, set a neutral weather city and avoid the Status tab, which shows IPs.
