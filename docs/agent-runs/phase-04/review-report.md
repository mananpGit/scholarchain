 # Phase 4 review report

  Type: code-reviewer rounds, compiled by the orchestrator from the reviewer's messages in the session transcript. The reviewer wrote no files. Timestamps are UTC (local is CST, UTC-6).

  The reviewer has no shell, so every round is by reading, not execution, except where it read supplied logs.

  ## Round 1: 2026-11-02 07:38Z
  Verdict: REQUEST CHANGES

  Findings:
  - B1 (blocking): one JSON record containing `\u0000` aborts the job instead of being rejected.
  - B2 (blocking): a record with no close tag swallows valid records, and the result depends on split layout.
  - M1: dirty runs silently reuse output from different code.
  - M2: raw inputs are identified by URI only and not bound to their snapshot.
  - M3: output-changing `-D` settings are missing from `configHash`.
  - M4: a superseded duplicate's enrichment survives, and an old proceedings record can win.
  - M5: `ExactIdentifierMatch.create` reports conflicts when members do not disagree.
  - M6: several implemented behaviours have no feature test.
  - Minor 1: sidecars checked for presence and validity, not identity.
  - Minor 2: too-large rejects carry false details.
  - Minor 3: counter balance rule overstated.
  - Minor 4: argument typos silently accepted.
  - Minor 5: an all-rejected input crashes the run.
  - Minor 6: entity expansion has no output cap.
  - Minor 7: the team-memory claim holds only for dblp.
  - Minor 8: two tests do not prove what they claim.
  - Minor 9: inter-job outputs are uncompressed.
  - Minor 10: hashing and identifier-prefix logic duplicated.
  - Minor 11: README and docstring gaps against the spec.

  What was fixed, per Round 2:
  - Fixed: B1, M1, M3, M4, M5, M6, Minors 1-8.
  - B2 fixed with stated limits, pinned by P01, P02, P03, R06.
  - M2 fixed for `file:` inputs only.
  - Minor 9 open by stated choice.
  - Minors 10 and 11 partly fixed.

  ## Round 2: 2026-11-02 22:03Z
  Verdict: REQUEST CHANGES (provisional). No blocking Hadoop or core defect by reading; one blocking hook bypass.

  Findings:
  - B1 (blocking): `>&file` writes anywhere and passes the fence.
  - B2 (blocking): `sbt check`, bounded runs and reverts not supplied.
  - M1: fence deadline not checked in the path and redirect loops.
  - M2: gaps in the denylist of variables that change what runs.
  - M3: `git remote -v set-url`, `add`, `remove` pass as a prefix match.
  - M4: floor secret-read sidesteps (`cat .en?`, `curl -d @.env`).
  - M5: `hadoop fs -rm -r -skipTrash s3a://b/` passes fence and guard.
  - M6: `--mode submit` always fails, after building, uploading and adding a step.
  - M7: secret guard has no crash trap.
  - Minor, hooks: `sed -Ei.bak`; variables in path arguments; `curl` and `wget` writer options; `cd /tmp/e; git status`; `git switch -f`; `policy_version` still `am-1`.
  - Minor, code: Crossref ISSN with no container title gives no `missing-name`; `--unverified-inputs` labels samples under the full snapshot ID; duplicated digest code.
  - Tests: P04, P22, P28, P29 loose; `LoneSurrogateSuite` "decoding bytes cannot make one" can't fail; `ChainIntegrationSuite:646` still `intercept[Exception]`.
  - Requested 10 independently chosen revert checks.

  What was fixed, per Round 3:
  - Fixed: B1 (digit-dash residual), M1, M2, M3, M5, M6, M7, Crossref dates and venue, digest consolidation, earlier hook minors except as listed.
  - M4 partly fixed (see N4).
  - Reverts: 10 of 10 predictions matched. P22 confirmed vacuous, stayed required.

  ## Round 3: 2026-11-03 00:39Z
  Verdict: REQUEST CHANGES (provisional). Hadoop and core still had no blocking defect by reading.

  Findings:
  - B1 (blocking, new): brace and tilde expansion escape every write-path check.
  - N2: redirect targets checked against `$CWD`, not `SEG_CWD`.
  - N3: `curl -No` and `wget -qO` clusters unread by destination checks.
  - N4: secret-read residuals: `cat .en{v,}`, `cat ~/.s?h/*`, `grep -r x ~/.s?h`.
  - Minor: `>&12-3`; `cd ../../../../tmp/e; git status`; `sed --i` newly allowed; `README:7` says EMR "unchanged"; README `Main-Class` claim UNVERIFIED; `TF_CLI_CONFIG_FILE` not denied; probable over-refusals on
  `grep '.*'`.
  What was fixed, per Round 4: B1, N2, N3, `sed --i`; N4's three spellings closed by reading; P04, P22, P28, P29 tightened. `r4b.log` shows the reverted code now failing P22. P04, P28, P29 not revert-tested.

  ## Round 4: 2026-11-03 01:34Z
  Verdict: APPROVE, conditional on a fresh `sbt check`, samples gate and `validate-agents.sh --all` output. Separately, on the `test-stop.sh` candidate: do not install yet.

  Findings:
  - K1 (non-blocking): `cd -` and variables in `cd` arguments mislead a later `rm`.
  - K2 (non-blocking): `check_secret_globs` token loop has no deadline.
  - Minor: probe spellings unproven until `--all` output supplied; P27 weaker than P28 and P29.
  - Candidate: prove the listing loop on bash 3.2 or replace it; state the escape hatch; delete `last-failure` on a pass.

  What was fixed, per Round 5: the requested candidate changes and K1. K2: not stated in Round 5 as a finding status; fixer's report and guard deadline at `dangerous-command-guard.sh:337` cited by the reviewer.

  ## Round 5: 2026-11-03 04:14Z
  Verdict: candidate REQUEST CHANGES (F1 only). Working tree: conditional APPROVE, no blocking finding. Floor against 0677441: nothing opened.

  Findings:
  - F1 (major, required for install): replay message overstates what was compared.
  - G1 (major, non-blocking): a comment apostrophe desynchronises the quote reader.
  - G2 (minor): fallback misses some nested-shell spellings; the fence stops them.
  - G3 (minor): the `|| words="$s"` fallback can't fire when awk fails.
  - K1a (minor): same-family `cd` forms not listed.
  - T1 (minor): count mismatch has no harness case.

  What was fixed, per Round 6: F1, G1, G3, T1. G2 and K1a KNOWN OPEN by human decision.

  ## Round 6: 2026-11-03 04:32Z
  Verdict: candidate APPROVE, cleared for the human to install, for the exact bytes reviewed. Working tree: conditional APPROVE, final only after a passing fresh `sbt check`.

  Findings:
  - C1 (minor, correction to the reviewer's own G1 report): the fence refused its example for an incidental reason; a close variant passes the fence.
  - N1 (minor): awk-stub test comment misdescribes the command it sends.
  - N2 (minor): "the fence refuses it" has no fence probe behind it.

  What was fixed, per Round 7: N1 and N2 closed; G1's fence-missed form pinned.

  ## Round 7: 2026-11-03 04:51Z
  Verdict: APPROVE, final as code review.

  Findings: no blocking or major finding open. G2 and K1a remain KNOWN OPEN by human decision.

  Answers given:
  - The `sbt check` log satisfies the reviewer's condition: 512, 177, 348 totals and `[success] Total time: 594 s, completed 10:41:47 PM`.
  - No path found from `validate-agents.sh` into `sbt check`.
  - No leftover P22 revert in `TeamAndExportTasks.scala`, by reading and `r4b.log`.

  Conditions and limits stated by the reviewer:
  - Stands unless the sha256 check or `--all` rerun reports a mismatch or failure.
  - It is not ratification of am-3.
  - `modules/core`, `modules/hadoop` and `tests/` were not re-reviewed in full this round.
  - "No Scala or test change after the run" was UNVERIFIED by the reviewer.

  ## Final result
  APPROVE, final as code review (Round 7).

  After Round 7: the human reported the sha256 match, and `validate-agents.sh --all` returned PASS. The verdict's stated conditions didn't fail.

  Not traced: any reviewer reading of commit c90d38b or of the raw runs. Both came after Round 7.