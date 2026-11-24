STATUS: COMPLETE
OWNER: rag-engineer
WORK ORDER: Single repair cycle on the Anthropic HTTP 400 handling, per the human's decisions and the code-reviewer findings. The provider message is kept out of every public surface (LlmError.Rejected carries the known error type only) and logged at WARN only, after sanitize, then redact, then a 300-character cap. There is no echo filtering. The two item-4 tests are restored byte-for-byte to HEAD. The temperature removal and the determinism wording are kept. Findings m3 (strip format and bidi characters) and m4 (step order) are fixed. The docs and test names now state plainly that the logged message is provider-authored and may quote request content.
FILES CREATED: none
FILES MODIFIED (diff vs HEAD b57d634):
- /Users/mananpatel/CS441/scholarchain/modules/rag/src/main/scala/scholarchain/rag/llm/AnthropicMessagesClient.scala
- /Users/mananpatel/CS441/scholarchain/modules/rag/src/main/scala/scholarchain/rag/workflow/Llm.scala
- /Users/mananpatel/CS441/scholarchain/modules/rag/src/test/scala/scholarchain/rag/llm/AnthropicMessagesClientSuite.scala
- /Users/mananpatel/CS441/scholarchain/modules/rag/src/test/scala/scholarchain/rag/workflow/FixRound2Suite.scala
- Workflow.scala was restored to HEAD text: `git diff HEAD -- modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala` is empty. Its HEAD comment ("Fixed text only ... never the provider's or the parser's text") is accurate again.
COMMANDS RUN (repo root; only the runs on the final tree count):
- git show HEAD:<path> > <path> for FixRound2Suite.scala, AnthropicMessagesClientSuite.scala, Workflow.scala -> exit 0 (restore before re-applying changes)
- sbt -batch rag/Test/scalafmt rag/scalafmt "rag/testOnly scholarchain.rag.llm.* scholarchain.rag.workflow.FixRound2Suite" -> exit 0. Reformatted 1 file. 47 passed: AnthropicMessagesClientSuite 17, FixRound2Suite 15, LlmCredentialsSuite 10, FixRound3LlmSuite 5.
- sbt -batch rag/test -> exit 0, 465 passed, 0 failed
- sbt -batch services/test -> exit 0, 137 passed, 0 failed
- sbt -batch check (final tree) -> exit 0, 859 s. Per-project passed: 640, 153, 361, 428, 137, 239 (tests), 465 (rag), 71. 0 failed in every project.
- sbt -batch "tests/testOnly scholarchain.tests.services.ServicesAdversarialSuite" x3 on the final tree -> run 1 exit 1 (23/24, test 20 failed with the same WORKFLOW_FAILED message the Stop hook saw); run 2 exit 0 (24/24); run 3 exit 0 (24/24)
- git diff -U3 HEAD -- <the two test files> | grep -E "^(@@|-[^-])" -> the only removed lines are the two temperature lines. The other hunks are pure additions at @@ -199 (AnthropicMessagesClientSuite) and @@ -148 (FixRound2Suite), which start after the closing brace of each item-4 test.
- An earlier `sbt check` started mid-repair and finished with exit 0, but it compiled an intermediate tree, so it is not counted. A failing run on another intermediate tree was the Stop hook run the coordinator reported.
TEST RESULTS: rag 465/465, services 137/137. Final `sbt check` all projects 0 failed, including tests 239/239. ServicesAdversarialSuite in isolation: 1 failure in 3 runs on an unchanged tree (intermittent; see RISKS).
VALIDATION RESULTS:
- Restored item-4 tests: AnthropicMessagesClientSuite "item 4: only a known provider error type is kept; the message never is" and FixRound2Suite "item 4: provider error text never reaches the abstention or the LLM error" are byte-identical to HEAD. No diff hunk falls inside either body. Both pass unchanged against the new code; the default `warn` parameter means no compile change was needed.
- Must-hold check (d): `Rejected(status, AnthropicMessagesClient.errorType(reply.body))` holds the known type only, so `describe` (which feeds StructuredFailure.reasons) never holds the message. The logged text comes from a local value, `logged`. The public-detail tests cover e.summary, e.describe, the abstention detail, the answer, the WorkflowResponse JSON, and the audit.
ASSUMPTIONS:
- I did not run the new tests against the pre-repair code. Each one asserts something new that the pre-repair code would fail:
  - Rejected(400) holds the type only: pre-repair it held "type: message".
  - summary is fixed text: pre-repair it included the detail.
  - NUL and format characters are removed: pre-repair they became spaces or were kept.
  - A malformed body gives "unknown_error": pre-repair it gave the MalformedBadRequest text.
  - The workflow abstention detail is fixed: pre-repair it included the message.
- The test "HTTP 400: the provider's error type and message are logged at WARN, once" has a log-format assertion that matches the pre-repair format as well. That test fails pre-repair only on its Rejected(400, "invalid_request_error") assertion.
RISKS:
- Open item (human decision, out of scope): an LLM HTTP 400 still comes back as an HTTP 200 PLAN_INVALID abstention and does not trip the query breaker (modules/services, Jobs.scala:80). Owner: service-engineer. Not touched.
- The WARN log line holds provider-authored text. It may quote request content (the question or prompt). It is sanitized, the key and `sk-ant-` shapes are redacted, and it is capped at 300 characters, but it is not filtered for echoes (human decision). Logs must stay operator-only. The test "HTTP 400: a provider message quoting request content is logged (operator-only), not public" documents this.
- ServicesAdversarialSuite test 20 is intermittent: 1 of 3 isolated runs on the same final tree failed, and the full `sbt check` passed 239/239. My assessment is that rag does not cause it. The test drives services' JobExecutor with a `FixedRunner` that throws immediately, and with a scripted workflow. It never constructs AnthropicMessagesClient, so the new `warn` parameter and the 400 path do not run. LlmError.summary and describe are back to HEAD text. In the failure, the async POST returned `WORKFLOW_FAILED` with a jobId in `details`. That error is produced only in services `JobRuntime.runJob` (JobRuntime.scala:232) when the runner throws. This points to a race in which the instantly failing job finishes before the async submit response is built. That is service and test timing, not rag. Routed under BLOCKED-ON below for follow-up. It does not block this repair.
- Generation is no longer deterministic, because temperature is not sent (unchanged from the first round). A human dev smoke against the live API is still needed.
MANUAL ACTION REQUIRED: A human reviews and commits the diff. A human re-runs the dev smoke against the live Anthropic API to confirm planning succeeds without temperature and that the 400 WARN line looks right.
BLOCKED-ON OWNER: service-engineer (follow-up, not blocking this repair): the LLM 400 to 200 PLAN_INVALID mapping and the breaker not tripping (Jobs.scala:80). service-engineer and/or test-engineer (follow-up, not blocking): intermittent ServicesAdversarialSuite test 20 (async submit returns WORKFLOW_FAILED when the job fails immediately).
BLOCKED-ON EVIDENCE: Isolated runs of `sbt -batch "tests/testOnly scholarchain.tests.services.ServicesAdversarialSuite"` on an unchanged tree: run 1 exit 1, "Failed: Total 24, Failed 1" at ServicesAdversarialSuite.scala:324: "the async request returned no jobId: {"error":{...,"code":"WORKFLOW_FAILED",...,"details":{"jobId":"job_...07","queryId":"qry_...08"},"status":500}}". Run 2 exit 0 (24/24). Run 3 exit 0 (24/24). Final `sbt check` exit 0 with tests 239/239. Logs: /private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/7b2da904-aad3-4d08-bcf1-11b4a6855639/scratchpad/adv1.log, adv2.log, adv3.log, check4.log.
NEXT GATE: code-reviewer re-review of the repair diff, then the human-run dev smoke.

1. Task and scope: Repair of the 400 policy and the reviewer findings, all inside modules/rag. Declined and routed: the services 400 mapping and breaker behaviour (service-engineer), and the flaky test 20 (service-engineer or test-engineer). I made no edits under tests/, services/, docs/, or infra/.

2. Changes:
- AnthropicMessagesClient.scala:
  - `temperature` stays removed.
  - The class doc states that output is not deterministic (unchanged). The "Rejections" paragraph now says: the error carries the known type only; on a 400 the WARN line alone adds the provider message, sanitized, redacted, and capped; the adapter adds no request body, headers, or key; the message is provider-authored and may quote request content; the log is operator-only.
  - In `send`, `err = Rejected(status, errorType(body))`. For a 400, the local `logged` value is "<summary>: " + `badRequestLogDetail(body, Seq(key))`. For other statuses it is `err.describe`. Then `warn(s"$modelId: $logged")`.
  - `badRequestLogDetail` (renamed from badRequestDetail): sanitize, then redact (the key and `sk-ant-[A-Za-z0-9_-]+`), then bound to 300. A malformed or non-JSON body gives the fixed `MalformedBadRequest` with no body content. No echo filtering.
  - `errorType` doc restored to its HEAD meaning, plus a pointer to the log.
- Llm.scala:
  - The line-4 wording keeps the reproducibility correction.
  - `summary` and `describe` restored to HEAD.
  - `object LlmError` keeps `MaxDetailChars = 300` and `bounded`. `sanitize` now works on code points: whitespace and space separators become a space; other control characters and every `Character.FORMAT` character (U+200B, U+202E, U+FEFF, and supplementary ones) are removed; then spaces are collapsed and the ends trimmed.
  - m1: the StructuredFailure doc ("never holds model, provider or store text") is unchanged from HEAD and true again.
- AnthropicMessagesClientSuite.scala: temperature-absence assertion, plus these new tests:
  - WARN line content, logged once, and no retry on 400.
  - The public error (summary, describe) never holds the message; the log does.
  - Sanitize, then redact, then bound: NUL, tab, and newline; U+200B, U+202E, and U+FEFF built from code points so the source holds no invisible characters; `sk-ant-abc<NUL>def` is fully redacted (m4); ≤300 characters with "..."; no key, header names, or adapter-added request text.
  - Malformed and non-JSON bodies log the fixed text only, and an error with a type but no message logs the type only.
  - Documenting test: a provider message quoting request content appears in the log, sanitized and capped, and never in summary or describe.
  - summary ignores any Rejected detail.
- FixRound2Suite.scala: new workflow test "HTTP 400: the provider message reaches the WARN log only, never the public response". It asserts the message is absent from e.summary, e.describe, the abstention detail (exact fixed text), the answer, the WorkflowResponse JSON, and the audit (via assertNoSentinel plus the message text). The log holds "invalid_request_error: <message>" and not the key.
- I removed the echo filtering I had added mid-repair (EchoWindowChars, EchoWithheld, and its test), per the human's decision.

3. Evaluation: retrieval and prompts are unchanged, so no prompt version changed. The offline CollaborationBenchmarkSuite gate inside rag/test passed (465/465). Live groundedness: NOT RUN (no live calls allowed).

4. Evidence: see COMMANDS RUN. Logs are in /private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/7b2da904-aad3-4d08-bcf1-11b4a6855639/scratchpad/ (targeted3.log, rag-test3.log, services-test3.log, check4.log, adv1.log, adv2.log, adv3.log).

5. Gate result: PASS on the offline evaluation, rag/test, services/test, and the final `sbt check`. Live smoke NOT RUN.

6. Risks and escalations: provider text in the operator-only log may quote request content (accepted by the human). The services 400 mapping and breaker behaviour go to service-engineer. The intermittent adversarial test 20 goes to service-engineer or test-engineer.
