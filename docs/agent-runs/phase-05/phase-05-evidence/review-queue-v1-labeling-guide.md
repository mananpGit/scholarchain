# review-queue-v1 labeling guide

You label `review-queue-v1-labeling.tsv`. Fill only the `label` column, and `label_notes` when it
helps. Do not open `review-queue-v1-decisions.tsv` while labeling: it holds what the system decided,
and seeing it would anchor your judgement. The row order is random and does not follow any outcome.

## Labels

| label | meaning |
| --- | --- |
| `same` | Both sides denote the same entity: the same person (`researcher-identity` rows) or the same work (`work` rows). |
| `different` | They denote different entities. |
| `unsure` | The evidence shown, plus a quick check of the source records, does not let you decide. Unsure rows are excluded from metrics, so prefer `unsure` to a guess. |

Leave the cell blank only for rows you have not looked at yet. Any other value is refused by the
harness. Do not change any other column, add rows, or reorder rows. Do not change the `split`
column: it was fixed at random (seed recorded in `review-queue-v1-manifest.json`) before any
labeling, and the harness uses it to keep calibration and reported results apart.

## Columns

- `left_*` and `right_*` show each side as its source states it: the name as printed (with the
  author position), the work title, venue, and year, the other authors of that work (`coauthors`),
  the mention's own affiliations, and identifiers (`orcid:`, `dblp-person-key:`, `openalex-author:`,
  `doi:`, `arxiv:`, `url:`, and the source record key). Nothing in these columns says whether the
  two sides agree.
- For `work` rows the `name` column is empty and `coauthors` lists the work's authors.
- Long lists are cut after 25 names with the total shown.

## How to decide

Researcher rows (two author mentions):

- Judge whether one person wrote both. Useful evidence: full given names, shared coauthors,
  affiliations, research topic and venue, and the years.
- Two mentions on the same work record (same source and source key) are normally two different
  coauthors, even if the names look alike. If the source record lists one person twice (a data
  error, for example the same name at two positions), label `same` and say so in `label_notes`.
- The same ORCID on both sides is strong evidence for `same`. Different ORCIDs mean `different`
  unless one is obviously a data error; then say so in `label_notes` and use `unsure`.
- **Unsuffixed common-name DBLP keys.** A DBLP person key such as `Wei Wang` without a four-digit
  suffix is not proof of one person: for common names DBLP's unsuffixed key often collects papers
  it has not yet assigned to a disambiguated person (`Wei Wang 0001`, `Wei Wang 0002`, ...). Treat
  an equal unsuffixed key on a common name as weak evidence and decide from coauthors, topic,
  venue, affiliations, and years; if those do not settle it, label `unsure`. Equal suffixed keys
  (`Wei Wang 0042` on both sides) are DBLP's curated identity and are strong evidence for `same`;
  different suffixes on the same name mean `different`.

Work rows (two work records):

- Judge whether both records describe one work.
- **Preprint and published versions.** An arXiv preprint (DOI `10.48550/arxiv.*` or an arXiv ID)
  and the published paper with the same title and authors are one work in two versions: label
  `same`, and write `preprint-version` in `label_notes`. This follows the human-approved policy;
  only label `different` when the published paper is substantially different work (for example a
  different title and a changed author list, or a survey built on the preprint).
- A conference paper and its extended journal version with a changed title or substantially new
  content are `different`; if title and authors are the same and only the venue differs, use
  `unsure` and say why.
- Two records with different, non-arXiv DOIs are usually different works (for example two
  chapters); label from the titles and authors, not from the DOIs alone.
- Different landing pages (`url:` values) are normal for one work and are not evidence against
  `same`.

When you finish, keep the file as tab-separated text with the same header and send it back
unchanged apart from `label` and `label_notes`. The harness joins it with the decisions file by
`row_id` and reports results on the `held-out` rows only.
