# modules/hadoop

MapReduce parse, normalise, blocking, and candidate-feature stages of ScholarChain. Owner:
`hadoop-engineer`. Depends only on `modules/core`. Nothing depends on this module: other stages read
its output files.

Every job is a real Hadoop `Job`, run through LocalJobRunner locally and on an EMR cluster unchanged.

## Running

Driver: `scholarchain.hadoop.pipeline.PipelineDriver` (a Hadoop `Tool`, so `-D` options work). Build the
jar with `sbt hadoop/assembly`, which writes `modules/hadoop/target/scala-3.3.9/scholarchain-hadoop-0.1.0.jar`.
Its manifest names the driver as `Main-Class`, so the command takes **no class name**: `hadoop jar` would
pass one to the driver as an argument, which it refuses as unknown.

```text
hadoop jar scholarchain-hadoop-0.1.0.jar \
  --output-root <uri> \
  --manifest file:///<repo>/datasets/dataset-manifest.yaml \
  --git-commit <40 hex> --git-dirty <true|false> \
  --input dblp=file:///<repo>/<manifest path>[,...] --input openalex=<file uri> \
  --input crossref=<file uri> --input opencitations=<file uri> --input ror=<file uri> \
  [--reducers 4] [--max-block-size 1000] [--max-exact-group-size 5000] \
  [--oversize-team-threshold 100] [--team-expansion-limit 5000] \
  [--year-min 1000] [--year-max 2027] [--dblp-encoding ISO-8859-1] \
  [--allow-truncated-gzip] [--map-output-codec org.apache.hadoop.io.compress.DefaultCodec] \
  [--unverified-inputs] [--allow-mixed-snapshot-labels]
```

**This does not yet run on EMR with real data.** `s3://` inputs, and a manifest that is not a `file:` URI
in a `datasets/` directory, are refused, because no rule yet maps an object URI to a manifest entry. The
rule is deferred until before any EMR run. `--unverified-inputs` is for generated test inputs only: it
skips the check, so it is not a route for real data. See "Input verification".

A dataset with no `--input` is skipped, with every later job running over the rest. An unknown or
repeated argument is refused. So is a path with a space or control character: `new Path(String)` takes
`%20` literally, so such a file has no spelling that both core's URI rule and Hadoop accept.

These task settings can change output, so they are `-D` options that feed `configHash`, and a changed
value gets a new output path:

| Setting | Default | Meaning |
| --- | --- | --- |
| `scholarchain.dblp.max-record-bytes` | 16 MiB | A larger dblp record, before or after entity expansion, is `record-too-large`. |
| `scholarchain.dblp.max-prolog-bytes` | 1 MiB | How much of the text before the first record is kept to read declarations. |
| `scholarchain.input.max-line-bytes` | 64 MiB | A longer line is cut by the reader. J02 rejects it as `record-too-large`. |

**Encoding.** A dblp document's XML declaration wins over `--dblp-encoding`, and a declared encoding
this JVM cannot supply fails the job. Without a declaration, a UTF-8 byte order mark means UTF-8, and
otherwise the option applies. The scanner reads markup as ASCII bytes, so the job also fails on a UTF-16
byte order mark, a NUL byte in a file's first four bytes (UTF-16 or UTF-32 with no mark), and any
encoding, declared or chosen, that does not write markup as ASCII, such as a declared UTF-16.

**Empty input.** When every record is rejected, or there is no input, later jobs with nothing to read
are skipped, and J09 is recorded with a sidecar of zero counts. The chain finishes with the rejects on
record.

The local bounded run, which is also the primary gate, runs the chain twice and compares every file
and counter. Results go under `modules/hadoop/target/bounded-run/<mode>/`.

```text
sbt "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedRun samples"
sbt "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedRun raw-dblp-prefix"
sbt "hadoop/Test/runMain scholarchain.hadoop.pipeline.LocalBoundedRun raw-dblp-prefix-spread"
```

`raw-dblp-prefix-spread` reads the dblp edge cases, the 32 MiB prefix, and the spread slice
`datasets/samples/dblp/dblp-2026-10-03-spread-441.xml`, the OpenAlex subset
`openalex-works-api-2026-11-05b-subset-441-4000.jsonl` with the OpenAlex edge cases, and the same
Crossref, OpenCitations, and ROR samples as `raw-dblp-prefix`. It passes the same
`--allow-truncated-gzip --max-block-size 50 --reducers 8`, plus `--allow-mixed-snapshot-labels`, because
the prefix and the slice carry different labels. A mode is checked before anything is deleted, and each
mode deletes and writes only `target/bounded-run/<mode>/`.

Hadoop is `Provided`, so a local driver needs the test classpath, which is why the runner is in
`src/test`.

## Job graph

```text
dblp XML ---- J01 ----+-- works, mentions, venues, identifiers, attributes
openalex ---- J02 ----+-- works, mentions, venues, institutions, topics, identifiers, attributes,
crossref ---- J02 ----+     abstracts, mention-institutions
opencitations J02 ----+-- citations, identifiers, attributes
ror --------- J02 ----+-- institutions, attributes
                      |
  per dataset J03 ----+-- entries  --> J04a claimed-entries --> J04b exact-matches, oversize-blocks
                      |
works+mentions J05a --+-- members  --> J05b block-keys, oversize-blocks, ready-blocks, fallback-input
                      |                 J05c block-keys, oversize-blocks, ready-blocks (only if needed)
                      |                 J06a keyed-pairs --> J06b match-candidates
                      |
  per dataset J07 ----+-- teams, author-papers --> J08 pair-candidates
                      |
everything -- J09 ----+-- work, author-mention, team, author-paper, pair-candidate, topic,
                          institution, venue, citation, enrichment-*
```

J04, J05, J06, and J09 run over all datasets together. J05 is a single job over the sources because
a block must be bounded across every source it is later joined over. Their `datasetId` is the sorted
participating IDs joined with `+`, and per-record traceability stays in `RecordRef.source`.

## Rules every job follows

| Topic | Rule |
| --- | --- |
| Output format | `TextOutputFormat`, `NullWritable` key, one JSON record per line. Sorted by the shuffle key within each `part-r-*`, except that in J01 and J02 a surviving record's field rejects follow its group's order rather than the `X` groups'. |
| Output compression | Off, by choice. Gzip output would make each part file one split, which limits parallelism in every later job, and plain lines keep the rejected files, sidecar byte counts, and Spark's reads simple. The cost is disk. The one measurement is 47 GiB, from a run over the 32 MiB dblp prefix. It says nothing about the full dump, and it predates later path and provenance changes, so it is not a current figure. |
| Map output compression | On. Codec `org.apache.hadoop.io.compress.DefaultCodec` (zlib, no native library needed), or `--map-output-codec`. |
| Combiner | None. No job's reduce step is a safe combine, since each keeps one chosen record or fans out. |
| Partitioner | `StableGroupPartitioner`: FNV-1a 64-bit of the key's group bytes, `floorMod` reducers. Never `hashCode`. |
| Sort | Raw byte order of `Text`, on `<group>NUL<sort>`. `GroupOnlyComparator` groups on `<group>`. A value's order inside a group comes from the key, so it does not depend on task timing. |
| Reducers | `--reducers` (default 4), the same for every job, and in `configHash`. |
| Determinism | No clock, no randomness, no unordered map iteration when writing. Speculation is off. Map fields use core's `CanonicalMaps`. |
| Shared state | None across tasks. Per-task fields only; LocalJobRunner shares one JVM, so no `object` holds mutable state. |
| Paths (input and output) | `<root>/<stage>/dataset=<id>/snapshot=<snapshot>/run=<run ID hex>/<output>/part-r-NNNNN`. |
| Idempotency | The path is a function of the run ID, and the run ID hashes the stage, commit, manifest, parameters, and input URIs. **On a clean tree**, a path with a sidecar is reused and not re-run, provided its part-file counts and bytes, including its rejected files, match what the sidecar states; a mismatch stops the run. **On a dirty tree (`--git-dirty true`), a path with a sidecar stops the run**: the commit does not name the code on a dirty tree, so that output may have come from different code. A path without a sidecar is an interrupted run: the driver stops, and a human removes it. Finished output is never deleted or overwritten. |
| Chain safety | A job refuses an upstream output unless its `_provenance.json` is present and valid, names that output and that run, and states the part-file count and bytes on disk. **Known limit: a same-size edit of a part file passes this check, and reuse.** A stored checksum would catch it, but it means reading every output byte when a job finishes and again before every job that reads it. The one measurement of that output is the 47 GiB above, a prefix figure that is not current and says nothing about the full dump. File count and bytes need only a listing. An accidental change is still caught if the file is read: the local file system's `.crc` files fail the read. A reused job does not read its files, so it does not catch it. |
| Working files | J01's and J02's second phase moves its results into the job's output, then removes `_consolidate` and `enrichment-pending`. A failed move, or either directory still being there afterwards, fails the job before its sidecar is written, so a job with leftovers cannot look finished. A directory already gone is no failure. The output stays for inspection, and a rerun stops at it as an interrupted run until a person removes it. |
| Winners | Which version or variant survives depends only on source facts: the record's rank, then a hash of its raw text or of its fields without provenance. It never depends on the reducers, the commit, or the input splits. |
| Failures | A failed task writes its cause under the job's `_failures/`, and the driver's error states it, because `job.getStatus` holds only `NA` for a LocalJobRunner failure. |

Counter groups: `scholarchain` holds the required names below, `scholarchain.rejected` holds rejected
lines per reason, `scholarchain.output` holds lines per output directory, `scholarchain.detail` holds
job-specific notes, `scholarchain.max` holds largest-value metrics (merged from each reducer's `stats/`
lines), `scholarchain.parameters` holds `git-dirty` and `reducers`, and `hadoop.task` holds the
record-based framework counters.

Required names, present in every job (zero when not applicable): `INPUT`, `ACCEPTED`, `REJECTED`
(whole records), `REJECTED_FIELD` (values refused inside a kept record), `DUPLICATE`, `CONFLICT`,
`OVERSIZE_BLOCK`, `OVERSIZE_AUTHOR_TEAM`, `EMITTED_PAIR`, `MISSING_KEY`, `SCHEMA_FAILURE`.

`INPUT` and `ACCEPTED` count a job's input records, so they balance. `INPUT = ACCEPTED + REJECTED` in
every job, with these exact exceptions and notes:

- J09: `INPUT = ACCEPTED + REJECTED + DUPLICATE`, as a repeat is neither kept nor refused.
- J05b: `INPUT = ACCEPTED + REJECTED_FIELD`, as a member with no key is refused field-level.
- J01 and J02 count a superseded duplicate under both `DUPLICATE` and `REJECTED`.
- J03, J04a, and J06b count `DUPLICATE` inside `ACCEPTED`, as a repeat is a valid input.
- J04b and J06b refuse a group, not an input record, so that refusal is `REJECTED_FIELD`.

What a job wrote is in the `scholarchain.output` group, and `scholarchain.files` holds each output's
part-file count and bytes.

## Input verification

Before any job starts, the driver hashes every input and compares it with the manifest. A file whose
checksum differs, or whose path has no entry under its dataset, stops the run with a message naming the
file, the expected value, and the actual value. Every failing file is named at once.

- **Finding the entry.** A `file:` input's path is taken relative to the repository root, which is the
  parent of the manifest's `datasets/` directory. It is matched on dataset and path, in
  `datasets[id=<id>].samples[]` or `datasets[id=<id>].checksums.acquisitions[]`, never by position. An
  entry with no flat `sha256`, such as a raw directory with `inventory_sha256`, lists no one file.
- **Which label a dataset's outputs are filed under.** `InputVerification.snapshotLabel` is the one
  place this is decided: the `snapshot_label` of the dataset's non-synthetic input. So it does not depend
  on input order, and a new label on a new entry needs no code change. Synthetic-only inputs, or several
  non-synthetic inputs with differing labels, stop the run. A non-synthetic entry with no label falls
  back to `datasets[].snapshot.id`.
- **Mixed labels, opt-in.** `--allow-mixed-snapshot-labels` (off by default) changes one case: when
  every non-synthetic input of a dataset has a label and the labels differ, the outputs are filed under
  the distinct labels sorted and joined with `+`, the same rule as the cross-dataset `datasetId`, so the
  result does not depend on input order. For example the dblp prefix plus the spread slice gives
  `dblp-2026-10-03-prefix-33554431+dblp-2026-10-03-sample-19516`. Synthetic-only inputs, a dataset with
  no snapshot, and a mix where one input has no label still stop the run, and the unverified route
  still uses `datasets[].snapshot.id`. When set, the parameter `scholarchain.inputs.snapshot-labels` is
  `mixed-sorted-joined`, so `configHash` and every run ID differ. When unset, that parameter is absent,
  so a default run's parameters and run IDs are exactly those of a run before the flag existed.
- **What a run records.** Each input is one counter in group `scholarchain.inputs` of the J01 or J02
  sidecar, named `<path>|<sha256>|label=...|parent=...|synthetic=...|listed=...`, whose value is its size
  in bytes. The chain report's `inputs` list holds the same facts. Each input's checksum also goes into
  `configHash`, so a changed file gives a different run ID and is never reused as the old one. These
  counters are run-level only: embedded per-record provenance is unchanged.
- **Generated inputs.** `--unverified-inputs` is the explicit route for files that no manifest lists.
  Off by default. Files are still hashed and recorded, with `listed=false`. Nothing is compared, the
  dataset's upstream `snapshot.id` is used, the parameter `scholarchain.inputs.verification` is
  `unverified` (so `configHash` and every run ID differ), and counter `inputs-verified` in group
  `scholarchain.parameters` is 0 in every sidecar.
- **`s3://` inputs are refused** without that flag. The manifest's entries are repo-relative paths, and no
  rule yet maps an object URI to one. That rule must exist before any EMR run.
- **Cost.** Each input is read once, whole, in the driver. A gzip input is hashed as stored, not
  decompressed.

## Open before EMR runs

Required before **any** EMR run:

- **The P01 and P02 scan.** A full-file scan for nested `key` or `mdate` attributes, because the only
  evidence is the 32 MiB prefix. See "Known limits of the scanner". The full dump is not on this machine,
  and its download awaits human approval.
- **The `s3://` mapping.** A rule from an object URI to a manifest entry. See "Input verification".

To settle before a full-dump EMR run, as no run at that size exists:

- **One mapper for the whole dump.** A gzip file is one split, so J01 reads all of dblp in one mapper. This
  is a scale limit on EMR, and how long it takes or how much it needs is unknown.

## Provenance

Two levels, with different meanings:

- **Embedded in a record.** Describes that record's own transformation: `inputRecordCount` is the
  source records consumed for it (1 for a map-side parse, the group size where a reducer combines
  records), `outputRecordCount` is 1, `rejectedRecordCount` is 0, and `outputUris` is the run's
  deterministic output directory, set in job configuration at submit time. `stage` is the job name.
  A running task cannot know run totals, so it does not state them. J09 passes records through, so
  each keeps the provenance of the job that made it.
- **Sidecar.** `_provenance.json`, written by the driver after a job finishes, using real counters,
  once for the job and once in each output directory. It is a plain core `Provenance`, so
  `Wire.decode[Provenance]` reads it. Its `counters` hold every counter above, and its
  `rejectedRecordUris` points at `rejected/v1` when lines exist. `_job-parameters.json` holds the
  parameters behind `configHash`. `rejectedRecordCount` counts whole records (`REJECTED`), and
  `scholarchain.output/rejected` counts all rejected-file lines including field-level ones.

`gitCommit` is the full HEAD. The tree's cleanliness is `--git-dirty`, stored as the counter
`scholarchain.parameters/git-dirty` and in `configHash`, so a dirty run never shares a path with a
clean one. When the flag is 1, the commit does not fully describe the code that ran, which is why a
dirty run refuses to reuse output.

## Rejected records

Path `<job output>/rejected/v1/part-r-*`; the format version is in the path and in each record. A
line is one `RejectedRecord` (`common/HadoopRecords.scala`):

| Field | Meaning |
| --- | --- |
| `schemaVersion` | 1 |
| `job`, `runId`, `datasetId` | The job that refused it. |
| `sourceUri`, `sourceOffset` | Where it came from. The offset is the record's byte offset in the stream the reader was given: decompressed bytes for gzip, and the line offset for a job reading earlier output. A reducer-side reject with no single source (J04, J05, J06, J07 orphans) uses the job's output URI and offset 0. |
| `reason` | A wire name below. |
| `scope` | `record`: refused whole. `field`: the record was kept, without this value. |
| `detail` | A short deterministic explanation. |
| `rawSha256`, `raw`, `rawTruncated` | Checksum of the whole raw record, its first 16,384 characters, and whether any were cut. A cut never splits a surrogate pair. A `record-too-large` dblp record is never held whole, so `raw` is a 1 KiB preview and the checksum is of its bytes as read. A J02 line cut at the cap has a checksum of only the part read, as `detail` says. |

Reasons: `malformed-json`, `malformed-xml`, `undefined-entity`, `truncated-record`, `record-too-large`,
`unsupported-record-type`, `missing-key`, `missing-title`, `invalid-title`, `missing-year`,
`year-out-of-range`, `missing-author-name`, `missing-name`, `invalid-identifier`, `self-citation`,
`schema-failure`, `duplicate-superseded`, `orphan-mention`, `oversize-team-not-expanded`, `oversize-exact-group`.

## Job contracts

`K` is `Text` and `V` is `Text` for all map outputs. Group and sort are the two parts of the key.
`X` groups (`X|<scope>|<reason>|<source>|<offset>`) carry rejected records in every job.
Output prefixes are `<root>/<stage>/...` per the path rule above. The manifest's `s3_prefixes` name where
raw inputs would live on S3, but `s3://` inputs are refused until a mapping rule exists.

### J01 DblpExtract

| | |
| --- | --- |
| Jobs | Two Hadoop jobs, reported as one result and one sidecar. |
| Input format | `DblpXmlInputFormat`, which splits plain XML on complete records (see below). Gzip is one split. |
| Input K, V | `LongWritable` record offset; `Text` status, declared entities, and record XML. |
| Map output | `R|dblp-work|<key>` sort `<inverted mdate>SOH<hash of raw text>SOH<source>SOH<offset>`, V everything the record contributes: its lines, field rejects, enrichment, and raw text. |
| Reducer | The first (newest `mdate`) writes `works`, `mentions`, `identifiers`, `attributes`, its field rejects, and its enrichment for the second phase. Any other is `duplicate-superseded`, and leaves nothing else behind. |
| Second phase | Reads the surviving records' enrichment. Map `C|venues|<key>` sort `<rank><hash of source facts>`. Reduce: one `Venue`, with a group count; a `proceedings` record outranks a work's mention of it. It is a separate job because whether a record survived is known only after the first shuffle. |
| Rejects | `undefined-entity`, `malformed-xml`, `truncated-record`, `record-too-large`, `unsupported-record-type`, `missing-key`, `missing-title`, `invalid-title`, `missing-year`, `year-out-of-range`, `schema-failure`, `duplicate-superseded`; field-level `invalid-identifier`. |
| Fixture | `datasets/samples/dblp/dblp-sample.xml`, `datasets/samples/synthetic/dblp-edge-cases.xml`, `DblpReaderSuite`, `NormalizerSuite`, `ChainIntegrationSuite`. |

Record types: `article`, `inproceedings`, `incollection`, `book`, `phdthesis`, `mastersthesis` are
works. `proceedings` is a venue, plus its editor attributes. `www`, `person`, `data` are
`unsupported-record-type`. Editors have no role in core's `AuthorMention`, so a work's or a volume's
editors are kept as attributes: names as `dblp-editor`, valid ORCID iDs as `dblp-editor-orcid`. The two
are separate values, so a record with several editors does not say which iD is whose.

**Record boundaries.** The scanner reads every file from its first byte, whatever the split, so the
records are a pure function of the file's bytes. A record belongs to the split containing the `<` of its
opening tag, and a reader reads past its split end to finish the last record it owns. So every record
has exactly one owner at every split point, even with a comment or CDATA section between records
holding a record shape, which no reader starting mid-file could recognise.

**Cost of that guarantee.** A split of a plain XML file reads the file from its start to its own end, so
a plain file costs about `file size x splits / 2` bytes read in total. That figure is calculated, not
measured. dblp's dump is gzip, which saves only this re-scan cost: a gzip file is one split, so J01 reads
the whole dump in one mapper. See "Open before EMR runs".

A record is any element directly under the root, so an unknown type is rejected rather than skipped.
The first element is the root unless its name is a dblp record type or it has a `key` or `mdate`
attribute, and `dblp` is never a record. Comments, processing instructions, and CDATA are text. Only the
record's own name is tracked, as a depth count, so a scan is linear and nothing grows with nesting. Any
other tag passes through, and the XML parser refuses one that does not balance.

An open tag with a `key` or `mdate` attribute starts a new record even inside another, because only
dblp's top-level elements have them, and the record it interrupts is `truncated-record`. So a missing
close tag or an unbalanced quote costs one record. A stray `<!NOTE don't>` ends at its first `>`: only a
`DOCTYPE` before the first element tracks quotes.

**End of input.** A stream cut after a whole record name, or inside a record's attributes, is
`truncated-record`. A stream cut inside a partial tag name (`<artic`), the root's own tag, or a comment,
instruction, CDATA section, or declaration sets the counter
`scholarchain.detail/DBLP_INPUT_ENDED_INSIDE_MARKUP`. It is set once, by the split owning where that
markup began.

**Known limits of the scanner:**

| Shape | What happens | Why it is accepted |
| --- | --- | --- |
| A nested element with a `key` or `mdate` attribute, such as `<title><cite key="b">` | It splits its record. For `<article key="a"><title>See <cite key="b">ref</cite>.</title><year>2020</year></article>` the records are `article` (`truncated-record`), `cite`, and `year` (both `unsupported-record-type`). | It cannot be told apart from a missing close tag, and telling them apart is what keeps a bad record from costing the rest of the file. **Accepted limit, untested on the full distribution. A full-file scan is required before any EMR run.** The only evidence is thin: a throwaway scan of the 32 MiB prefix found none of its 315,117 tags with `key=` or `mdate=` inside an open record. That prefix is 3.0% of the compressed snapshot, with 3 `article` records, no journals, and no `www` or `person` records, so the count says little about the rest of the dump. The full dump is not on this machine, and its download awaits human approval. `dblp.dtd` is not in this repository and was not read, so nothing here says whether the DTD allows these. |
| A record with no close tag whose successor has neither attribute | It absorbs that successor. Both are refused by the XML parser, and the scan resynchronises at the next tag with either attribute. | The same rule. |
| An unterminated comment, instruction, or CDATA section inside a record | The rest of the file is swallowed. The record is `truncated-record`, later records are not read, and the counter above is set. | XML gives no way to tell where it should have ended. |
| A `key` or `mdate` attribute past the 1 MiB open-tag cap, after a record with no close tag | It does not interrupt that record. `<article key="a"><title>U.</title>` then `<article pad="...1 MiB..." key="b">...</article>` then a record `c` gives INPUT 2: `a` and `b` end as one `truncated-record`, whose reject holds a preview and a checksum of all of it, and `c` is kept. | It takes two defects at once. Seeing that attribute would mean holding a tag of any size, because if it starts a new record its bytes belong to that record and not the one already open. Under the root, a tag like this is a record anyway, so it costs nothing on its own. A self-closed tag past the cap is still recognised, because that needs no bytes held. |
| An unbalanced quote in a real `DOCTYPE` before the first element | The rest of the file is swallowed, and the counter above is set. | A `DOCTYPE` has to track quotes, as a value can hold `>`. |

**Entities.** They come from the HTML Latin-1 table and the file's internal DTD subset. A declaration
inside a comment does not count, a reference inside a comment, instruction, or CDATA is not a reference,
and a declared value's quotes and angle brackets are escaped, so it cannot inject an attribute. A bare
`&` in a value stays malformed XML and rejects the record using it. External entities are
never loaded, and expansion is one pass, capped at the record limit.

**Lone surrogates and refused keys.** Core's `sourceKey` and `token` refuse a lone surrogate, because
UTF-8 writes one as `?`. No source record can bring one to a key:

- A JSON line holding one is a `malformed-json` record reject before any field is read.
- A surrogate character reference in dblp XML is `malformed-xml`, including through a declared entity.
- Decoding bytes gives replacement characters, never a surrogate.
- Core's name and title rules remove one from the values blocking keys are built from.

`Digests.sha256Hex` still keeps such strings apart for anything else that reaches it, such as a member
line edited to hold an escape: it hashes their UTF-16 code units behind a 0xFF byte instead of UTF-8. The
digest of well-formed text is unchanged. That covers digests only. A value holding one is still written
as `?` if it reaches an output, and `rawSha256` stays the checksum of the text as written.

A refused key never disappears silently:

| Key | Result |
| --- | --- |
| dblp, OpenAlex, or Crossref record key, OpenCitations `oci` or PID used as an anchor or `RecordRef` key | Record reject, `missing-key`. An unusable OMID costs the row even when the side has a DOI. |
| dblp author name | Field reject, `invalid-identifier`. The slot stays, under its raw name, with no key. |
| dblp or Crossref venue key, such as a container title over 1024 characters | Field reject, `invalid-identifier`. The work stays, with no venue. |
| OpenAlex topic or hierarchy ID | Field reject, `invalid-identifier`, once per distinct level and ID, so `primary_topic` repeating an entry of `topics` reports once. Only that level is lost. |

**Missing values.** Core's `Topic`, `Venue`, and `Institution` each need a key and a name. A source value
with only one of them cannot become that record, so it is reported, and what it has is kept as a source
attribute:

| Source value | Field reject | Kept as |
| --- | --- | --- |
| OpenAlex topic or hierarchy level with no ID | `missing-key` | `openalex-topic-name` on the work |
| OpenAlex topic or hierarchy level with no name | `missing-name` | `openalex-topic-id` on the work |
| OpenAlex venue with no ID | `missing-key` | `openalex-venue-name` on the work |
| OpenAlex venue with no name | `missing-name` | `openalex-venue-id` on the work |
| OpenAlex institution with an ID and no name | `missing-name` | `openalex-affiliation-ror`, `openalex-affiliation-id` on the mention |
| Crossref institution with a ROR ID and no name | `missing-name` | `crossref-affiliation-ror` on the mention |
| Crossref venue with an ISSN or short title and no container title | `missing-name` | `crossref-venue-id`, `crossref-venue-short-name` on the work |
| Topic, level, or venue with neither | `missing-key` | Nothing is left to keep |

The work's `venueId` and `topicIds`, and the mention's institution link, stay empty for these, because
no record exists for them to point to.

**A topic's parent.** A topic points to its nearest surviving ancestor, or to none. So a missing
`parentTopicId` means no parent is known, not that the topic is a root. With `domain` and `field` both
dropped, `subfields/1705` has no parent, and the two field rejects on that source record say what was
lost. A level the source does not state at all gets no reject.

### J02 SourceNormalize (one job per dataset)

| | |
| --- | --- |
| Jobs | Two Hadoop jobs, as J01, when the dataset has enrichment. |
| Input format | `BoundedLineInputFormat`, JSON Lines. It cuts a line at the cap instead of skipping it as Hadoop's own cap does, and skips a UTF-8 byte order mark at the start of a file, as Hadoop's own reader does. Every later job reads through it too. |
| Input K, V | `LongWritable` line offset; `Text` line. |
| Map output | As J01. Dedupe keys: `openalex-work|<W id>`, `crossref-work|<doi>`, `opencitations-row|<oci>`, `ror-organization|<ror>`. |
| Reducer | As J01. Outputs: OpenAlex `works`, `mentions`, `mention-institutions`, `identifiers`, `attributes`, `abstracts`, `venues`, `topics`, `institutions`. Crossref `works`, `mentions`, `mention-institutions`, `attributes`, `venues`, `institutions`. OpenCitations `citations` (core `GraphEdge` `CITES`), `identifiers`, `attributes`. ROR `institutions`, `attributes`. |
| Rejects | `malformed-json` (including a string with a lone surrogate, which UTF-8 cannot hold), `record-too-large`, `missing-key`, `missing-title`, `invalid-title`, `year-out-of-range` (including a fractional year), `self-citation`, `schema-failure`, `duplicate-superseded`; field-level `invalid-identifier`, `missing-author-name`, `missing-key`, `missing-name`, `missing-year` (a year that is not a number; the work stays, with no year), `schema-failure` (an attribute failing its contract). |
| Year | OpenAlex and Crossref keep a work with no year, with `year = None`, counted as `WORK_WITHOUT_YEAR` in `scholarchain.detail`. dblp still rejects it, as `missing-year` in `scholarchain.rejected`. Crossref reads `issued`, then `published`: an absent, null, or empty date is simply no date, and a present but malformed structure, such as `"issued":2020` or `{"date-parts":[2020]}`, is a field-level `missing-year`, and the next field is still read. `None` stays through every later job: exact identifiers do not read it, blocking emits no `year` key and no `year=` fallback, candidates have no `year_gap`, and teams, author-paper records, pairs, and the export carry it unchanged. |
| Fixture | The samples of each dataset, `datasets/samples/synthetic/openalex-edge-cases.jsonl`, `NormalizerSuite`. |

OpenAlex `citedWorkIds` are OpenAlex-anchored because a cited work is known only by its W ID; a cited
work with a DOI has a DOI-anchored ID elsewhere. The exact index (where OpenCitations rows carry both)
connects them, and resolving that belongs to a later stage. OpenCitations rows carry no title, so they
give a `GraphEdge` and no `WorkRecord`. Crossref abstracts are never read, because of their license.

### J03 ExactIdentifierIndex (one job per dataset)

| | |
| --- | --- |
| Input | `works`, `mentions`, `institutions`, `identifiers` of J01 or J02, chosen by directory. |
| Map output | `E|<kind>|<type>|<value>` sort the record reference, V an `ExactIdentifierEntry`. |
| Reducer | Writes `entries`, sorted. A repeated `(key, record)` counts `DUPLICATE`. |
| Counters | `MISSING_KEY` counts a record holding no exact identifier. It is common and not a reject. |
| Rejects | `schema-failure`; field-level `invalid-identifier`. |
| Fixture | `CommonSuite`, `ChainIntegrationSuite`. |

Indexed: DOI, arXiv, ORCID, ROR, OpenAlex (work, author, institution), Semantic Scholar. ORCID, arXiv,
and Semantic Scholar are excluded as datasets and are indexed when they appear inside selected sources.

### J04 ExactIdentifierJoin (two jobs)

| | J04a ExactClaimAttach | J04b ExactIdentifierJoin |
| --- | --- | --- |
| Input | Every J03 `entries`. | `claimed-entries`. |
| Map output | `K|<kind>|<record>` sort `<type>SOH<value>`, V the entry. | `J|<kind>|<type>|<value>` sort the record, V a `ClaimedEntry`. |
| Reducer | Attaches all of a record's identifiers to each entry (a record holds a handful). A repeat counts `DUPLICATE`. Writes `claimed-entries`. | Streams the group, holding at most `--max-exact-group-size` members. Two or more give `ExactIdentifierMatch` via core's `create`, which derives conflict. A conflict counts `CONFLICT`. |
| Oversize | N/A | Over the maximum: `OVERSIZE_BLOCK`, plus `OversizeBlock` (`not-expanded`) for a blockable kind or `oversize-exact-group` for an institution. |
| Counters | | `SINGLETON_IDENTIFIER_KEY` in `scholarchain.detail`. `scholarchain.max/largest-exact-group`. |
| Rejects | `schema-failure`. | Field-level `oversize-exact-group`, `schema-failure`, since they refuse a group. |
| Fixture | `ChainIntegrationSuite`. | `ChainIntegrationSuite`; `RobustnessSuite` for both oversize branches. |

These are observations. Entity resolution decides what they mean.

### J05 BlockingKey (up to three jobs)

| | J05a BlockMembers | J05b BlockingKey | J05c BlockingKeyFallback |
| --- | --- | --- | --- |
| Input | `works`, `mentions` of dblp, OpenAlex, Crossref. | `members`. | J05b `fallback-input`. |
| Map output | `T|<source>|<key>` sort `0` (work) or `1<position>`, V the record. | `B|<kind>|<type>|<value>` for each primary key, sort the record, V a `BlockMember`. | As J05b, on the given key. |
| Reducer | Joins a work with its mentions; writes one `BlockMember` each, holding year and peer surnames. Peer lists are capped at 50. | `BlockReducer`, below. | `BlockReducer` in fallback mode. |
| Rejects | `schema-failure`, `orphan-mention`. | Field-level `missing-key` when no key can be built; field-level `schema-failure`. | Field-level `schema-failure`. |
| Fixture | `ChainIntegrationSuite`, `RobustnessSuite`. | `BlockingSuite`, `ChainIntegrationSuite`, `RobustnessSuite`. | The oversize fixture in `ChainIntegrationSuite`. |

**J05 reads all records, not only unmatched ones.** The specification's job chain says "unmatched
records". J05 blocks every work and mention, so entity resolution still sees features for an exactly
matched pair, and whether an exact match settles a pair is its decision, not this stage's. The one
exception is a pair sharing a stable ID, which core refuses, and which J06a counts.

Keys, built by `BlockingKeys` from core's `Normalization`: researcher `normalized-name` (without
dblp's homonym suffix), `initials` (first initial and surname), `coauthor-context` (surname and each
of the two smallest peers), `affiliation` (surname and three affiliation tokens). Work `title`, `year`
(with three title tokens), `venue` (with two). A value over core's 1024-character limit is hashed.

Fallback keys are `composite`, `<parent type>:<parent value>|<narrowing>`: researcher `year=`,
`coauthor=`, `affiliation=`; work `year=`, `source=`, `title=` (first eight code points).

**Oversize policy.** Maximum block size `B` is `--max-block-size`.

1. `BlockReducer` writes every member to `block-keys` as it streams and holds at most `B` of them, so
   its memory is bounded by `B` whatever the group's real size. A bigger reducer is not the strategy.
2. A block of at most `B` members goes to `ready-blocks`.
3. A J05b block over `B` counts `OVERSIZE_BLOCK`, writes `OversizeBlock` with `fallback-keys`, and sends
   members to `fallback-input` under their fallback keys. The key itself gives no pairs.
4. A J05c block over `B` counts `OVERSIZE_BLOCK`, writes `OversizeBlock` with `not-expanded`, and gives
   no pairs. Fallback keys are not re-keyed. A member with no fallback key counts
   `OVERSIZE_MEMBER_WITHOUT_FALLBACK_KEY`.

### J06 CandidateJoin (two jobs)

| | J06a CandidatePairs | J06b CandidateJoin |
| --- | --- | --- |
| Input | `ready-blocks` of J05b and J05c. | `keyed-pairs`. |
| Map output | `B|<kind>|<type>|<value>` sort the record, V a `KeyedMember`. | `C|<kind>|<left>|<right>` sort the key, V a `KeyedPair`. |
| Reducer | Holds the block (at most `B`) and expands every pair, with features. A larger group fails the task, as a pipeline bug. Pairs sharing a stable ID count `PAIR_WITH_SAME_RECORD_ID`: core rejects them, and they are an exact match. | Consolidates the keys that found a pair into one `MatchCandidate`, via core's `create`. Each extra key counts `DUPLICATE`. |
| Rejects | None. | Field-level `schema-failure`, since it refuses a group. |
| Fixture | The oversize fixture in `ChainIntegrationSuite`, `RobustnessSuite`. | `BlockingSuite`, `ChainIntegrationSuite`. |

**Expected candidate counts.** A block of `s` members gives `s(s-1)/2` pairs in J06a, so one key gives
at most `B(B-1)/2`, and a run gives at most that many per key. J06b has at most as many candidates as
J06a has pairs.

Features (`CandidateFeatures`, set `hadoop-candidate-features-v1`) are measurements: researcher
`name_token_jaccard`, `peer_surname_jaccard`, `affiliation_token_jaccard`, `year_gap`; work
`title_token_jaccard`, `author_surname_jaccard`, `year_gap`; categorical agreement on `orcid`,
`source_author_key`, `homonym_suffix`, `initials`, `surname`, `doi`, `arxiv`, `venue`; plus
`source_pair` and `same_source_key`. Nothing here scores, thresholds, or decides. Entity resolution
does that from these values.

### J07 PublicationTeam (one job per dataset with works)

| | |
| --- | --- |
| Input | `works`, `mentions` of one dataset. |
| Map output | `T|<source>|<key>` sort `0` or `1<position>`. |
| Reducer | One `MentionTeamRecord` per retained work, including an empty one, and one `AuthorPaperRecord` per mention. A team is bounded by one source record, whose size the record reader caps. |
| Counters | `OVERSIZE_AUTHOR_TEAM`, over either the threshold or the limit. `scholarchain.max/max-team-size`. |
| Rejects | `schema-failure`, `orphan-mention`. |
| Fixture | `ChainIntegrationSuite`, `RobustnessSuite`. |

### J08 CoauthorPairExpansion (one job per dataset with works)

| | |
| --- | --- |
| Input | J07 `teams`. |
| Map output | Pairs are generated here, lazily. `P|<source>|<key>` sort `<left position><right position>`, V a `MentionPairCandidate`, validated by core's `create`. |
| Reducer | Streams the pairs, unconsolidated. `EMITTED_PAIR`. `scholarchain.max/largest-pair-expansion`. |
| Rejects | `schema-failure`; field-level `oversize-team-not-expanded`, and field-level `schema-failure` for a pair core refuses. |
| Fixture | `PairExpansionSuite`, `ChainIntegrationSuite`, `RobustnessSuite`. |

A team of `n` gives exactly `n(n-1)/2` pairs. A person listed twice is still two mentions, so that pair
is emitted with `sameAuthorKey` set.

**Validation cost.** Every pair goes through core's `create`, which recomputes two mention IDs and the
provenance run ID. J09 validates each pair again when it decodes it. One local `PairValidationTiming` run
on one machine, before later code changes, measured about 19 microseconds a pair in one thread. For a team
at the default limit of 5000 (12,497,500 pairs), that was 236 s of the 628 s J08 took in that run. Whether
the machine was otherwise idle was not recorded, so read these as rough sizes, not current figures.

**Oversize team policy.** Over `--oversize-team-threshold`: counted as `OVERSIZE_AUTHOR_TEAM` and
**still expanded**, with `oversizeTeam` set. Over `--team-expansion-limit`: counted, stays in `teams`,
and is **not expanded**, with one `oversize-team-not-expanded` line giving the pair count it would have
produced. A limit below the threshold is allowed, and a team over either is counted.

### J09 GraphCandidateExport

| | |
| --- | --- |
| Input | The normalised records, teams, author-paper records, and pairs of all datasets. |
| Map output | `G|<export dir>|<record identity>` sort `<rank><hash>`, V the line, validated by its contract. |
| Reducer | One line per identity, unchanged, written to `work`, `author-mention`, `team`, `author-paper`, `pair-candidate`, `topic`, `institution`, `venue`, `citation`, `enrichment-attribute`, `enrichment-abstract`, `enrichment-mention-institution`. A ROR-dataset institution outranks another dataset's. |
| Decisions | Match decisions do not exist until Phase 5, so J09 reads none and exports none. |
| Rejects | `schema-failure` (including an identity holding a control character). |
| No input | When nothing is exportable, no Hadoop job runs, and the job is recorded with a sidecar of zero counts. |
| Fixture | `ChainIntegrationSuite`, `RobustnessSuite`. |

## Record formats

Everything another stage reads uses a core contract: `WorkRecord`, `AuthorMention`, `Venue`,
`Institution`, `Topic`, `GraphEdge`, `ExactIdentifierEntry`, `ExactIdentifierMatch`,
`BlockingKeyRecord`, `OversizeBlock`, `MatchCandidate`, `Provenance`, and the pre-resolution records
in core's `model/PreResolution.scala`:

| Output | Export directory | Core record |
| --- | --- | --- |
| `teams` | `team` | `MentionTeamRecord` |
| `author-papers` | `author-paper` | `AuthorPaperRecord` |
| `pair-candidates` | `pair-candidate` | `MentionPairCandidate` |
| `attributes` | `enrichment-attribute` | `SourceAttributeRecord` |
| `mention-institutions` | `enrichment-mention-institution` | `MentionInstitutionRecord` |
| `abstracts` | `enrichment-abstract` | `AbstractTextRecord` |

These hold source facts, never a researcher ID, outcome, or confidence. Core's `PublicationTeam`,
`AuthorshipRecord`, and `CoauthorPairCandidate` come later, once mentions are mapped to researchers.
An attribute that fails its contract is a field-level `schema-failure`, which costs that value and
not the record.

Private to this module: `RejectedRecord`, which is Hadoop's by assignment, and the internal records
`BlockMember`, `KeyedMember`, `KeyedPair`, and `ClaimedEntry`, which do not leave it. They are in
`common/HadoopRecords.scala`.

## Tests

`src/test` runs under `sbt check`, including the integration tests, which are real jobs through
LocalJobRunner: `ChainIntegrationSuite` (whole chain, oversize policies, determinism, split
independence, idempotency, sidecars) and `RobustnessSuite` (hostile and unusual input). `DblpReaderSuite`, `NormalizerSuite`, `PairExpansionSuite`,
`BlockingSuite`, and `CommonSuite` cover the pure code. `MixedSnapshotLabelsSuite` covers
`--allow-mixed-snapshot-labels`, and `LocalBoundedRunModesSuite` checks each bounded-run mode's
arguments and output directory without running a job. `src/it` holds nothing yet: the heavier runs over
raw data are `LocalBoundedRun raw-dblp-prefix` and `raw-dblp-prefix-spread`, run by hand, and `PairValidationTiming` measures pair
validation cost, also by hand.
