# Synthetic edge cases (`datasets/samples/synthetic/`)

Owner: dataset-engineer. **These files are hand-constructed and are not upstream data.** They follow
the upstream formats so that parsers, rejection paths, and entity resolution can be tested
with known expectations. Every record states its expectation inline. dblp records use
`<note type="synthetic-expectation">`. OpenAlex lines use `"_synthetic": true` and `"_expectation"`.

Conventions: dblp keys start with `synthetic/`. OpenAlex ids use the reserved-looking range
`W9000000000x` / `A9000000000x`. Fake DOIs use the example prefix `10.5555`. The only ORCID
person is ORCID's published fictitious identity Josiah Carberry (`0000-0002-1825-0097`, valid check digit).

## dblp-edge-cases.xml (13 records)

| Key | Expectation |
| --- | --- |
| `synthetic/dblp/MissingTitle01` | REJECT: no title |
| `synthetic/dblp/MissingYear01` | REJECT: no year |
| `synthetic/dblp/DuplicateKey01` (x2) | DEDUPLICATE: same key twice; keep the later `mdate` |
| `synthetic/dblp/InvalidDoi01` | ACCEPT_WITHOUT_DOI: `ee` is not a DOI |
| `synthetic/dblp/DoiCaseVariant01` | MATCH: `dx.doi.org` and mixed case normalise to the real `10.1109/igarss.2003.1295372` |
| `synthetic/dblp/UnicodeNfd01` | NORMALISE: NFD combining marks must equal the NFC names in the real sample |
| `synthetic/dblp/OrcidAlias01`, `OrcidAlias02` | MATCH: same ORCID, different name spellings |
| `synthetic/dblp/BadOrcidChecksum01` | DROP_IDENTIFIER: ORCID `0000-0002-1825-0098` fails MOD 11-2 (deliberate) |
| `synthetic/dblp/YearOutOfRange01` | REJECT: year 2999 |
| `synthetic/dblp/HomonymNoSuffix01` | AMBIGUOUS: unsuffixed "Ning Xie" alongside real 0003, 0007, and 0008 |
| `synthetic/dblp/UndefinedEntity01` | REJECT_PARSE: `&notanentity;`; only this record fails, the rest of the file still parses |

## openalex-edge-cases.jsonl (6 lines)

| Line | Expectation |
| --- | --- |
| 1 `W90000000001` | ACCEPT_WITHOUT_DOI |
| 2 `W90000000002` | MATCH: upper-case DOI duplicates a real work; must not create a second WorkRecord |
| 3 `W90000000003` | ACCEPT: authorship with null author id and an institution without ROR |
| 4 `W90000000004` | FLAG_RETRACTED |
| 5 (no id) | REJECT: missing `id` |
| 6 `W90000000006` | REJECT_PARSE: truncated JSON line |

The expectations are proposals from dataset-engineer. The binding rejection and match policy belongs
to hadoop-engineer (parse and reject) and entity-resolution-engineer (match decisions).
