Use the entity-resolution-engineer agent to implement the ScholarChain entity-resolution subsystem against the Phase 3 contracts and Phase 4 MatchCandidate records.
  
  Required behavior:
  - Exact identifier rules for DOI, arXiv ID, ORCID, OpenAlex ID, Semantic Scholar ID, and repository URL.
  - Normalization for Unicode, punctuation, whitespace, title markup, initials, name order, and DOI prefixes.
  - Feature functions for researcher-name similarity, initials, author order, coauthor overlap, affiliation compatibility, ORCID or external IDs, title similarity, year distance, venue compatibility,
  citation-neighborhood evidence when available, and source reliability.
  - A versioned scoring policy.
  - Separate thresholds for accepted, rejected, and unresolved results.
  - Conflict detection when authoritative identifiers disagree.
  - LLM adjudication only for a bounded unresolved band.
  - Strict JSON schema for LLM adjudication with accept, reject, and abstain outcomes.
  - No LLM call may alter source records or create an identifier not present in the candidates.
  - Cache LLM adjudications by input hash, prompt version, model version, and policy version. 
  - Produce accepted, rejected, unresolved, and conflict outputs.
  - Generate a review queue for human-labeled evaluation examples.
  
  Evaluation requirements:
  - At least 200 manually reviewed candidate pairs.
  - Precision, recall, F1, confusion matrix, and coverage, reported separately for researcher-identity resolution and work resolution when both are implemented.
  - Metrics by match path: exact ID, deterministic bibliographic, probabilistic, and LLM-adjudicated. 
  - Error analysis with at least ten false positives and ten false negatives when available. 
  - Threshold sensitivity analysis.
  
  Run sbt check and the gold-set evaluation.
  Report the policy version, feature definitions, thresholds, model and prompt versions, confusion matrix, unresolved rate, and representative errors.
  
  Input: modules/hadoop/target/bounded-run/raw-dblp-prefix-spread/ (read from run2/, not from URIs inside records). Run B context: docs/agent-runs/phase-04c/human-gate.md and spec-audit.md. Carry-overs: null
  years (SupportingWork.year requires Int, settle before Spark or RAG); OpenAlex citation IDs may not join to DOI work IDs; choose block size from run B counters (9.4M candidates at limit 50, 1,732 oversize
  blocks) and report recall impact; prioritize exact IDs (ORCID, OpenAlex author ID) before fuzzy blocking; decide policy for the 7 J04b conflicts (OpenAlex duplicate works per DOI, ORCIDs mapped to multiple
  OpenAlex author IDs). Build the LLM client behind an interface with a deterministic fake client. If a command is refused, skip it and record it.
  
  Additions: (1) No labels exist yet. Build the evaluation harness and test it only on a small synthetic fixture named NOT gold; do not report fixture numbers as results, report real metrics as pending my
  labels. (2) Stratify the review queue across match paths and across researcher vs work resolution, and put source record IDs and a blank label column on every row. (3) No matching logic, threshold, feature or
  prompt may read labels; thresholds are fixed before labeling. Write generated data under git-ignored target/ directories and evidence under docs/agent-runs/phase-05/, never datasets/. 