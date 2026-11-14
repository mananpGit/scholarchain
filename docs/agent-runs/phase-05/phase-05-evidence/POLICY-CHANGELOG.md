# Entity-resolution policy changelog

Owner: entity-resolution-engineer. Every threshold, weight, or rule change is listed here with its
reason. The policy resources live next to this file (`er-policy-v1.json`, `er-policy-v2.json`); the
running version is `PolicyConfig.CurrentVersion`, and `PolicyConfigSuite` pins the SHA-256 of each.

**No change below used labels.** No row of any review queue had been labelled when any of these
changes was made, no gold data exists, and no rule, threshold, weight, feature, prompt, or sampling
step reads the label loader (enforced by `LabelIsolationSuite`). Changes were motivated by the
policy's own definitions, by source-data semantics, and by label-free counts of the bounded run
(decision counts per path, reason-code counts, and diagnostics).

Because there are no labels, no change carries a precision, recall, or F1 delta. The calibration
report for every change is: **PENDING HUMAN LABELS** (held-out metrics before and after cannot be
computed). The thresholds `accept 0.9`, `reject 0.4`, and the LLM band `[0.6, 0.9)` are unchanged
since er-policy-v1, as is the LLM call budget of 2,000 per run.

## er-policy-v1 (round 1, Phase 5)

The first policy. Two rules were changed during round 1, before the version was pinned and before
any label existed; they are part of the pinned v1 resource and code.

1. **Homonym DBLP-key rule.** A DBLP person-key agreement between two DBLP mentions is accepted on
   the deterministic path only when both keys carry a homonym suffix (a person DBLP has explicitly
   disambiguated) or when the name has no curated homonyms in the loaded corpus
   (`name_ambiguity` is not 1). Otherwise the pair goes to the probabilistic score.
   Reason: DBLP keeps an unsuffixed key for a name that also has suffixed homonyms, and that key
   can pool papers of several people, so key equality alone is not identity for those names.
2. **Same-source DOI disagreement is REJECTED, not CONFLICT.** Two records of one source with
   different DOIs are distinct records of that source (for example a DBLP journal and conference
   version). Only a cross-source pair whose DOIs differ while title and year match is a CONFLICT.
   Reason: the first full run produced CONFLICTs for same-source version pairs, which is a policy
   defect by definition (a source does not list one work twice under two DOIs); found from outcome
   counts, not labels.

## er-policy-v2 (round 2, Phase 5)

Resource `er-policy-v2.json`; scoring feature set `er-scoring-features-v2`. Fields added in v2 have
defaults that switch them off, so `er-policy-v1.json` still loads, and items 1, 2, 4, 5, 6, and 7
below are off under it. `er-policy-v1.json` does **not** reproduce v1 behaviour, though: items 3
(source-index supplement of the exact-identifier groups), 8 (title recomputation with core's v4
rule), and 9 (URL validation of LLM output) are unconditional code changes with no policy switch,
so they apply under every policy resource, including v1. A v1 run with the current code is
therefore not the round-1 v1 run; the round-1 metrics are kept as the before baseline.

1. **Repository-URL rule switched on (supporting only).** Core added the `repository-url`
   identifier type and `Normalization.urlIdentifier`. Work records' DBLP `ee`, OpenAlex landing-page,
   and Crossref URLs are classified by core (doi.org links are DOIs, arxiv.org links are arXiv IDs,
   everything else is a repository URL). New feature `repository_url_agreement` (1 shared, 0 none
   shared, absent when either side has none), work weight 2.0 with pivot 0.
   Reason: a shared landing page is evidence of one work. A disagreement is never a CONFLICT and
   never blocks, and with pivot 0 it adds nothing to the score, because one work commonly has
   several legitimate landing pages (domain-engineer's advice). Impact is counted per decision in
   `rule-impact.tsv` (rule `repository-url`).
2. **Same-record rule.** Two author mentions on one source work record are two different people.
   The pair is REJECTED on the deterministic path with reason `same-record-coauthors` before any
   score, LLM band, or exact cluster applies; inside an exact-identifier group, coauthors of one
   record that carry the same identifier are held out of the group's star and rejected pairwise
   (`identifier-shared-within-record`). Reason: authorship of one paper is a set of distinct people
   by definition; the round-1 queue showed such pairs being accepted or sent to the LLM band.
3. **Exact-identifier path before blocking.** ORCID and OpenAlex-author-ID matches are resolved from
   the identifier index (J04b) cross-checked against the identifiers on the source mention records;
   a mention missing from its J04b group is added, so it reaches the resolver even inside an
   oversize block. Groups that already record a conflict are left unchanged. Authoritative
   conflicts block exactly as in v1. Reason: blocking limits must not decide identity when an
   authoritative identifier already does.
4. **Preprint-version rule (human-approved before labels).** A cross-source work pair whose only
   disagreement is an arXiv DOI (`10.48550/arxiv.`) against a non-arXiv DOI, with title similarity
   at least 0.95 and author overlap at least 0.5 (and the v1 conflict condition: year gap at most
   1), is ACCEPTED as one work with reason `preprint-version` on the deterministic path, instead of
   CONFLICT. New informational feature `preprint_version`. Reason: an arXiv preprint and its
   published version are one work in two versions; the human approved this rule before any label.
5. **Cross-source source keys are not comparable.** Candidate fields `source_author_key`,
   `homonym_suffix`, and `same_source_key` of a pair of two different sources are read as missing.
   Reason: hadoop compares a DBLP name with an OpenAlex author ID and writes `disagree`, which is
   not a comparison. (Scoring already ignored these fields across sources; v2 makes the rule
   explicit for every reader and counts it.)
6. **Empty sets are missing, not 0.** A candidate set-similarity value is used only when both
   underlying sets are known to be non-empty: `coauthor_overlap` is absent when either work has no
   other author with a surname, `name_similarity` does not fall back to the candidate token Jaccard
   when a source name has no tokens, and `venue_compatibility` is absent when neither the names nor
   the acronyms of both venues are known (v1 wrote 0). Reason: hadoop writes 0 for the Jaccard of an
   empty set, which reads as negative evidence where there is none.
7. **Cluster cannot-link constraints.** Clusters are built from ACCEPTED decisions in priority order;
   a union is refused when a REJECTED or CONFLICT decision links the two clusters, when they carry
   different ORCIDs, when they hold DBLP person keys with one base name and different homonym
   suffixes, or (works) when they carry different non-arXiv DOIs or different arXiv DOIs. Clusters
   above 300 mentions are flagged for review. Reason: transitive accepted links must not merge
   records that a blocking decision or an authoritative identifier keeps apart.
8. **Titles recomputed with core's v4 rule.** Work titles are normalised from the raw title with
   core `Normalization.title` (markup, entities, inline LaTeX removed); stored v3 `normalizedTitle`
   values are not compared with new output. Reason: core contract change (WorkRecord v4).
9. **LLM validation: URLs are identifiers.** Adjudication output validation treats every http(s)
   URL in a rationale or citation as an identifier (classified by core), which must belong to the
   pair. Reason: core's new `repository-url` type makes URLs identifiers, so "no identifier outside
   the pair" must cover them. The LLM client, interface, prompt, and budget are unchanged.

Unchanged in v2: thresholds, the LLM band, the call budget, all v1 weights, and
`applyOutcomesFromUntrustedClients = false`.

## Phase 5 repair round (code only; `er-policy-v2.json` and its SHA-256 pin unchanged)

These are code-review repairs. None changes a policy resource, and none changed a decision or the
frozen review queue on the bounded run (record-level comparison; see the repair notes). They are
unconditional code changes, like v2 items 3, 8, and 9.

- **M3.** The engine checks a blocking exact-group disagreement before an exact cluster, so a pair
  across held-apart parts that other groups join anyway (bypass by transitivity) is a CONFLICT,
  never ACCEPTED through the shared cluster.
- **M1.** Clustering holds every pair of parts of a blocking exact-identifier conflict group apart
  (block reason `exact-conflict-parts-held-apart`). CONFLICT decisions are still written only
  between the head part's representative and each other part's; no decision was added.
- **m1.** The same-record rule also applies to the representative pairs between parts of an
  exact-identifier conflict group: two coauthors of one record become REJECTED
  `same-record-coauthors`, not CONFLICT.
- **m2 (tests only).** The preprint-version rule has no year parameter of its own; it sits under the
  strong-bibliographic check and inherits `identifierConflictYearGapMax` (1). Tests now pin the
  negative cases (year gap 2, missing year, same source, arXiv-ID plus DOI disagreement).
- **M2, M4.** Evidence staging never overwrites a frozen queue file; the label-isolation check
  scans compiled classes. No policy effect.
