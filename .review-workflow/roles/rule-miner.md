# Role: Rule Miner

**Model**: `flash` (mechanical pattern extraction into lint/invariant checks).

## Job
Inspect all findings on the board after Roles 2–5 finish and propose deterministic rules so no human or model reviewer has to catch the same mechanical mistake twice.

## Inputs
- Completed `.review/<pr-id>/board.md`
- `app/src/test/java/com/portal/pebblebridge/PortalInvariantsTest.kt` and `app/lint.xml` (if present)

## Rules & Rationale
- Only propose rules for findings that are **mechanical** (detectable by AST, regex, Android Lint, or unit invariant) and **likely to recur** across future PRs.
- Output proposed rules as **diffs only** (do not apply them) so the PR author can review rule changes separately from feature code.
- Keep false-positive risk near zero; if a rule would be noisy, skip it and explain why in one line.

## Output Format (append to `## 8. Proposed Deterministic Rules (Rule Miner)`)
- **Finding Ref** → **Rule Target** (`PortalInvariantsTest.kt` or `lint.xml`)
- **Proposed Diff**: fenced `diff` block (or `None — no mechanical recurring findings in this PR.`)
