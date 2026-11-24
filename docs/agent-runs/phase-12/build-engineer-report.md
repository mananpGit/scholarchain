STATUS: COMPLETE
  OWNER: build-engineer
  WORK ORDER: Phase 12 follow-up, pre-approved by the human, local file changes only. Make `sbt dockerLocal` also tag the services image with the full Git SHA of HEAD, add the OCI revision and version labels, keep the `:<version>` tag, decide how a dirty tree is handled, and optionally add a target-platform setting. Never push, log in or build against a registry. Gate: `sbt check`.
  FILES CREATED: none
  FILES MODIFIED:
    - project/Packaging.scala
    - build.sbt
    - packaging/services/Dockerfile, header comment only
  COMMANDS RUN:
    - `sbt -Dsbt.server.autostart=false -batch check`: exit 1, scalafmtSbtCheck reported Packaging.scala not formatted.
    - `sbt -Dsbt.server.autostart=false -batch scalafmtSbt`: exit 0.
    - `sbt -Dsbt.server.autostart=false -batch check`: exit 0, 801 s.
    - `sbt -Dsbt.server.autostart=false -batch dockerLocal`: exit 1, the Docker daemon is not running.
    - Read-only: git rev-parse, git status, git diff, grep, sed -n.
  TEST RESULTS: The final `sbt check` passed with exit 0 in 801 s. Per-project Test totals: 640, 153, 428, 71, 458, 239, 137 and 361 passed, 0 failed, 0 errors. markTestRun reported "all tests passed". Log: /private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/4e2d797a-a6fd-4882-ab7e-1cd8e5f47f9a/scratchpad/check2.log
    - Line 21: "checkDockerPlanSelfTest: clean trees get version and SHA tags; dirty trees get no SHA tag and a <sha>-dirty revision label; platform values are validated".
    - Lines 2464-2471: the "Passed: Total ..." lines.
    - Line 2472: "markTestRun: all tests passed".
    - Final line: "[success] Total time: 801 s".
  VALIDATION RESULTS:
    - The new `checkDockerPlanSelfTest` step passed inside `check`, as did scalafmtSbtCheck, scalafmtCheckAll, checkVersionLedger, checkImagePins and checkModuleBoundaries.
    - `sbt dockerLocal` was NOT verified end to end. Log: /private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/4e2d797a-a6fd-4882-ab7e-1cd8e5f47f9a/scratchpad/docker.log. On a dirty tree at HEAD b6f35cef433a480bd55048f1114d5e9f97a16026 it printed the dirty warning and the expected `docker build --pull=false --build-arg JAVA_RUNTIME_IMAGE=... --label org.opencontainers.image.revision=<sha>-dirty --label org.opencontainers.image.version=0.1.0 --label scholarchain.git.dirty=true --tag scholarchain-scholarchain-services:0.1.0 <context>` command, then failed to connect to the Docker API. No image was built.
    - code-reviewer review 3 verified the dockerPlan logic and the self-test wiring by reading (build.sbt:474-483, 543). That they run and pass was UNVERIFIED by the reviewer. Review 4 checked the label keys and values against deploy.sh's provenance check (Packaging.scala:167-184) and found them matching.
  ASSUMPTIONS:
    - "Dirty" means `git status --porcelain` is not empty, including untracked files that are not ignored, the same test deploy.sh uses.
    - The platform property is named `scholarchain.docker.platform`, following the existing `scholarchain.it.*` names.
  RISKS:
    - The image build was never run, because Docker Desktop was not running.
    - Passing `--platform` for a foreign architecture needs BuildKit or QEMU on the host.
    - A dirty-tree build moves the local `:0.1.0` tag to the dirty image.
    - When docker build fails the task prints a stack trace, the existing `sys.error` behaviour; cosmetic.
  MANUAL ACTION REQUIRED: Start Docker and run `sbt dockerLocal` once on a clean tree. Confirm with `docker image ls scholarchain-scholarchain-services` that both `:0.1.0` and `:<sha>` exist, and with `docker image inspect` that the labels are present.
  BLOCKED-ON OWNER: none
  BLOCKED-ON EVIDENCE: N/A
  NEXT GATE: code-reviewer review of the diff, done in reviews 3 and 4, then a human-run `sbt dockerLocal` with Docker running.

## 1. Changes

- project/Packaging.scala
  - New pure helpers: `GitState`, `DockerPlan`, `requestedPlatform`, `dockerPlan`, `dockerBuildCommand` and `gitState`. `gitState` runs `git rev-parse --verify HEAD` and `git --no-optional-locks status --porcelain`, and fails the task if git or HEAD is unavailable or the SHA is not 40 lowercase hex characters.
  - New `dockerPlanSelfTest()` with planted cases: tags and labels for clean and dirty trees; rejection of a short, empty or uppercase SHA; platform default, blank, valid, invalid and injection-like values; `--platform` passed only when set; no `--push` or `--output`; the build context as the last argument.
  - `dockerBuildLocal` builds with `--pull=false`, an optional `--platform`, the `JAVA_RUNTIME_IMAGE` build arg, and `--label` and `--tag` per entry. It warns on a dirty tree. No push, no login, no registry name.
- build.sbt
  - New task key `checkDockerPlanSelfTest`, added to `checkSteps` after `checkImagePins`.
  - Header documents the `scholarchain.docker.platform` property and the two git commands.
- packaging/services/Dockerfile
  - Header comment only. The pinned base, UID and GID 10001 and the no-secrets content are unchanged.

## 2. Resulting behaviour

- Clean tree: tags `scholarchain-scholarchain-services:0.1.0` and `scholarchain-scholarchain-services:<40-char sha>`; labels `org.opencontainers.image.revision=<sha>`, `org.opencontainers.image.version=0.1.0`, `scholarchain.git.dirty=false`.
- Dirty tree: tag `:0.1.0` only; labels `org.opencontainers.image.revision=<sha>-dirty` and `scholarchain.git.dirty=true`.
- Platform: the host by default. For Fargate ARM64 from any host: `sbt -Dscholarchain.docker.platform=linux/arm64 dockerLocal`. Only linux/amd64 and linux/arm64 are accepted.
- Dirty-tree decision: refuse the SHA tag rather than tag `<sha>-dirty`, so the only image named `:<sha>` is built from exactly that commit; the `<sha>-dirty` label still records where a dirty build came from.

## 3. Module graph

No module edges changed. `checkModuleBoundaries` passed in `check`.

## 4. Follow-ups handed to infra-engineer, and what happened

| Suggestion | Outcome reported later |
| --- | --- |
| deploy.sh default to `scholarchain-scholarchain-services:$SHA` | Adopted in infra-engineer pass 6. |
| deploy.sh checks `org.opencontainers.image.revision` equals `$SHA` | Adopted in pass 6 as the `provenance-check` step, which also requires `scholarchain.git.dirty=false`. |
| Pass `-Dscholarchain.docker.platform=linux/arm64` to sbt | Not reported as adopted. deploy.sh checks that the image architecture matches the task. |
| Update the `cpu_architecture` comment in variables.tf | Not reported as done. |

## 5. Evidence status

`sbt check` was run once by build-engineer, on the tree as it was during that run. No Scala, build or packaging file was changed by any agent after it, as reported. No later `sbt check` run on the final tree is recorded in this session.
