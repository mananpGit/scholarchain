 # Phase 4: agent fence assessment
  Status: human decision, 2026-11-02. The matching text in docs/agents.md section 6 is
  marked [proposed: am-3, pending human ratification] until am-3 is ratified.
  ## Assessment
  A text-scanning fence cannot be complete. agent-fence.sh and
  dangerous-command-guard.sh read a command as text before the shell runs it. The shell
  then quotes, expands, and resolves that text by its own rules, and the Bash tool runs
  zsh, while the fence's scanner was written for bash. Any form the scanner does not
  model can mean something different when it runs. Passing probes show only that the
  listed cases behave as written.
  ## Decision
  The fence is a guardrail against mistakes, not a security boundary.
  The backstops are:
  - code review
  - the human's git status and diff review after each phase
  - IAM, once AWS credentials exist
  ## Evidence from this phase
  Executed on the session's hooks, with harmless payloads:
  - $'...' quoting hid a following command from the fence.
  - bash -n +n ran code.
  - zsh =(...) and ${(e)X} ran code.
  - A hook that crashed or timed out let the tool run.
  Found by reading the code, passed the hooks' checks or was reported as passing, and
  later closed:
  - >&file wrote to any path with no check on the target.
  - datasets/\.\./infra/... passed after the '..' bypass had been reported closed.
  - docs/AGENTS.md got past the protection on docs/agents.md, because macOS filenames
    ignore case.
  Read from the code, then confirmed on a copy and closed in the final round:
  - brace and tilde expansion in write paths ({.,}./ and ~-/); real zsh expanded them
  - redirect targets checked against the wrong directory
  - curl -No; wget -qO was already denied from the root
  - sed --i, a widening introduced during this work
  - secret-read spellings cat .en{v,}, cat ~/.s?h/*, grep -r x ~/.s?h
  - G1: an apostrophe in a comment made the guard treat a following `cat .en?` as quoted text (guard-only gap; fence did not catch the form either)
  - G3: if awk failed, the guard checked no globs at all
  - K1: `cd -` and variables in cd arguments let a later rm hit the wrong directory

  Remaining bypasses print as KNOWN OPEN in validate-agents.sh --all (31 at this writing, e.g. cd hadoop core, cd ~-, cd +1, cd -1, sort -uo, sed {-i,...}).

  Sources: factory-engineer's audit and code-reviewer's review; not independently reproduced by the human.

  ## Limits accepted
  - Secret-read patterns: the three named spellings are closed, and the class is a
    documented limit. Only an OS-level or IAM control can close it.
  - Programs agents may run, such as sbt and owned python3 scripts, run arbitrary code
    by design.
  - How Claude Code treats a hook that never starts or is killed is untested. Assume
    the tool runs.
  - Hook crash and timeout behaviour was observed once by editing a hook in place. That
    method is now prohibited, so it cannot be re-checked and a later Claude Code version
    could change it unnoticed.
  ## Policy for this family
  One final round in Phase 4. Any further bypass is recorded as KNOWN OPEN, not chased.
