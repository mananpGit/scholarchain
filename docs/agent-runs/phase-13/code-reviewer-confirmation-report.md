STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Confirmation review of the Phase 13 repair cycle: check F2 to F9 against the changed files, look for regressions the repair introduced, and give a verdict. F1 is an open item by the human's order.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (no shell; Read and Grep on the local tree only)
TEST RESULTS: tests not verified by reviewer. No bash -n, shellcheck, scripts/check.sh, sbt check, or terraform output was supplied.
VALIDATION RESULTS: Syntax and regexes checked by reading only. Nothing executed (BSD sed, perl, jq included).
ASSUMPTIONS: The files on disk are the repaired state. F1 stays open for this phase (no fence entry, no ownership row).
RISKS: Open items O1 to O4. None is a blocker; all fail closed.
MANUAL ACTION REQUIRED: (1) Human accepts the shared-throttle residual risk recorded at README.md:99. (2) Human runs scripts/check.sh and supplies its shell-syntax, shell-lint and summary.json output. (3) Human does one real macOS run of an sbt-driven wrapper (scripts/package.sh or scripts/check.sh) to settle O1. (4) F1 stays open.
BLOCKED-ON OWNER: none for this phase. F1 later goes to factory-engineer.
BLOCKED-ON EVIDENCE: N/A
NEXT GATE: The human reviews the scripts/check.sh output and the git diff, then commits.

## Verdict
APPROVE. No blockers. F2 to F9 fixed. F1 open by the human's order. Four new open items. Tests not verified by reviewer.

## Finding status
| Finding | Status | Checked |
| --- | --- | --- |
| F2 redaction | FIXED | archive-evidence.sh:109 LC_ALL=C; :112-113 IAM unique IDs and session; :115 ip-N-N-N-N before account/IPv4 rules; :118-119 IPv4 suffix keeps sentence-final "." and still rejects a fifth number. POSIX ERE; BSD behaviour UNVERIFIED by execution. |
| F3 retry output | FIXED | common.sh:170, :189 stderr; sc_retry_to common.sh:178-193; used at plan.sh:95-98, archive-evidence.sh:205-215. |
| F4 timeouts | FIXED | GNU timeout/gtimeout with --kill-after=30 (common.sh:146-149); perl process-group fallback (common.sh:104-139); refuse without either; 124/137 documented. |
| F5 OCI index | FIXED | infra deploy.sh:199-285: exact single manifest; index reduced to exactly one non-attestation linux/<arch> entry, same checks; pre-signed URL handling unchanged. |
| F6 throttle text | FIXED (text); human must accept the risk | ingress.tf:93-105, :172-173; README.md:60-62, :99. |
| F7 cleanup scope | FIXED (left to the human) | cleanup.sh:20-26, :136 name runtime data resources; :85 dirty-tree refusal for plan-destroy. |
| F8 mode message | FIXED | run-bounded-pipeline.sh:76 |
| F9 jq and timeouts | FIXED | infra deploy.sh:341, :344; rollback.sh:92, :147, :150; smoke-test.sh:133, archive-evidence.sh:174 under sc_timeout 120. |

Guard-blocked wrappers (scripts/deploy.sh, scripts/cleanup.sh, scripts/run-bounded-pipeline.sh): re-read in full, no syntax errors found; UNVERIFIED until bash -n and shellcheck output is supplied.

## New open items
- O1 (UNVERIFIED, likely on macOS): both timeout paths put the command in a background process group while sc_run_logged (common.sh:250) leaves stdin on the terminal. A child that reads the terminal or calls tcsetattr (sbt launcher stty) stops on SIGTTIN/SIGTTOU and stalls until the timeout (up to 5400 s), then fails. Fails closed. Fix: stdin from /dev/null in sc_run_logged, or ignore TTOU/TTIN in the perl child. Owner: infra-engineer.
- O2 (UNVERIFIED): for a pushed image index, check_scan (infra deploy.sh:289-293) reads scan findings by tag; basic scanning may not support indexes, so the scan step could fail after provenance passes, using up the immutable tag. do_verify compares the task imageDigest with the index digest; which digest ECS reports is UNVERIFIED. Owner: infra-engineer, or build-engineer with `--provenance=false`.
- O3 (nit): MANIFEST.json `redaction` list (archive-evidence.sh:225) omits IAM unique IDs/sessions and ip-N-N-N-N. Owner: infra-engineer.
- O4 (nit): run-experiment.sh:208 treats an outside SIGKILL (exit 137, e.g. OOM) as a timeout. Owner: infra-engineer.

## Ownership
Unchanged from the first review: every path in infra-engineer's policy territory, no constitutional edits. docs/agents.md still has no scripts/** row (F1, open).
