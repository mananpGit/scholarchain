# Persistent ScholarChain storage stack (Phase 7).
#
# AWS provider pin: exactly 6.73.0 (constraint "= 6.73.0", recorded in .terraform.lock.hcl).
# Why 6.73.0: on 2026-11-17, a temporary authoring probe with an uncapped ">= 6.0.0"
# constraint and `terraform init -upgrade` resolved 6.73.0 as the newest release. The probe
# constraint is gone; the lock file was regenerated against "= 6.73.0".
# Its schema (`terraform providers schema -json`) contains aws_s3vectors_vector_bucket,
# aws_s3vectors_index and aws_s3vectors_vector_bucket_policy. Neither S3 Vectors resource has an
# index-mode argument in this version, so each index takes the bucket's default mode, which is
# ENHANCED for vector buckets created on or after 2026-09-30; see s3vectors.tf.
# Bump only deliberately: change the constraint, run `terraform init -upgrade` and
# `terraform providers lock` for every platform, and commit the new lock file.
terraform {
  # >= 1.9 is required for the cross-variable validations in variables.tf.
  required_version = ">= 1.9.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "= 6.73.0"
    }
  }

  # Local state on the human's machine. *.tfstate and .terraform/ are git-ignored.
  backend "local" {
    path = "terraform.tfstate"
  }
}
