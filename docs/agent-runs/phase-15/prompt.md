Use the experiment-engineer agent to execute approved ScholarChain data and elasticity experiments without modifying production algorithms.
  Experiment A: Hadoop and Spark baseline
  - Run the bounded corpus at minimum EMR capacity.
  - Record input records, output records, task counts, duration, shuffle, failures, and estimated cost.
  Experiment B: Hadoop and Spark burst
  - Run a larger manifest or higher partition count.
  - Observe EMR managed scaling or the approved instance-fleet response.
  - Record requested, provisioned, and released capacity over time.
  Experiment C: embedding backlog
  - Enqueue a controlled number of text chunks.
  - Observe SQS queue depth, embedding-worker task count, throughput, retry count, and drain time.
  Experiment D: query load
  - Run at least four concurrency levels such as 1, 10, 50, and 100 concurrent clients, adjusted for budget.
  - Measure p50, p95, p99 latency, throughput, error rate, ECS task count, CPU, memory, Neptune latency, DynamoDB throttles, vector-query latency, and LLM latency.
  Experiment E: retrieval modes
  - Compare graph-only, S3-Vectors-only, and fused retrieval.
  - If OpenSearch is implemented, compare the hot or hybrid tier as a fourth mode.
  Experiment F: failure and recovery
  - Trigger one safe failure such as a worker termination, transient downstream failure, or poison message.
  - Show retry, dead-letter, idempotency, and recovery behavior.
  Rules:
  - Every experiment has a committed YAML or JSON manifest.
  - Raw metrics are immutable after collection.
  - Derived plots and tables are reproducible from scripts.
  - Record commit SHA, dataset snapshot, configuration, resource limits, start and end time, Region, and run IDs.
  - Never silently discard failed runs.
  - Do not tune the implementation during a run and report the result as one experiment.
  Produce raw data, plots, a results summary, and a limitations section.
  
  Required scaling rules include:
  | Component | Required rule or policy | Required evidence |
  |---|---|---|
  | EMR | Managed scaling or justified fleet policy with bounded minimum and maximum | Node or capacity units over time, pending work, duration |
  | Embedding workers | ECS target tracking or step scaling on SQS backlog per task | Queue depth, desired and running tasks, drain time |
  | Graph retriever | ECS target tracking on CPU or request count with latency alarm | Task count, CPU, p95 latency |
  | Vector retriever | ECS target tracking on CPU or request count | Task count, query latency, errors |
  | Rank and synthesis services | Queue depth, CPU, or request-based scaling with bounded maximum | Task count, queue, p95 latency, LLM latency |
  | DynamoDB | On-demand or autoscaled provisioned capacity | Consumed capacity and throttles |
  | Step Functions and SQS | Retry and dead-letter policy rather than manual polling loops | Execution state, retries, dead-letter count |
  
  Context and scope for this session (this wins where it conflicts with the text above):
  AUTHOR ONLY. Write manifests and commands; do not run any experiment and make no AWS or
  Anthropic/Voyage calls. The human commits, approves and runs each manifest with
  scripts/run-experiment.sh. Read that script's header in full first: manifests are JSON under
  experiments/manifests/<id>.json with the fields listed there. Leave approval.approved=false;
  the human sets approval after review.
  Facts: dev service is deployed (revision 3, image 77d3376); git_commit_under_test is
  77d33763eb9982d3ad972d59fb4a02738989756b; region us-east-2; environment "cloud" for live runs
  and "local" for offline ones; the dataset manifest version must equal manifest_version in
  datasets/dataset-manifest.yaml. Neptune, EMR, pipeline orchestration and interface endpoints
  are OFF and are enabled by the human through the normal plan and apply (infra-engineer), not by
  you. Name resolution and graph reads need Neptune. The query route is throttled at about 1
  request per second at the API Gateway stage (shared bucket): plan for 429s and record them as
  a measured result. Each paid query costs about 0.02 USD.
  Found by the human in the repo: there is exactly one ECS service (the API service), no
  embedding-worker service, and no Scala code that consumes SQS; the SQS pipeline queue and its
  dead-letter queue belong to the Step Functions pipeline. EMR has instance fleets and a managed
  scaling policy (gated off). DynamoDB is on-demand. An ECS target-tracking policy for the API
  service is being added by the infra-engineer in a separate change (min 1, max 3 by default).
  Budget: all AWS experiments together about 15 USD, all paid model queries about 150. Put
  per-experiment caps in resource_limits. Experiment A uses the minimum EMR capacity.
  First task, a feasibility check from the code and Terraform (read only): for each of
  experiments A to F say what exists and what does not, including whether the code can select
  graph-only, vector-only and fused retrieval, whether OpenSearch exists, and what
  scripts/run-bounded-pipeline.sh runs for A and B. Estimate EMR cost and wall time from
  infra/terraform/runtime/emr.tf instance types. Experiment C is expected to be NOT RUN
  (no worker, no SQS consumer): confirm and say what, if anything, can be measured instead.
  Write manifests and commands only for what can run without changing production code. List the
  rest as NOT RUN with the reason; do not fabricate or stub results.
  Deliver: the manifests and commands, a table of feasible and not-feasible experiments with
  cost and wall-time estimates, and the 14-label report (no dates, account IDs, ARNs or
  hostnames) in the scratchpad reports folder.

