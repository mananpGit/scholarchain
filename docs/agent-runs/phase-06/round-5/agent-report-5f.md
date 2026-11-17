# Phase 6 Round 5f: report

  Tags: [V] verified by the orchestrator against a file or command output (method given); [R] reported by spark-engineer and not confirmed from a file by the orchestrator, so read every [R] as [?]; [I] inferred;
  [?] not confirmable from a file.

  ## OUTPUTS
  - The jar is unchanged: sha256 `0df545cfeda9c7c5f8d16428a831380fea1d4527fb9868994294940350eadcbb`, last written 2026-11-15 11:56:43 CST [V: shasum, stat]. Spark-engineer hashed it at the start and end of the
  round with the same result [R].
  - Files changed this round:
    - `modules/spark/PHASE6-EMR-RUNBOOK.md`: 785 lines [V: wc]
    - `modules/spark/PHASE6-ROUND4-SCHEMAS.md`: 552 lines [V]
    - `modules/spark/target/phase-06/final-jar-smoke/commands-and-exit-codes.txt`: appended, now 78 lines [V] (79 lines by the reviewer's count, including a trailing line [?])
  - Evidence of record unchanged: `final/`, export of record `final/round-4/export/`.

  STATUS: COMPLETE. One deviation from the work order's wording, in item 5 (m-d), was accepted by the user [?: acceptance inferred from the user's next work order, which states the rule as restart from round-1].

  OWNER: spark-engineer.

  WORK ORDER: Round 5f: runbook and doc fixes M1 and m-a to m-f from the final confirmation review, a scan of the whole runbook (item 8), and recording the user's smoke test. Wording and command text only; no code
  change (not even comments), no jar rebuild, no core edits, no docs/agent-runs/ writes, no AWS calls, no sbt clean.

  FILES CREATED: none.

  FILES MODIFIED: the three files in OUTPUTS. `git status --short` [V] is otherwise unchanged: the two doc-only core edits, the untracked spark paths, `?? modules/spark/PHASE6-EMR-RUNBOOK.md` and
  `docs/agent-runs/phase-06/`. No source, test, core or build file changed [R]; the orchestrator's `find -newer jar` over modules/spark/src, modules/core/src, project/ and build.sbt found only sbt cache files
  under project/target/ [V].

  COMMANDS RUN:
  - spark-engineer [R], read-only except the appended log and the two doc edits:
    - jar `shasum` at 15:33:50 CST and 21:39:15Z;
    - jq, grep, wc, sed and stat on the smoke files and the runner sources;
    - `sbt -batch checkVersionLedger` at 21:39:08Z: exit 0, 211 files clean.
    - Blocked by the fence (did not run): `awk`, a `$(...)` substitution, `time`.
    - An aws-docs search returned 403 (a documentation lookup, not an AWS API call).
  - Orchestrator [V]:
    - `shasum` of the jar; `stat` of the jar; `find … -newer` the jar; `git status --short`;
    - grep of the runbook for `$SUBMIT`, `a01`, `a02` and `SUBMIT[@]`;
    - read of runbook lines 244-343;
    - `wc -l` on the three files.
    - One attempt, `git -C …`, was blocked by the fence and rerun without `-C`.

  TEST RESULTS:
  - No tests run (no code changed). checkVersionLedger passed [R].
  - The last full `sbt check` (Round 5e, 1,314 tests, 0 failed) still applies: nothing under src/ changed since [V: find -newer].

  VALIDATION RESULTS:
  - M1 fixed [V: runbook lines 257-299 read]:
    - Section 3.5 builds `SUBMIT=( … )` as a bash array; `--driver-java-options "$DRV_OPTS"` is one quoted element.
    - All five round blocks run `"${SUBMIT[@]}" --class … "$JAR"` with every URI quoted.
    - A note says the commands are for bash on the EMR primary node.
    - `printf '%q ' "${SUBMIT[@]}"; echo` prints the prefix as bash parsed it.
    - No `$SUBMIT` remains; 7 uses of `SUBMIT[@]` (5 blocks, the printf line, one mention in text) [V: grep].
  - m-a fixed [V]: `--conf "spark.executor.extraJavaOptions=$EXE_OPTS"` is in the array. The block reads `/etc/spark/conf/spark-defaults.conf` first and appends the `-D` flags to any EMR default for the driver or
  executor key. Deviation: the variables `$DRV_OPTS` / `$EXE_OPTS` are used instead of the literal string, so the append needs no hand edit; with no EMR default each equals the literal string.
  - m-b done [R; key figures V by the orchestrator in the confirmation review: run ID, config hash, FAIL count, EQUAL count, tablesDifferent]:
    - Runbook section 0.1 and section 9 record the user's smoke test as passed: run on 2026-11-15 in the VS Code terminal [?]; run ID run:18ca9f7e08237412eb2e9e8f28b5fcb7, status COMPLETE; config hash
  sha256:2914273c330378c1026727ab048f74fa9ed398e58907814941bf34b1043a55c3 and run ID equal to final/round-4; 0 FAIL lines; 344 hard checks pass; compare log tablesDifferent=0 with 73 EQUAL lines, 735 s, completed
  15:20:39 CST; scalaLibraryRuntime 2.13.18; master local[8].
    - Smoke log lines 24-78: a block headed "recorded by spark-engineer from the human's artifacts, not run by any agent", with the java command and compare command, start and end times (Spark run 20:56:24Z to
  21:04:38Z, Uptime 493,401 ms; compare first timestamp 21:08:26Z, end 21:20:39Z), a statement that the user's shell exit codes were NOT CAPTURED, and the intermediate files extcp-lines.txt (212 lines) and
  provided-lines.txt (203 lines). It also notes `sbt-export.txt` left in final-jar-smoke/.
  - m-c fixed [V]: the only `a01` left is the single setter `A=a01` (line 265) and the example in text (line 68). Section 6.1 and 6.3 use `$A`; section 6.1 has a `: "${A:?…}"` guard; the 6.3 `put-object` gained
  `--bucket` and `--region`.
  - m-d fixed with a deviation [R]:
    - After any failed round the chain restarts at round-1 under a new attempt token; the work order said "from the failed round's predecessor onwards". Reason given: every round from round-2 on reads round-1, so
  reading only the new token always needs round-1 under it; the two rules agree only when round-1 or round-2 fails.
    - Per-round URI variables rejected: they still have a human pick an upstream URI under another token.
    - Code gap confirmed by the agent: round-2-flagged does not check which round-1 its previous round-2 used (Round2GraphAnalytics.scala:275-318).
    - The runbook states that a hand-edited URI paired with that run's own ID and sha256 would pass the identity checks.
    - Section 4.0 names downloaded manifests by attempt and round (`./$A-r1-manifest.json`), and says to unset old values and rebuild `SUBMIT` when the token changes.
  - m-e fixed [R; VERIFIED by the confirmation review]: schema doc lines 492-497 say `scalaLibraryLocal` reads `unknown` when scala-library loads from the fat jar (RunVersions.scala:16-19 pattern); the smoke
  manifest line 54 shows it.
  - m-f fixed [R; VERIFIED by the confirmation review]: schema doc lines 447-453 and 473 mark the shuffle and spill tables as the superseded round-4-final's and point to runbook sections 7 and 3.3.
  - Item 8 scan, found and fixed [R]:
    - unquoted `$R` region variable in section 2 (zsh would pass one bad argument): region written out in each command;
    - `shasum` became `sha256sum` on the primary node;
    - unquoted `$B`, `$JAR` and `$COMMIT` quoted;
    - `put-object` missing `--bucket` and `--region`;
    - event-log copy needs `--recursive` when the log is a directory;
    - note that `SUBMIT` fixes `$A` when built and must be rebuilt for a new attempt.
    - Left unchanged on purpose: unquoted `$F` and `$PWD` in section 9 (the command of record; the path has no spaces).

  ASSUMPTIONS [R]:
  - The EMR primary node's login shell is bash and `jq` is installed (marked UNTESTED).
  - Whether EMR sets `spark.{driver,executor}.extraJavaOptions` is unknown (the docs lookup failed).
  - The exact commands the user typed for smoke steps 1-3 are unknown; the files are under final-jar-smoke/, not the working directory.

  RISKS (at the time):
  - Nobody had executed the new section 3.5 block in bash; the fence blocks `bash -n`. (Stage B later ran all five rounds with exit 0 [?: user's terminal output for Rounds 1, 2, 2-flagged; .exit files for Rounds
  3, 4].)
  - Under the retry rule a failure in round-4 reruns the whole chain (about 44 minutes of local-equivalent compute plus cluster time).
  - Round-2-flagged does not check which round-1 its previous round-2 used; the no-hand-edit rule is the only protection.

  MANUAL ACTION REQUIRED (at the time):
  1. Accept or reject the item 5 deviation.
  2. Review the diffs of the two .md files and the new smoke-log block.
  3. On the cluster, run section 3.5 in bash and check the printf output before the round-1 canary.
  4. The scala-library pin decision and the single commit.

  BLOCKED-ON OWNER: storage-engineer (loader formats). docs/agent-runs/ has no owner.

  BLOCKED-ON EVIDENCE: none for this round.

  NEXT GATE: narrow confirmation review, then the commit, then the Stage B canary.

  NOT VERIFIED BY THE ORCHESTRATOR:
  - Runbook lines outside 244-343 beyond the grep (later read in full by the confirmation review).
  - That the section 3.5 block runs in bash.
  - Every EMR-specific claim.

  ## Narrow confirmation review (code-reviewer, read-only)

  Verdict: APPROVE. No blocker or major open.
  - M1 fixed: SUBMIT array at runbook:280-293; round blocks at 371-377 (round-1), 401-406 (round-2), 426-433 (round-2-flagged), 452-457 (round-3), 478-485 (round-4), all with `"${SUBMIT[@]}"` and quoted URIs;
  upstream variables correct per round; every flag matches final/<round>/commands-and-exit-codes.txt apart from `--master` and the URIs.
  - m-a to m-f fixed, with file:line evidence (runbook:291-292, :201; runbook:38-54 and :700-731 plus smoke log 25-78; runbook:68 and :265 only for `a01`; schema doc 492-497; schema doc 447-453 and 473).
  - No code changed: jar hash unchanged and no source newer than the jar [V by the orchestrator].
  - Smoke-log entry honest about missing exit codes (lines 29, 37, 71) and matches full-run-1.log, compare-with-final-round-4.log and the smoke run-manifest.json; 212 - 9 = 203 for the classpath files.
  - Section 3.5 valid bash 5; no line would fail. Without `set -e`, a missing defaults file or no matching key leaves the defaults empty and uses JOPTS alone; the sed handles "key value", "key=value" and "key:
  value"; quoted values pass through as one argument. Section 4.0, 6.1 (also zsh) and 6.3 valid.
  - Retry rule consistent at runbook sections 1 (68-82), the single `A=` line (265), section 4 intro (314-316), section 4.0 (320-321, 336-340) and section 5 (528-533).
  - New minors (spark-engineer), decision not recorded [?]:
    - minor-1 runbook:541, 544: "The first line stops if A is unset" overstates it in pasted bash; harmless (empty prefix syncs nothing).
    - minor-2 runbook:325-331: no non-empty check on R1_ID / R1_SHA; fails safe.
    - minor-3 runbook:630-631, 675-677: the failure notes do not point back to the retry rule.
    - minor-4 smoke log line 67: "exitCode 0" is Spark's stop code, not the shell's; correctly qualified at lines 29 and 37.
  - Risks: EMR settings untested at review time; a missing spark-defaults.conf silently drops EMR JVM options; the smoke test proves Round 4 equivalence only.

