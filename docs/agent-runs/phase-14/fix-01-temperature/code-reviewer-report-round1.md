STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Read-only review of the uncommitted rag-engineer diff, five files under modules/rag. The change stops sending `temperature` and puts the provider's HTTP 400 error type and message into the logged error and the abstention detail.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (no shell). I used only Read, Grep and Glob on the local tree.
TEST RESULTS: Tests were not run by the reviewer. I read the logs rag-engineer cited. /private/tmp/claude-501/-Users-mananpatel-CS441-scholarchain/7b2da904-aad3-4d08-bcf1-11b4a6855639/scratchpad/rag-test.log:118 says "Passed: Total 463, Failed 0". services-test.log:57 says "Passed: Total 137, Failed 0". check.log:34-36 shows a scalafmt failure on 2 rag files. check2.log:2463-2472 shows every suite passing (rag 463, services 137) and "[success] Total time: 890 s". I cannot see exit codes, and I cannot prove the logs match the final tree byte for byte.
VALIDATION RESULTS: The code was checked by reading it, with Grep for temperature and determinism claims. No live call and no AWS access.
ASSUMPTIONS: The work order's "at most 300 characters" means the part taken from the provider (type plus message). Fixed prefixes added by the client and the workflow are not counted.
RISKS: Since fix round 2 item 4, the user-facing answer text and abstention.detail held only fixed text. They now carry up to 300 characters of provider text. It is redacted only for the API key and for text shaped like `sk-ant-`. It is not screened for an echo of the request, and it skips the UntrustedText and DisplayPolicy screens. Separately, and already true before this change, a 400 from a config fault on every call is classified as PLAN_INVALID, a 200 content abstention, so it never counts against the query breaker.
MANUAL ACTION REQUIRED: This is a security-relevant change: provider free text now reaches user-facing output. Under docs/agents.md section 4, a human must approve it before merge. The human stages and commits.
BLOCKED-ON OWNER: N/A
BLOCKED-ON EVIDENCE: N/A
NEXT GATE: rag-engineer fixes M1 and M2 (minors optional), then sbt check on the final tree, then human security sign-off and commit.

1. Scope reviewed
Uncommitted working tree on top of HEAD b57d634 (main):
- /Users/mananpatel/CS441/scholarchain/modules/rag/src/main/scala/scholarchain/rag/llm/AnthropicMessagesClient.scala
- /Users/mananpatel/CS441/scholarchain/modules/rag/src/main/scala/scholarchain/rag/workflow/Llm.scala
- /Users/mananpatel/CS441/scholarchain/modules/rag/src/main/scala/scholarchain/rag/workflow/Workflow.scala
- /Users/mananpatel/CS441/scholarchain/modules/rag/src/test/scala/scholarchain/rag/llm/AnthropicMessagesClientSuite.scala
- /Users/mananpatel/CS441/scholarchain/modules/rag/src/test/scala/scholarchain/rag/workflow/FixRound2Suite.scala

I also traced the change into services: Jobs.scala and DisplayPolicy.scala under /Users/mananpatel/CS441/scholarchain/modules/services/src/main/scala/scholarchain/services/app/.

2. Verdict: REQUEST CHANGES. None of the findings is blocking. The temperature fix itself is correct. Fix M1 and M2 before merge, and get the human security sign-off.

3. Findings

M1 (major, security-relevant, not blocking). Owner: rag-engineer.
- Where: AnthropicMessagesClient.scala:278 and :467-487, with Llm.scala:46-49. The docs promise "The request body, the headers and the key are never part of the detail" and "never the request body, headers or key".
- Problem: the code guarantees only that the adapter adds none of these. Whatever text the provider writes in `error.message` passes through, apart from the key and `sk-ant-` redaction.
- Failure scenario: a 400 whose message quotes part of the input, such as a validation error that names an offending value or a content fragment. Quoted fenced dataset evidence from the synthesis system prompt, or the system prompt itself, would then appear:
  - in `abstention.detail` (Workflow.scala:527 and :631);
  - in the user-facing `answer`, through `abstentionText` and `Text.clean(detail, 400)` at Workflow.scala:978;
  - and services would serve it unchanged. DisplayPolicy.workflowResponse (DisplayPolicy.scala:228-230) screens only `abstention.resolutions`, and Outcomes.classify (Jobs.scala:80) returns PLAN_INVALID and SYNTHESIS_INVALID as 200 answers.
  Dataset text placed there skips the UntrustedText name and instruction checks and the excerpt fence that fix round 5 added.
- Fix, either:
  (a) inside `send`, the request body is in hand. Drop the message, falling back to the type only, when it shares a substring of a fixed length (for example 24 characters) with `requestBody(r)`; or
  (b) at minimum, narrow the docs to state the real guarantee (the adapter adds no request text; the provider's text is passed through after key redaction) and have the human accept that risk explicitly.

M2 (major, test adequacy, not blocking). Owner: rag-engineer.
- Where: AnthropicMessagesClientSuite.scala:255-263 and FixRound2Suite.scala:171-174.
- Problem: the "never holds the request" assertions cannot fail as written. The canned provider message never contains request text, so the asserted absence is true by construction. They do not test the property the docs claim.
- Fix:
  - If (a) is taken, add a test where the 400 message echoes the system or user marker and assert it is dropped.
  - If (b) is taken, rename the assertions so they do not claim to cover echoes.

m1 (minor). Owner: rag-engineer.
- Where: Llm.scala:195-198 (StructuredFailure doc).
- Problem: it still says `summary` "never holds model, provider or store text". It now holds provider text for a 400 (StructuredOutput.call at Llm.scala:288 passes `e.summary`).
- FixRound2Suite.scala:43 has the same stale header ("no ... provider text in answers or abstentions").
- Scenario: a future reviewer relies on the contract comment and widens where `summary` is shown.

m2 (minor). Owner: rag-engineer.
- Where: Llm.scala:55-58.
- Problem: `summary` exposes the detail of any `Rejected(400, d)` from any LlmClient. Key redaction exists only inside the Anthropic adapter (AnthropicMessagesClient.scala:483-484).
- Scenario: a second LlmClient, or a ScriptedLlmClient in a benchmark, that builds `Rejected(400, rawText)` would show unredacted text to users.
- Fix: apply the `sk-ant-` redaction in `LlmError.summary` as well, or document that a 400 detail must already be redacted.

m3 (minor). Owner: rag-engineer.
- Where: Llm.scala:77-82 (`sanitize`).
- Problem: it replaces only ISO control characters and whitespace. Unicode format characters survive: U+202E bidi override, U+200B, U+FEFF.
- Scenario: a provider message with a bidi override reorders the displayed abstention text. Elsewhere the codebase refuses format characters for names (Workflow.scala:956-958).

m4 (minor, ordering). Owner: rag-engineer.
- Where: AnthropicMessagesClient.scala:483-484.
- Problem: redaction runs before `sanitize`. A key echoed with an embedded control character (`sk-ant-abc\u0000def`) has only its first part redacted. The `def` tail survives as plain text after sanitize turns the control character into a space.
- This is low likelihood, and the fix is cheap: sanitize, then redact, then bound.

Note (not a defect):
- `LlmError.describe` at Llm.scala:67-68 bounds the detail again for every status. That is harmless, since non-400 details are type names.
- Bounding is applied idempotently in three places. Lengths are consistent: the detail is at most 300; `summary` is at most 38 + 300; the abstention detail is about 34 + 338; the answer is capped at 400 by Text.clean.

4. Verification
- Temperature is gone from the request body. VERIFIED: AnthropicMessagesClient.scala:299-307 builds only model, max_tokens, system and messages. Test asserts absence at AnthropicMessagesClientSuite.scala:49.
- No other "temperature" in modules/rag/src, modules/services/src, docs/ (excluding agent-runs), or README. VERIFIED by Grep. The only hits are the new doc text, tests, and dataset sample titles.
- No remaining claim that determinism depends on temperature. VERIFIED by Grep for sampling, reproducib and determinis. The remaining "deterministic" hits cover graph evidence, chunking, templates, the verifier and offline embedders, none of which depend on the LLM. Llm.scala:3-6 and AnthropicMessagesClient.scala:264-271 now say output is not guaranteed deterministic.
- 400 detail path, end to end. VERIFIED by reading:
  - `send` builds `Rejected(400, badRequestDetail(...))` at AnthropicMessagesClient.scala:417-423;
  - `StructuredOutput.call` sets `summary = e.summary` (Llm.scala:288);
  - the workflow places it in the plan abstention (Workflow.scala:527) and the synthesis abstention (Workflow.scala:631);
  - it then reaches `Abstention.toJson` "detail" (Workflow.scala:47-52) and the answer through Workflow.scala:978;
  - services passes it through unscreened (DisplayPolicy.scala:228-230; Jobs.scala:80 returns 200).
  - The audit stores only abstentionReason (Audit.scala:59, 93, 135), so the provider text does not reach the audit.
- The detail is at most 300 characters and ends in "..." when cut, with no lone high surrogate. VERIFIED: Llm.scala:87-92, and tests at AnthropicMessagesClientSuite.scala:250-254 and FixRound2Suite.scala:186.
- A malformed or non-JSON 400 body gives a fixed text with no body content. VERIFIED: AnthropicMessagesClient.scala:468-472, and the test at :270-284.
- Unknown error types become unknown_error on every status. VERIFIED: :474-478 and :455-458, and the test at :201-204.
- The key and `sk-ant-` text are redacted. VERIFIED for whole tokens without control characters; m4 is the gap.
- A rejection is logged through `warn` with the model ID and `describe`. VERIFIED: :422 and :430. rag declares slf4j-api at build.sbt:323.
- Test counts and sbt check success. UNVERIFIED as to exit code and tree identity. Log contents were read as listed in TEST RESULTS.

5. Ownership and boundary audit
- All five paths are under modules/rag/**, which rag-engineer owns. No overlap.
- No new module edges: the only new import is org.slf4j, a library already declared for rag.
- No Terraform, scripts, other modules, or docs were changed, as the work order required.
- No secrets, .env reads, or real credentials. The test keys are placeholders (`test-placeholder-key`, `test-placeholder-llm-key`, `sk-ant-api03-AbC_d-9`, which is synthetic).
- Feature tests are present: the request has no temperature field; the 400 detail propagates to the error, summary and log, is sanitized, bounded and redacted, falls back to a fixed text for malformed bodies, and appears in the workflow abstention.
- Moving "item 4" from 400 to 403/404 (AnthropicMessagesClientSuite.scala:180-205, FixRound2Suite.scala:146-158) is a legitimate restatement, not a weakening. The work order deliberately changes the 400 contract. Every other status keeps the same exact-equality assertions plus the full `assertNoSentinel` check on the response JSON and audit. The new 400 behaviour has its own positive and negative tests. The real gap is M2: the new negative assertions do not test echoes.

6. Escalations for a human
- Security: fix round 2 item 4 deliberately kept provider text out of user-visible output. This change reverses that for HTTP 400. A human should explicitly accept that up to 300 characters of provider-authored text, redacted only for the key, can appear in `answer` and `abstention.detail` over the public API, or require M1(a).
- Outside this work order (owner: service-engineer): an LLM 400 abstention is classified as a 200 content answer and does not count against the breaker (Jobs.scala:80). A persistent provider-side config fault, like the temperature defect, therefore never trips the breaker.
