provider "aws" {
  region = var.region

  # Refuse to run against any account other than the one the human names.
  allowed_account_ids = [var.aws_account_id]

  default_tags {
    tags = local.tags
  }
}

data "aws_partition" "current" {}

data "aws_availability_zones" "available" {
  #checkov:skip=CKV_AWS_394:Already filtered to available zones that need no opt-in; the stack takes the first two (or the pinned availability_zone_ids), so zone names are not hard-coded.
  state = "available"

  filter {
    name   = "opt-in-status"
    values = ["opt-in-not-required"]
  }
}

locals {
  stack      = "runtime"
  name       = "${var.project}-${var.environment}"
  account_id = var.aws_account_id
  partition  = data.aws_partition.current.partition

  # Two AZs. When availability_zone_ids is set, it pins the AZs by ID (needed in us-east-1,
  # where API Gateway VPC links V2 do not support use1-az3; see apigateway-vpc-links-v2.html).
  az_names = (
    length(var.availability_zone_ids) == 2
    ? [for id in var.availability_zone_ids : data.aws_availability_zones.available.names[index(data.aws_availability_zones.available.zone_ids, id)]]
    : slice(sort(data.aws_availability_zones.available.names), 0, 2)
  )

  # Cost-allocation tags. Project, Environment and CostCenter must be activated once as
  # cost-allocation tags in the Billing console (human action) before Cost Explorer groups by them.
  tags = merge(
    {
      Project     = var.project
      Stack       = local.stack
      Environment = var.environment
      ManagedBy   = "terraform"
      CostCenter  = var.cost_center
      Owner       = var.owner
      Lifecycle   = local.cleanup ? "course-cleanup" : "persistent"
    },
    var.extra_tags,
  )

  # ---------------------------------------------------------------- lifecycle switches
  # cleanup_mode may be true only for the course environment (validated in variables.tf). It is the
  # single, explicit switch that turns off deletion protection and lets Terraform remove
  # non-empty buckets and repositories, so a human-run destroy of the course env succeeds.
  cleanup = var.cleanup_mode
  protect = !var.cleanup_mode

  # ---------------------------------------------------------------- gates
  # Every resource that costs money while it exists is behind one of these, all false by default.
  nat_on       = var.enable_nat
  service_on   = var.enable_service
  ingress_on   = var.enable_service && var.enable_ingress
  endpoints_on = var.enable_interface_endpoints
  neptune_on   = var.enable_neptune
  emr_on       = var.enable_emr
  pipeline_on  = var.enable_pipeline_orchestration

  # ---------------------------------------------------------------- storage-stack references
  storage_name = "${var.project}-${var.storage_environment}"

  storage_table_keys = [
    "run-ledger",
    "entity-link-cache",
    "query-session",
    "evidence-bundle",
    "artifact-registry",
    "researcher-metric-cache",
  ]
  storage_tables = { for k in local.storage_table_keys : k => "${local.storage_name}-${k}" }
  storage_table_arns = {
    for k, n in local.storage_tables : k => "arn:${local.partition}:dynamodb:${var.region}:${local.account_id}:table/${n}"
  }

  artifacts_arn = "arn:${local.partition}:s3:::${var.artifact_bucket_name}"
  vector_bucket_arn = (
    "arn:${local.partition}:s3vectors:${var.region}:${local.account_id}:bucket/${var.vector_bucket_name}"
  )
  vector_index_arns = {
    for k, n in var.vector_index_names : k => "${local.vector_bucket_arn}/index/${n}"
  }

  loader_role_name      = coalesce(var.storage_loader_role_name, "${local.storage_name}-storage-loader")
  integration_role_name = coalesce(var.storage_integration_role_name, "${local.storage_name}-storage-integration-test")

  kms_via = {
    s3        = "s3.${var.region}.amazonaws.com"
    dynamodb  = "dynamodb.${var.region}.amazonaws.com"
    s3vectors = "s3vectors.${var.region}.amazonaws.com"
    secrets   = "secretsmanager.${var.region}.amazonaws.com"
  }
}
