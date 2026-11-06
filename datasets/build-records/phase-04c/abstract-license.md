# Phase 4c finding: OpenAlex abstract text and its license

Owner: dataset-engineer. Written 2026-11-06. This is a finding, not a policy decision. The manifest
and `datasets/licenses/openalex.md` were not changed for this item. The human decides.

## Scope

About 11,874 OpenAlex abstracts exist only locally, in
`datasets/work/phase-04b/openalex-abstracts-api-2026-11-05b.jsonl` (git-ignored). The manifest gives
11,996 works with a non-empty `abstract_inverted_index` in batch api-2026-11-05b, of which 11,874 are at
least 200 characters once rebuilt. The committed subset
`datasets/samples/openalex/openalex-works-api-2026-11-05b-subset-441-4000.jsonl` has no abstracts. The
question: what do OpenAlex's published terms say about storing, redistributing, and embedding abstract
text, including putting the text or its embeddings in a vector store?

## What the repository records today

- `datasets/licenses/openalex.md` (terms checked 2026-10-27): license CC0-1.0, and
  "Abstracts (`abstract_inverted_index`) are left out of the committed sample to keep it small and as a
  precaution, because publisher abstracts may carry third-party rights even though OpenAlex distributes
  them under CC0."
- `datasets/dataset-manifest.yaml`, openalex limitations: "Abstracts (abstract_inverted_index) are kept
  as-is in local raw files only. OpenAlex data is CC0, but abstract text may originate from publishers;
  committing abstracts needs a license review first."
- Manifest side-file entry `chain_use`: no chain stage reads the abstract side file. It is kept local
  "because abstract text may be publisher-sourced."

## Sources consulted (all accessed 2026-11-06)

| # | URL | Page date shown | What it says on this topic |
| --- | --- | --- | --- |
| S1 | https://help.openalex.org/access/overview/ | last updated 2026-11-03 | All data is CC0 |
| S2 | https://help.openalex.org/access/pricing/ | last updated 2026-11-03 | Every record is CC0; PDFs carry their own license |
| S3 | https://openalex.org/about | none | Data is CC0 |
| S4 | https://help.openalex.org/api-entities/works/work-object (`docs.openalex.org/api-entities/works/work-object` redirects here with a 301) | last updated 2026-11-02 | `abstract_inverted_index`: no plaintext "for legal reasons" |
| S5 | https://help.openalex.org/data/works/attributes/ | last updated 2026-11-02 | Same field text as S4 |
| S6 | https://help.openalex.org/data/works/ | last updated 2026-11-02 | Abstracts and often full text are tracked |
| S7 | https://openalex.org/terms | none | Title "Terms \| OpenAlex". Says the terms are in PDFs ("The PDFs are the canonical versions"). The PDFs are not linked in the served HTML, so they were **not read**. |
| S8 | https://help.openalex.org/, https://help.openalex.org/data/, https://help.openalex.org/access/, https://help.openalex.org/additional-help/faq, https://openalex.org/ | none | Nothing on licensing, abstracts, or rights |

Not consulted, because the network scope for this task was OpenAlex pages only:
`s3://openalex/LICENSE.txt` (seen 2026-10-27 per the license record), the Creative Commons CC0 legal
code, and Crossref's pages. The Crossref quote below comes from the repository record
`datasets/licenses/crossref.md` (checked 2026-10-27 and 2026-10-28) and was not re-fetched.

## Key statements (direct quotes)

On the license of the data:

- S1: "However you get it, all the data is free and open under CC0."
- S2: "Every record is released under a CC0 public-domain license, with no "personal use only" carve-out
  and no permission to ask."
- S2: "All OpenAlex data is free."
- S3: "Our data is CC0, our code is open source, and our governance is transparent."

On abstracts specifically (S4, the same text in S5):

- "The abstract as an inverted index — each word mapped to its positions."
- "OpenAlex does not ship plaintext abstracts for legal reasons; reconstruct the abstract from the index."
- "Abstracts come from diverse sources, sometimes text-mined from the fulltext, so one can occasionally
  carry trailing text that isn’t part of the abstract (section headings, keywords)"

On full text and third-party licenses:

- S6: "Once a work exists, OpenAlex tracks its own metadata — title, abstract (and often full text),
  publication date, type" (the sentence continues).
- S2: "OpenAlex caches more than 70 million open-access full-text PDFs (plus machine-readable TEI XML)."
- S2: "a new PDF is only usable with fresh metadata (its license, and which work it belongs to)"

Related (repository record, not re-fetched): Crossref's REST API documentation, as quoted in
`datasets/licenses/crossref.md`, says "Some abstracts contained in the metadata may be subject to
copyright by publishers or authors."

## What the terms say on each question

| Question | What the consulted OpenAlex pages say |
| --- | --- |
| Storing abstract text locally | No explicit statement. The data, including the inverted index, is described as CC0 (S1, S2, S3). |
| Redistributing abstract text (committing it, serving it in answers) | No explicit statement. The CC0 statements cover "all the data" and "every record". OpenAlex also says it does not ship plaintext abstracts "for legal reasons" (S4), and that abstracts come "from diverse sources" (S4), which suggests it does not treat plaintext abstracts as free of other rights. It does not say what those legal reasons are. |
| Reconstructing plaintext from the index | S4 tells users to "reconstruct the abstract from the index". Nothing says whether the rebuilt text is then CC0. |
| Generating embeddings | Not mentioned on any consulted page. |
| Putting abstract text or embeddings into a vector store | Not mentioned on any consulted page. |
| Publisher or author rights in abstracts | Not stated by OpenAlex on the consulted pages, apart from the "legal reasons" sentence. Crossref (repository record) says some abstracts "may be subject to copyright by publishers or authors". |

## Uncertainties (stated plainly)

1. **The binding terms of service were not read.** S7 says the canonical terms are PDFs. Their links are
   not in the HTML that was fetched, so they may contain clauses on abstracts, third-party content, or
   warranties that this finding does not cover. A human should open https://openalex.org/terms in a
   browser and read the PDFs.
2. **"For legal reasons" is not explained.** It may mean that OpenAlex is not sure it can redistribute
   plaintext abstracts. If so, the CC0 dedication on "all the data" may not, in practice, clear
   third-party rights in abstract text. This is an inference, not a statement on any page.
3. **A CC0 dedication waives only the rights the dedicator holds.** If a publisher or author holds
   copyright in an abstract, OpenAlex's CC0 cannot waive it. This is a general reading of how
   dedications work, not legal advice, and no consulted OpenAlex page confirms or denies it.
4. **Embeddings and vector stores are not addressed.** Whether an embedding vector is a copy or a
   derivative of the abstract is a legal question no consulted source answers. Storing the abstract
   text itself as vector-store metadata, or quoting it in RAG answers, is a plain copy or
   redistribution of the text, so questions 2 and 3 apply in full.
5. **The quotes were fetched through a summarising web tool** (pages converted to markdown and
   extracted by a model). They should be spot-checked in a browser before they are cited in the
   manifest or the final report.
6. **Batch and date.** The local abstracts came from the REST API on 2026-11-05/06 (batch
   api-2026-11-05b). The terms above were read on 2026-11-06. Pages S1, S2, S4, S5, and S6 show
   last-updated dates of 2026-11-02 or 2026-11-03, so the wording may have changed since the
   2026-10-27 check.

## What I recommend recording in the manifest (for the human to decide; not applied)

Record the facts and leave the policy to the human:

- Under the openalex `license` block, or a new `abstract_terms` block: `checked_on: "2026-11-06"`, the URLs
  S1, S2, S4, and S7, and the two load-bearing quotes ("all the data is free and open under CC0" and
  "OpenAlex does not ship plaintext abstracts for legal reasons; reconstruct the abstract from the
  index").
- An explicit status field, for example `abstract_rights_status: unresolved`, with a note that the terms
  PDFs at https://openalex.org/terms were not read by an agent.
- A `permitted_abstract_uses` field filled in only after the human decides. Options for the human, none
  chosen here:
  - (a) Keep the current state: local only, not committed, not embedded, not loaded.
  - (b) Embed locally and load only vectors keyed by work id into the vector store, with no abstract text
    in vector metadata, in committed files, or in answers. Answers cite the work id, DOI, and title.
  - (c) Treat abstracts as CC0 like the rest of OpenAlex data: commit, embed, store, and quote them.
  - (d) Allow abstracts only for works whose OpenAlex `best_oa_location` or `primary_location` license
    is a permissive open license (for example CC BY), recorded per work. This is a narrower basis,
    but it relies on work-level license metadata whose coverage was not measured here.
- Keep `datasets/licenses/openalex.md` and the manifest limitations in step with whichever option is
  chosen. Under any option that loads data, storage-engineer needs to know whether text may go into
  vector metadata.
