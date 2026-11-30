STATUS: COMPLETE
  OWNER: experiment-engineer
  WORK ORDER: Post-APPROVE small fixes N1, N2 and N5, plus the human-run note in the manifest. No commit, no run, nothing written under experiments/results/, and no key file opened or read.
  FILES CREATED: none. A temporary helper, experiments/evaluation/p16/_syntax.py, was created for the syntax check and deleted.
  FILES MODIFIED:
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/run.py
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/g7_repro.py
  - /Users/mananpatel/CS441/scholarchain/experiments/evaluation/p16/selftest.py
  - /Users/mananpatel/CS441/scholarchain/experiments/manifests/p16-offline-eval.json
  COMMANDS RUN:
  - `python3 -I experiments/evaluation/p16/selftest.py`: exit 0, 73/73 PASS. Fixtures were not regenerated; it was not needed.
  - `python3 -I experiments/evaluation/p16/_syntax.py`: exit 0. All 13 .py files compile; no bytecode written.
  - `rm experiments/evaluation/p16/_syntax.py`: exit 0.
  - `python3 -I experiments/collectors/validate_manifest.py experiments/manifests/p16-offline-eval.json`: exit 0, OK.
  - `git status --porcelain -uall`, filtered: no changes outside experiments/evaluation/p16/** and the manifest.
  TEST RESULTS: selftest 73/73 PASS, exit 0.
  VALIDATION RESULTS: syntax exit 0; validate_manifest OK, exit 0.
  ASSUMPTIONS:
  - The self-test's driver cases use a throwaway key created inside the self-test's temp directory. They never touch the data-root key.
  - The new regen `--manifest` argument defaults to experiments/manifests/p16-offline-eval.json, so the step-4 command for regen does not change.
  RISKS:
  - g7 regen is not run by the self-test, because it needs the real published runs. The N5 change was checked by compiling it only.
  - The rating sheet and rubric were not regenerated. No change in this round affects them.
  MANUAL ACTION REQUIRED: The human commits experiments/evaluation/p16/** and experiments/manifests/p16-offline-eval.json, then makes the approval commit. The human then runs step 5 (below) in their own terminal.
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: N/A
  NEXT GATE: Human commit and approval, then I run steps 0 and 2-4, then the human runs step 5.

  Fixes
  - **N1, FIXED.** run.py `all` now checks for index.json in both stage directories before it compares them. If either is missing, it prints "NOT FROZEN: index.json missing in stage(s) ...", exits 1 and writes
  nothing to the final folders.
    - New self-test case: a fixture manifest with "g7" removed from group_seed_offsets makes both stages crash after creating their directories but before index.json.
    - The case passes: exit 1, no dest folder created, no index.json in either stage.
    - Before this fix those two empty stage directories would have compared as byte-identical.
  - **N2, FIXED.** PYTHONHASHSEED is no longer set, and `-I` is kept.
    - The run.py comment, the self-test message and the manifest's determinism metric now all say the same thing: the two stages run in separate processes, each with its own independent random hash seed. Because
  `-I` implies `-E`, PYTHONHASHSEED would be ignored, so it is not set.
    - The manifest metric also states that a stage without index.json refuses the freeze.
  - **N5, FIXED.** It was trivial. g7_repro.py regen now reads the two E run IDs from the manifest's parameters.g3_headline_runs, as g3 does, and builds the reproduction file name from them. The manifest's
  command_note says no known limit remains here.
  - **Manifest, DONE.**
    - run_steps[5] now begins "HUMAN-RUN ONLY" and uses the placeholders <KEY_FILE>, <RUN_ID> and <SCRATCH>.
    - A new field, run_steps_who, says that run_steps[0] to [4] are agent-runnable, with [1] only before the approval commit.
    - It says run_steps[5] is run by the human, because it reads the data-root redaction key: the floor guard refuses that command for agents, and CLAUDE.md forbids agents reading key material.
    - It says <SCRATCH> must be the same directory, outside the repository, that steps [2] to [4] used.

  Step 5 for the human (one line, typed in your own terminal from the repository root /Users/mananpatel/CS441/scholarchain):


  SCHOLARCHAIN_REDACTION_KEY_FILE=<KEY_FILE> python3 -I experiments/evaluation/p16/run.py all --manifest experiments/manifests/p16-offline-eval.json --run-id <RUN_ID> --scratch <SCRATCH>/stage --sbt-summary
  <SCRATCH>/sbt-summary.json --regen <SCRATCH>/regen.json

  - **<KEY_FILE>**: the absolute path of your data-root redaction key, which only you know. I did not look for it or open it. It must have mode 600 and sit outside the repository, or the run refuses.
  - **<SCRATCH>**: the same absolute directory, outside the repository, that steps 2-4 used. I will report it after I run those steps. It must already contain build/, sbt-summary.json and regen.json from those
  steps, and it must not yet contain stage/ (the run creates stage/a, stage/b and stage/freeze).
  - **<RUN_ID>**: the UTC start time plus 6 lowercase hex characters, in the form YYYYMMDDTHHMMSSZ-xxxxxx, for example 20261130T101500Z-3f9a2c (any 6 hex characters). It must not already exist under
  experiments/results/raw/p16-offline-eval/ or experiments/results/derived/p16-offline-eval/. A wrongly formatted ID exits 2.

  Expected exit codes
  - **0, frozen**: both stages are byte-identical, every scan is clean, the files are written, and every group succeeded.
  - **1, not frozen**: nothing is written under experiments/results/ when a stage is missing index.json, the stages differ, or a stage scan or the pre-write scan finds something. The stage folders stay in
  <SCRATCH>/stage for inspection.
    - Exit 1 also follows a successful freeze when a group failed (its <group>-error.json is frozen with the results) or the post-write scan finds something.
  - **3, refused before staging**: the scratch directory is inside the repository, the run folders already exist, a manifest input checksum does not match, the key is missing or unusable, or no bucket literal was
  found in the prep dir.

  Files after a successful freeze
  - `experiments/results/raw/p16-offline-eval/<RUN_ID>/`: g1-entity-resolution.json, g1-per-row.csv, g2-graph.json, g3-retrieval.json, g4-answers.json, g5-performance.json, g5-measured.csv, g6-factory.json,
  g6-hand-check-sample.csv, g7-reproducibility.json, index.json, run-meta.json, determinism.json, scan.json, SHA256SUMS. A <group>-error.json appears only if that group failed.
  - `experiments/results/derived/p16-offline-eval/<RUN_ID>/`: tables.md and provenance.json, which lists the raw files by path and sha256.