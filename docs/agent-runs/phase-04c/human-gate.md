# Phase 4c human gate

Commit Hash (code run B ran from): 881090bdca31cffe8e29ed4a7eca4d796a90908e
Commit Hash (evidence files): 48c342e6db905853ba4731c20105c6734b41c17a

- Added an opt-in flag so the Hadoop run can mix snapshot labels. Default still refuses, no tests weakened. Skipped run A since modules/, project/ and build.sbt are unchanged since Phase 4. Phase 4 output backed up and untouched.
- Run B ran twice with identical output. OpenAlex identifier entries went from 455 to 36,895, candidates from 8.69M to 9.40M, oversize blocks from 1,507 to 1,732, run time from 4,325 s to 4,712 s.
- Follow-up checks: self-pairs are harmless, the 7 conflicts are OpenAlex duplicates, and most candidate volume comes from author-name blocking.
- DBLP DTD verified and checksummed (file stays local). Fixed a stale test count (7 to 9). sbt check does not run the Python dataset tests, so ran both before commits.
- Abstract policy: option (b). Abstracts stay local and uncommitted, and only embeddings go to the vector store. Status unresolved. OpenAlex terms read, no abstract-specific clause.
- Accepting the current data state per the spec audit. Open: ORCID question (ask in class), graph edges and chunks unmeasured, cost budget undefined, enrichment coverage about 1.35%.