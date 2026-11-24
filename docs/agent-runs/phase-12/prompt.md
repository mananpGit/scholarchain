Use the infra-engineer agent to create the ScholarChain AWS infrastructure under infra/terraform and the approved operational scripts under scripts.
  
  Required Terraform modules or equivalent organization:
  
  1. Foundation
  - Provider versions pinned.
  - Remote state design documented.
  - Required tags.
  - Budget and cost-allocation tags where course accounts allow.

  2. Network
  - VPC in at least two Availability Zones.
  - Public subnets only for approved ingress components.
  - Private application and data subnets.
  - Route tables, NAT or controlled egress, and VPC endpoints where justified.
  - Security groups chained by service role rather than broad CIDR access.

  3. Identity and encryption
  - Least-privilege roles for EMR, ECS tasks, Step Functions, deployment execution, loaders, and runtime readers.
  - Separate runtime and deployment permissions.
  - KMS keys or approved AWS-managed encryption choices.
  - Secrets Manager records referenced by ARN, never secret values in Terraform source or plans.

  4. Data lake
  - Raw, curated, graph, RAG, artifact, log, and report S3 buckets or prefixes.
  - Versioning where needed.
  - Encryption, public-access blocking, lifecycle rules, and deletion safeguards.
  - Glue catalog resources when used.

  5. EMR
  - Hadoop and Spark applications.
  - Managed scaling or instance-fleet policy.
  - Log and bootstrap configuration.
  - Bounded default capacity.
  - Spot task capacity only when failure behavior is handled.

  6. DynamoDB
  - Required tables and indexes.
  - On-demand or autoscaled provisioned capacity with justification.
  - Point-in-time recovery where appropriate.

  7. Neptune
  - Cluster or serverless configuration.
  - Subnet and parameter groups.
  - Encryption, backups, deletion protection for non-ephemeral environments.
  - Loader role and read-only runtime role.

  8. S3 Vectors
  - Vector bucket resources.
  - Index resources for every required index.
  - Encryption, tags, and access policies.
  - Use current Terraform provider resources supported at implementation time and pin the provider version.

  9. Optional OpenSearch
  - Deploy only when used by an implemented and evaluated hot or hybrid tier.
  - Define access, encryption, logging, and capacity policy.

  10. Runtime compute
  - ECR repositories with immutable Git SHA tags and scan-on-push.
  - ECS cluster and Fargate task definitions.
  - Services for query, graph retrieval, vector retrieval, ranking, answer synthesis, verification, and workers, or a justified consolidation that preserves independent scaling where needed.
  - Internal service discovery and approved ingress.

  11. Workflow and messaging
  - Step Functions state machines.
  - SQS queues and dead-letter queues.
  - EventBridge rules when used.

  12. Observability
  - CloudWatch log groups.
  - Dashboards and alarms.
  - Metrics for EMR, ECS, SQS, Neptune, DynamoDB, S3 Vectors clients, API latency, LLM usage, and errors.

  13. Cost and safety
  - Bounded defaults.
  - Environment-specific variable files without secrets.
  - Deletion protection for stateful resources in persistent environments.
  - Explicit cleanup mode for the course environment.

  Required scripts:
  - plan.sh
  - deploy.sh
  - rollback.sh
  - smoke-test.sh
  - run-bounded-pipeline.sh
  - cleanup.sh

  Script requirements:
  - bash strict mode.
  - No interactive prompts inside agent-run scripts.
  - Refuse dirty source trees before deployment.
  - Tag images by Git SHA.
  - Print greppable step markers.
  - Verify the deployed revision.
  - Fail loudly with evidence.
  - Never hide terraform plan output.
  - Cleanup requires explicit human invocation and lists affected resources before deletion.

  Run terraform fmt -check, terraform validate, a non-destructive plan, shell syntax checks, and security scans selected by the team.
  Present the complete plan summary, add/change/destroy counts, estimated high-cost resources, stateful replacements, IAM changes, and required human actions. Do not apply.

  Additions and overrides for this phase:
  - You have no credentials, so do not run terraform plan or any AWS call. Run init -backend=false, fmt -check,
    validate, bash -n and shellcheck (the only scanner available). Still present the full plan summary from the
    work order (add/change/destroy counts, high-cost resources, stateful replacements, IAM changes, human actions),
    derived from the Terraform source and labelled expected. The human runs the real plan afterwards and compares.
  - Read infra/terraform/storage, infra/terraform/neptune-burst and infra/scripts first. Existing Phase 7/8 resources
    (6 DynamoDB tables, S3 buckets, 5 S3 Vectors indexes, loader and integration-test roles) must not be replaced,
    destroyed, renamed or have their state touched: reference them. Expected stateful replacements: zero. Any change
    to the storage stack is small, separate and listed.
  - Budget $25 total (about $3 spent). Gate every costly resource (Neptune, EMR, NAT, ECS service, ingress) behind a
    variable that defaults to off. Give cost per hour and per day. No OpenSearch; EMR defined but off.
  - The service is ONE process (single instance, in-memory state): one Fargate service, desired count 1.
  - Terraform creates empty secrets only; the human sets the values.
  - .gitignore ignores *.tfvars and tracks *.tfvars.example: commit the environment files as *.tfvars.example. Do not
    edit .gitignore except to propose a narrow exception, listed in the report.
  - Add from Phases 9-11: QueryAudit table (runtime PutItem/GetItem only); snapshot-prefix read; LLM-key secret
    access; API-key secret; s3vectors:ListVectors for the loader role; a read-only role for the live suite
    (GetObject on semantic-context/*, GetItem on the metric cache, s3vectors read); an empty test vector index
    for the A5 suite.
  - Ingress: compare ALB and API Gateway (an ALB without a domain is HTTP only). Default: API Gateway HTTP API with a
    VPC link. Egress: compare NAT (live window only, behind a variable) and a public-IP task. Default: NAT.
  - Before reporting, hand the Terraform to the code-reviewer for a read-only IAM and exposure review.