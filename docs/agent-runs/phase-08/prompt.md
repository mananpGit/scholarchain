Use the storage-engineer and rag-engineer in separate delegated work orders to build the embedding and S3 Vectors ingestion path.

Storage-engineer work:
- Implement a bounded embedding work queue using SQS or a manifest-driven batch design.
- Implement vector write batches through the S3 Vectors API.
- Store authoritative source text and generated profile documents in ordinary S3.
- Store vector key, researcher or community ID, relevant time window, topic or institution IDs, document type, source dataset, model version, text hash, and run ID as compact metadata.
- Detect and skip unchanged text by content hash and embedding model version.
- Record failures and retry counts in RunLedger.

Rag-engineer work:
- Define deterministic rendering templates for researcher profiles, community profiles, collaboration paths, and representative-paper summaries.
- Define chunking policies for permitted abstracts or longer text when used.
- Define embedding model versioning.
- Create retrieval smoke tests with known expected researcher, topic, or community neighbors.
- Create a compact semantic-context format for the synthesis agent.

Required indexes:
- researcher-profile-v1
- collaboration-community-v1
- paper-abstract-v1
- collaboration-path-v1
- topic-institution-summary-v1

Run the local contract tests and a bounded AWS ingestion of at least 10,000 vectors or an instructor-approved smaller corpus when the selected dataset subset does not produce 10,000 meaningful units.
Report throughput, rejected records, duplicate handling, query latency samples, index counts, metadata schema, and embedding model version.

Context:
- Phases 0-7 are done. Follow the repo's agent rules: 14-field reports with BLOCKED-ON, code-reviewer review, human gate. Agents must not run AWS, Terraform or live embedding calls. The human runs the live ingestion from a runbook the agents write.
- The five S3 Vectors indexes above already exist from the Phase 7 storage stack. Write to them. Do not create or change infrastructure. If a Terraform change is needed, report it as BLOCKED-ON infra-engineer. For the work queue, use the manifest-driven design stored in S3. Do not use SQS, because it would be a new AWS resource.
- Embeddings use Voyage voyage-4-lite at 1024 dimensions, behind a port with provider, model and dimension as config. There is no Bedrock: the AWS account is new and Bedrock quotas are unavailable. Synthesis will use the Anthropic API directly in a later phase, so no Anthropic client is needed now. Read the Voyage key from the VOYAGE_API_KEY environment variable only. Never write it to a file, log, report or test fixture. Prefer the JDK HttpClient. If a new dependency is needed, route it to build-engineer and dependency-updater.
- rag never builds AWS clients. Use storage only through the adapter ports. Do not change modules/storage internals, infra/terraform or the core storage config contracts without routing to their owners.
- Source data is the Phase 6 Round 4 export: 296,425 works, 445,088 researchers, 177,730 communities of size 2 or more, 1,601 topics, 20 path summaries. Generated profile and summary text is the main source. Real abstracts exist for only 11,996 OpenAlex works and still need a license review. Use generated paper summaries for paper-abstract-v1 unless the license is cleared, and report which you used.
- The bounded Neptune subset (1,417 researchers and 11,803 works) can be a first slice, but the ingestion must reach 10,000 vectors in total. No instructor approval exists. If the data yields fewer than 10,000 meaningful units, report the shortfall and stop. Do not lower the target.

