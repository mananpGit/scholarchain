# Neptune burst stack (Phase 7): created, loaded, tested, and destroyed by the human on its own.
# Depends on the persistent `storage` stack (roles, artifact bucket, CMK) being applied first.
# Provider pin: see ../storage/versions.tf for the 6.73.0 justification; both stacks use the
# same version.
terraform {
  required_version = ">= 1.9.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "= 6.73.0"
    }
  }

  # Local state on the human's machine, separate from the storage stack's state.
  backend "local" {
    path = "terraform.tfstate"
  }
}
