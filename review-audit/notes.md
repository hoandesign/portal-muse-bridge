# Working Notes (`review-audit/notes.md`)

## Surprises & Divergences from the Brief

1. **PR history size (4 PRs vs. 50 PRs in brief)**:
   - `hoandesign/portal-muse-bridge` has 4 merged PRs total (`#1`–`#4`), though each PR was very large (+1,190 to +4,004 LOC; +8,880 LOC total) and included multiple follow-up fix commits after Portal hardware testing.
   - Despite the small PR count, the signal density is unusually high: **10 concrete escaped bugs** are directly documented in `git log` and PR summaries.

2. **Where past reviews actually lived**:
   - GitHub PR review comments = `0` across all 4 PRs.
   - All subagent reviews ran **in-session** via `invoke_subagent` (`research` subagent) governed by the user's global skill `engineering-review-ship-workflow` (Phase 4) and `user_global` rules.
   - Because earlier turns were compacted and subagent transcript files were not persisted under the current VM's `/home/antigravity/.gemini/jetski/brain/<subagent-id>/`, exact per-review token counts are estimated rather than read from raw logs.

3. **Biggest empirical finding — why PR #4 R1 returned `GO` and R2 found 12 more bugs**:
   - PR #4 was 2,023 LOC spanning Android WebView sandboxing, file persistence, Jetpack Compose layout, and Muse commands.
   - A single monolithic reviewer context found 13 valid issues and then stopped digging — missing SSRF (`shouldInterceptRequest`), missing `onRelease` teardown, Android 9 CSS `clamp()`/`gap:` incompatibility, and `AndroidView` `MATCH_PARENT` collapse.
   - Splitting into **Deterministic Invariants (Gate 1)** + parallel **Intent / State-Model / Security** roles directly solves this attention-saturation failure mode.

4. **Prompt mismatch in `engineering-review-ship-workflow`**:
   - The global skill's Phase 4 checklist explicitly mentions React, SSR/hydration, Safari/WebKit, LCP/CLS, and `dist/`. Keeping role prompts stack-aware (or repo-local under `.review-workflow/roles/` while making the global skill stack-agnostic) avoids wasting reviewer focus on irrelevant checks.

5. **Repo constraints respected in Phases 1–3**:
   - Zero files outside `review-audit/` were modified during Phases 1–3.
   - No commits, pushes, or CI changes were made.
