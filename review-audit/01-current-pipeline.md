# Phase 1: Current Code Review & Verification Pipeline

## Scope & Inventory

Repository: `hoandesign/portal-muse-bridge` (public Android/Kotlin/Jetpack Compose app targeting Meta Portal 1st gen, API 28 / Android 9).

Every file, skill, and setting that currently shapes code review, verification, and merging:

| Path / Source | Role | Model (if any) | Blocks merge? | Notes |
|---|---|---|---|---|
| Global Skill: `engineering-review-ship-workflow` | Prompt / workflow template | `inherit` (parent model) | Soft gate (agent discipline, not CI-enforced) | Defines 5-phase cloud workflow; Phase 4 spawns a single read-only `research` subagent to audit Code/Architecture, Design/UX/A11y, and Performance. Still uses web-centric prompts (React, SSR, `dist/`, Safari/WebKit). |
| Global Rule: `user_global` (Cloud Session Workflow Rules) | Policy / rule | N/A | Soft gate | Mandates baseline verification, adversarial independent review before push, local verification, and asking before pushing to `main` or opening a new PR. |
| [`AGENTS.md`](../AGENTS.md) | Repo-specific rules & pitfalls | N/A | No (prose guidance only) | Documents Muse protocol rules, Portal API 28 quirks (`DatagramSocket`, `WebView` `MATCH_PARENT`, CSS `clamp()`/`gap`), 4-shade HomeScreen rules, screensaver & privacy rules. None of these rules are enforced by a linter or CI check. |
| [`.github/workflows/build-debug-apk.yml`](../.github/workflows/build-debug-apk.yml) | CI deterministic gate & release publisher | N/A | Yes (CI status check) | Runs `./gradlew testDebugUnitTest --no-daemon`, `./gradlew assembleDebug --no-daemon`, and `apksigner verify --print-certs` (verifies APK cert SHA-256 matches `DEBUG_KEYSTORE_BASE64`). Does **not** run `lintDebug`, `ktlint`, `detekt`, or static security/API-28 checks. |
| [`app/build.gradle.kts`](../app/build.gradle.kts) | Build, test & Android Lint config | N/A | Only if `lintDebug` is invoked (it isn't) | Configures Compose, `compileSdk 36`, `minSdk 28`, `targetSdk 29`, Robolectric unit tests (`isIncludeAndroidResources = true`), and `lint { disable += "ExpiredTargetSdkVersion" }`. No `detekt`, `ktlint`, or custom lint rules configured. |
| `app/src/test/java/com/portal/pebblebridge/*.kt` | Unit test suite (9 files, 116 tests) | N/A | Yes (via `testDebugUnitTest`) | Covers Home logic, Live Call protocol (STUN/SRTP/H.264/Thrift), MCP HTTP server, MiniAppStore, BLE/Noise/Features/TokenRefresh, ZaloBotClient. No Compose UI tests, no WebView/HTML static checks, no state-machine property tests. |
| `.claude/`, `.cursor/`, `.github/copilot-instructions.md`, pre-commit hooks, GitHub branch protection | Not present | N/A | No | None of these exist in the repository today. |

---

## Current End-to-End Pipeline

```mermaid
flowchart LR
    A["1. Feature coded by main agent"] --> B["2. Local Gradle check\n./gradlew testDebugUnitTest assembleDebug\n(manual / agent-run)"]
    B --> C["3. Single Read-Only Subagent\n(engineering-review-ship-workflow Phase 4)\nReads files & diff in 1 context"]
    C -->|"Findings (prose)"| D["4. Main agent fixes findings\n& re-runs subagent until GO"]
    D --> E["5. Push to feature branch\n& open GitHub PR"]
    E --> F["6. GitHub Actions CI\nbuild-debug-apk.yml\ntestDebugUnitTest + assembleDebug + apksigner"]
    F --> G["7. Manual sideload test\non physical Meta Portal\n(dev-latest APK)"]
    G -->|"Hardware/UI bugs found"| H["8. Follow-up fix commits\n(sometimes 2nd manual review)"]
    H --> F
    G -->|"Verified on Portal"| I["9. Merge to main"]
```

### Key Observations from Phase 1
1. **No deterministic static analysis in CI**: Android Lint (`lintDebug`), Kotlin formatting/static analysis (`ktlint`/`detekt`), and Portal API 28 invariant checks are completely absent from `build-debug-apk.yml`.
2. **All review happens in-session, not in GitHub PR comments**: GitHub PRs #1–#4 have `0` GitHub review comments; all subagent reviews ran inside the coding session via `invoke_subagent` (`research` type) and were summarized in PR descriptions.
3. **Single monolithic reviewer**: One subagent handles architecture, protocol correctness, concurrency/state machines, security, Android 9 compatibility, and UI/a11y simultaneously, with a generic web-oriented prompt template (`engineering-review-ship-workflow`).
4. **Prose-only institutional memory**: Every Portal/Muse bug we fixed was recorded as prose in `AGENTS.md`, not converted into a deterministic check.
