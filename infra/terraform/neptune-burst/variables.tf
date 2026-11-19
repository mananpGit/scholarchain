variable "region" {
  description = "AWS region (human decision: us-east-2)."
  type        = string
  default     = "us-east-2"
}

variable "aws_account_id" {
  description = "The 12-digit AWS account this stack may touch. Supplied in an uncommitted tfvars file."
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
  description = "Environment name, matching the storage stack."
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

# ------------------------------------------------------------------ network and bastion

variable "vpc_cidr" {
  description = "CIDR of the dedicated burst VPC."
  type        = string
  default     = "10.42.0.0/16"
}

variable "admin_cidr" {
  description = "The single CIDR allowed to SSH to the bastion (the human's public IP as /32). No default. Supplied in an uncommitted tfvars file."
  type        = string

  validation {
    condition     = can(cidrhost(var.admin_cidr, 0)) && tonumber(split("/", var.admin_cidr)[1]) >= 24 && !startswith(var.admin_cidr, "0.0.0.0")
    error_message = "admin_cidr must be a valid IPv4 CIDR with prefix length /24 or narrower (prefer /32), never 0.0.0.0/0."
  }
}

variable "bastion_key_pair_name" {
  description = "Name of an EXISTING EC2 key pair in the region. The key material is never read or written by Terraform or agents."
  type        = string
}

variable "bastion_instance_type" {
  description = "Bastion instance type (arm64, matching the AL2023 arm64 AMI)."
  type        = string
  default     = "t4g.nano"
}

# ------------------------------------------------------------------ Neptune

variable "neptune_instance_class" {
  description = "Neptune instance class (human decision: db.t4g.medium)."
  type        = string
  default     = "db.t4g.medium"
}

variable "neptune_engine_version" {
  description = "Neptune engine version. null lets Neptune choose its current default."
  type        = string
  default     = null
}

variable "neptune_kms_key_arn" {
  description = "Optional CMK for Neptune storage encryption. null uses the AWS managed key aws/rds (no monthly key charge)."
  type        = string
  default     = null
}

# ------------------------------------------------------------------ inputs from the storage stack

variable "artifact_bucket_name" {
  description = "Runtime-artifact bucket from the storage stack output artifact_bucket_name."
  type        = string
}

variable "artifact_kms_key_arn" {
  description = "Storage CMK from the storage stack output storage_kms_key_arn (the bulk loader must decrypt SSE-KMS objects)."
  type        = string

  validation {
    condition     = can(regex("^arn:aws:kms:[a-z0-9-]+:[0-9]{12}:key/", var.artifact_kms_key_arn))
    error_message = "artifact_kms_key_arn must be a KMS key ARN."
  }
}

variable "load_source_prefix" {
  description = "Neptune load-source prefix in the artifact bucket, from the storage stack output neptune_load_source_prefix."
  type        = string
  default     = "graph/neptune-load/"

  validation {
    condition     = startswith(var.load_source_prefix, "graph/") && endswith(var.load_source_prefix, "/")
    error_message = "load_source_prefix must start with graph/ and end with /."
  }
}

variable "runtime_role_name" {
  description = "Runtime role name from the storage stack (gets read-only Neptune data access while the cluster exists)."
  type        = string
}

variable "loader_role_name" {
  description = "Loader role name from the storage stack (gets Neptune bulk-loader job actions while the cluster exists)."
  type        = string
}

variable "integration_role_name" {
  description = "Integration-test role name from the storage stack (gets read-only Neptune data access while the cluster exists)."
  type        = string
}
