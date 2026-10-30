# Schema notes: ROR organizations (`ror`)

Owner: dataset-engineer. Raw fields only. Core mapping is domain-engineer's contract.

- Upstream: REST API v2 `GET https://api.ror.org/v2/organizations/{id}` (schema_version 2.1 in
  `admin.last_modified`). The Zenodo data dump uses the same v2 record shape.
- Sample: `datasets/samples/ror/ror-organizations-sample.jsonl`. **Unprojected** v2 records, one per line, keys sorted.

## Fields

| Field | Type | Null? | Notes | Maps to |
| --- | --- | --- | --- | --- |
| `id` | URL `https://ror.org/0xxxxxxNN` | never | The bare id is `0` + 6 Crockford base32 chars + a 2-digit MOD 97-10 checksum. | `Institution` id, ROR key |
| `names[]` | list of `{value, types[], lang}` | no | `types` contains `ror_display`, `label`, `alias`, or `acronym`. **Use the entry whose types include `ror_display` as the canonical name.** `names[0]` is sometimes an acronym (for example `SZU`, `NCCU`). | `Institution.name` and aliases |
| `types[]` | list of enum | no | `education`, `facility`, `company`, `funder`, `healthcare`, `government`, `nonprofit`, `archive`, `other`. | institution kind |
| `status` | `active` / `inactive` / `withdrawn` | no | Inactive or withdrawn records can have `successor` relationships. | |
| `established` | int | yes | | |
| `locations[]` | list | no | `geonames_id` and `geonames_details` (`name` (city), `country_code`, `country_name`, `country_subdivision_*`, `lat`, `lng`, `continent_*`). | location |
| `external_ids[]` | list of `{type, all[], preferred}` | | `type`: `grid`, `isni`, `wikidata`, `fundref`. | extra linkage keys |
| `relationships[]` | list of `{type, id, label}` | may be empty | `parent`, `child`, `related`, `successor`, `predecessor`. | hierarchy |
| `links[]` | list of `{type, value}` | | `website`, `wikipedia`. | |
| `domains[]` | list of string | may be empty | | |
| `admin` | `{created, last_modified}` with `date` and `schema_version` | no | | provenance |

## Known quirks

1. The sample is a seeded subset (15) of the ROR ids that OpenAlex institutions reference. **Not every
   ROR id in the OpenAlex sample resolves inside the ROR sample.** Joins must tolerate misses.
2. OpenAlex stores ROR as a URL. Strip `https://ror.org/` before joining.
