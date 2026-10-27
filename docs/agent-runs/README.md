# Agent-run evidence (docs/agent-runs/)

This directory records what each project phase's agent runs did, as verifiable evidence for human review.

## Ownership

`docs/agent-runs/**` is owned by the **Human Architect**. It is human-owned evidence.

- No agent owns this directory or writes to it. That includes factory-engineer, documentation-engineer, and the orchestrator (the main session).
- Agents may only read it.
- The human creates every entry, either by writing it directly or by copying an agent's final report into it verbatim.

## Layout

There is one directory per phase, `docs/agent-runs/phase-<NN>/`, where `<NN>` is the two-digit phase number (for example `phase-00`, `phase-01`). Each phase directory contains these four files:

| File | Purpose |
| --- | --- |
| `prompt.md` | The prompt issued for the phase, recorded as it was issued. This includes any human input supplied with it, such as a ratification statement or the authority matrix text. |
| `agent-report.md` | The report the phase's run returned to the human. Where possible, this is the agent's final report copied verbatim. If the entry is the orchestrator's relay or summary of that report instead, the entry says so. |
| `commit.txt` | The git commit hash that records the phase's accepted result, for example `Commit Hash: <full sha>`. It stays empty until the phase is committed. |
| `human-gate.md` | The Human Architect's own review notes for the phase: what was checked, any manual changes, and the gate decision (for example accepted). It stays empty until the human records the gate. |

An empty file means that step has not happened yet. It does not mean the step passed.

## Agent report entries

Every agent report entry in `agent-report.md` starts with the universal report contract header. It uses exactly these labels, in this order, and every field is filled. A field with nothing to report says `none` or `N/A`; no field is left out.

```text
STATUS: COMPLETE | BLOCKED-ON | FAILED
OWNER:
WORK ORDER:
FILES CREATED:
FILES MODIFIED:
COMMANDS RUN:
TEST RESULTS:
VALIDATION RESULTS:
ASSUMPTIONS:
RISKS:
MANUAL ACTION REQUIRED:
BLOCKED-ON OWNER:
BLOCKED-ON EVIDENCE:
NEXT GATE:
```

The agent's role-specific fields follow the header. These are defined in that agent's file under `.claude/agents/` and in the common report contract in `docs/agents.md` section 8. They add detail to the header and never replace any field in it.

## What is never stored

- Hidden model reasoning is never stored. That includes chain of thought, internal deliberation, and scratch reasoning. Evidence is limited to observable artefacts: prompts as issued, tool calls and their outputs, diffs, files, and the agent's final report.
- Secrets, credentials, `.env` contents, tokens, and account-identifying values beyond what the report needs are never stored. Redact them as `[REDACTED]`.

## Rules

- Entries are append-only. Corrections are new entries that reference the earlier one.
- Every quantitative claim points to a file path or command output in the same entry.
- No entry contains hidden reasoning (see above).
- No entry contains secrets (see above).
