STATUS: COMPLETE
  OWNER: factory-engineer
  WORK ORDER: Phase 12 constitutional changes, drafted for human ratification, in seven rounds:
    - Round 0: the fence entry for the new pipeline script `infra/scripts/pipeline/run-bounded-pipeline.sh`.
    - Round 1: the human's decisions on the round 0 open questions.
    - Round 2: final repair cycle from review 3.
    - Round 3: review 4 items S1 to S3 and `terraform version`.
    - Round 4: review 5 items F1, F2, F3 and line 31, and recording am-4.
    - Round 5: review 6 item S1, `cd` argument rules.
    - Round 6: the human's decision that agents do not use `cd` at all.
    No AWS calls in any round. Every change after round 0 narrows privilege or corrects text, except `terraform version`, which restores the ratified HEAD grant in a narrower form.
  FILES CREATED: none in the repository. Scratchpad only: probe.jsonl, the scratch project under proj/, validator outputs va-*.txt, and the cumulative constitutional diffs constitutional-cumulative.diff and -r4 to -r7.diff.
  FILES MODIFIED:
    - .claude/hooks/agent-fence.sh
    - .claude/hooks/dangerous-command-guard.sh
    - .claude/hooks/agent-policy.json
    - .claude/hooks/validate-agents.sh
    - .claude/settings.json
    - docs/agents.md
    - .claude/agents/factory-engineer.md, .claude/agents/infra-engineer.md, .claude/agents/deploy-engineer.md, .claude/agents/incident-responder.md, .claude/agents/hadoop-engineer.md
    - .claude/commands/deploy.md, .claude/commands/rollback.md, .claude/commands/incident.md, .claude/commands/run-pipeline.md
    - Final cumulative diff: 15 files, 749 insertions, 95 deletions, saved at /private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/4e2d797a-a6fd-4882-ab7e-1cd8e5f47f9a/scratchpad/constitutional-cumulative-r7.diff
    - Not changed in any round: CLAUDE.md, .mcp.json, test-stop.sh, scala-format.sh, secret-guard.sh.
  COMMANDS RUN:
    - Every round: `bash -n` on the changed hooks, `python3 -I -m json.tool` on agent-policy.json, settings.json and .mcp.json, `ls -l .claude/hooks/*.sh`, and `.claude/hooks/validate-agents.sh --all`; exit 0 on the final run of each round. Payload-only spot checks against the live fence and guard, where nothing was executed.
    - From round 2 on, each fence change was tested first on a scratch copy. The validator run against the scratch project exited 1 in rounds 2 to 6, with 27 to 29 errors that came from the scratch location under a /tmp write prefix with no git repo; no new probe failed there.
    - Commands refused by the live hooks during the rounds, all with no effect: a grep naming emr-hadoop-smoke.sh (guard too-slow-to-check) and a `$(...)` probe in round 0; a heredoc python edit, a `$SP` redirect, and a spot check quoting `aws stepfunctions start-execution` in round 1; a `cmp` and a `for` loop in round 2; a `bash -n` whose message text matched the new guard `refresh` pattern, and an `awk` pipe, in round 3; a grep over the scratch fence (guard deadline) in round 6, re-run from inside the scratch directory, rc=0.
  TEST RESULTS: N/A. No application code was touched. Hook behaviour is tested by validator probes:
    | Round | Fence probes | Guard probes | Other | `--all` result |
    | --- | --- | --- | --- | --- |
    | baseline before round 1 | 395 | 119 | | PASS, 35 warnings |
    | 0 | +47 new | +2 new | 52 one-writer | run 1 PASS, 35 warnings; run 2 exit 1, one error, the pre-existing `emr-hadoop-smoke.sh --mode plan` guard probe at the 25 s deadline |
    | 1 | 528 | 147 | 15 write, 13 secret, 52 one-writer | PASS, 35 warnings, three runs |
    | 2 | 694 | 152 | 15 write, 13 secret | PASS, 34 warnings, two runs |
    | 3 | 790 | 152 | 15 write, 13 secret | PASS, 33 warnings, two runs |
    | 4 | 811 | 152 | 15 write, 13 secret | PASS, 36 warnings |
    | 5 | 830 | 152 | 15 write, 13 secret | PASS, 32 warnings |
    | 6, final | 1056 | 152 | 15 write, 13 secret, 52 one-writer, 930 real paths | PASS, 31 warnings, 0 errors |
  VALIDATION RESULTS: Final round: JSON parses, `bash -n` clean, all hook scripts executable, frontmatter, collision, orphan and one-writer audits pass. The 31 warnings are 28 KNOWN OPEN probes plus 3 for the unowned `docs/agent-runs/**` path. Output file: /private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/4e2d797a-a6fd-4882-ab7e-1cd8e5f47f9a/scratchpad/va-r7.txt. These are factory-engineer's runs; the code-reviewer read va-r7.txt but did not run it, and no human run is recorded in this session.
  ASSUMPTIONS:
    - The committed docs/agents.md was the ratified constitution, am-1 to am-3.
    - Human decisions and confirmations reached factory-engineer only through the orchestrator. factory-engineer drafted on them because they narrow privilege or correct text, and asked the human to confirm directly. The human gave these confirmations in their own words in the session prompts: the factory-engineer.md edit and am-4; the infra-engineer.md edit; the agent-file and command wording edits, limited to removing `cd` instructions.
    - The Claude Code Bash tool does not keep shell variables between calls.
  RISKS:
    - Hook scripts and agent-policy.json acted as soon as written, before ratification. settings.json, agent files, commands and docs/agents.md act after a restart. This session started with 30 s hook timeouts while the on-disk deadlines are 60 s, so a check taking 30 to 60 s is killed and the tool runs, until a restart.
    - A slow check can hold a Bash call for up to about 60 s.
    - Deliberate over-refusals: line continuations for every caller; a pipeline script without `--env`, including `--help`; any `TF_*` setting, including `TF_LOG`; terraform paths containing `..`; quoted patterns that look like assigning expansions; any `cd` for every caller, the orchestrator included.
    - The fence is a guardrail, not a sandbox; code review, the human's diff review and IAM are the backstops.
  MANUAL ACTION REQUIRED: Ratify or revert the cumulative constitutional diff, including am-4, then restart the session. Decide whether review 8 findings F1 and F2 are fixed later or stay documented limits, and confirm F7, the orchestrator `cd` ban.
  BLOCKED-ON OWNER: N/A
  BLOCKED-ON EVIDENCE: N/A
  NEXT GATE: Human constitutional ratification, then a session restart.

## Round 0: fence entry for run-bounded-pipeline.sh

- Trigger: infra-engineer's pass 1, BLOCKED-ON factory-engineer, because the new pipeline script had no `mode_gated_scripts` entry.
- Change: `mode_gated_scripts` entry with agent modes `plan` and `verify` and human-only mode `submit`; exact-path `bash_allow` for hadoop-engineer only; 47 fence probes, 2 guard probes and 1 KNOWN OPEN probe for the evidence-directory redirect; the EMR-submitter detector extended to Step Functions `start-execution`; docs/agents.md sections 4 and 6; run-pipeline.md.
- Privilege delta: hadoop-engineer WIDENED to plan and verify of the new script; everyone else unchanged; the validator narrowed.
- Open questions raised: Q1 list spark-engineer; Q2 let infra-engineer run plan mode; Q3 block the evidence-directory redirect; Q4 guard tightening for `run-bounded-pipeline` and `stepfunctions start-execution`; Q5 hadoop-engineer with `--env course`; Q6 course deploys and plan.sh for deploy-engineer; Q7 the guard deadline refusing emr-hadoop-smoke.sh.

## Round 1: human decisions

- Decisions applied: spark-engineer not listed; evidence-directory overrides blocked; `aws stepfunctions start-execution`, `start-sync-execution` and `redrive-execution` blocked; hook deadline 60 s; no `course` for deploy, rollback or smoke; plan.sh denied to deploy-engineer. Q5 left open.
- Changes: `script_env_deny` (`SCHOLARCHAIN_EVIDENCE_DIR`, `SCHOLARCHAIN_*_DIR`, `TMPDIR`, `TMP`, `TEMP`, `TEMPDIR`); `bash_deny_scripts` for deploy-engineer; smoke added to env-gated prefixes; every `--env` occurrence checked; `printf -v` and assigning expansions refused; HOOK_DEADLINE 25 to 60 in fence and guard; settings timeouts 30 to 90; guard blocks Step Functions start verbs on Bash and MCP and its wrapper scan reads the `mode_gated_scripts` keys; validator checks timeout at least deadline + 15 s and no `course` in `approved_envs`; about 130 fence and 28 guard probes.
- Report error, later found by review 3 F1: "Until a human ratifies this and restarts the session, the previous configuration is in force." This was wrong for hooks and policy, and was corrected in round 2.

## Round 2: final repair cycle from review 3

| Finding | Fix |
| --- | --- |
| F1 wording on when changes act | docs/agents.md section 4 "Constitutional change" row rewritten: hooks and policy act on write, the rest after restart. |
| F3 backslash-newline bypass | The fence refuses any backslash-newline, for every caller. |
| F5 smoke `--base-url` | `smoke_check` refuses `--base-url` in any spelling and expansion-built arguments, for every agent. |
| U1 state reads | Terraform screen allows only `fmt`, `validate` and `init -backend=false`, optionally after one `-chdir`. deploy-engineer loses `terraform show` and `output`. The guard adds `refresh`. |
| F8 settings deny rules | Three `aws stepfunctions` deny rules. |
| Q5, answered no | hadoop-engineer's pipeline scripts env-gated to dev and staging; `--env` required. |
| diagnose/ | Env-gated for incident-responder. |

Also reported: a pre-existing floor-guard gap, where the guard on its own lets `terraform app\<newline>ly` through (verified rc=0), now covered by the fence; `terraform version` newly refused; the workflow change that a human runs every plan, to be recorded as am-4.

## Round 3: review 4 items

| Finding | Fix |
| --- | --- |
| S1 `TF_*` variables | `TF_*` added to the assignment-word denylist and to an `export`, `env`, `declare`, `typeset`, `readonly`, `local`, `integer`, `float` screen. |
| S2 terraform screen | `fmt` requires `-check`; `-chdir`, the cwd and fmt paths must resolve inside `infra/terraform/`; no path arguments to validate or init; `-from-module` refused; a second `-chdir` refused. settings.json allow rule narrowed to `Bash(terraform fmt -check:*)`. |
| S3 effect wording | docs/agents.md line 3 and factory-engineer.md final paragraph rewritten. |
| N1 repeated `-chdir` | Refused. |
| N2 `terraform version` | Allowed bare or with one `-json`, no `-chdir`. |

About 96 new probes. Open question raised: `init -plugin-dir`.

## Round 4: review 5 items

| Finding | Fix |
| --- | --- |
| F1 `cd` with `..` | `tf_under` refuses any path containing `..`. |
| F2 `TERRAFORM_CONFIG` | Added to the denylist and the export screen. |
| F3 plugin-dir | Documented: terraform named as an allowed interpreter; `init -plugin-dir` and planted providers recorded as KNOWN OPEN. |
| F4, F5, F6 | Symlinks, `$[TF_X=1]` and `T\F_X=` recorded as KNOWN OPEN. |
| F7 missing probes | Recorded generically, because the list was not in the work order. |
| F8 line 31 | factory-engineer.md now reads "Never mark it approved or merged yourself." |
| am-4 | Recorded in the docs/agents.md header and infra-engineer's gate: a human runs every terraform plan; infra-engineer's gate is format, validate, script syntax checks and security scan; agents read no Terraform state. |

## Round 5: review 6 S1, `cd` argument rules

- Change: `cd` refuses more than one argument and any argument starting with `-`, `+` or `~` or containing `$`. Four `cd` KNOWN OPEN probes became enforced denies; 15 deny and 4 allow probes added. docs/agents.md and infra-engineer.md mention TERRAFORM_CONFIG, the `..` refusal and the one-plain-path `cd` rule (review 6 N3).
- Review 7 then found brace, backslash, pipeline, background and failed-`cd` escapes.

## Round 6: no `cd` at all

- Change: the directory-tracking `cd` branch removed; `cd`, `pushd`, `popd`, `chdir` and `builtin` refused outright; `command` allowed only with `-v` or `-V`; AUTO_CD rule refusing a command word that ends in `/` or names an existing directory; `"cd"` removed from `common_bash`; SEG_CWD set once from the payload cwd and never changed.
- Probes: deny probes for 13 spellings, alone and after `;`, plus `&&`, `||`, `|`, `&`, `( )`, `{ }` and assignment prefixes, for hadoop-engineer, infra-engineer, deploy-engineer, factory-engineer, general-purpose and the orchestrator; review 7's brace, backslash, pipe, `&` and failed-`cd` forms; AUTO_CD denies; the `cd ../../../../tmp/e; git status` open probe became a deny. Allow probes for `terraform -chdir=infra/terraform/runtime validate`, `terraform fmt -check -recursive infra/terraform`, `terraform -chdir=... init -backend=false`, the smoke and pipeline scripts with `--env dev`, `sbt`, `sbt test`, the orchestrator's validator run and `command -v cd`, `bash -n`, root-relative redirects and `git status`.
- Workflow check: no allowed workflow needs `cd`. The approved scripts change directory only internally (deploy.sh:139, emr-hadoop-smoke.sh:524 and :890), which the fence does not see. Two human runbooks still contain `cd infra/terraform/...`: storage-teardown-checklist.md and neptune-burst-destroy-checklist.md, owned by infra-engineer and left alone.
- Payload-only check: `cd modules/hadoop | rm build.sbt` as hadoop-engineer was refused with "cd is not permitted: agents do not change directory".
- Review 8 verdict: APPROVE.

## Floor invariants

Reported preserved in every round: dangerous-command guard (strengthened by the Step Functions blocks and `refresh`), test-stop hook, formatter, secret-read denial, terraform apply and destroy denial, destructive AWS denial, force-push denial.

## Remaining KNOWN OPEN items, as reported in round 6

- Symlinks are not resolved.
- `init -plugin-dir` and planted provider binaries.
- `$[TF_X=1]` and the `T\F_X=` misparse.
- `aws stepfunctions test-state`, UNVERIFIED.
- Approved scripts call `terraform output` internally, which the fence cannot see.
- The guard on its own misses backslash-newline.
- smoke-test.sh has no environment check of its own.
- deploy-engineer and incident-responder keep plain `curl`.
- The orchestrator cannot `cd` back if its cwd is not the repo root; a restart is needed.

Ratification status: PENDING HUMAN RATIFICATION.
