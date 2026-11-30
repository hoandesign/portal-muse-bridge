# Phase 2: Historical Audit of Reviewed PRs & Subagent Reviews

## Dataset

All **4 merged PRs** in `hoandesign/portal-muse-bridge` (100% of PR history; GitHub PR review comments = 0 because all reviews ran as in-session `research` subagents under `engineering-review-ship-workflow` Phase 4):

| PR | Title | Diff Size | Subagent Review Rounds | Subagent Findings Acted On | Follow-up / Escaped Bugs After Initial `GO` |
|---|---|---:|---:|---:|---:|
| **#1** | `feat(muse): align with latest muse-gadget-sdk protocol contract` | +1,663 / -115 (15 files) | 1 | Token refresh + `RefreshGate` hardening | 3 (`nodeId` refresh 401/429 storm, `McpHttpServerTest` port race, CI `ANDROID_USER_HOME` wrong APK cert) |
| **#2** | `feat(zalo): add Zalo Bot long-polling bridge to Meta Muse AI` | +1,190 / -0 (6 files) | 2 | Token masking, `org.json` null safety, coroutine cancellation, settings UX (`ed4ccaa`) | 0 (caught before merge) |
| **#3** | `feat: Gadget API (#515) + Live Voice & Video Call over Meta Muse` | +4,004 / -37 (24 files) | 2 | 15 findings in R1 → fixed → `GO` | 4 (`museSessionId` as `thread_id` HTTP 400, missing `app_id=hatch-web` + `x-app-id` override HTTP 400, API 28 `DatagramSocket.connect()` ICE failure, `SurfaceView` rounded-corner punch-through) |
| **#4** | `feat: Portal Mini-Apps OS Launcher, Muse app_* commands, and Home Call/Apps icons` | +2,023 / -60 (13 files) | 2 (R2 triggered manually by user) | 13 findings in R1 (`GO`) + 12 findings in R2 (`GO`) = 25 | 3 on Portal hardware (`WebView` missing `MATCH_PARENT` clipped to top strip, Android 9 WebView CSS `clamp()`/`gap` broken, UI pixel-icon craft) + 12 missed by R1 and caught only in R2 |

**Total**: 4 PRs, **+8,880 lines** (+2,220 avg/PR), **~45+ subagent findings acted on (~90%+ action rate)**, and **10 significant bugs escaped initial review / `GO` verdict** (7 hit physical Portal hardware or CI, 3+ security/lifecycle bugs required a user-requested 2nd review).

---

## 1. Finding Clusters (Estimated across PRs #1–#4)

| Cluster | Share of Findings | Acted On? | Representative Examples |
|---|---:|---:|---|
| **State handling & lifecycle** | ~28% | ~95% | `WebView` missing `onRelease` teardown; `key(running.launchToken)` stale WebView reuse; coroutine cancellation in `ZaloBotClient`; `RefreshGate` 401/429 retry storm; Pomodoro `00:00` reset state; `saveState` writing after `remove`; Call→PiP auto-minimize transitions |
| **Security & sandboxing** | ~22% | 100% | `shouldInterceptRequest` missing loopback/LAN/RFC1918/CGNAT/`file://` SSRF block; predictable origin hostname → SHA-256; `PortalWebBridge` nullable JS params & `sendToMuse` rate-limit; `160 KB` HTML cap; Zalo/BLE token logging prevention |
| **Android 9 (API 28) / Portal platform quirks** | ~20% | 100% | `DatagramSocket.connect()` failing on API 28; `WebView` without `LayoutParams(MATCH_PARENT)` collapsing to ~100px; Chromium v69–74 lacking CSS `clamp()` & flex `gap`; `SurfaceView` z-order punch-through; API 28 `WebSettings` flags |
| **Protocol / upstream SDK contract** | ~14% | 100% | Missing `&app_id=hatch-web` on Noise WS; hardcoded `x-app-id: musegadget` rejected on `/voice/*`; passing `museSessionId` as `thread_id`; `nodeId` vs wrong ID on token refresh; `org.json` `optString` returning literal `"null"` |
| **UI / A11y / Portal ergonomics** | ~10% | ~85% | Touch targets `< 48dp`; top-right hint/HISTORY alignment; pixel icon fidelity |
| **Tests & CI hygiene** | ~6% | 100% | Hardcoded port `18787` race in `McpHttpServerTest`; missing `ANDROID_USER_HOME` in CI keystore restore; missing non-resurrection test for deleted built-in mini-apps |

---

## 2. Escaped Bugs Ledger (Every Escaped Bug → Named Catching Check)

| # | PR | Escaped Bug | Why Old Review Missed It | Named Check That Would Have Caught It |
|---|---|---|---|---|
| **E1** | #1 | Token refresh sent wrong ID & looped on HTTP 401/429 (`9014c7d`) | Single reviewer read diff line-by-line without modeling the `Token → 401 → Refresh → 429` retry state machine | **State-Model Verifier** (explicit retry/backoff state table) + **Property/Unit Test** asserting bounded retries on repeated 401/429 |
| **E2** | #1 | CI restored `debug.keystore` without setting `ANDROID_USER_HOME`, producing wrongly signed APK (`5ead18a`) | Reviewer only read YAML text; didn't trace where AGP resolves `debug.keystore` or require cert verification | **Deterministic CI Gate**: `apksigner verify --print-certs` asserting APK SHA-256 == keystore SHA-256 *(already added in `5ead18a`)* |
| **E3** | #1 | `McpHttpServerTest` flaky port bind / startup race (`ca1766a`) | No check against hardcoded localhost ports or `Thread.sleep` readiness in tests | **Deterministic Lint / Static Rule**: flag hardcoded server ports in `src/test/` unless justified |
| **E4** | #3 | Live Call HTTP 400: passed chat `museSessionId` as `thread_id` | Reviewer checked Kotlin syntax, did not verify request payload contract against upstream `muse-gadget-sdk` | **Intent Reader + Contract Test**: diff request JSON/headers against upstream SDK reference fixtures |
| **E5** | #3 | Live Call HTTP 400: missing `&app_id=hatch-web` on Noise WS + `x-app-id: musegadget` injected on `/voice/*` | Single reviewer missed interaction across `MuseLinkClient` (header injection) and `LiveVoiceCall`/`LiveVideoCall` (caller) — hidden behind abstraction | **Abstraction Check + Contract Unit Test** asserting Noise URL query params and `/voice/*` headers |
| **E6** | #3 | Video Call `No ICE connectivity` on Portal API 28 (`DatagramSocket.connect()` fails on Android 9) | Platform-specific runtime quirk; not detectable from pure diff reading without an API-28 rule | **Deterministic Static Rule** (forbid `DatagramSocket.connect(` in `app/src/main/`) — *partially not catchable before first discovery, now 100% catchable for regressions* |
| **E7** | #3 | `SurfaceView` z-order punch-through broke rounded corners on Portal | Reviewer didn't check Android `SurfaceView` vs `TextureView` clipping semantics under Compose `clip(RoundedCornerShape)` | **Deterministic Static Rule / Android UI Checklist**: warn on `SurfaceView` inside clipped Compose containers |
| **E8** | #4 | Mini-app WebView clipped to ~100px strip at top of Portal screen (`AndroidView` missing `LayoutParams(MATCH_PARENT, MATCH_PARENT)`) | R1 reviewer read `AndroidView { WebView(ctx) }` and assumed Compose `Modifier.fillMaxSize()` sized the child View | **Deterministic Static Rule + Robolectric Layout Test**: require `LayoutParams(MATCH_PARENT, MATCH_PARENT)` on every `AndroidView` factory creating a `WebView` |
| **E9** | #4 | Built-in Pomodoro & Flip Clock HTML used CSS `clamp()` and flex `gap:` (unsupported in Android 9 Chromium v69–74) | R1 reviewer assumed modern Chrome CSS; no API-28 WebView compatibility gate existed | **Deterministic Unit Test / Static Rule**: regex-scan built-in HTML templates & `portal.app_guide` for `clamp(` and flex `gap:` |
| **E10** | #4 | Missed in R1 (`GO`), caught only when user manually ran R2: missing `onRelease` WebView teardown, missing `shouldInterceptRequest` loopback/LAN SSRF block, `saveState` writing after `remove`, Pomodoro `00:00` reset | Single-pass reviewer stopped after finding 13 items (context/attention saturation on a 2,023-line diff) without dedicated **Security** and **State-Model** passes | **Dedicated Security Reviewer** (SSRF/origin/bridge audit with exploit inputs) + **State-Model Verifier** (`MiniAppStore` & Pomodoro state tables + `onRelease` lifecycle check) |

---

## 3. Recurring Comments / Themes (>= 2 PRs → Candidates for Lint Rules or Tests)

| Recurring Issue | Seen In | Proposed Deterministic Rule / Test |
|---|---|---|
| **Token / secret leakage in logs** | PR #1, #2, #3, #4 | Static check / test ensuring `Log.*` never prints `token`, `accessToken`, `refreshToken`, `provision_v2`, or raw BLE payloads |
| **Android `org.json` `optString()` returning literal `"null"`** | PR #1, #2, #3 | Custom lint / static rule flagging `optString(` without `isNull()` guard (or enforcing a shared `JSONObject.optStringOrNull()` helper) |
| **Lifecycle / resource teardown on Compose / Coroutines** | PR #2, #3, #4 | Static check requiring `onRelease` on `AndroidView` hosting `WebView`/`TextureView`/`MediaCodec`, plus coroutine cancellation tests |
| **Portal API 28 hardware/WebView invariants** | PR #3, #4 | Automated Gradle test (`PortalInvariantsTest.kt`) scanning `app/src/main/` for forbidden patterns: `DatagramSocket.connect(`, `WebView` without `MATCH_PARENT`, CSS `clamp(` / flex `gap:` in built-in HTML, hardcoded hex colors in `ui/home/` |
| **Android Lint never run in CI** | PR #1–#4 | Add `./gradlew lintDebug --no-daemon` to `build-debug-apk.yml` (deterministic gate before any model review) |

---

## 4. Prompt Meta-Analysis (`engineering-review-ship-workflow` Phase 4)

Auditing the current Phase 4 prompt in `engineering-review-ship-workflow`:

1. **Web-centric mismatch**: Asks the reviewer to check *"React render purity, SSR/hydration safety, Safari/WebKit, LCP/CLS, `dist/` artifacts"* — completely mismatched to an Android 9 / Kotlin / Jetpack Compose / WebRTC / Noise repo, wasting attention and missing Android-specific failure modes (`AndroidView` sizing, `WebView` Chromium v69–74, `MediaCodec`, `DatagramSocket`).
2. **Monolithic single-agent overload**: Asks ONE subagent to audit Code, Architecture, Design/UX/A11y, and Performance across 2,000–4,000 line diffs in a single context. Empirically, PR #4 R1 found 13 issues and declared `GO`, yet a fresh R2 reviewer immediately found 12 more real bugs (including SSRF and WebView leaks).
3. **No evidence requirement**: Asks for findings and a `Ship` verdict without requiring each finding to carry **machine-verifiable evidence** (a failing test, reproducing input, exact state trace, or rule pointer).
4. **No explicit state-machine mandate**: Never asks the reviewer to enumerate implicit state machines and check unhandled transitions — yet **~28% of all findings** and **4 of 10 escaped bugs** were state/lifecycle transition bugs.
5. **No problem-first (Intent) check**: Jumps straight into auditing the diff/implementation without first stating the problem independently and checking whether the solution is in the right layer.
6. **No rule-mining loop**: Recurring findings are fixed in-place and occasionally documented in `AGENTS.md` prose, never systematically converted into deterministic lint rules or invariant tests.

---

## 5. Current Review Cost Estimate

Exact token logs from earlier compacted turns are unavailable, so cost is estimated from diff sizes and review rounds:
- **Typical large PR (#3, #4: 2,000–4,000 LOC, 2 rounds)**: ~150k–300k input tokens + ~15k–25k output tokens across 2 monolithic subagent runs ≈ **\$1.50–\$4.00 per PR** (using frontier model), **plus** high human wall-clock cost when bugs escape to physical Portal sideloading and require 3–6 extra fix-build-sideload cycles.
- **Key insight**: Spending ~\$0 on deterministic gates (`lintDebug` + `PortalInvariantsTest`) and splitting model spend into focused parallel roles with tiered models (`flash` for mechanical Coordinator/Rule Miner, `inherit`/frontier for Intent/State-Model/Security) catches far more bugs per dollar while avoiding the expensive Portal hardware debug loop.
