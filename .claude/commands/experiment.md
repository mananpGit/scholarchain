---
description: Plan and run a reproducible ScholarChain experiment or bounded load test through experiment-engineer, with the manifest committed by the human first and raw results immutable.
argument-hint: <experiment-name> <hypothesis> [local|cloud]
disable-model-invocation: true
---

# /experiment

**[proposed: am-3, pending human ratification]** covers the human-commit wording in this file's description line.

**Responsible agent:** `experiment-engineer`

Arguments: `$ARGUMENTS`

## Gates

1. **Manifest first.** experiment-engineer writes `experiments/manifests/<name>`. The manifest exists and the human has committed it before the run. **[proposed: am-3, pending human ratification]** The manifest covers the hypothesis, the git commit under test, the dataset manifest version, environment, parameters, seed, metrics, the stopping rule, and the load profile bounds.
2. **No production edits.** Production algorithms, thresholds, and configuration are never changed to improve results. Any needed change is routed to the owning module agent as a separate, reviewed change before the experiment, and the manifest records the new commit.
3. **Immutable raw results.** Raw results are written once into `experiments/results/raw/`. The fence forbids editing, overwriting, moving, or deleting them.
4. **Reproducible run.** A rerun of the manifest falls within the stated tolerance, or the result is reported as NOT REPRODUCIBLE.
5. **Cost.** Cloud runs or load beyond the bounded profile need human approval first.

## Procedure

1. If the mode is `cloud`, confirm cost and scale approval with the human.
2. Invoke `experiment-engineer` with the name, hypothesis, and mode.
3. Relay the report. If the human wants results written up, route to `documentation-engineer` with the raw-result paths.
