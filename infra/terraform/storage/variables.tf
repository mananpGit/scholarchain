variable "region" {
  description = "AWS region for every regional resource (human decision: us-east-2)."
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
  description = "Environment name used in resource names and tags."
  type        = string
  default     = "dev"

  validation {
    condition     = contains(["dev", "staging"], var.environment)
    error_message = "environment must be dev or staging."
  }
}

variable "cost_center" {
  description = "CostCenter tag value for cost attribution."
  type        = string
  default     = "scholarchain-phase7"
}

variable "artifact_bucket_name" {
  description = "Globally unique name of the runtime-artifact bucket (storage.s3.bucket). Supplied in an uncommitted tfvars file."
  type        = string

  validation {
    condition     = can(regex("^[a-z0-9][a-z0-9-]{1,61}[a-z0-9]$", var.artifact_bucket_name))
    error_message = "artifact_bucket_name must be 3-63 lowercase letters, digits or hyphens."
  }

  # Cross-variable validation (Terraform >= 1.9): this stack must never create a bucket under
  # the Phase 6 bucket's name.
  validation {
    condition     = var.artifact_bucket_name != var.phase6_bucket_name
    error_message = "artifact_bucket_name must not equal phase6_bucket_name; the Phase 6 bucket is never managed by this stack."
  }
}

variable "vector_bucket_name" {
  description = "Name of the S3 Vectors bucket (storage.s3-vectors.bucket). Supplied in an uncommitted tfvars file."
  type        = string

  validation {
    condition     = can(regex("^[a-z0-9][a-z0-9-]{1,61}[a-z0-9]$", var.vector_bucket_name))
    error_message = "vector_bucket_name must be 3-63 lowercase letters, digits or hyphens."
  }

  validation {
    condition     = var.vector_bucket_name != var.phase6_bucket_name
    error_message = "vector_bucket_name must not equal phase6_bucket_name; the Phase 6 bucket is never managed by this stack."
  }
}

variable "phase6_bucket_name" {
  description = "Name of the existing Phase 6 bucket. Referenced by name only; this stack never manages, imports, or changes it."
  type        = string
}

variable "grant_loader_phase6_export_read" {
  description = "When true, the loader role may read (GetObject, ListBucket) the Phase 6 Round 4 export prefix and the Phase 6 Neptune load-source prefix. Off by default: STORAGE-DESIGN.md section 14 has the human's own credentials do the sync."
  type        = bool
  default     = false
}

variable "phase6_export_prefix" {
  description = "Phase 6 Round 4 export prefix (no leading slash, trailing slash required)."
  type        = string
  default     = "scholarchain/phase-06/stage-b/a01/round-4/export/"

  validation {
    condition     = endswith(var.phase6_export_prefix, "/") && !startswith(var.phase6_export_prefix, "/")
    error_message = "phase6_export_prefix must end with / and must not start with /."
  }
}

variable "phase6_load_source_prefix" {
  description = "Optional Neptune load-source prefix inside the Phase 6 bucket, granted to the loader only with grant_loader_phase6_export_read. Empty means none."
  type        = string
  default     = ""

  validation {
    condition     = var.phase6_load_source_prefix == "" || (endswith(var.phase6_load_source_prefix, "/") && !startswith(var.phase6_load_source_prefix, "/"))
    error_message = "phase6_load_source_prefix must be empty, or end with / and not start with /."
  }
}

variable "neptune_load_source_prefix" {
  description = "Prefix in the runtime-artifact bucket that holds Neptune bulk-load files (storage.neptune.load-source-uri). Must sit under the graph/ prefix."
  type        = string
  default     = "graph/neptune-load/"

  validation {
    condition     = startswith(var.neptune_load_source_prefix, "graph/") && endswith(var.neptune_load_source_prefix, "/")
    error_message = "neptune_load_source_prefix must start with graph/ and end with /."
  }
}

variable "runtime_trusted_principal_arns" {
  description = "IAM principal ARNs allowed to assume the runtime role (for example the human's SSO role, later the service's compute role)."
  type        = list(string)

  validation {
    condition     = length(var.runtime_trusted_principal_arns) > 0 && alltrue([for a in var.runtime_trusted_principal_arns : can(regex("^arn:aws:iam::${var.aws_account_id}:(role|user)/[^*?]+$", a))])
    error_message = "Give at least one IAM role or user ARN in aws_account_id; other accounts, account roots and wildcards are not accepted."
  }
}

variable "loader_trusted_principal_arns" {
  description = "IAM principal ARNs allowed to assume the loader role (the human who runs loads)."
  type        = list(string)

  validation {
    condition     = length(var.loader_trusted_principal_arns) > 0 && alltrue([for a in var.loader_trusted_principal_arns : can(regex("^arn:aws:iam::${var.aws_account_id}:(role|user)/[^*?]+$", a))])
    error_message = "Give at least one IAM role or user ARN in aws_account_id; other accounts, account roots and wildcards are not accepted."
  }
}

variable "integration_trusted_principal_arns" {
  description = "IAM principal ARNs allowed to assume the integration-test role (the human who runs sbt storage/It/test)."
  type        = list(string)

  validation {
    condition     = length(var.integration_trusted_principal_arns) > 0 && alltrue([for a in var.integration_trusted_principal_arns : can(regex("^arn:aws:iam::${var.aws_account_id}:(role|user)/[^*?]+$", a))])
    error_message = "Give at least one IAM role or user ARN in aws_account_id; other accounts, account roots and wildcards are not accepted."
  }
}

variable "max_session_duration_seconds" {
  description = "Maximum session length for the three roles."
  type        = number
  default     = 3600
}

variable "noncurrent_version_expiration_days" {
  description = "Days after which noncurrent object versions in the artifact bucket expire."
  type        = number
  default     = 30
}

variable "logs_expiration_days" {
  description = "Days after which current objects under logs/ expire (0 disables the rule)."
  type        = number
  default     = 90
}

variable "dynamodb_deletion_protection" {
  description = "Deletion protection on the six DynamoDB tables. Turn off in a reviewed change before a deliberate destroy."
  type        = bool
  default     = true
}

variable "create_budget" {
  description = "Create a monthly AWS Budgets cost budget with e-mail alerts (no budget actions, so no charge)."
  type        = bool
  default     = true
}

variable "monthly_budget_limit_usd" {
  description = "Monthly cost budget limit in USD for the whole account."
  type        = string
  default     = "10"
}

variable "budget_alert_emails" {
  description = "E-mail addresses for budget alerts. Supplied in an uncommitted tfvars file."
  type        = list(string)
  default     = []

  validation {
    condition     = alltrue([for e in var.budget_alert_emails : can(regex("^[^@ ]+@[^@ ]+$", e))])
    error_message = "Each budget alert address must look like an e-mail address."
  }
}
