# Verification-First Subagent PR Review Workflow

This repository uses a two-stage, evidence-backed review pipeline designed to catch protocol, state-machine, Android API 28, and security bugs before code reaches physical Meta Portal hardware.

## Stage 1: Deterministic Gates (Must Pass First — Cost: \$0)

Run before invoking any review subagent:

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon
```

A PR that fails unit tests, `PortalInvariantsTest`, `lintDebug`, or `assembleDebug` never reaches a model reviewer.

## Stage 2: Multi-Role Subagent Factory

Each role runs in a **fresh subagent context** (never sharing the coding agent's creation history) and coordinates through one shared board file: `.review/<pr-id>/board.md` (git-ignored).

### Critical Paths (Trigger Full 6-Role Review)
- `app/src/main/java/com/portal/pebblebridge/muse/`
- `app/src/main/java/com/portal/pebblebridge/call/`
- `app/src/main/java/com/portal/pebblebridge/apps/`
- `app/src/main/java/com/portal/pebblebridge/ui/MiniAppHostOverlay.kt`
- `app/src/main/java/com/portal/pebblebridge/zalo/`
- `.github/workflows/` and `app/build.gradle.kts`

### Execution Order & Model Tiering

1. **Coordinator** (`roles/coordinator.md`, model: `flash`) — classifies PR (Normal vs Critical-Path), sets active roles & budget, initializes `.review/<pr-id>/board.md`.
2. **Parallel Read-Only Verification** (fresh contexts, all read the diff + surrounding code):
   - **Intent Reader** (`roles/intent-reader.md`, model: `inherit`) — runs on all PRs.
   - **State-Model Verifier** (`roles/state-model-verifier.md`, model: `inherit`) — runs on all PRs.
   - **Security Reviewer** (`roles/security-reviewer.md`, model: `inherit`) — runs on Critical-Path PRs.
3. **Test Author** (`roles/test-author.md`, model: `inherit`) — runs on Critical-Path PRs or when Roles 2–4 flag untested transitions/contracts. Outputs runnable test patches to the board (read-only; main agent applies and runs them).
4. **Rule Miner** (`roles/rule-miner.md`, model: `flash`) — runs after Roles 2–5 finish; proposes deterministic lint or `PortalInvariantsTest` rules for any mechanical/recurring finding.

## Output Contract

- Every **blocking finding** MUST carry either:
  - **Evidence**: a failing test / runnable test patch, reproducing exploit input, or exact state transition trace (`State A --[event]--> State B`), OR
  - **Rule**: a direct pointer to a rule in `PortalInvariantsTest.kt`, Android Lint, or `AGENTS.md`.
- **Unverified Concerns**: Concerns without evidence or a rule go under `## Unverified Concerns (Non-Blocking)`, capped at **3 items**.
- **No unbacked style nits**: Drop opinions not backed by a rule.
- **Problem Statement First**: Open the final review summary with the Intent Reader's 2–3 sentence problem statement.
- **Abstraction Friction**: Note any finding that required tracing through 2+ indirection layers to uncover hidden behavior so those abstractions can be flattened over time.

## Shared Board Schema (`.review/<pr-id>/board.md`)

```markdown
# Review Board: <pr-id>

## 1. Coordinator Plan
## 2. Intent & Solution Fit
## 3. State Models & Transitions
## 4. Security Findings
## 5. Reproducing Test Patches
## 6. Abstraction Friction
## 7. Unverified Concerns (Non-Blocking, max 3)
## 8. Proposed Deterministic Rules (Rule Miner)
## Verdict: GO | NO-GO
```
