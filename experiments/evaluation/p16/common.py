"""Shared helpers for the Phase 16 offline evaluation (p16). Owner: experiment-engineer. Stdlib only.

Determinism rules (manifest experiments/manifests/p16-offline-eval.json):
  - no timestamps, host names, user names or absolute paths inside result files; run timing goes
    to run-meta.json only, which the determinism comparator excludes;
  - every random draw uses random.Random(seed) with the manifest seed (per group: seed + offset);
  - JSON is written with sort_keys and a trailing newline; CSV rows are sorted by the caller;
  - floats are rounded (ROUND digits) so that platform repr differences cannot leak in.

Every metric carries a tag (see tag_measured / tag_computed / tag_not_measurable):
  measured           a value read from a named source file (path, and a JSON path or line);
  computed offline   a value this code computes from named inputs (method stated);
  not measurable now a metric the evaluation cannot produce now (reason stated).
"""

from __future__ import annotations

import csv
import hashlib
import io
import json
import math
import random
import sys
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Sequence

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[2]
sys.path.insert(0, str(REPO / "experiments" / "analysis"))
import stats_common as S  # noqa: E402  (experiments/analysis/stats_common.py)

ROUND = 6
PREP_LABEL = "<prep-dir>"
OUTSIDE_LABEL = "input held outside the repo"


# ---------------------------------------------------------------- tags


def tag_measured(source: str, where: Optional[str] = None, note: Optional[str] = None) -> Dict[str, Any]:
    d: Dict[str, Any] = {"tag": "measured", "source": source}
    if where:
        d["where"] = where
    if note:
        d["note"] = note
    return d


def tag_computed(method: str, inputs: Sequence[str] = ()) -> Dict[str, Any]:
    return {"tag": "computed offline", "method": method, "inputs": list(inputs)}


def tag_not_measurable(why: str) -> Dict[str, Any]:
    return {"tag": "not measurable now", "why": why}


def metric(value: Any, tag: Dict[str, Any], **extra: Any) -> Dict[str, Any]:
    d = {"value": rnd(value)}
    d.update(tag)
    d.update({k: rnd(v) for k, v in extra.items()})
    return d


# ---------------------------------------------------------------- numbers


def rnd(v: Any) -> Any:
    if isinstance(v, bool) or v is None:
        return v
    if isinstance(v, float):
        if math.isnan(v) or math.isinf(v):
            return None
        return round(v, ROUND)
    if isinstance(v, list):
        return [rnd(x) for x in v]
    if isinstance(v, tuple):
        return [rnd(x) for x in v]
    if isinstance(v, dict):
        return {k: rnd(x) for k, x in v.items()}
    return v


def ratio(a: float, b: float) -> Optional[float]:
    return (a / b) if b else None


def wilson(k: int, n: int, z: float = 1.959963984540054) -> Optional[List[float]]:
    """Wilson score 95% interval for k successes in n trials; None when n == 0."""
    if n <= 0:
        return None
    p = k / n
    den = 1 + z * z / n
    centre = (p + z * z / (2 * n)) / den
    half = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / den
    return [max(0.0, centre - half), min(1.0, centre + half)]


def boot_mean_ci(xs: Sequence[float], seed: int, boot: int = 2000) -> Dict[str, Any]:
    """Mean with a seeded percentile bootstrap 95% CI (resampling the items of xs)."""
    xs = [float(x) for x in xs if x is not None]
    n = len(xs)
    if n == 0:
        return {"n": 0, "mean": None, "ci95": None}
    mean = sum(xs) / n
    if n < 2:
        return {"n": n, "mean": mean, "ci95": None}
    rng = random.Random(seed)
    ms = sorted(sum(xs[rng.randrange(n)] for _ in range(n)) / n for _ in range(boot))
    return {"n": n, "mean": mean, "ci95": [S.nearest_rank(ms, 2.5), S.nearest_rank(ms, 97.5)]}


def cluster_boot_quantiles(clusters: Dict[str, List[float]], qs: Sequence[float], seed: int, boot: int = 2000) -> Dict[str, Any]:
    """Nearest-rank quantiles of the pooled values, with a seeded cluster bootstrap 95% CI: each
    replicate draws len(clusters) cluster keys with replacement and pools all their values."""
    keys = sorted(clusters)
    pooled = [v for k in keys for v in clusters[k]]
    out: Dict[str, Any] = {"clusters": len(keys), "n": len(pooled)}
    for q in qs:
        out[f"p{int(q)}"] = S.nearest_rank(pooled, q)
    if len(keys) < 2:
        for q in qs:
            out[f"p{int(q)}_ci95"] = None
        return out
    rng = random.Random(seed)
    reps: Dict[float, List[float]] = {q: [] for q in qs}
    for _ in range(boot):
        s: List[float] = []
        for _ in keys:
            s.extend(clusters[keys[rng.randrange(len(keys))]])
        for q in qs:
            reps[q].append(S.nearest_rank(s, q))
    for q in qs:
        out[f"p{int(q)}_ci95"] = [S.nearest_rank(reps[q], 2.5), S.nearest_rank(reps[q], 97.5)]
    return out


# ---------------------------------------------------------------- files


def sha256_file(p: Path) -> str:
    return S.sha256_file(Path(p))


def sha256_bytes(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def label_path(p: Path, prep: Optional[Path] = None) -> str:
    """Repository-relative path, or <prep-dir>/<relative> for the data-root input, never an
    absolute path. Anything else is shown as <outside>/<name>."""
    p = Path(p).resolve()
    if prep is not None:
        pr = Path(prep).resolve()
        if p == pr or pr in p.parents:
            rel = p.relative_to(pr).as_posix()
            return PREP_LABEL + ("/" + rel if rel != "." else "")
    r = REPO.resolve()
    if p == r or r in p.parents:
        return p.relative_to(r).as_posix()
    return "<outside>/" + p.name


def input_record(p: Path, prep: Optional[Path] = None, with_hash: bool = True) -> Dict[str, Any]:
    d: Dict[str, Any] = {"path": label_path(p, prep), "exists": Path(p).is_file()}
    if d["exists"]:
        d["bytes"] = Path(p).stat().st_size
        if with_hash:
            d["sha256"] = sha256_file(p)
    if prep is not None and d["path"].startswith(PREP_LABEL):
        d["held"] = OUTSIDE_LABEL
    return d


def read_tsv(p: Path) -> List[Dict[str, str]]:
    with open(p, encoding="utf-8", newline="") as f:
        return list(csv.DictReader(f, delimiter="\t"))


def read_csv(p: Path) -> List[Dict[str, str]]:
    with open(p, encoding="utf-8", newline="") as f:
        return list(csv.DictReader(f))


def read_json(p: Path) -> Any:
    return json.loads(Path(p).read_text(encoding="utf-8"))


def read_jsonl(p: Path) -> List[Any]:
    return S.read_jsonl(Path(p))


def dumps(obj: Any) -> str:
    return json.dumps(rnd(obj), indent=2, sort_keys=True, ensure_ascii=False) + "\n"


def write_json(p: Path, obj: Any) -> None:
    """Create-only, deterministic."""
    p.parent.mkdir(parents=True, exist_ok=True)
    with open(p, "x", encoding="utf-8", newline="\n") as f:
        f.write(dumps(obj))


def csv_text(rows: Iterable[Dict[str, Any]], cols: List[str]) -> str:
    buf = io.StringIO()
    w = csv.DictWriter(buf, fieldnames=cols, extrasaction="ignore", lineterminator="\n")
    w.writeheader()
    for r in rows:
        w.writerow({k: rnd(r.get(k)) for k in cols})
    return buf.getvalue()


def write_csv(p: Path, rows: Iterable[Dict[str, Any]], cols: List[str]) -> None:
    p.parent.mkdir(parents=True, exist_ok=True)
    with open(p, "x", encoding="utf-8", newline="") as f:
        f.write(csv_text(rows, cols))


def write_text(p: Path, s: str) -> None:
    p.parent.mkdir(parents=True, exist_ok=True)
    with open(p, "x", encoding="utf-8", newline="\n") as f:
        f.write(s)


def prf(tp: int, fp: int, fn: int) -> Dict[str, Any]:
    p = ratio(tp, tp + fp)
    r = ratio(tp, tp + fn)
    f1 = (2 * p * r / (p + r)) if (p is not None and r is not None and (p + r) > 0) else None
    return {"precision": p, "precision_wilson95": wilson(tp, tp + fp), "recall": r, "recall_wilson95": wilson(tp, tp + fn),
            "f1": f1, "tp": tp, "fp": fp, "fn": fn,
            "f1_ci_note": "no closed-form interval for F1; report precision and recall intervals"}
