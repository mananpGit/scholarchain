STATUS: COMPLETE
OWNER: rag-engineer
WORK ORDER: Stop sending `temperature` to the Anthropic Messages API. Correct the claims that LLM output is reproducible because temperature is 0. On HTTP 400, put the provider's sanitized error.type and error.message (at most 300 characters) into the logged error and into the workflow abstention detail. Add feature tests.
FILES CREATED: none
FILES MODIFIED:
- /Users/mananpatel/CS441/scholarchain/modules/rag/src/main/scala/scholarchain/rag/llm/AnthropicMessagesClient.scala
- /Users/mananpatel/CS441/scholarchain/modules/rag/src/main/scala/scholarchain/rag/workflow/Llm.scala
- /Users/mananpatel/CS441/scholarchain/modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala (comment only)
- /Users/mananpatel/CS441/scholarchain/modules/rag/src/test/scala/scholarchain/rag/llm/AnthropicMessagesClientSuite.scala
- /Users/mananpatel/CS441/scholarchain/modules/rag/src/test/scala/scholarchain/rag/workflow/FixRound2Suite.scala
COMMANDS RUN (all from the repo root):
- grep -rniE "temperature|determinis|reproducib" modules/rag/src -> exit 0
- sbt -batch "rag/testOnly scholarchain.rag.llm.* scholarchain.rag.workflow.FixRound2Suite" -> exit 0, 45 passed (AnthropicMessagesClientSuite 15, FixRound2Suite 15, LlmCredentialsSuite 10, FixRound3LlmSuite 5)
- sbt -batch rag/test -> exit 0, 463 passed, 0 failed
- sbt -batch services/test -> exit 0, 137 passed, 0 failed
- sbt -batch check (first run) -> exit 1: scalafmtCheck failed on the 2 rag test files I edited
- sbt -batch rag/Test/scalafmt rag/scalafmt -> exit 0, reformatted those 2 files
- sbt -batch check (second run) -> exit 0, 890 s. Per-project totals: 640, 361, 153, 239, 428, 71, 137, 463 passed, 0 failed. markTestRun wrote .last-test-run.
TEST RESULTS: rag 463/463, services 137/137. `sbt check` passes on the final tree, all modules 0 failed.
VALIDATION RESULTS: `sbt check` PASS (format check, compile, all tests). No AWS, Anthropic, or Voyage calls; only fake transports and in-memory secret sources were used.
ASSUMPTIONS:
- "Logged error" means a new slf4j WARN that the client emits on every non-200, non-retried rejection. Before this change rag did not log LLM errors. The message is `"<modelId>: " + LlmError.describe`. The logger is injectable as the constructor parameter `warn: String => Unit`, which defaults to slf4j.
- Only HTTP 400 carries the provider message. For other rejections (401, 403, 404, 413) the detail is still the known error type only, and the abstention detail is still the fixed "model request rejected with HTTP <s>". I kept this to stay within scope.
- error.type is still filtered to the documented `KnownErrorTypes`. Any other type becomes `unknown_error`, so a provider-chosen type string never reaches users.
- I did not run the new tests against the old code. They fail without the change for these reasons: the old code sent `"temperature": 0`, which the new absence assertion rejects. The old 400 detail was the bare type `invalid_request_error`, not `invalid_request_error: <message>`. `AnthropicMessagesClient.MalformedBadRequest` and `LlmError.MaxDetailChars` did not exist, so the new tests would not compile.
RISKS:
- Intentional policy change: fix round 2, item 4 used to keep the provider's free text out of the abstention detail. For HTTP 400 that text is now in the abstention detail, and so in the public WorkflowResponse JSON and the answer text. It is sanitized: the API key and any `sk-ant-` shaped text are redacted, control characters are removed, whitespace is collapsed, and it is cut to 300 characters. It is provider-authored text, though. If a provider echoed part of the prompt (the question or bundle text) in a 400 message, that fragment could appear in the detail. The request body as a whole is never put in the detail, and the tests confirm that markers from the system and user prompts do not leak in the tested case. Raise this in security review if user-facing details must stay fixed text.
- Changing an existing test: FixRound2Suite's "item 4: provider error text never reaches the abstention or the LLM error" asserted the old 400 behaviour, which the work order reverses. I rewrote it to cover the same "no provider text" guarantee using HTTP 403, and added a separate 400 test. AnthropicMessagesClientSuite's item-4 test was changed the same way: 403 and 404 keep the type only, and an unknown type on a 400 is still dropped. I did not weaken any guarantee beyond the explicit 400 change.
- Generation is no longer deterministic. Re-running the benchmark against the live model may give different drafts. Verification still gates every claim.
- Under test, slf4j-api has no provider in the rag test scope, so it prints a one-time NOP warning. This is harmless.
MANUAL ACTION REQUIRED: A human should re-run the dev smoke (live Anthropic) to confirm planning succeeds without temperature. Review and commit the diff.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of the diff (security-relevant: provider text in the user-facing abstention detail on 400), then the human-run dev smoke.

1. Task and scope: Fix the live-run defect in the Anthropic client: drop temperature, and surface the 400 error detail. Declined items: none needed. The determinism grep found only one temperature-dependent claim (Llm.scala line 4) besides the client doc. Claims about deterministic graph evidence, chunking, templates, the verifier, and offline embedders do not depend on temperature and were left alone. I found no docs/ claims and edited nothing outside modules/rag.

2. Changes:
- AnthropicMessagesClient.scala:
  - `requestBody` no longer sends "temperature".
  - The class doc now says no sampling parameter is sent, explains why (the dev-smoke 400), and states that output is not guaranteed deterministic. Reproducibility rests on the prompt template label, the model ID, and the audit.
  - On a 400, the detail comes from the new `badRequestDetail(body, secrets)`, which yields `"<knownType>: <sanitized message>"` of at most 300 characters. A non-JSON or malformed body, or one with no error object, gets the fixed `MalformedBadRequest` text with no body content at all.
  - Every rejection is logged through the new `warn` parameter. 401 still clears the cached key. No retry and no fallback model were added.
- Llm.scala:
  - Corrected the line-4 temperature claim.
  - New `object LlmError` with `MaxDetailChars = 300`, `sanitize`, and `bounded`. `bounded` cuts to 297 characters plus "..." and never leaves a lone surrogate.
  - `summary` for `Rejected(400, d)` now returns `"model request rejected with HTTP 400: " + bounded(sanitize(d))`. It re-bounds detail built outside the adapter.
  - `describe` bounds the detail too.
- Workflow.scala: updated the comment at the plan-abstention site. Path from client error to abstention: `AnthropicMessagesClient.send` returns `LlmError.Rejected(400, detail)`. `StructuredOutput.call` builds a `StructuredFailure` with `summary = e.summary`. `Workflow` then calls `abstain(PlanInvalid, "no valid plan after N attempt(s): " + f.summary)`. The synthesis stage uses the same `f.summary`.
- AnthropicMessagesClientSuite.scala:
  - Request test now asserts the "temperature" key is absent.
  - Item-4 test is restated for non-400 statuses.
  - New tests: (a) the provider's 400 type and message reach the error, summary, and log, and a 400 is not retried; (b) sanitizing, redacting the key and key-shaped text, the ≤300 bound and "...", and no system or user prompt marker, request body, header names, or key in the detail, summary, describe, or log; (c) non-JSON, empty, array, string-error, and missing-error bodies give the fixed detail with no body text, and an error with a type but no message keeps the type only; (d) `summary` re-bounds an externally built 400 detail.
- FixRound2Suite.scala: shared `rejectingClient` helper. The no-provider-text test now uses 403. New workflow-level test: the exact 400 abstention detail is "no valid plan after 1 attempt(s): model request rejected with HTTP 400: invalid_request_error: `temperature` is deprecated for this model.". It also checks that the request body and key are not in the detail, response JSON, or audit, and that a 5000-character message is cut to exactly 300 characters ending in "...".

3. Evaluation: dataset version N/A. This change does not touch retrieval or prompts, so no prompt version changed and retrieval metrics were not re-run separately. The offline CollaborationBenchmarkSuite gate inside rag/test passed (463/463), using scripted models that are unaffected by sampling settings. Live groundedness before and after: NOT RUN (no live calls allowed). Failure examples: none.

4. Evidence: rag/test exit 0 (463 passed); services/test exit 0 (137 passed); sbt check exit 1 before formatting, then exit 0 after. Logs are in /private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/7b2da904-aad3-4d08-bcf1-11b4a6855639/scratchpad/ (rag-test.log, services-test.log, check.log, check2.log).

5. Gate result: PASS on the offline evaluation and `sbt check`. The live retrieval and groundedness re-check was NOT RUN; a human dev smoke is pending.

6. Risks and escalations: putting provider text in user-facing 400 details is a security-relevant change and should get code-reviewer and human review. No escalation to other owners is needed.
