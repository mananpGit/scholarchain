STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Addendum to my review of the uncommitted rag-engineer diff (five files under modules/rag, HEAD b57d634). It re-sorts my findings under the human's new decision: an HTTP 400 is logged at WARN only, the public detail is the known type only, and the two "item 4" tests go back to HEAD exactly.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (no shell). I used only Read and Grep.
TEST RESULTS: Not run by me. The logs I read earlier cover the superseded diff, not the repair, so they give no evidence for the repaired tree.
VALIDATION RESULTS: Checked by reading the code. One extra Grep: `StructuredFailure.reasons` (which holds `LlmError.describe`) is not read by any main code in rag/workflow or services. So the 400 detail reaches public output only through `summary`. VERIFIED by Grep over modules/*/src/main.
ASSUMPTIONS: The repair keeps the provider message out of `LlmError.Rejected.detail` and only logs it.
RISKS: Prompt text that the provider echoes back can still land in WARN logs (log retention, CloudWatch readers). That risk is smaller than before because it is operator-only, but nothing filters it.
MANUAL ACTION REQUIRED: The human reviews the final diff and commits. Under the new decision the change is no longer a user-facing exposure, so the security escalation from my first report is withdrawn. The log-content risk above is the only remaining item for the human to accept.
BLOCKED-ON OWNER: N/A
BLOCKED-ON EVIDENCE: N/A
NEXT GATE: The repaired diff comes back for my final check, then `sbt check` on the final tree. My verdict on the current tree is unchanged (REQUEST CHANGES), now driven by the repair the human ordered and by the findings that still apply below.

1. Scope reviewed: same five files as my first report.

2. Verdict: REQUEST CHANGES, pending the repair. Nothing blocking. The temperature removal and the determinism wording are correct and should stay.

3. Findings, re-sorted

Superseded by the human's decision (no action beyond the repair itself):
- M1, public part: provider text in `abstention.detail`, the `answer` text and the services response (Workflow.scala:527, :631, :978; DisplayPolicy.scala:228-230). SUPERSEDED.
- m1: the StructuredFailure doc at Llm.scala:195-198 and the FixRound2Suite.scala:43 header were stale. Both become accurate again once `summary` is fixed text. SUPERSEDED. The repair must also revert the `summary` doc at Llm.scala:45-50.
- m2: `summary` exposing any client's 400 detail (Llm.scala:55-58). SUPERSEDED once `case Rejected(400, d)` is removed and `Rejected(s, _)` covers every status.
- My judgment that moving "item 4" to 403/404 was a legitimate restatement. SUPERSEDED: those tests are restored exactly to HEAD.

Still applies, all owned by rag-engineer:

- M1-residual (minor). AnthropicMessagesClient.scala:467-487 and doc :275-280. The message is logged after only key and `sk-ant-` redaction.
  - Scenario: a 400 that quotes part of the request (a system-prompt fragment or fenced dataset text) is written to the WARN log.
  - Fix:
    - Inside `send`, the request body is available. Drop the message, logging the type only, when it shares a substring of fixed length (for example 24 characters) with `requestBody(r)`.
    - Or state in the doc that provider text is logged as received after key redaction, and drop any claim that the request body is never logged.

- M2 (minor once retargeted). The tests asserting "no request text" in the log (AnthropicMessagesClientSuite.scala:255-263) pass by construction, because the canned provider message never contains the markers.
  - Fix: add a case whose 400 message echoes the system or user marker, then assert the outcome of whichever M1-residual option is chosen.

- m3 (minor). Llm.scala:77-82. `sanitize` does not strip Unicode format characters (U+202E, U+200B, U+FEFF).
  - Scenario: a bidi override in a provider message reorders a log line shown to an operator.
  - Fix: also replace characters whose `Character.getType` is FORMAT.

- m4 (minor). AnthropicMessagesClient.scala:483-484. Redaction runs before `sanitize`.
  - Scenario: a key echoed as `sk-ant-abc\u0000def` is redacted only up to the control character, so `def` (the rest of the key) reaches the log.
  - Fix: sanitize, then redact the key and `sk-ant-` text, then bound.

- New check for the repair (must hold):
  - `LlmError.Rejected(400, d)` must carry the known type only. `describe` feeds `StructuredFailure.reasons` (Llm.scala:285) as well as the log line, and a provider message in `d` would reappear the moment anything reads `reasons`.
  - Log from a local value, for example `warn(s"$model: HTTP 400: ${badRequestDetail(...)}")`, and build the `Rejected` with `errorType(body)`.
  - The new public-detail test should cover `e.summary` and `e.describe` as well as the abstention detail, the response JSON and the audit.

4. Verification (unchanged from my first report unless noted)
- Temperature removed: VERIFIED (AnthropicMessagesClient.scala:299-307; test at AnthropicMessagesClientSuite.scala:49).
- No remaining temperature-dependent determinism claim in modules/rag/src, modules/services/src, docs/ (excluding agent-runs) or README: VERIFIED by Grep.
- The bound is at most 300 characters with no lone high surrogate: VERIFIED (Llm.scala:87-92). It now applies to the logged text.
- The adapter itself puts no headers and no key in the log: VERIFIED (only the key is redacted, at :483; headers are never read into the detail). Request text echoed by the provider is NOT guarded (M1-residual).
- `reasons` is not read in public output: VERIFIED by Grep.
- Test counts for the repaired tree: UNVERIFIED.

5. Ownership and boundary audit: unchanged. All paths are owned by rag-engineer. No new module edges: slf4j-api is already declared for rag at build.sbt:323. No secrets, Terraform, scripts or other modules touched.

6. Escalations for a human: the user-facing exposure is withdrawn by the decision. The remaining question is whether provider-echoed prompt text in WARN logs is acceptable, or whether the substring filter in M1-residual should be required. Separately, and outside this diff (owner: service-engineer): an LLM 400 still produces a 200 PLAN_INVALID answer that does not count against the query breaker (Jobs.scala:80).
