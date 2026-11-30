STATUS: BLOCKED-ON
  OWNER: factory-engineer
  WORK ORDER: Phase 17, draft only. Draft a constitutional amendment that gives `reports/**` to documentation-engineer so it can write `reports/final-report.md` (course-spec.md:744 and :2165). No file is written
  or edited. Every proposed change appears below as a unified diff.
  FILES CREATED: none
  FILES MODIFIED: none (the working tree is unchanged; all changes are proposed diffs in this report)
  COMMANDS RUN: read-only only: git status --short; ls; grep/sed/cat over .claude/hooks/agent-policy.json, .claude/hooks/agent-fence.sh, .claude/hooks/validate-agents.sh, .claude/agents/documentation-engineer.md,
  docs/agents.md, CLAUDE.md, .claude/commands, .claude/settings.json, .gitignore, docs/course/course-spec.md; python3 -m json.tool .claude/hooks/agent-policy.json (exit 0, JSON_OK); git log --oneline -3 --
  .claude/hooks/agent-policy.json. One attempt to run `python3 -c` was refused by the fence (not in the allowlist), and I did not retry it. validate-agents.sh was not run, as the work order asked.
  TEST RESULTS: N/A (no tests apply; the change has not been applied)
  VALIDATION RESULTS: The current policy parses as JSON (exit 0). The proposed policy hunk only changes one string inside an existing array, so the result stays valid JSON. Checked by reading, not run. The
  proposed validate-agents.sh hunks add only lines that use the file's existing `PROBES` heredoc format and `write_probe` calls. `bash -n` was not run on the proposed text, because it exists only in this report.
  Run it after applying.
  ASSUMPTIONS: (1) This resolves the fuzzy am-1 phrase "plus the final report" in the documentation-engineer row (course-spec.md, ownership table around :346) using the course layout (`reports/` at the repository
  root, :744) and the deliverable `reports/final-report.md` (:2165). (2) `reports/` does not exist yet (`ls reports` gives "No such file or directory"), so no existing path changes owner. (3) The human may label
  this ratification am-5. Hunk A1 is optional wording for that.
  RISKS: (1) The policy hunk widens documentation-engineer's write territory as soon as it is written, in every running session, before ratification and before the agent file or docs/agents.md take effect. Apply
  it last, or only when ratifying. (2) The fence matches `write_allow` as case-sensitive text (agent-fence.sh:127), and `reports/*` does not match the bare directory `reports`. So `mkdir reports` through Bash is
  refused, while the Write tool, which creates parent directories, works. This is the same behaviour as every other territory and needs no change. (3) Once applied, the new write_probe "allow" line in
  validate-agents.sh fails until the policy hunk is also applied. Apply both together, policy first.
  MANUAL ACTION REQUIRED: The human reviews and ratifies (or rejects) the diffs below and applies them. Factory-engineer applies them only if the human asks in a later run. Suggested order: B (docs/agents.md) and
  C (agent file), which do nothing until restart; then P (policy) and V (validator), which act immediately. Then run `.claude/hooks/validate-agents.sh --all` and restart the session.
  BLOCKED-ON OWNER: human (constitutional ratification)
  BLOCKED-ON EVIDENCE: The work order forbids any write. Adding `reports/*` to a write_allow widens privilege, and the gate requires a human-ratified matrix entry first. Today `reports/` is unowned in
  .claude/hooks/agent-policy.json (no `reports` string anywhere in it) and in docs/agents.md.
  NEXT GATE: Human ratification of this amendment, then application, then `validate-agents.sh --all` passing, then a session restart.

  ## 1. Matrix basis
  - am-1 (course specification) documentation-engineer row: "`README.md`, `docs/**` except ..., plus the final report, diagrams, and demo script". "The final report" is a fuzzy phrase. The current resolution
  (docs/agents.md section 2.1, marked [proposed]) puts it at `docs/report/**`.
  - The course spec puts it at `reports/final-report.md`: the repository layout has a top-level `reports/` (docs/course/course-spec.md:744), and the deliverable list names `reports/final-report.md` (:2165).
  - Proposed amendment (suggested label am-5): resolve "the final report" to `reports/**` for documentation-engineer. `docs/report/**` stays inside documentation-engineer's existing `docs/**` and keeps the Phase
  16 evaluation report (`docs/report/evaluation/phase-16-evaluation.md`, the only file there today).
  - Every hunk below depends on this one ratification.

  ## 2. Changes (proposed, none applied)
  - `.claude/hooks/agent-policy.json`: add `reports/*` to documentation-engineer's `write_allow`.
  - `docs/agents.md`: optional header am-5 mention (A1); section 2 row (A2); section 2.1 update of the existing "final report" row plus a new `reports/` row (A3); section 3 routing row (A4).
  - `.claude/agents/documentation-engineer.md`: frontmatter `description` and the "Owned artifacts" list.
  - `.claude/hooks/validate-agents.sh`: one-writer probe sample `reports/final-report.md=documentation-engineer`; write probes: allow for documentation-engineer, deny for experiment-engineer.
  - Checked and needing no change: `CLAUDE.md` (does not name documentation-engineer's territory); `.claude/commands/*` (experiment.md:25 routes write-ups to documentation-engineer without naming a path);
  `.claude/settings.json` (no rule mentions `reports`); `.mcp.json` (no change); `.claude/hooks/agent-fence.sh` and `secret-guard.sh` (data-driven, no path literal for this); `.gitignore` (no `reports` entry, and
  it is build-engineer's file anyway); `policy_version` stays `"am-1"`, as it did through am-2 to am-4. Renaming it is a separate decision.

  ## 3. Privilege delta
  - documentation-engineer: write paths WIDENED by `reports/**`. Tools unchanged (Read, Grep, Glob, Write, Edit, Bash). bash_allow unchanged. Autonomy unchanged.
  - `__orchestrator__`: unchanged (`write_allow: []`).
  - `__default__`: unchanged (`write_allow: []`).
  - All other agents: unchanged. No permission rules, MCP servers, or deny rules change.

  ## 4. Floor invariants (all preserved: no hook logic, guard, or settings rule is touched)
  - Dangerous-command guard: preserved. dangerous-command-guard.sh is not in the diff.
  - Test-stop hook: preserved. test-stop.sh and the Stop registration are not in the diff.
  - Formatter: preserved. scala-format.sh is not in the diff.
  - Secret-read denial: preserved. secret-guard.sh and the settings deny rules are not in the diff, and `reports/*` is not a secret pattern.
  - Terraform apply/destroy denial: preserved. Not touched.
  - Destructive AWS denial: preserved. Not touched.
  - Force-push denial: preserved. Not touched.

  ## 5. Audits (by inspection; validate-agents.sh not run, as instructed)
  - Collision: no agent, command, or hook names change. The documentation-engineer description still separates it from the other agents (none of them mentions reports/ or the final report).
  - Orphan: no hook is added or removed, and no registration changes. Every agent stays documented.
  - One-writer: I read every `write_allow` in agent-policy.json (lines 33-139). None matches a path under `reports/`: there is no bare `*`, no `r*` prefix, and no `reports` string. `never_write` and `create_only`
  don't touch it. After the change, `reports/**` has exactly one writer, documentation-engineer. `__orchestrator__` and `__default__` keep empty write_allow lists. No overlap with `docs/report/**`, which is a
  different prefix, and both belong to documentation-engineer. The real-path audit (`--all`) is unaffected today because `reports/` holds no files. Once files exist, they are owned, so they will not be flagged as
  unowned.

  ## 6. Validation
  - `python3 -m json.tool .claude/hooks/agent-policy.json`: exit 0 on the current file.
  - Proposed policy text: one array element added to an existing array, so it stays valid JSON at every step. It is a single-line replacement, so no intermediate state is possible.
  - Shell syntax, executable bits, frontmatter: not changed, because no file was written. After applying, run `python3 -m json.tool .claude/hooks/agent-policy.json`, `bash -n .claude/hooks/validate-agents.sh`, and
  `.claude/hooks/validate-agents.sh --all`. The frontmatter keeps `name`, `description`, and `tools`.

  ## 7. Full diff (proposed)

  ### P. .claude/hooks/agent-policy.json
  ```diff
  --- a/.claude/hooks/agent-policy.json
  +++ b/.claude/hooks/agent-policy.json
  @@ -123,3 +123,3 @@
       "documentation-engineer": {
  -      "write_allow": ["README.md", "docs/*"],
  +      "write_allow": ["README.md", "docs/*", "reports/*"],
         "write_deny": ["docs/agents.md", "docs/agent-runs/*", "docs/incidents/*"],
  ```

  ### A. docs/agents.md
  A1 (optional, header records am-5):
  ```diff
  --- a/docs/agents.md
  +++ b/docs/agents.md
  @@ -4,3 +4,3 @@

  -Source of truth: authority matrix **am-1** (course specification, provided by the human as "Human Input - Ratification"), as amended by **am-2** (MatchDecision ownership in core, and the dataset manifest path
  `datasets/dataset-manifest.yaml`), **am-3** (MapReduce blocking and candidate features owned by hadoop-engineer, the MatchCandidate and shared normalization contracts in core, exact-identifier policy in
  entity-resolution, and human-only EMR submission), and **am-4** (a human runs every `terraform plan`; infra-engineer's gate is format, validate, script syntax checks, and security scan, and agents read no
  Terraform state). Where am-1 uses a fuzzy phrase, the concrete path below is a factory-engineer proposal and is marked **[proposed]** until ratified.
  +Source of truth: authority matrix **am-1** (course specification, provided by the human as "Human Input - Ratification"), as amended by **am-2** (MatchDecision ownership in core, and the dataset manifest path
  `datasets/dataset-manifest.yaml`), **am-3** (MapReduce blocking and candidate features owned by hadoop-engineer, the MatchCandidate and shared normalization contracts in core, exact-identifier policy in
  entity-resolution, and human-only EMR submission), **am-4** (a human runs every `terraform plan`; infra-engineer's gate is format, validate, script syntax checks, and security scan, and agents read no Terraform
  state), and **am-5** (the top-level `reports/**` folder, including the final report `reports/final-report.md`, owned by documentation-engineer). Where am-1 uses a fuzzy phrase, the concrete path below is a
  factory-engineer proposal and is marked **[proposed]** until ratified.

  ```

  A2 (section 2 row):
  ```diff
  @@ -32,3 +32,3 @@
   | `experiment-engineer` | `experiments/**` (including `experiments/manifests/**` and create-only `experiments/results/raw/**`), `load-tests/**` | Altering production algorithms to improve reported results |
  Reproducible run and immutable raw results | Read, Grep, Glob, Write, Edit, Bash |
  -| `documentation-engineer` | `README.md`, `docs/**` except `docs/agents.md`, `docs/agent-runs/**`, `docs/incidents/**`. Final report `docs/report/**`, diagrams `docs/diagrams/**`, demo script `docs/demo/**`
  **[proposed paths]** | Inventing results or changing implementation | Link check, command replay, evidence review | Read, Grep, Glob, Write, Edit, Bash |
  +| `documentation-engineer` | `README.md`, `docs/**` except `docs/agents.md`, `docs/agent-runs/**`, `docs/incidents/**`. `reports/**` (final report `reports/final-report.md`, am-5). Evaluation and supporting
  reports `docs/report/**`, diagrams `docs/diagrams/**`, demo script `docs/demo/**` **[proposed paths]** | Inventing results or changing implementation | Link check, command replay, evidence review | Read, Grep,
  Glob, Write, Edit, Bash |
   | `incident-responder` | `docs/incidents/**` (incident timelines and diagnosis reports) | Schema changes, destructive data repair, infrastructure authorship | Human escalation for data, security, or destructive
  actions | Read, Grep, Glob, Write, Edit, Bash, aws-api (read-only), aws-docs |
  ```

  A3 (section 2.1: rewrite the existing final-report row and add the `reports/` row):
  ```diff
  @@ -53,3 +53,4 @@
   | experiment manifests, raw result collectors | `experiments/manifests/**`, `experiments/collectors/**`, raw outputs in `experiments/results/raw/**` (create-only) | Immutability is enforced by the fence: no
  Edit, no overwrite, no rm or mv. |
  -| final report, diagrams, demo script | `docs/report/**`, `docs/diagrams/**`, `docs/demo/**` | Inside documentation-engineer's `docs/**`. |
  +| diagrams, demo script, evaluation reports | `docs/diagrams/**`, `docs/demo/**`, `docs/report/**` | Inside documentation-engineer's `docs/**`. `docs/report/**` stays owned by documentation-engineer and holds
  evaluation reports such as the Phase 16 evaluation report (`docs/report/evaluation/phase-16-evaluation.md`). It is no longer the location of the final report. |
  +| final report; `reports/` folder; `reports/final-report.md` | `reports/**` (documentation-engineer; final report at `reports/final-report.md`) | The course specification puts a top-level `reports/` folder in
  the repository layout (docs/course/course-spec.md:744) and requires `reports/final-report.md` as a deliverable (:2165). The fence's `reports/*` pattern covers every nested path. No other agent's territory
  matches `reports/`, and `__orchestrator__` and `__default__` keep no write territory. Ratified as am-5. |
   | blocking keys, match features and feature names | Split by stage. `modules/hadoop/**` (hadoop-engineer): MapReduce blocking jobs, bounded block-key generation, oversize-block handling, deterministic candidate
  feature computation that produces `MatchCandidate` artifacts. `modules/entity-resolution/**` (entity-resolution-engineer): scoring features, thresholds, calibration, decision production, LLM adjudication
  schema, gold-set evaluation, consuming `MatchCandidate` artifacts. `modules/core/**` (domain-engineer): the `MatchCandidate` contract and related record contracts, shared pure name and title normalization. | The
  course specification has hadoop-engineer implement blocking and emit `MatchCandidate` feature records (Phase 4, J05 `BlockingKeyJob`, J06 `CandidateJoinJob`), and entity-resolution-engineer work against those
  records (Phase 5). No path territory changes and no compile-time edge is added: hadoop still depends only on core, and the two stages exchange `MatchCandidate` data only through versioned artifacts typed by
  core. |
  ```
  (If A1 is not taken, replace "Ratified as am-5." with "**[proposed]**".)

  A4 (section 3 routing):
  ```diff
  @@ -87,3 +87,3 @@
   | Experiments and load tests (`/experiment`) | `experiment-engineer` | Manifest and immutable raw results |
  -| README, docs, final report, diagrams, demo | `documentation-engineer` | Link check and command replay |
  +| README, docs, final report (`reports/final-report.md`) and other `reports/` content, evaluation reports, diagrams, demo | `documentation-engineer` | Link check and command replay |
   | Dependency version bumps and advisories | `dependency-updater` | `sbt check` and vulnerability review |
  ```

  ### C. .claude/agents/documentation-engineer.md
  ```diff
  --- a/.claude/agents/documentation-engineer.md
  +++ b/.claude/agents/documentation-engineer.md
  @@ -2,3 +2,3 @@
   name: documentation-engineer
  -description: Owns ScholarChain user-facing documentation. Use for README.md and docs/ (architecture, setup, operations guides, the final report under docs/report, diagrams under docs/diagrams, and the demo
  script under docs/demo), with link checks and command replay. Excludes docs/agents.md, docs/agent-runs, and docs/incidents. Never invents results or changes implementation.
  +description: Owns ScholarChain user-facing documentation. Use for README.md, docs/ (architecture, setup, operations guides, evaluation reports under docs/report, diagrams under docs/diagrams, and the demo
  script under docs/demo), and reports/ (the final report reports/final-report.md), with link checks and command replay. Excludes docs/agents.md, docs/agent-runs, and docs/incidents. Never invents results or
  changes implementation.
   tools: Read, Grep, Glob, Write, Edit, Bash
  @@ -14,3 +14,4 @@
   - `docs/**` except `docs/agents.md` (factory-engineer), `docs/agent-runs/**` (unowned and pending ratification), and `docs/incidents/**` (incident-responder).
  -- The final report in `docs/report/**`, diagrams in `docs/diagrams/**`, and the demo script in `docs/demo/**`.
  +- `reports/**`, including the final report `reports/final-report.md`.
  +- Evaluation and supporting reports in `docs/report/**`, diagrams in `docs/diagrams/**`, and the demo script in `docs/demo/**`.

  ```
  (Body line 22's "Keep diagrams as source ... under `docs/diagrams/`" and the Invariants section need no change.)

  ### V. .claude/hooks/validate-agents.sh
  ```diff
  --- a/.claude/hooks/validate-agents.sh
  +++ b/.claude/hooks/validate-agents.sh
  @@ -426,3 +426,4 @@
   docs/architecture.md=documentation-engineer
   docs/report/final-report.md=documentation-engineer
  +reports/final-report.md=documentation-engineer
   docs/diagrams/pipeline.mmd=documentation-engineer
  @@ -1247,3 +1248,5 @@
   write_probe deny "$H" Write modules/core/x.scala
   write_probe allow documentation-engineer Write docs/guide.md
  +write_probe allow documentation-engineer Write reports/final-report.md
  +write_probe deny experiment-engineer Write reports/final-report.md
   write_probe allow experiment-engineer Write experiments/results/raw/new-probe.json
  ```
  (The second hunk's line numbers assume the first hunk is applied, which shifts it by one. Original line 1247 becomes new line 1248.)

  ## 8. Open questions and blockers
  - Human: ratify the `reports/**` resolution, and choose whether to record it as am-5 (hunk A1) or keep it marked [proposed].
  - Human: confirm that `docs/report/**` keeps evaluation reports (Phase 16) and is no longer the final-report location, as worded in A3.
  - When each part acts once applied: `.claude/hooks/agent-policy.json` (P) and `.claude/hooks/validate-agents.sh` (V) act as soon as they are written, in every running session, before ratification. P widens
  documentation-engineer's fence at that moment. V's new probes run on the next validator invocation. `docs/agents.md` (A1-A4) and `.claude/agents/documentation-engineer.md` (C) act only after a session restart.
  Until then, a running documentation-engineer has the fence permission from P but its old role text. That is why P should be applied only at ratification, followed by a restart.
  - Unchanged and still open: the `docs/agent-runs/**` ownership gap (section 2.2).

  Ratification status: PENDING HUMAN RATIFICATION

  Relevant paths: /Users/mananpatel/CS441/scholarchain/.claude/hooks/agent-policy.json, /Users/mananpatel/CS441/scholarchain/docs/agents.md,
  /Users/mananpatel/CS441/scholarchain/.claude/agents/documentation-engineer.md, /Users/mananpatel/CS441/scholarchain/.claude/hooks/validate-agents.sh,
  /Users/mananpatel/CS441/scholarchain/docs/course/course-spec.md