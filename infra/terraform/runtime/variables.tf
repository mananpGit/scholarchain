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
  description = "Additional tags merged into the provider default tags."
  type        = map(string)
  default     = {}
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
  description = "COSTS MONEY. A bounded EMR cluster (Hadoop + Spark) with managed scaling, auto-termination and a Spot task fleet. Requires enable_nat. Expensive scale change: the human approves cost before apply. Submitting steps is human-only."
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

# ==================================================================== EMR (gated)

variable "emr_release_label" {
  description = "EMR release (7.x: Hadoop and Spark). Confirm availability in the region before apply."
  type        = string
  default     = "emr-7.9.0"

  validation {
    condition     = can(regex("^emr-7\\.[0-9]+\\.[0-9]+$", var.emr_release_label))
    error_message = "emr_release_label must be an emr-7.x.y release."
  }
}

variable "emr_instance_type" {
  description = "Instance type of the primary and core nodes."
  type        = string
  default     = "m5.xlarge"
}

variable "emr_task_instance_types" {
  description = "Spot task fleet instance types (diversified for Spot capacity)."
  type        = list(string)
  default     = ["m5.xlarge", "m5a.xlarge", "m6i.xlarge"]
}

variable "emr_max_task_spot_units" {
  description = "Upper bound of Spot task capacity (instance fleet units) managed scaling may add."
  type        = number
  default     = 2

  validation {
    condition     = var.emr_max_task_spot_units >= 0 && var.emr_max_task_spot_units <= 4
    error_message = "emr_max_task_spot_units must be in [0, 4]; more is an expensive scale change for the human."
  }
}

variable "emr_ondemand_fallback_units" {
  description = "On-Demand units managed scaling may add when Spot is unavailable (beyond the 1 primary + 1 core)."
  type        = number
  default     = 1

  validation {
    condition     = var.emr_ondemand_fallback_units >= 0 && var.emr_ondemand_fallback_units <= 2
    error_message = "emr_ondemand_fallback_units must be in [0, 2]."
  }
}

variable "emr_idle_timeout_seconds" {
  description = "Auto-termination after this many idle seconds."
  type        = number
  default     = 3600

  validation {
    condition     = var.emr_idle_timeout_seconds >= 60 && var.emr_idle_timeout_seconds <= 7200
    error_message = "emr_idle_timeout_seconds must be in [60, 7200]."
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
