# ==================================================================== account and naming

variable "region" {
  description = "AWS region. Must equal the storage stack's region (human decision: us-east-2)."
  type        = string
  default     = "us-east-2"
}

variable "aws_account_id" {
  description = "The 12-digit AWS account this stack may touch (provider allowed_account_ids). Supplied in an uncommitted tfvars file."
  type        = string

  validation {
    condition     = can(regex("^[0-9]{12}$", var.aws_account_id))
    error_message = "aws_account_id must be 12 digits."
  }
}

variable "project" {
  description = "Project tag and name prefix."
  type        = string
  default     = "scholarchain"
}

variable "environment" {
  description = "Runtime environment. dev and staging are persistent; course is the short-lived course-demo environment that may be torn down with cleanup_mode."
  type        = string
  default     = "dev"

  validation {
    condition     = contains(["dev", "staging", "course"], var.environment)
    error_message = "environment must be dev, staging, or course."
  }
}

variable "cleanup_mode" {
  description = "Course-env teardown switch. true turns off deletion protection, lets Terraform empty and remove the EMR bucket and the ECR repository, and sets the secret recovery window to 0. Allowed only when environment = course."
  type        = bool
  default     = false

  validation {
    condition     = !var.cleanup_mode || var.environment == "course"
    error_message = "cleanup_mode may be true only for the course environment; dev and staging keep deletion protection."
  }
}

variable "cost_center" {
  description = "CostCenter tag value (cost-allocation tag)."
  type        = string
  default     = "scholarchain-phase12"
}

variable "owner" {
  description = "Owner tag value (a team or role name, never a personal e-mail)."
  type        = string
  default     = "scholarchain-course"
}

variable "extra_tags" {
  description = "Additional tags merged into the provider default tags. May not carry (case-insensitive) for-use-with-amazon-emr-managed-policies, Project or Environment. The EMR tag widens what the EMR service role may do to a resource, so it is set only on the VPC (while emr-spark-8.x EMR is on), the two app subnets, the three EMR security groups and the EMR cluster (which AmazonEMRServicePolicy_v2 requires; EMR propagates it to the instances, EBS volumes, ENIs and launch templates it creates). Project and Environment come from var.project and var.environment and must not be overridden: IAM conditions on aws:ResourceTag/Project and aws:ResourceTag/Environment (iam.tf: Step Functions EMR steps, EMR DescribeCluster) decide which clusters those roles may act on."
  type        = map(string)
  default     = {}

  validation {
    condition = length(setintersection(
      toset([for k in keys(var.extra_tags) : lower(k)]),
      toset(["for-use-with-amazon-emr-managed-policies", "project", "environment"]),
    )) == 0
    error_message = "extra_tags must not contain for-use-with-amazon-emr-managed-policies, Project or Environment (any letter case): the first would reach every resource through default_tags, and the other two would override the tags that IAM tag conditions depend on."
  }
}

# ==================================================================== storage-stack references

variable "storage_environment" {
  description = "Environment of the storage stack this runtime reads (its resources are named <project>-<storage_environment>-...)."
  type        = string
  default     = "dev"

  validation {
    condition     = contains(["dev", "staging"], var.storage_environment)
    error_message = "storage_environment must be dev or staging (the storage stack's allowed values)."
  }
}

variable "artifact_bucket_name" {
  description = "Runtime-artifact bucket (storage stack output artifact_bucket_name)."
  type        = string

  validation {
    condition     = can(regex("^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$", var.artifact_bucket_name))
    error_message = "artifact_bucket_name must be a valid S3 bucket name."
  }
}

variable "vector_bucket_name" {
  description = "S3 Vectors bucket (storage stack output vector_bucket_name)."
  type        = string

  validation {
    condition     = can(regex("^[a-z0-9][a-z0-9-]{1,61}[a-z0-9]$", var.vector_bucket_name))
    error_message = "vector_bucket_name must be 3-63 lowercase letters, digits or hyphens."
  }
}

variable "vector_index_names" {
  description = "The five runtime S3 Vectors indexes, by core configuration key."
  type        = map(string)
  default = {
    researcher-profile        = "researcher-profile-v1"
    collaboration-community   = "collaboration-community-v1"
    paper-abstract            = "paper-abstract-v1"
    collaboration-path        = "collaboration-path-v1"
    topic-institution-summary = "topic-institution-summary-v1"
  }

  validation {
    condition     = length(var.vector_index_names) == 5
    error_message = "Exactly the five configured runtime indexes are expected."
  }
}

variable "storage_kms_key_arn" {
  description = "Storage CMK (storage stack output storage_kms_key_arn). Encrypts the artifact bucket, the tables, the vector bucket; reused here for QueryAudit, the secrets, the EMR bucket, the SQS queues, and the log groups."
  type        = string

  validation {
    condition     = can(regex("^arn:aws:kms:[a-z0-9-]+:[0-9]{12}:key/[0-9a-f-]+$", var.storage_kms_key_arn))
    error_message = "storage_kms_key_arn must be a KMS key ARN."
  }
}

variable "storage_loader_role_name" {
  description = "Storage loader role name. null derives <project>-<storage_environment>-storage-loader."
  type        = string
  default     = null
}

variable "storage_integration_role_name" {
  description = "Storage integration-test role name. null derives <project>-<storage_environment>-storage-integration-test."
  type        = string
  default     = null
}

# ==================================================================== network

variable "vpc_cidr" {
  description = "CIDR of the runtime VPC. Must not overlap the neptune-burst VPC (10.42.0.0/16)."
  type        = string
  default     = "10.60.0.0/16"

  validation {
    condition     = can(cidrhost(var.vpc_cidr, 0)) && tonumber(split("/", var.vpc_cidr)[1]) <= 20
    error_message = "vpc_cidr must be a valid IPv4 CIDR of /20 or larger."
  }
}

variable "availability_zone_ids" {
  description = "Exactly two AZ IDs to use (for example [\"use2-az1\", \"use2-az2\"]), or [] for the first two available AZ names."
  type        = list(string)
  default     = []

  validation {
    condition     = length(var.availability_zone_ids) == 0 || length(var.availability_zone_ids) == 2
    error_message = "availability_zone_ids must be empty or contain exactly two AZ IDs."
  }
}

# ==================================================================== cost gates (all off by default)

variable "enable_nat" {
  description = "COSTS MONEY. One NAT gateway plus its Elastic IP for private egress (LLM and embedding APIs, ECR, Secrets Manager, CloudWatch Logs). Turn on only for a live window. Required by enable_service and enable_emr."
  type        = bool
  default     = false
}

variable "enable_interface_endpoints" {
  description = "COSTS MONEY. Interface VPC endpoints (interface_endpoint_services) in both private app subnets. Optional with NAT: keeps AWS API traffic off the NAT path."
  type        = bool
  default     = false
}

variable "interface_endpoint_services" {
  description = "Service suffixes for interface endpoints when enable_interface_endpoints is true."
  type        = list(string)
  default     = ["secretsmanager", "ecr.api", "ecr.dkr", "logs"]
}

variable "enable_service" {
  description = "COSTS MONEY. The single ECS Fargate service (desired_count 1). Requires enable_nat and a non-empty image_tag."
  type        = bool
  default     = false
}

variable "enable_ingress" {
  description = "COSTS MONEY (per request, plus the Cloud Map hosted zone). API Gateway HTTP API + VPC link + Cloud Map service discovery in front of the service. Effective only with enable_service."
  type        = bool
  default     = false
}

variable "enable_neptune" {
  description = "COSTS MONEY. A runtime Neptune cluster (one instance) in the private data subnets, reachable only from the service security group."
  type        = bool
  default     = false
}

variable "enable_emr" {
  description = "COSTS MONEY. A bounded EMR cluster (default emr-spark-8.1.0, Spark only; emr-7.x for Hadoop + Spark) with an On-Demand core fleet (plus an On-Demand task fleet and managed scaling only when emr_max_task_units > 0), idle auto-termination and a hard lifetime limit. Requires enable_nat and create_emr_bucket. Expensive scale change: the human approves cost before apply. Submitting steps is human-only."
  type        = bool
  default     = false
}

variable "create_emr_bucket" {
  description = "The EMR work bucket (logs, bootstrap script, jars, smoke runs). Needed by enable_emr; kept when EMR is turned off so a gate change never removes logs. Storage only, no hourly charge."
  type        = bool
  default     = false
}

variable "neptune_deletion_protection" {
  description = "Deletion protection on the runtime Neptune cluster in dev and staging. Turning Neptune off there is a reviewed two-step change: false first, then enable_neptune = false. The course env never protects Neptune (live window only; the graph is rebuildable)."
  type        = bool
  default     = true
}

variable "enable_pipeline_orchestration" {
  description = "Step Functions state machine for the bounded Hadoop-then-Spark pipeline, with an SQS notification queue and DLQ. No hourly charge; billed per state transition and request. Starting an execution submits EMR steps and is human-only."
  type        = bool
  default     = false
}

variable "enable_container_insights" {
  description = "COSTS MONEY. ECS Container Insights on the runtime cluster (CloudWatch custom metrics and performance logs; for one task, roughly a few USD per month while the task runs)."
  type        = bool
  default     = false
}

variable "enable_flow_logs" {
  description = "COSTS MONEY. VPC flow logs to a CloudWatch log group with bounded retention (ingestion is billed per GB)."
  type        = bool
  default     = false
}

variable "flow_logs_traffic_type" {
  description = "Traffic captured by VPC flow logs: REJECT (default, the security-relevant part at a fraction of the volume) or ALL."
  type        = string
  default     = "REJECT"

  validation {
    condition     = contains(["REJECT", "ALL", "ACCEPT"], var.flow_logs_traffic_type)
    error_message = "flow_logs_traffic_type must be REJECT, ACCEPT or ALL."
  }
}

variable "create_dashboard" {
  description = "Create the CloudWatch dashboard (free for the first 3 dashboards per account, then about USD 3 per month)."
  type        = bool
  default     = false
}

variable "create_secrets" {
  description = "Create the empty Secrets Manager secrets (USD 0.40 per secret per month, prorated). Values are set by the human, never by Terraform."
  type        = bool
  default     = true
}

variable "create_query_audit_table" {
  description = "Create the QueryAudit DynamoDB table (on-demand, no charge while idle)."
  type        = bool
  default     = true
}

# ==================================================================== service

variable "image_tag" {
  description = "Image tag deployed by the task definition: the full 40-character git commit SHA the image was built from. Empty means no task definition is registered."
  type        = string
  default     = ""

  validation {
    condition     = var.image_tag == "" || can(regex("^[0-9a-f]{40}$", var.image_tag))
    error_message = "image_tag must be empty or a full 40-character lowercase git SHA."
  }

  # Cross-variable check (Terraform >= 1.9), so this message appears instead of an index error.
  validation {
    condition     = !var.enable_service || var.image_tag != ""
    error_message = "enable_service = true needs image_tag (the full git SHA of an image already pushed to ECR)."
  }
}

variable "ecs_service_max_capacity" {
  description = "COSTS MONEY above 1. Upper bound for ECS service target-tracking autoscaling (min is fixed at 1). Default 1 keeps the single in-memory-state task (human decision); raise it only for a recorded scaling run and set it back to 1 before any deploy, rollback or verify. Bounded to 1..4 so Fargate cost is capped at 4 tasks."
  type        = number
  default     = 1

  validation {
    condition     = var.ecs_service_max_capacity >= 1 && var.ecs_service_max_capacity <= 4 && floor(var.ecs_service_max_capacity) == var.ecs_service_max_capacity
    error_message = "ecs_service_max_capacity must be a whole number from 1 to 4."
  }
}

variable "ecs_cpu_target_percent" {
  description = "Average service CPU percent that ECS target-tracking autoscaling holds. May be lowered for a recorded scaling experiment. Capped at 80 so the target stays below the existing 85 percent ecs-cpu-high alarm."
  type        = number
  default     = 60

  validation {
    condition     = var.ecs_cpu_target_percent >= 10 && var.ecs_cpu_target_percent <= 80
    error_message = "ecs_cpu_target_percent must be from 10 to 80."
  }
}

variable "task_cpu" {
  description = "Fargate task CPU units."
  type        = number
  default     = 1024
}

variable "task_memory" {
  description = "Fargate task memory (MiB). The JVM heap is 75 percent of it (packaging/services/Dockerfile)."
  type        = number
  default     = 2048
}

variable "cpu_architecture" {
  description = "Fargate CPU architecture; must match the image built by sbt dockerLocal (which builds for the host: ARM64 on Apple Silicon). deploy.sh refuses a mismatch."
  type        = string
  default     = "ARM64"

  validation {
    condition     = contains(["X86_64", "ARM64"], var.cpu_architecture)
    error_message = "cpu_architecture must be X86_64 or ARM64."
  }
}

variable "container_port" {
  description = "services.http.port inside the container."
  type        = number
  default     = 8080
}

variable "generation_model_id" {
  description = "scholarchain.rag.generation-model-id (non-secret). Required when enable_service is true."
  type        = string
  default     = ""
}

variable "snapshot_manifest_key" {
  description = "Key (inside the artifact bucket) of the collaboration snapshot manifest, e.g. semantic-context/collaboration-snapshot/run-<hex>/snapshot-manifest.json. Required when enable_service is true."
  type        = string
  default     = ""

  validation {
    condition     = var.snapshot_manifest_key == "" || can(regex("^semantic-context/collaboration-snapshot/run-[0-9a-z]+/snapshot-manifest\\.json$", var.snapshot_manifest_key))
    error_message = "snapshot_manifest_key must be semantic-context/collaboration-snapshot/run-<id>/snapshot-manifest.json."
  }
}

variable "neptune_endpoint_when_disabled" {
  description = "Placeholder Neptune host name passed to the service when enable_neptune is false. core requires a syntactically valid host; graph calls then fail fast and the service answers without graph evidence."
  type        = string
  default     = "neptune-disabled.invalid"
}

variable "service_extra_environment" {
  description = "Extra NON-SECRET environment variables for the container (for example SCHOLARCHAIN_SERVICES_QUERY_SYNC_WINDOW). Never put a key or token here."
  type        = map(string)
  default     = {}

  validation {
    condition = alltrue([
      for k, v in var.service_extra_environment :
      can(regex("^SCHOLARCHAIN_[A-Z0-9_]+$", k)) && !can(regex("(?i)(api_key$|secret$|token|password)", k)) && !can(regex("^(sk-|pa-)", lower(v)))
    ])
    error_message = "Only SCHOLARCHAIN_* non-secret keys are allowed; secret values and key-shaped values are refused."
  }
}

variable "log_retention_days" {
  description = "Retention of every log group in this stack (bounded)."
  type        = number
  default     = 14

  validation {
    condition     = contains([1, 3, 5, 7, 14, 30], var.log_retention_days)
    error_message = "log_retention_days must be one of 1, 3, 5, 7, 14, 30."
  }
}

# ==================================================================== ingress

variable "api_throttle_rate_limit" {
  description = "Steady-state requests per second for the explicit read-only GET routes (health, readiness, metrics, jobs, results, evidence, graph, explain)."
  type        = number
  default     = 5

  validation {
    condition     = var.api_throttle_rate_limit > 0 && var.api_throttle_rate_limit <= 50
    error_message = "api_throttle_rate_limit must be in (0, 50]; more is a reviewed cost decision."
  }
}

variable "api_throttle_burst_limit" {
  description = "Burst requests for the explicit read-only GET routes."
  type        = number
  default     = 10

  validation {
    condition     = var.api_throttle_burst_limit >= 1 && var.api_throttle_burst_limit <= 100
    error_message = "api_throttle_burst_limit must be in [1, 100]."
  }
}

variable "api_query_throttle_rate_limit" {
  description = "Steady-state requests per second for the $default route, which carries POST /v1/query and every route-key variant of it (each may start an LLM workflow). Must not exceed api_throttle_rate_limit."
  type        = number
  default     = 1

  validation {
    condition     = var.api_query_throttle_rate_limit > 0 && var.api_query_throttle_rate_limit <= var.api_throttle_rate_limit
    error_message = "api_query_throttle_rate_limit must be > 0 and at most api_throttle_rate_limit."
  }
}

variable "api_query_throttle_burst_limit" {
  description = "Burst requests for the $default route (POST /v1/query and its variants). Must not exceed api_throttle_burst_limit."
  type        = number
  default     = 3

  validation {
    condition     = var.api_query_throttle_burst_limit >= 1 && var.api_query_throttle_burst_limit <= var.api_throttle_burst_limit
    error_message = "api_query_throttle_burst_limit must be >= 1 and at most api_throttle_burst_limit."
  }
}

variable "api_count_alarm_threshold" {
  description = "Alarm when the API receives more than this many requests in 5 minutes (traffic or abuse spike)."
  type        = number
  default     = 1000

  validation {
    condition     = var.api_count_alarm_threshold >= 1 && var.api_count_alarm_threshold <= 100000 && floor(var.api_count_alarm_threshold) == var.api_count_alarm_threshold
    error_message = "api_count_alarm_threshold must be a whole number in [1, 100000]."
  }
}

variable "api_4xx_alarm_threshold" {
  description = "Alarm when the API returns more than this many 4xx in 5 minutes (for example API-key guessing)."
  type        = number
  default     = 100

  validation {
    condition     = var.api_4xx_alarm_threshold >= 1 && var.api_4xx_alarm_threshold <= 100000 && floor(var.api_4xx_alarm_threshold) == var.api_4xx_alarm_threshold
    error_message = "api_4xx_alarm_threshold must be a whole number in [1, 100000]."
  }
}

# ==================================================================== Neptune (gated)

variable "neptune_instance_class" {
  description = "Neptune instance class for the runtime cluster."
  type        = string
  default     = "db.t4g.medium"
}

variable "neptune_engine_version" {
  description = "Neptune engine version. null lets Neptune choose its current default."
  type        = string
  default     = null
}

variable "neptune_load_source_prefix" {
  description = "Prefix in the artifact bucket that the Neptune bulk loader may read."
  type        = string
  default     = "graph/neptune-load/"

  validation {
    condition     = startswith(var.neptune_load_source_prefix, "graph/") && endswith(var.neptune_load_source_prefix, "/")
    error_message = "neptune_load_source_prefix must start with graph/ and end with /."
  }
}

variable "enable_neptune_loader_host" {
  description = "COSTS MONEY; security-relevant. A temporary EC2 host in a private app subnet, reached only through SSM Session Manager (no SSH, no inbound rule, no public IP), from which a human starts and polls Neptune bulk-load jobs with the host role (neptune_loader_host.tf). Requires enable_neptune and enable_nat (SSM through the NAT). Turn it off after the load."
  type        = bool
  default     = false

  # Cross-variable check (Terraform >= 1.9), so a missing gate is reported before any plan math.
  validation {
    condition     = !var.enable_neptune_loader_host || (var.enable_neptune && var.enable_nat)
    error_message = "enable_neptune_loader_host needs enable_neptune (the cluster to load) and enable_nat (SSM and AWS API traffic leave through the NAT; no interface endpoints are used)."
  }
}

variable "neptune_loader_host_instance_type" {
  description = "Instance type of the Neptune loader host. arm64 Graviton burstable only, because the AMI is the AL2023 arm64 image."
  type        = string
  default     = "t4g.nano"

  validation {
    condition     = can(regex("^t4g\\.(nano|micro|small)$", var.neptune_loader_host_instance_type))
    error_message = "neptune_loader_host_instance_type must be t4g.nano, t4g.micro or t4g.small."
  }
}

# ==================================================================== EMR (gated)

variable "emr_release_label" {
  description = "EMR release. Default emr-spark-8.1.0 (Spark 4.1.1, Scala 2.13.17, Java 17): the release the Phase 6 Spark rounds ran on, and the Spark version in project/Versions.scala. emr-spark-8.x installs Spark only (no MapReduce application). emr-7.x.y stays accepted for the Hadoop smoke path (Hadoop + Spark 3.5). Other emr-spark-8 releases are refused until reviewed, because the jar is built against Spark 4.1.1."
  type        = string
  default     = "emr-spark-8.1.0"

  validation {
    condition     = can(regex("^(emr-7\\.[0-9]+\\.[0-9]+|emr-spark-8\\.1\\.0)$", var.emr_release_label))
    error_message = "emr_release_label must be emr-spark-8.1.0 or an emr-7.x.y release."
  }
}

variable "emr_yarn_am_on_demand_label" {
  description = "Enable YARN node labels and pin application masters to the ON_DEMAND label. Documented for EMR 7.x only; on emr-spark-8.x it is unverified, and an unassigned label would leave application masters pending, so it is refused there. Default false: every node in this stack is On-Demand, so the label protects nothing."
  type        = bool
  default     = false
}

variable "emr_primary_instance_type" {
  description = "Instance type of the single primary node (runs the client-mode Spark driver, 8g heap in the Phase 6 runbook). Phase 6 shape: m5.xlarge."
  type        = string
  default     = "m5.xlarge"
}

variable "emr_core_instance_type" {
  description = "Instance type of the core nodes (HDFS, YARN, executors). Phase 6 shape: m5.2xlarge."
  type        = string
  default     = "m5.2xlarge"
}

variable "emr_core_instance_count" {
  description = "COSTS MONEY. On-Demand core nodes, one instance fleet unit each. Also the managed-scaling minimum when emr_max_task_units > 0. Phase 6 shape: 2."
  type        = number
  default     = 2

  validation {
    condition     = var.emr_core_instance_count >= 1 && var.emr_core_instance_count <= 3 && floor(var.emr_core_instance_count) == var.emr_core_instance_count
    error_message = "emr_core_instance_count must be a whole number in [1, 3]; more is an expensive scale change for the human."
  }
}

variable "emr_worker_ebs_size_gb" {
  description = "gp3 data volume per core and task node, in GiB. Holds YARN local dirs (shuffle and spill) and HDFS. Phase 6 rounds wrote 21-59 GB of shuffle per round across the cluster (measured), and shuffle files live until the round ends; 128 GiB per node keeps a 2-core cluster at about 4x headroom."
  type        = number
  default     = 128

  validation {
    condition     = var.emr_worker_ebs_size_gb >= 64 && var.emr_worker_ebs_size_gb <= 512
    error_message = "emr_worker_ebs_size_gb must be in [64, 512]."
  }
}

variable "emr_task_instance_type" {
  description = "Instance type of the On-Demand task nodes that managed scaling may add. One instance is one unit. Same type as core by default, so an added node holds the same executor shape."
  type        = string
  default     = "m5.2xlarge"
}

variable "emr_max_task_units" {
  description = "COSTS MONEY. Upper bound of On-Demand task units on top of the core nodes (no Spot: a lost node would lose localCheckpoint blocks). When > 0 the task fleet starts at 1 unit (EMR refuses a fleet whose targets are both 0, InstanceFleetConfig) and managed scaling, minimum = core units, is expected to release the idle unit; every task-node hour is billed. 0 removes the task fleet and the managed scaling policy (EMR refuses a maximum equal to the minimum). Default 1 (about 0.48 USD per hour at m5.2xlarge, estimate)."
  type        = number
  default     = 1

  validation {
    condition     = var.emr_max_task_units >= 0 && var.emr_max_task_units <= 2 && floor(var.emr_max_task_units) == var.emr_max_task_units
    error_message = "emr_max_task_units must be a whole number in [0, 2]; more is an expensive scale change for the human."
  }
}

variable "emr_idle_timeout_seconds" {
  description = "Auto-termination after this many idle seconds, idle as EMR defines it (Management Guide emr-auto-termination-policy.html: no active YARN application, HDFS use under 10%, no notebook or application-UI connection, no pending step). Measured in Phase 15 A version 2 (cloudwatch-emr.json): IsIdle stayed 1 from Ready (17:00:13) to 17:10 although command-runner steps ran 17:04:31-17:04:46, and went to 0 only after a Spark step started (17:10:36), so short command-runner steps do not reset the clock and it effectively starts at Ready. Does not fire while a step hangs; emr_max_lifetime_minutes covers that. Default 900 (Phase 6 used 15 minutes); B version 2 sets 1800 in tfvars (human decision, README B history). API range 60-604800."
  type        = number
  default     = 900

  validation {
    condition     = var.emr_idle_timeout_seconds >= 60 && var.emr_idle_timeout_seconds <= 7200
    error_message = "emr_idle_timeout_seconds must be in [60, 7200]."
  }
}

variable "emr_max_lifetime_minutes" {
  description = "HARD cluster lifetime. The bootstrap action schedules a power-off of every node this many minutes after that node bootstraps, so a hung step or a forgotten cluster cannot run overnight. Cluster creation fails if the timer cannot be scheduled. Default 130: about 2.9 USD for the Phase 6 shape and about 3.9 USD with one task node held the whole time (estimates). Experiments A and B set 150 in tfvars (human decision, Phase 15), with cost ceilings of 4.0 USD for A and 6.0 USD for B version 2."
  type        = number
  default     = 130

  validation {
    condition     = var.emr_max_lifetime_minutes >= 30 && var.emr_max_lifetime_minutes <= 360 && floor(var.emr_max_lifetime_minutes) == var.emr_max_lifetime_minutes
    error_message = "emr_max_lifetime_minutes must be a whole number in [30, 360]."
  }
}

# ==================================================================== pipeline orchestration (gated)

variable "pipeline_timeout_seconds" {
  description = "Hard timeout of one state-machine execution."
  type        = number
  default     = 10800
}

# ==================================================================== principals

variable "deploy_trusted_principal_arns" {
  description = "Principals that may assume the deployment role (ECR push and ECS service roll only). Empty skips the role."
  type        = list(string)
  default     = []

  validation {
    condition     = alltrue([for a in var.deploy_trusted_principal_arns : can(regex("^arn:aws:iam::${var.aws_account_id}:(role|user)/[^*?]+$", a))])
    error_message = "Give IAM role or user ARNs in aws_account_id; other accounts, account roots and wildcards are not accepted."
  }
}

variable "live_test_trusted_principal_arns" {
  description = "Principals that may assume the read-only live-test role (ReadOnlyAwsSuite A1-A4). Empty skips the role."
  type        = list(string)
  default     = []

  validation {
    condition     = alltrue([for a in var.live_test_trusted_principal_arns : can(regex("^arn:aws:iam::${var.aws_account_id}:(role|user)/[^*?]+$", a))])
    error_message = "Give IAM role or user ARNs in aws_account_id; other accounts, account roots and wildcards are not accepted."
  }
}

variable "neptune_loader_grant" {
  description = "When enable_neptune is true, attach bulk-loader job actions on the runtime cluster to the storage loader role."
  type        = bool
  default     = true
}

# ==================================================================== A5 test vector index

variable "create_test_vector_index" {
  description = "Create the empty dedicated test index for the bounded storage suite A5 (SCHOLARCHAIN_STORAGE_IT_VECTOR_INDEX). No charge while empty."
  type        = bool
  default     = true
}

variable "grant_integration_role_test_index" {
  description = "Attach read/write/exact-delete on the test index (only) to the storage integration-test role."
  type        = bool
  default     = true
}

# ==================================================================== monitoring

variable "alarm_email_addresses" {
  description = "E-mail addresses subscribed to the alarm topic (each must confirm). Empty creates the topic with no subscription."
  type        = list(string)
  default     = []

  validation {
    condition     = alltrue([for e in var.alarm_email_addresses : can(regex("^[^@ ]+@[^@ ]+$", e))])
    error_message = "Each alarm address must look like an e-mail address."
  }
}
