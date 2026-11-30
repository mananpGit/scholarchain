# Phase 17 human gate

Decision: ACCEPTED WITH OPEN ITEMS
Accepted commit: 97fad4bd2cc1144138b2aa55c4fbad7665f76a2d (phase 17 documentation and release manifest)
Documented state: HEAD 1782097 (Phase 16 record) plus am-5 commit d68c7db.

## Scope
Documentation written from verified repository state and archived experiment evidence. No AWS, no credentials, no network, no new experiments. Deliverables: README.md, reports/final-report.md, docs/{api,architecture,data-lineage,deliverables,demo-script,evaluation,release-manifest,runbook,service-limits,threat-model,version-record}.md. docs/agents.md is referenced, not rewritten.

## Human decisions
- Ratified am-5 (commit d68c7db): reports/** owned by documentation-engineer, because the course spec puts reports/final-report.md in the repository layout (course-spec.md:744, :2165).
- Final report restructured into the 25 sections of course-spec.md lines 2860-2890 on my correction; section 26 (Technology choices) added.
- Technology rationale not recorded in the repo is given as "author's decision, Phase 17"; Region and sonnet-5-5 remain approval or decision only; uPickle and MUnit have no reason recorded.
- Release manifest checksums were computed read-only by the orchestrator (shasum -a 256) and are labelled as such; the final-report checksum was computed by me after the commit.
- University email filled in by me; the placeholder was removed everywhere.
- .gitleaks.toml (my file, no owner in docs/agents.md) allowlists public DBLP sample data, the Phase 5 review queue and test placeholder values; it was reviewed by hand and no real credential was found.

## Checks
- Final review: code-reviewer APPROVE WITH NITS; all major and minor findings fixed; nits N1-N3 and the new section 26 were fixed and re-reviewed (see code-reviewer-section-26-report.md).
- Final test run: sbt check exit 0 on 1782097 plus the docs; eight project lines, all 0 failed, summing to 2494 (the sum is the orchestrator's arithmetic); opt-in AWS and Docker suites were compiled and format-checked but not run. The log is held outside the repo.
- Leak checks (2026-11-30, repository public): gitleaks over all 52 commits clean with the allowlist; account ID absent from tracked files, all history and the gz files; sensitive files (tfvars, keys, credentials) never tracked; new files scanned before commit (gitleaks, account ID, bucket names) clean.

## Open items
1. Spec line 2890 (why each major technology is used) is only partly met: no reason recorded for uPickle and MUnit, for claude-sonnet-5-5 beyond the instructor's approval, or for the Region beyond "human decision".
2. Live demo items 11-15 and 19 were not replayed; no live window.
3. A Phase 6 bucket name appears in 7 committed files (Phase 6 and 7 records and two Spark docs), introduced by commits 44f076c and 48c1691, written before the rule against printing bucket names. It is not a credential; the bucket has all four S3 public-access blocks on (verified 2026-11-30); it is deleted after grading. History was not rewritten, because that would change every later commit hash recorded in the Phase 15 and 16 gates.
4. The review sampled about 40 links and did not check anchors; runbook, service-limits, data-lineage and the later parts of architecture and threat-model were only spot-checked.
5. Unrouted findings from the agents: rollback.sh --previous wording conflicts with the Phase 14 release record (infra-engineer); infra/scripts/diagnose/ is empty although incident-responder's allowlist names it (infra-engineer); docs/agents.md section 7 says uv is not installed, but it is now on PATH (factory-engineer).
6. Claims the reviewer could not trace to a repo file are sourced to the session (listed in the code-reviewer reports and final-report.md).
7. Items carried from Phases 15 and 16 (see their human gates), including B version 2 raw not published, draft retrieval-benchmark status, blank human rating sheet and the 37-question answer mode never run.
8. Deletion of the Phase 6 bucket after grading.