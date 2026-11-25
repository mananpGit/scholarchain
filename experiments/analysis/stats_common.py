"""Shared helpers for the derivation scripts. Owner: experiment-engineer. Stdlib only.

Derived outputs never go under experiments/results/raw/. They go under
experiments/results/derived/<experiment id>/<raw run name>/ (create-only) and name every raw
input by path and sha256, so a derived table can be traced to, and rebuilt from, its raw files.
"""

from __future__ import annotations

import csv
import datetime as dt
import hashlib
import json
import math
import random
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Sequence

REPO = Path(__file__).resolve().parents[2]


def read_jsonl(p: Path) -> List[Dict[str, Any]]:
    if not p.exists():
        return []
    out = []
    with open(p, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line:
                out.append(json.loads(line))
    return out


def read_json(p: Path) -> Any:
    if not p.exists():
        return None
    return json.loads(p.read_text(encoding="utf-8"))


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def raw_label(raw_dir: Path) -> str:
    """How a raw run is named in derived files: <id>/<run>, plus where it was read from. Never an
    absolute path (that would carry the home directory and user name)."""
    raw_dir = Path(raw_dir).resolve()
    where = "repository experiments/results/raw" if REPO.resolve() in raw_dir.parents else "runner data root (before publish)"
    return f"{raw_dir.parent.name}/{raw_dir.name} ({where})"


def inputs_manifest(raw_dir: Path) -> List[Dict[str, str]]:
    """Every file of the raw run (recursively), as <id>/<run>/<relative path> with its sha256. The
    hashes are the same before and after publish_raw.py copies the run into the repository."""
    raw_dir = Path(raw_dir)
    out = []
    for p in sorted(x for x in raw_dir.rglob("*") if x.is_file()):
        out.append({"path": f"{raw_dir.name}/{p.relative_to(raw_dir).as_posix()}", "sha256": sha256_file(p)})
    return out


def default_out(raw_dir: Path) -> Path:
    """Derived outputs go next to the raw run they come from, so the derivations work in both
    places: a published raw run (experiments/results/raw/<id>/<run>) -> experiments/results/
    derived/<id>/<run>; a raw run still in the data root (<...>/output/raw/<id>/<run>) ->
    <...>/output/derived/<id>/<run> (outside the repository, so the window stays commit-free)."""
    raw_dir = Path(raw_dir).resolve()
    exp_id, run = raw_dir.parent.name, raw_dir.name
    if REPO.resolve() in raw_dir.parents:
        return REPO / "experiments" / "results" / "derived" / exp_id / run
    return raw_dir.parents[2] / "derived" / exp_id / run


def analysis_provenance(repo: Path = REPO) -> Dict[str, Any]:
    """The analysis code that produced a derived output (human decision: experiments/analysis/ is
    not pinned by the runner, so each output records it): HEAD, the last commit that touched
    experiments/analysis/, and dirty = true when any file there is modified or untracked."""
    import subprocess

    def git(*args: str) -> Optional[str]:
        try:
            p = subprocess.run(["git", "-C", str(repo), *args], capture_output=True, text=True, timeout=30)
        except (OSError, subprocess.TimeoutExpired):
            return None
        # rstrip only: porcelain lines start with a status column that may be a space.
        return p.stdout.rstrip("\n") if p.returncode == 0 else None

    status = git("status", "--porcelain", "--", "experiments/analysis")
    dirty_files = [l[3:] for l in (status or "").splitlines() if l.strip()]
    return {
        "head_commit": git("rev-parse", "HEAD"),
        "analysis_last_commit": git("log", "-1", "--format=%H", "--", "experiments/analysis") or None,
        "dirty": bool(dirty_files) if status is not None else None,
        "dirty_files": sorted(dirty_files),
        "note": None if status is not None else "git unavailable: provenance unknown",
    }


def prov_line() -> str:
    p = analysis_provenance()
    return f"analysis code {p.get('analysis_last_commit') or p.get('head_commit') or 'unknown'} (HEAD {p.get('head_commit') or 'unknown'}, dirty={str(p.get('dirty')).lower()})"


def finalize_derived(out: Path, script: str, raw_dir: Path) -> Dict[str, Any]:
    """provenance.json in the derived directory: the analysis code (commit, dirty), the script, the
    raw run read, and every output file with its sha256 (CSV and PNG files carry no metadata of
    their own, so this sidecar is their record). Create-only."""
    prov = analysis_provenance()
    files = [{"path": p.name, "sha256": sha256_file(p)} for p in sorted(Path(out).iterdir()) if p.is_file() and p.name != "provenance.json"]
    doc = {"schema": "scholarchain-derived-provenance.v1", "script": script, "raw_run": raw_label(raw_dir),
           "analysis_code": prov, "outputs": files}
    write_json(Path(out) / "provenance.json", doc)
    return doc


def parse_ts(s: Optional[str]) -> Optional[dt.datetime]:
    """ISO 8601 from this tool ("...Z") or from the AWS CLI ("...+00:00", other offsets)."""
    if not s or s == "None":
        return None
    s = s.strip().replace(" ", "T")
    if s.endswith("Z"):
        s = s[:-1] + "+00:00"
    # Python 3.9 accepts only 3 or 6 fractional digits.
    if "." in s:
        head, rest = s.split(".", 1)
        frac = ""
        i = 0
        while i < len(rest) and rest[i].isdigit():
            frac += rest[i]
            i += 1
        tz = rest[i:]
        frac = (frac + "000000")[:6]
        s = f"{head}.{frac}{tz}"
    t = dt.datetime.fromisoformat(s)
    if t.tzinfo is None:
        t = t.replace(tzinfo=dt.timezone.utc)
    return t.astimezone(dt.timezone.utc)


def nearest_rank(xs: Sequence[float], q: float) -> Optional[float]:
    """Nearest-rank percentile (q in (0, 100]); None for an empty sample."""
    if not xs:
        return None
    s = sorted(xs)
    k = max(1, math.ceil(q / 100.0 * len(s)))
    return s[k - 1]


def describe(xs: Sequence[float], seed: int, boot: int = 2000) -> Dict[str, Any]:
    """n, mean, sd, min, max, p50/p95/p99 (nearest rank) and seeded bootstrap 95% CIs for p50 and
    p95. p99 is flagged not estimable below 100 samples (it is then within the top sample or two)."""
    xs = [float(x) for x in xs if x is not None]
    n = len(xs)
    d: Dict[str, Any] = {"n": n}
    if n == 0:
        return d
    mean = sum(xs) / n
    sd = math.sqrt(sum((x - mean) ** 2 for x in xs) / (n - 1)) if n > 1 else 0.0
    d.update(
        mean=round(mean, 1),
        sd=round(sd, 1),
        min=min(xs),
        max=max(xs),
        p50=nearest_rank(xs, 50),
        p95=nearest_rank(xs, 95),
        p99=nearest_rank(xs, 99),
        p99_estimable=n >= 100,
    )
    if n >= 2:
        rng = random.Random(seed)
        b50, b95 = [], []
        for _ in range(boot):
            s = [xs[rng.randrange(n)] for _ in range(n)]
            b50.append(nearest_rank(s, 50))
            b95.append(nearest_rank(s, 95))
        d["p50_ci95"] = [nearest_rank(b50, 2.5), nearest_rank(b50, 97.5)]
        d["p95_ci95"] = [nearest_rank(b95, 2.5), nearest_rank(b95, 97.5)]
    return d


def make_out_dir(out: Path) -> Path:
    if "results/raw" in str(out).replace("\\", "/"):
        raise SystemExit("derived output must not be under experiments/results/raw/")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.mkdir()  # create-only: a derived directory is never overwritten
    return out


def write_csv(p: Path, rows: List[Dict[str, Any]], cols: List[str]) -> None:
    with open(p, "x", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=cols, extrasaction="ignore")
        w.writeheader()
        for r in rows:
            w.writerow(r)


def write_json(p: Path, obj: Any) -> None:
    with open(p, "x", encoding="utf-8") as f:
        json.dump(obj, f, indent=2, sort_keys=True)
        f.write("\n")


def write_text(p: Path, s: str) -> None:
    with open(p, "x", encoding="utf-8") as f:
        f.write(s)


def md_table(rows: List[Dict[str, Any]], cols: List[str]) -> str:
    def fmt(v: Any) -> str:
        if v is None:
            return "n/a"
        if isinstance(v, float):
            return f"{v:.3g}" if abs(v) < 1000 else f"{v:.0f}"
        return str(v)

    lines = ["| " + " | ".join(cols) + " |", "| " + " | ".join("---" for _ in cols) + " |"]
    for r in rows:
        lines.append("| " + " | ".join(fmt(r.get(c)) for c in cols) + " |")
    return "\n".join(lines) + "\n"


def in_window(t: Optional[dt.datetime], start: Optional[dt.datetime], end: Optional[dt.datetime]) -> bool:
    return t is not None and start is not None and end is not None and start <= t <= end


def cw_points(cw: Any, label: str) -> List[Dict[str, Any]]:
    if not isinstance(cw, dict):
        return []
    for m in cw.get("metrics", []):
        if m.get("label") == label:
            return m.get("datapoints") or []
    return []


def cw_labels(cw: Any, prefix: str, suffix: str) -> Iterable[str]:
    if not isinstance(cw, dict):
        return []
    return [m["label"] for m in cw.get("metrics", []) if m["label"].startswith(prefix) and m["label"].endswith(suffix)]
