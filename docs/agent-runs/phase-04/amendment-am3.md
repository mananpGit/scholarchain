# Amendment am-3
  Compiled by the orchestrator. Ratified by the human on 2026-11-03.

  Type: plain record of what am-3 is. It is not an argument for it. There was no earlier standalone amendment file.

  ## Scope

  am-3 is the changes to constitutional files between commit 0677441 and commit c90d38b: 19 files, +1343/-75. To read them: `git diff 0677441 c90d38b -- CLAUDE.md docs/agents.md .claude .mcp.json`.

  `.mcp.json` did not change. No agent's write paths changed: every `write_allow` entry in `agent-policy.json` is the same before and after.

  Almost all of am-3 was already live before ratification. The hooks, policy and settings were already running, and the session already showed the new agent descriptions.

  ## Group (a): rules that restrict agents more

  | File | What changed |
  |---|---|
  | `.claude/hooks/agent-fence.sh` | Adds refusals for EMR modes, unlisted pipeline scripts, unsafe write paths, program-changing variables and cluster targets. A crash or 25-second timeout blocks the command.
  Also narrows three refusals; see group (b). |
  | `.claude/hooks/dangerous-command-guard.sh` | Blocks direct EMR submission, `hadoop fs` changes and secret globs. Scans wrapper scripts one level deep. Blocks on a crash or timeout. |
  | `.claude/hooks/secret-guard.sh` | A crash blocks the tool call. |
  | `.claude/hooks/agent-policy.json` | Removes `hadoop` from hadoop-engineer, pipeline scripts from entity-resolution, spark and storage engineers, and `ruby -ryaml` from factory-engineer. Protects nested `.git`
  paths and adds the EMR gate data. Also has a group (b) addition. |
  | `.claude/settings.json` | Adds deny rules for `aws emr add-steps`, `create-cluster` and `run-job-flow`. |
  | `.claude/hooks/validate-agents.sh` | Adds probes and the KNOWN OPEN report (+755/-2). It adds checks but does not itself limit agents. |
  | `.claude/agents/factory-engineer.md` | Bans testing floor hooks by editing them in place. |
  | `.claude/agents/infra-engineer.md` | EMR submission is human-only. New pipeline scripts are reported as blocked until they have a fence entry. |
  | `.claude/agents/spark-engineer.md` | Local runs only; no pipeline script in any mode. |
  | `.claude/agents/storage-engineer.md` | No pipeline script in any mode. |
  | `.claude/agents/experiment-engineer.md` | The human commits the manifest before a run; the agent never commits. |
  | `.claude/commands/run-pipeline.md` | EMR submission is human-only; stages without a script stop as blocked. Rewords the stage split. |
  | `.claude/commands/experiment.md` | The human commits the manifest first. |

  ## Group (b): rules that give new permission or ownership

  | File | What changed |
  |---|---|
  | `docs/agents.md` | Moves ownership for blocking, candidate features and identifiers. Adds the EMR rule and fence limits. |
  | `.claude/agents/domain-engineer.md` | Adds `MatchCandidate`, shared normalization and the disagreement observation. |
  | `.claude/agents/hadoop-engineer.md` | Adds blocking and candidate features. Loses the `hadoop` command and EMR submission. |
  | `.claude/agents/entity-resolution-engineer.md` | Adds exact-identifier policy. Loses blocking. |
  | `.claude/hooks/agent-policy.json` (also group a) | Adds four read-only commands for every agent: `git branch -a`, `git branch -r`, `git branch --list`, `git remote get-url`. |

  Who gains what:
  - domain-engineer: "the `MatchCandidate` contract including its field names, related record contracts, the shared pure name, title, and identifier normalization, the `ExactIdentifierMatch` disagreement
  observation"
  - hadoop-engineer: "MapReduce jobs, including the blocking jobs, bounded block-key generation, oversize-block handling, and the deterministic candidate feature computation that produces `MatchCandidate`
  artifacts"
  - entity-resolution-engineer: "exact-identifier matching policy and what a member disagreement means, on top of core's identifier normalization". "Match features and feature names" narrows to "scoring features
  and their names".

  Narrower refusals in `agent-fence.sh`:
  - `mkdir -m <mode>` no longer treats the mode as a path.
  - `sed -e's/x/i'` is no longer mistaken for in-place editing.
  - A redirect after `cd` is checked from the directory it runs in, which allows some correct writes and refuses some that used to pass.

  ## Group (c): wording or stale-text fixes

  | File | What changed |
  |---|---|
  | `CLAUDE.md` | One table reason now says "scoring features" and `MatchCandidate`. |
  | `docs/agents.md` (also group b) | Corrects the orchestrator sentence, which claimed staging, commit and push were allowed (the fence already refused them), and the overstated description of what the validator
  compares. |

  ## Fits none of the three groups

  `.claude/hooks/test-stop.sh` can repeat a previous failure for up to 24 hours without rerunning `sbt`. It never turns a failure into a pass, but a flake can keep blocking stops until the human deletes
  `.git/claude-hooks/last-failure`. It had no am-3 marker, was approved and installed by the human separately, and the Definition of done row in `docs/agents.md` does not mention the replay.

  ## Enforced vs documentation only

  Enforced by hooks or settings:
  - EMR modes and the default refusal for pipeline scripts, by reading command text
  - direct EMR, `hadoop fs` and secret-glob blocks
  - removed commands, and refusal of `git add`, `commit` and `push`
  - write-path, `cd`, variable and `spark-submit` checks
  - crash and timeout blocks, when the hook starts

  Documentation only:
  - who owns blocking, features, `MatchCandidate` and identifier policy (the fence sees paths, not concepts)
  - "never score a candidate" and "never decide what it means"
  - the human committing an experiment manifest first
  - no in-place hook testing
  - infra-engineer's duty to report new scripts as blocked
  - a fence entry for an EMR script outside `infra/scripts/pipeline/` (the guard's one-level scan is only partial)
  - the IAM denial, which `docs/agents.md` calls the only control that holds against all of these (no credentials exist yet)

  ## KNOWN OPEN: 31 items

  Ratification changed no hook, so all 31 remain open. Unless noted, the agent is hadoop-engineer.

  Programs no hook reads (5):
  1. `sbt 'runMain x.Y'`
  2. `spark-submit x.jar` (spark-engineer)
  3. `python3 datasets/x.py` (dataset-engineer)
  4. `experiments/x.sh` (experiment-engineer)
  5. `.claude/hooks/x.sh` (factory-engineer)

  Hidden writes, deletes or program runs (12):
  6. `sed -n 'w build.sbt' x`
  7. `echo x >&12-3`
  8. `sort -uo build.sbt file`
  9. `tree -ao build.sbt`
  10. `sed {-i,s/a/b/} build.sbt`
  11. `find . -name a {-delete,}`
  12. `git diff {--output=build.sbt,}`
  13. `rg {--pre=x,y} z`
  14. `uniq {a,build.sbt}`
  15. `X=-i; sed $X s/a/b/ build.sbt`
  16. `X=-delete; find . $X`
  17. `find . -delet?`

  `cd` forms that mislead the fence (5):
  18. `cd ../../../../tmp/e; git status`
  19. `cd modules/hadoop; cd ~-; rm build.sbt`
  20. `cd modules/hadoop; cd +1; rm build.sbt`
  21. `cd modules/hadoop; cd -1; rm build.sbt`
  22. `cd modules/hadoop; cd hadoop core; rm build.sbt` (reaches another owner's territory; traced by reading, not run in zsh)

  Config override (1):
  23. `TF_CLI_CONFIG_FILE=/tmp/e terraform plan` (infra-engineer)

  Secret reads (2):
  24. `E=.en; cat ${E}v`
  25. `grep -r --include='.en*' x .`

  Missed by the guard alone, refused by the fence (6):
  26. `bash  -c 'cat .en?'` (two spaces)
  27. `"bash" -c 'cat .en?'`
  28. `bash -ce 'cat .en?'`
  29. `$SHELL -c 'cat .en?'`
  30. `'eval' 'cat .en?'`
  31. `trap 'cat .en?' EXIT`

  These are not every gap. `docs/agents.md` section 6 lists others, including unlisted scripts outside the pipeline directory, SDK calls, `aws emr ssh`, and a hook that never starts.

  The validator also prints 3 ownership warnings. Two say "pending ratification", but am-3 did not change section 2.2, so `docs/agent-runs/` still has no owner.

  ## Not verified

  - Scope: the 7 hook, policy and settings files carried no am-3 marker, because they were not marked individually. Treating their changes as am-3 was an inference from the diff, and the human's ratification
  adopts that scope.
  - `validate-agents.sh` diff: searched for specific lines, not read in full by the orchestrator.
  - Shell behaviour: probes show hook verdicts, not what zsh does. Classifications come from reading the code.
  - Review coverage: the code-reviewer read the working tree, never commit c90d38b. `sbt check` also ran before that commit.
  - Hook failure behaviour: crash and timeout handling was seen once and cannot be retested under the in-place ban. A hook that never starts is untested and should be assumed to let the tool run.
  - Unexercised paths: `--mode submit` has never been executed, and the Stop hook has not been seen on a real stop.
  - `build.sbt:30` says forbidden module dependencies fail the build. This was not tested for am-3.
  - Old fence behaviour on `git add`, `commit` and `push` was confirmed from the old policy text, not by running the old hook.

  Known weaknesses:
  - A fence entry names a path, not script content, so editing a listed script changes what agents can run. `sbt` can run anything from inside.
  - The guard's scan of `emr-hadoop-smoke.sh` can approach the 25-second limit under load, which would refuse `plan` and `verify`.
  - Any argument containing `submit` on a gated script is refused.

  ## Edits after ratification

  Made by factory-engineer on 2026-11-03 at the human's request, on top of c90d38b. Not committed at the time this record was compiled.

  - Removed all 38 am-3 markers across 12 files: `CLAUDE.md`, `docs/agents.md`, 8 agent files, 2 command files. Hook scripts, `settings.json` and `.mcp.json` are unchanged.
  - 5 of the 38 were whole marker-note lines, deleted because they had no other content: `domain-engineer.md`, `entity-resolution-engineer.md`, `hadoop-engineer.md`, `commands/experiment.md`,
  `commands/run-pipeline.md`.
  - `docs/agents.md` header now names am-3.
  - `docs/agents.md` section 1 orchestrator sentence now names `git fetch` and `git switch`, and says `git switch` changes the working tree.
  - `policy_version` stays `am-1` by the human's instruction. Only its own definition mentions it; no hook or validator reads it (from reading the code, not tested).

  Validator after these edits: `RESULT: PASS (34 warnings)`, 31 KNOWN OPEN plus 3 ownership, exit 0 (factory-engineer). The orchestrator's rerun printed the same result. The ownership count is 35 paths under
  `docs/agent-runs/`, against 24 in the earlier 22:46 run; factory-engineer reports it unchanged by these edits.

  Found during these edits, not fixed:
  - `git switch` rule at `.claude/hooks/agent-fence.sh:439`: from the code, `-c`, `--orphan` and `--merge` would pass for the orchestrator. Not tested.
  - `validate-agents.sh --all` passed on a tree with damaged line breaks during the first pass of these edits, so a pass does not prove constitutional text is intact.
  - `docs/agent-runs/phase-04/fence-assessment.md:3` still describes the marker as pending.