# Runtime VPC across two AZs. SECURITY-RELEVANT (network exposure).
#
# Subnet tiers (per AZ):
#   public       NAT gateway only (when enable_nat). No task, cluster or database runs here.
#   private-app  the ECS task, the API Gateway VPC link ENIs, EMR nodes, interface endpoints.
#                Default route to the NAT gateway when enable_nat.
#   private-data Neptune only. No default route at all: local traffic plus the S3 gateway
#                endpoint (bulk loader).
#
# Free with all gates off: VPC, subnets, route tables, internet gateway, and the S3 and DynamoDB
# gateway endpoints (gateway endpoints have no hourly or data charge).

resource "aws_vpc" "this" {
  cidr_block           = var.vpc_cidr
  enable_dns_support   = true
  enable_dns_hostnames = true

  tags = { Name = "${local.name}-runtime" }

  lifecycle {
    # One local state per environment through workspaces (README.md, "State"). Applying the
    # course tfvars to the dev state, or the reverse, would replace a whole environment.
    precondition {
      condition     = terraform.workspace == var.environment
      error_message = "Select the workspace named like the environment first (TF_WORKSPACE=<env> or terraform workspace select <env>)."
    }
  }
}

# Lock down the default security group: no rules.
resource "aws_default_security_group" "this" {
  vpc_id = aws_vpc.this.id

  tags = { Name = "${local.name}-runtime-default-locked" }
}

resource "aws_internet_gateway" "this" {
  vpc_id = aws_vpc.this.id

  tags = { Name = "${local.name}-runtime" }
}

resource "aws_subnet" "public" {
  count = 2

  vpc_id                  = aws_vpc.this.id
  cidr_block              = cidrsubnet(var.vpc_cidr, 8, count.index)
  availability_zone       = local.az_names[count.index]
  map_public_ip_on_launch = false

  tags = { Name = "${local.name}-public-${local.az_names[count.index]}", Tier = "public" }
}

resource "aws_subnet" "app" {
  count = 2

  vpc_id                  = aws_vpc.this.id
  cidr_block              = cidrsubnet(var.vpc_cidr, 8, 10 + count.index)
  availability_zone       = local.az_names[count.index]
  map_public_ip_on_launch = false

  # AmazonEMRServicePolicy_v2 only acts on subnets and security groups carrying this tag.
  tags = {
    Name                                     = "${local.name}-app-${local.az_names[count.index]}"
    Tier                                     = "private-app"
    for-use-with-amazon-emr-managed-policies = "true"
  }
}

resource "aws_subnet" "data" {
  count = 2

  vpc_id                  = aws_vpc.this.id
  cidr_block              = cidrsubnet(var.vpc_cidr, 8, 20 + count.index)
  availability_zone       = local.az_names[count.index]
  map_public_ip_on_launch = false

  tags = { Name = "${local.name}-data-${local.az_names[count.index]}", Tier = "private-data" }
}

# ------------------------------------------------------------------ public routing

resource "aws_route_table" "public" {
  vpc_id = aws_vpc.this.id

  tags = { Name = "${local.name}-public" }
}

resource "aws_route" "public_internet" {
  route_table_id         = aws_route_table.public.id
  destination_cidr_block = "0.0.0.0/0"
  gateway_id             = aws_internet_gateway.this.id
}

resource "aws_route_table_association" "public" {
  count = 2

  subnet_id      = aws_subnet.public[count.index].id
  route_table_id = aws_route_table.public.id
}

# ------------------------------------------------------------------ NAT (gated)

# COSTS MONEY: one NAT gateway (single AZ, accepted for a single-task service) and its public
# IPv4 address. Only during a live window.
resource "aws_eip" "nat" {
  count = local.nat_on ? 1 : 0

  domain = "vpc"

  tags = { Name = "${local.name}-nat" }
}

resource "aws_nat_gateway" "this" {
  count = local.nat_on ? 1 : 0

  allocation_id = aws_eip.nat[0].id
  subnet_id     = aws_subnet.public[0].id

  tags = { Name = "${local.name}-nat" }

  depends_on = [aws_internet_gateway.this]
}

# ------------------------------------------------------------------ private routing

resource "aws_route_table" "app" {
  vpc_id = aws_vpc.this.id

  tags = { Name = "${local.name}-app" }
}

resource "aws_route" "app_nat" {
  count = local.nat_on ? 1 : 0

  route_table_id         = aws_route_table.app.id
  destination_cidr_block = "0.0.0.0/0"
  nat_gateway_id         = aws_nat_gateway.this[0].id
}

resource "aws_route_table_association" "app" {
  count = 2

  subnet_id      = aws_subnet.app[count.index].id
  route_table_id = aws_route_table.app.id
}

resource "aws_route_table" "data" {
  vpc_id = aws_vpc.this.id

  tags = { Name = "${local.name}-data" }
}

resource "aws_route_table_association" "data" {
  count = 2

  subnet_id      = aws_subnet.data[count.index].id
  route_table_id = aws_route_table.data.id
}

# ------------------------------------------------------------------ gateway endpoints (free)

locals {
  # AWS-owned buckets EMR nodes read during bootstrap (EMR Management Guide, "Minimum Amazon S3
  # policy for private subnet"), plus the AL2023 package repository for EMR 7.x (bucket name from
  # the AL2023 documentation). Used by the endpoint policy and the node role (iam.tf).
  # CHECK ON FIRST EMR RUN: bootstrap failures with 403 from S3 mean a bucket is missing here.
  emr_aws_owned_bucket_objects = [
    "arn:${local.partition}:s3:::repo.${var.region}.emr.amazonaws.com/*",
    "arn:${local.partition}:s3:::${var.region}.elasticmapreduce/*",
    "arn:${local.partition}:s3:::prod.${var.region}.appinfo.src/*",
    "arn:${local.partition}:s3:::aws157-logs-prod-${var.region}/*",
    "arn:${local.partition}:s3:::al2023-repos-${var.region}-de612dc2/*",
  ]
}

# S3 gateway endpoint: the service's artifact reads, EMR's S3 traffic, and the Neptune bulk loader
# stay off the NAT path. Policy: this account's principals only. SECURITY-RELEVANT.
data "aws_iam_policy_document" "s3_endpoint" {
  #checkov:skip=CKV_AWS_283:Gateway endpoint policy; the any-principal statements are restricted by aws:PrincipalAccount and aws:ResourceAccount, or to read-only GetObject on named AWS-owned buckets.
  # This account's principals, to this account's buckets only: the endpoint cannot be used to
  # copy data into a bucket owned by another account (review N3). The AWS-owned buckets that
  # EMR and ECR need are allowed read-only by the statements below.
  statement {
    sid       = "ThisAccountPrincipalsToThisAccountBuckets"
    actions   = ["s3:*"]
    resources = ["*"]

    principals {
      type        = "AWS"
      identifiers = ["*"]
    }

    condition {
      test     = "StringEquals"
      variable = "aws:PrincipalAccount"
      values   = [local.account_id]
    }

    condition {
      test     = "StringEquals"
      variable = "aws:ResourceAccount"
      values   = [local.account_id]
    }
  }

  # EMR nodes read the EMR release repositories and AWS-owned buckets during bootstrap
  # (emr-plan-vpc-subnet.html, "Minimum Amazon S3 policy for private subnet").
  statement {
    sid       = "EmrReleaseRepositories"
    actions   = ["s3:GetObject"]
    resources = local.emr_aws_owned_bucket_objects

    principals {
      type        = "AWS"
      identifiers = ["*"]
    }
  }

  # ECR stores image layers in an AWS-owned bucket; Fargate pulls them through this endpoint
  # (vpc-endpoints.html in the Amazon ECR User Guide, "Minimum Amazon S3 bucket permissions").
  statement {
    sid       = "EcrImageLayers"
    actions   = ["s3:GetObject"]
    resources = ["arn:${local.partition}:s3:::prod-${var.region}-starport-layer-bucket/*"]

    principals {
      type        = "AWS"
      identifiers = ["*"]
    }
  }
}

resource "aws_vpc_endpoint" "s3" {
  vpc_id            = aws_vpc.this.id
  service_name      = "com.amazonaws.${var.region}.s3"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = [aws_route_table.app.id, aws_route_table.data.id]
  policy            = data.aws_iam_policy_document.s3_endpoint.json

  tags = { Name = "${local.name}-s3" }
}

data "aws_iam_policy_document" "dynamodb_endpoint" {
  #checkov:skip=CKV_AWS_283:Gateway endpoint policy; the any-principal statement is restricted by aws:PrincipalAccount to this account and to this account's tables.
  statement {
    sid       = "ThisAccountPrincipalsOnly"
    actions   = ["dynamodb:*"]
    resources = ["arn:${local.partition}:dynamodb:${var.region}:${local.account_id}:table/*"]

    principals {
      type        = "AWS"
      identifiers = ["*"]
    }

    condition {
      test     = "StringEquals"
      variable = "aws:PrincipalAccount"
      values   = [local.account_id]
    }
  }
}

resource "aws_vpc_endpoint" "dynamodb" {
  vpc_id            = aws_vpc.this.id
  service_name      = "com.amazonaws.${var.region}.dynamodb"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = [aws_route_table.app.id]
  policy            = data.aws_iam_policy_document.dynamodb_endpoint.json

  tags = { Name = "${local.name}-dynamodb" }
}

# ------------------------------------------------------------------ interface endpoints (gated)

# COSTS MONEY: per endpoint, per AZ, per hour, plus per GB. Not needed while NAT is on; they keep
# Secrets Manager, ECR and CloudWatch Logs traffic private and cut NAT data charges.
resource "aws_vpc_endpoint" "interface" {
  for_each = local.endpoints_on ? toset(var.interface_endpoint_services) : toset([])

  vpc_id              = aws_vpc.this.id
  service_name        = "com.amazonaws.${var.region}.${each.key}"
  vpc_endpoint_type   = "Interface"
  subnet_ids          = aws_subnet.app[*].id
  security_group_ids  = [aws_security_group.endpoints.id]
  private_dns_enabled = true

  tags = { Name = "${local.name}-${each.key}" }
}
