"""Group 6: the agentic software factory, by keyword counting over the git-tracked text files of
docs/agent-runs/** (read-only) and the subject lines of git log. All counts are APPROXIMATE.

Kept (human rule for the Phase 16 repair round), per phase and per agent:
  blocked_on      lines matching "STATUS: BLOCKED-ON"
  manual_actions  "MANUAL ACTION REQUIRED:" lines whose value is not none / N/A
  repair_files    repair-<n>.md, review-and-fixes.md and *repair-cycle*.md files
CUT (code review F2-F4; not reliable by keyword within the time box): first-pass acceptance,
reviewer findings by severity, and fence/guard refusal counts. The review formats differ per phase
(Final vs first verdict, "## Verdict" headings, high/medium/low, blocker/should-fix/nit,
MAJOR-R1), and most refusals are described in prose rather than quoted.
"""

from __future__ import annotations

import random
import re
import subprocess
from pathlib import Path
from typing import Any, Dict, List

import common as C

AGENTS = ["factory-engineer", "build-engineer", "domain-engineer", "dataset-engineer", "hadoop-engineer", "entity-resolution-engineer",
          "spark-engineer", "storage-engineer", "rag-engineer", "service-engineer", "test-engineer", "code-reviewer", "infra-engineer",
          "deploy-engineer", "experiment-engineer", "documentation-engineer", "incident-responder", "dependency-updater"]
TEXT_SUFFIXES = {".md", ".txt"}
MAX_BYTES = 2_000_000
BLOCKED = re.compile(r"STATUS:\s*BLOCKED-ON")
MANUAL = re.compile(r"^\s*MANUAL ACTION REQUIRED:\s*(.*)$")
REPAIR = re.compile(r"^(repair-\d+\.md|review-and-fixes\.md|.*repair-cycle.*\.md)$")
REWRITE = re.compile(r"\brewr(?:ite|ote|itten|iting)\b", re.I)
CUT = {
    "first_pass_acceptance": "CUT: the first review verdict cannot be found reliably by keyword (final verdicts precede round tables; '## Verdict' headings put the value on the next line)",
    "reviewer_findings_by_severity": "CUT: severity vocabularies differ by phase (MAJOR/MINOR, MAJOR-R1, high/medium/low/trivial, blocker/should-fix/nit) and rounds repeat labels",
    "refusal_counts": "CUT: quoted refusal strings are rare; most refusals are described in prose ('refused by the fence'), so exact-string counts would understate them",
}
LIMITS = [
    "Approximate: self-reported text, keyword counting; a line quoted twice counts twice, a manual action phrased differently is missed.",
    "Unrecoverable reports: several subagent reports were not recovered (Phase 15 open item 3: E-1, E-3, E-4, E-5, E-6 and several earlier ones), so counts are lower bounds.",
    "Per-agent attribution uses the file name or the OWNER: line; files without either are 'unattributed'.",
    "Only git-tracked files are read (git ls-files).",
]


def _agent(path: Path, text: str) -> str:
    stem = path.stem
    for a in sorted(AGENTS, key=len, reverse=True):
        if stem.startswith(a):
            return a
    m = re.search(r"^\s*OWNER:\s*`?([a-z-]+)`?", text, re.M)
    if m and m.group(1) in AGENTS:
        return m.group(1)
    return "unattributed"


def tracked_files(root: Path, repo: Path) -> List[Path]:
    root = Path(root).resolve()
    rel = root.relative_to(Path(repo).resolve()).as_posix()
    p = subprocess.run(["git", "-C", str(repo), "ls-files", "-z", "--", rel], capture_output=True, timeout=120)
    if p.returncode != 0:
        raise RuntimeError("git ls-files failed")
    out = []
    for x in sorted(s for s in p.stdout.decode("utf-8", "replace").split("\0") if s):
        f = Path(repo) / x
        if f.suffix in TEXT_SUFFIXES and f.is_file() and f.stat().st_size <= MAX_BYTES:
            out.append(f)
    return out


def run(runs_root: Path, repo: Path, seed: int, sample_size: int = 10, git: bool = True, files: List[Path] = None) -> Dict[str, Any]:
    root = Path(runs_root)
    files = files if files is not None else tracked_files(root, repo)
    per_phase: Dict[str, Dict[str, Any]] = {}
    per_agent: Dict[str, Dict[str, int]] = {}
    hits: List[Dict[str, Any]] = []
    rewrite_passages: List[Dict[str, Any]] = []
    for p in files:
        rel = p.resolve().relative_to(root.resolve())
        phase = rel.parts[0] if len(rel.parts) > 1 else "(root)"
        text = p.read_text(encoding="utf-8", errors="replace")
        agent = _agent(p, text)
        ph = per_phase.setdefault(phase, {"files": 0, "blocked_on": 0, "manual_actions": 0, "repair_files": 0})
        ag = per_agent.setdefault(agent, {"files": 0, "blocked_on": 0, "manual_actions": 0})
        ph["files"] += 1
        ag["files"] += 1
        label = C.label_path(p)
        if REPAIR.match(p.name):
            ph["repair_files"] += 1
            hits.append({"kind": "repair_file", "file": label, "line": 1})
        for i, line in enumerate(text.splitlines(), 1):
            if BLOCKED.search(line):
                ph["blocked_on"] += 1
                ag["blocked_on"] += 1
                hits.append({"kind": "blocked_on", "file": label, "line": i})
            m = MANUAL.match(line)
            if m and m.group(1).strip().strip("`").lower().rstrip(".") not in ("", "none", "n/a"):
                ph["manual_actions"] += 1
                ag["manual_actions"] += 1
                hits.append({"kind": "manual_actions", "file": label, "line": i})
            if p.name == "human-gate.md" and REWRITE.search(line):
                rewrite_passages.append({"file": label, "line": i})
    rng = random.Random(seed)
    hits_sorted = sorted(hits, key=lambda h: (h["file"], h["line"], h["kind"]))
    sample = sorted(rng.sample(hits_sorted, min(sample_size, len(hits_sorted))), key=lambda h: (h["file"], h["line"]))
    totals = {k: sum(v.get(k, 0) for v in per_phase.values()) for k in ("blocked_on", "manual_actions", "repair_files")}
    return {
        "schema": "scholarchain-p16-g6-factory.v2",
        "label": "approximate",
        "inputs": {"tree": C.label_path(root) + "/** (git-tracked .md and .txt, read-only)", "files_scanned": len(files)},
        "per_phase": dict(sorted(per_phase.items())),
        "per_agent": dict(sorted(per_agent.items())),
        "totals": totals,
        "cut": CUT,
        "commits_by_phase_label": _git_phase_counts(repo) if git else C.tag_not_measurable("git log not read in this run (fixture run)"),
        "substantial_human_rewrite": {**C.tag_not_measurable("the human makes all commits, so authorship cannot separate agent text from human rewrites"),
                                      "human_gate_passages_mentioning_rewrite": rewrite_passages},
        "hand_check_sample": {"seed": seed, "size": len(sample), "hits_total": len(hits_sorted), "sample": sample},
        "limits": LIMITS,
        **C.tag_computed("approximate keyword counting over git-tracked text files", [C.label_path(root) + "/**"]),
    }


def _git_phase_counts(repo: Path) -> Dict[str, Any]:
    try:
        p = subprocess.run(["git", "-C", str(repo), "log", "--format=%s", "HEAD"], capture_output=True, text=True, timeout=60)
    except (OSError, subprocess.TimeoutExpired):
        return C.tag_not_measurable("git unavailable")
    if p.returncode != 0:
        return C.tag_not_measurable("git log failed")
    counts: Dict[str, int] = {}
    total = 0
    for s in p.stdout.splitlines():
        total += 1
        m = re.search(r"\bphase[ -]?(\d+[a-z]?)\b", s, re.I)
        k = ("phase-" + m.group(1).zfill(2)) if m else "(no phase label)"
        counts[k] = counts.get(k, 0) + 1
    return {"commits": total, "by_label": dict(sorted(counts.items())),
            "note": "commit subjects only; the human makes every commit; labels can be wrong (the Phase 15 gate notes E commits labelled phase 16)"}
