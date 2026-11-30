# Phase 3: Verification-First Subagent PR Review Workflow Design

## Design Goals (Grounded in Phase 2 Evidence)

Phase 2 showed that our single-subagent review missed **10 real bugs** across 4 PRs because:
1. No deterministic static checks ran in CI (`lintDebug` and Portal API 28 invariants were missing).
2. One reviewer context saturated on 2,000–4,000 LOC diffs (PR #4 R1 returned `GO` while 12 security/lifecycle bugs remained).
3. Implicit state machines (`RefreshGate`, Live Call/PiP/ICE, `MiniAppStore`/WebView) were never modeled explicitly.
4. Findings did not require machine-verifiable evidence, and recurring bugs stayed as `AGENTS.md` prose instead of becoming automated checks.

---

## 1. Critical Paths (`hoandesign/portal-muse-bridge`)

PRs touching any of these paths automatically trigger the **Full Critical-Path Review** (all 6 roles):
- `app/src/main/java/com/portal/pebblebridge/muse/` — Noise crypto, BLE `provision_v2` tokens, `RefreshGate`, `PortalCommands`
- `app/src/main/java/com/portal/pebblebridge/call/` — Live Voice/Video Call, ICE/STUN/SRTP/H.264, `MediaCodec`, audio capture
- `app/src/main/java/com/portal/pebblebridge/apps/` & `ui/MiniAppHostOverlay.kt` — WebView sandbox, `shouldInterceptRequest`, `PortalBridge`, file storage
- `app/src/main/java/com/portal/pebblebridge/zalo/` — Zalo Bot token handling & `chat_id` whitelist
- `.github/workflows/` & `app/build.gradle.kts` — CI signing keystore, permissions, build/lint gates

---

## 2. Gate Order

### Gate 1: Deterministic Gates First (Cost: \$0 — Must Pass Before Any Subagent Runs)
1. **Unit & Invariant Tests**: `./gradlew testDebugUnitTest --no-daemon`
   - Includes a new deterministic **`PortalInvariantsTest.kt`** that mechanically enforces every recurring Portal/Android-9 rule from Phase 2:
     - No `DatagramSocket.connect(` in `app/src/main/`.
     - Every `AndroidView` creating a `WebView` sets `LayoutParams(MATCH_PARENT, MATCH_PARENT)` and defines `onRelease`.
     - Built-in mini-app HTML templates and `portal.app_guide` contain no CSS `clamp(` or flexbox `gap:` (Android 9 Chromium v69–74).
     - No hardcoded `#RRGGBB` / `Color(0x...)` in `ui/home/` (4-shade `GB.*` palette rule).
     - No `Log.*` calls referencing `accessToken`, `refreshToken`, `provision_v2`, or raw bot tokens.
     - No unguarded `org.json.JSONObject.optString(` without `isNull()` / shared helper.
2. **Android Lint**: `./gradlew lintDebug --no-daemon`
   - Catches API 28/29 `NewApi` calls, `SetJavaScriptEnabled`/WebView security warnings, missing permissions, and resource leaks.
3. **APK Build & Signature Check**: `./gradlew assembleDebug --no-daemon` (+ `apksigner verify --print-certs` in CI).

> A PR that fails Gate 1 **never reaches a model reviewer**.

---

### Gate 2: Multi-Role Subagent Review Factory (Shared Board: `.review/<pr-id>/board.md`)

Each role runs in its **own fresh subagent context** (never seeing the coding session's creation history) and reads/appends to one shared findings board `.review/<pr-id>/board.md`.

| Role | Subagent Type & Model | Runs On | Inputs | Job | Board Output |
|---|---|---|---|---|---|
| **1. Coordinator** | `research` (`flash`) | All PRs | PR metadata, `git diff --stat`, critical-path list | Classify Normal vs Critical-Path, choose active roles, set token/dollar cap, initialize `.review/<pr-id>/board.md` | Review Plan + Budget |
| **2. Intent Reader** | `research` (`inherit`) | All PRs | PR description, surrounding modules (not just diff), upstream `muse-gadget-sdk` if protocol-related | State the problem in 2–3 sentences independent of the chosen fix; judge solution-fit, layer placement, and hidden abstractions | Problem Statement + Solution-Fit Verdict + Abstraction Flags |
| **3. State-Model Verifier** | `research` (`inherit`) | All PRs | Diff + every module whose state the diff reads/writes | Enumerate every implicit state machine touched; write explicit state/transition tables; check unhandled/unreachable/racy transitions | State Tables + Unhandled Transitions (with exact traces) |
| **4. Security Reviewer** | `research` (`inherit`) | Critical-Path PRs | Diff + data-flow context + `lintDebug` report | Audit WebView SSRF/origin/JS-bridge, Noise/BLE/Zalo secret handling, untrusted input, CI secret exposure | Findings with Proof (exploit input, failing test, or exact data-flow trace) |
| **5. Test Author** | `self` (`inherit`) | Critical-Path PRs (or when Roles 2–4 flag gaps) | Problem statement + state tables + security proofs on board | Write reproducing acceptance/property tests for flagged transitions & contracts; run `./gradlew testDebugUnitTest`; report red/green | Test Files + Command Results |
| **6. Rule Miner** | `research` (`flash`) | All PRs (after Roles 2–5) | Completed `.review/<pr-id>/board.md` | Convert any mechanical/recurring finding into a proposed rule diff for `PortalInvariantsTest.kt` or `lint.xml` (proposed only, not auto-applied) | Proposed Rule Diffs |

**Model Selection Rationale:**
- **`flash`** for **Coordinator** and **Rule Miner**: strictly mechanical classification, routing, and regex/lint-rule drafting — low latency and ~10× cheaper per token.
- **`inherit` (frontier model)** for **Intent Reader**, **State-Model Verifier**, **Security Reviewer**, and **Test Author**: deep multi-file reasoning, protocol contract verification, state-space analysis, and writing accurate Kotlin/Robolectric tests where false negatives cost real hardware debug cycles.

> **Note on Parallelism**: Roles 2, 3, and 4 are read-only and run **in parallel** after Coordinator initializes the board, minimizing wall-clock time while keeping strict context isolation. Role 5 (Test Author) runs sequentially after Roles 2–4 if any findings need executable proof, followed by Role 6 (Rule Miner).

---

## 3. Output Contract

Every finding posted to the PR (or returned to the main coding agent) MUST carry one of:
- **Evidence**: a failing unit/property test, a reproducing input/exploit payload, or an exact state transition trace (`State A --[event]--> State B (bug)`).
- **Rule**: a pointer to the deterministic rule in `PortalInvariantsTest.kt`, Android Lint, or `AGENTS.md`.

Additional contract rules:
- **Unverified Concerns**: Concerns without executable evidence or a rule pointer go in a separate, clearly labeled **"Unverified Concerns (Non-Blocking)"** section, capped at **3 items**.
- **No unbacked style nits**: Style opinions not backed by a rule are dropped.
- **Problem Statement First**: Every PR review summary opens with the **Intent Reader's 2–3 sentence problem statement** so the author immediately sees whether the reviewer understood the goal.
- **Abstraction Check**: Whenever a finding required tracing through 2+ indirection layers to discover hidden behavior (e.g., `MuseLinkClient` silently injecting `x-app-id: musegadget` into `/voice/*` calls), log the layer in an **Abstraction Friction** section on the board so we can flatten high-friction abstractions over time.

---

## 4. Escaped Bug Coverage Matrix (Phase 2 → Phase 3)

| Escaped Bug | Catching Gate / Role in New Workflow |
|---|---|
| **E1** Token refresh 401/429 retry storm (`PR #1`) | **State-Model Verifier** (retry/backoff state table) + **Test Author** (bounded-retry property test) |
| **E2** CI `debug.keystore` missing `ANDROID_USER_HOME` (`PR #1`) | **Gate 1 Deterministic CI**: `apksigner verify --print-certs` (already enforced) |
| **E3** Flaky hardcoded port in `McpHttpServerTest` (`PR #1`) | **Gate 1 Deterministic**: `PortalInvariantsTest` / test hygiene rule |
| **E4** `museSessionId` passed as `thread_id` (`PR #3`) | **Intent Reader** (upstream SDK contract check) + **Test Author** (request payload contract test) |
| **E5** Missing `app_id=hatch-web` + hidden `x-app-id` header (`PR #3`) | **Intent Reader** (Abstraction Check on `MuseLinkClient`) + **Test Author** (URL/header contract test) |
| **E6** API 28 `DatagramSocket.connect()` ICE failure (`PR #3`) | **Gate 1 Deterministic**: `PortalInvariantsTest` forbidding `DatagramSocket.connect(` *(regression-proof)* |
| **E7** `SurfaceView` rounded-corner punch-through (`PR #3`) | **Gate 1 Deterministic**: `PortalInvariantsTest` / Android UI invariant check |
| **E8** `WebView` missing `LayoutParams(MATCH_PARENT)` (`PR #4`) | **Gate 1 Deterministic**: `PortalInvariantsTest` + Robolectric layout test |
| **E9** Android 9 Chromium CSS `clamp()` / flex `gap:` (`PR #4`) | **Gate 1 Deterministic**: `PortalInvariantsTest` scanning built-in HTML & `portal.app_guide` |
| **E10** R2 security & lifecycle bugs (`onRelease`, SSRF, `saveState` after `remove`, Pomodoro `00:00`) (`PR #4`) | **Gate 1** (`onRelease` invariant) + **Security Reviewer** (SSRF/origin proof) + **State-Model Verifier** (`MiniAppStore` & Pomodoro state tables) |

**Result**: **10/10** historical escaped bugs now have a named deterministic gate or specialized verification role.

---

## 5. Estimated Cost & Time Budget

| PR Type | Roles Run | Est. Tokens (In / Out) | Est. Cost | Est. Wall-Clock |
|---|---|---:|---:|---:|
| **Normal PR** (e.g., UI polish, docs, non-critical feature) | Gate 1 + Coordinator (`flash`) + Intent Reader + State-Model Verifier + Rule Miner (`flash`) | ~60k–110k / ~6k–10k | **\$0.80 – \$1.50** | ~1.5 – 2.5 min |
| **Critical-Path PR** (Muse/RTC/WebView/Zalo/CI) | Gate 1 + All 6 roles (Roles 2–4 in parallel, then Test Author + Rule Miner) | ~160k–280k / ~15k–25k | **\$2.50 – \$5.00** | ~3 – 5 min |

---

## 6. Proposed Phase 4 Implementation Plan (Pending Your Approval)

If you approve, Phase 4 will work on a **new branch** (e.g., `feat/verification-review-workflow`) and produce:
1. **Commit 1 (Workflow & Role Prompts)**:
   - `.review-workflow/README.md` (pipeline, gate order, board schema `.review/<pr-id>/board.md`, output contract)
   - `.review-workflow/roles/` (`coordinator.md`, `intent-reader.md`, `state-model-verifier.md`, `security-reviewer.md`, `test-author.md`, `rule-miner.md`) — concise, principle-driven prompts.
   - Update `AGENTS.md` to reference `.review-workflow/` and add `.review/` to `.gitignore`.
   - *(Optional, pending Decision #1 below)* Update the global `engineering-review-ship-workflow` skill so every future session uses this verification-first multi-role workflow.
2. **Commit 2 (Deterministic Gates — Separate Commit)**:
   - Add `app/src/test/java/com/portal/pebblebridge/PortalInvariantsTest.kt` encoding all recurring API 28 / security / HomeScreen / `org.json` invariants.
   - Add `./gradlew lintDebug --no-daemon` to `.github/workflows/build-debug-apk.yml` (verified green locally first).
3. **Eval Set & Measurement (`review-audit/04-results.md`)**:
   - Seed a lightweight historical eval set from this repo's real escaped bugs (e.g., reverting fixes for E1, E5, E8, E9, E10 on temporary scratch diffs) + clean commits, compare old vs new workflow on recall, noise, evidence share, tokens, and wall-clock time, and open a **draft PR**.

---

## 7. The 3 Decisions I Am Least Sure About (Please Confirm Before Phase 4)

1. **Repo-only vs. Global Skill Upgrade**:
   - Should Phase 4 **only** build `.review-workflow/` + deterministic checks inside `hoandesign/portal-muse-bridge`, **or also** upgrade your global `engineering-review-ship-workflow` skill so all your other repos/cloud sessions automatically use this multi-role verification workflow?
2. **Eval Set Size & Execution Scope in Phase 4**:
   - This repo only has **4 merged PRs** total (not 50 + 10 clean PRs). For Phase 4's eval (`review-audit/04-results.md`), should we run a **focused empirical eval** using 4–5 real seeded escaped bugs from PRs #1/#3/#4 + 3–4 clean historical commits from `git log` (keeping eval token spend modest), or skip the live old-vs-new LLM replay and just verify the deterministic gates + run a live dry-run of the new workflow on the PR itself?
3. **CI `lintDebug` Strictness & `Test Author` Write Scope**:
   - Should `lintDebug` in `.github/workflows/build-debug-apk.yml` **hard-fail** CI on lint errors (with `lint.xml` baselining any pre-existing non-critical warnings), and should the **Test Author** subagent actually commit/stage reproducing tests during review (`self` subagent) or only output test patches to `.review/<pr-id>/board.md` for the main agent to apply?
