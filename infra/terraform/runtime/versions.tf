# ScholarChain runtime stack (Phase 12): network, the single ECS Fargate service, ingress, the
# QueryAudit table, Secrets Manager placeholders, IAM, monitoring, and the gated Neptune, EMR
# and pipeline-orchestration resources.
#
# This stack REFERENCES the persistent storage stack (infra/terraform/storage) by name and ARN
# through variables only. It never reads that stack's state (no terraform_remote_state), and it
# has no moved, import or removed blocks. Nothing here can replace or destroy a storage resource.
#
# AWS provider pin: exactly 6.73.0, the same version as ../storage and ../neptune-burst (see
# ../storage/versions.tf for why). Its schema contains aws_s3vectors_index, used for the A5 test
# index in s3vectors.tf. Bump only deliberately, in all three stacks together.
terraform {
  # >= 1.9 for cross-variable validations in variables.tf.
  required_version = ">= 1.9.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "= 6.73.0"
    }
  }

  # ------------------------------------------------------------------ state
  # Today: local state on the human's machine, one state per environment through Terraform
  # workspaces or separate checkouts (see README.md, "State"). *.tfstate is git-ignored.
  backend "local" {
    path = "terraform.tfstate"
  }

  # Remote-state design (documented only; NOT enabled, because no agent has credentials and the
  # bucket does not exist). To adopt it, a human:
  #   1. creates a dedicated state bucket in a separate bootstrap stack (versioning on, SSE-KMS
  #      with its own CMK, public access blocked, TLS-only bucket policy, no lifecycle expiry of
  #      current versions), readable and writable only by the human apply role;
  #   2. replaces the local backend above with the block below and runs
  #      `terraform init -migrate-state` per environment;
  #   3. never shares the state bucket with application data (the artifact bucket).
  # S3 native locking (use_lockfile) replaces a DynamoDB lock table.
  #
  # backend "s3" {
  #   bucket       = "<state-bucket>"
  #   key          = "scholarchain/runtime/<environment>/terraform.tfstate"
  #   region       = "us-east-2"
  #   encrypt      = true
  #   kms_key_id   = "<state-cmk-arn>"
  #   use_lockfile = true
  # }
}
