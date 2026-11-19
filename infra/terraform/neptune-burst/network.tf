# Dedicated burst VPC. No NAT gateway. Neptune sits in two private subnets with no internet
# route; the bulk loader reaches S3 through the S3 gateway endpoint on the private route table.
# The bastion sits in one public subnet. SECURITY-RELEVANT (network exposure).

resource "aws_vpc" "this" {
  cidr_block           = var.vpc_cidr
  enable_dns_support   = true
  enable_dns_hostnames = true

  tags = { Name = "${local.name}-neptune-burst" }
}

# Lock down the default security group: no rules at all.
resource "aws_default_security_group" "this" {
  vpc_id = aws_vpc.this.id
}

resource "aws_internet_gateway" "this" {
  vpc_id = aws_vpc.this.id

  tags = { Name = "${local.name}-neptune-burst" }
}

resource "aws_subnet" "public" {
  vpc_id                  = aws_vpc.this.id
  cidr_block              = cidrsubnet(var.vpc_cidr, 8, 0)
  availability_zone       = local.azs[0]
  map_public_ip_on_launch = false

  tags = { Name = "${local.name}-neptune-burst-public-${local.azs[0]}" }
}

resource "aws_subnet" "private" {
  count = 2

  vpc_id                  = aws_vpc.this.id
  cidr_block              = cidrsubnet(var.vpc_cidr, 8, 10 + count.index)
  availability_zone       = local.azs[count.index]
  map_public_ip_on_launch = false

  tags = { Name = "${local.name}-neptune-burst-private-${local.azs[count.index]}" }
}

resource "aws_route_table" "public" {
  vpc_id = aws_vpc.this.id

  tags = { Name = "${local.name}-neptune-burst-public" }
}

resource "aws_route" "public_internet" {
  route_table_id         = aws_route_table.public.id
  destination_cidr_block = "0.0.0.0/0"
  gateway_id             = aws_internet_gateway.this.id
}

resource "aws_route_table_association" "public" {
  subnet_id      = aws_subnet.public.id
  route_table_id = aws_route_table.public.id
}

# Private route table: local route only, plus the S3 gateway endpoint prefix list.
resource "aws_route_table" "private" {
  vpc_id = aws_vpc.this.id

  tags = { Name = "${local.name}-neptune-burst-private" }
}

resource "aws_route_table_association" "private" {
  count = 2

  subnet_id      = aws_subnet.private[count.index].id
  route_table_id = aws_route_table.private.id
}

# S3 gateway endpoint (bulk-load-tutorial-vpc.html). Its policy allows only GetObject and
# ListBucket on the Neptune load-source prefix, and GetBucketLocation on the artifact bucket,
# for principals of this account. SECURITY-RELEVANT (endpoint policy).
data "aws_iam_policy_document" "s3_endpoint" {
  statement {
    sid       = "ReadNeptuneLoadSourceObjects"
    actions   = ["s3:GetObject"]
    resources = ["arn:${local.partition}:s3:::${var.artifact_bucket_name}/${var.load_source_prefix}*"]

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

  statement {
    sid       = "ListNeptuneLoadSourcePrefix"
    actions   = ["s3:ListBucket"]
    resources = ["arn:${local.partition}:s3:::${var.artifact_bucket_name}"]

    principals {
      type        = "AWS"
      identifiers = ["*"]
    }

    condition {
      test     = "StringEquals"
      variable = "aws:PrincipalAccount"
      values   = [local.account_id]
    }

    # Same prefix condition as the bulk-load role's ListBucket statement.
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["${var.load_source_prefix}*"]
    }
  }

  statement {
    sid       = "GetArtifactBucketLocation"
    actions   = ["s3:GetBucketLocation"]
    resources = ["arn:${local.partition}:s3:::${var.artifact_bucket_name}"]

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

resource "aws_vpc_endpoint" "s3" {
  vpc_id            = aws_vpc.this.id
  service_name      = "com.amazonaws.${var.region}.s3"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = [aws_route_table.private.id]
  policy            = data.aws_iam_policy_document.s3_endpoint.json

  tags = { Name = "${local.name}-neptune-burst-s3" }
}

# ------------------------------------------------------------------ security groups

resource "aws_security_group" "bastion" {
  name        = "${local.name}-neptune-bastion"
  description = "Bastion: SSH from admin_cidr only; egress only to Neptune 8182"
  vpc_id      = aws_vpc.this.id

  tags = { Name = "${local.name}-neptune-bastion" }
}

resource "aws_security_group" "neptune" {
  name        = "${local.name}-neptune"
  description = "Neptune: 8182 from the bastion only; egress only HTTPS to the S3 gateway endpoint"
  vpc_id      = aws_vpc.this.id

  tags = { Name = "${local.name}-neptune" }
}

resource "aws_vpc_security_group_ingress_rule" "bastion_ssh" {
  security_group_id = aws_security_group.bastion.id
  description       = "SSH from the single admin CIDR"
  ip_protocol       = "tcp"
  from_port         = 22
  to_port           = 22
  cidr_ipv4         = var.admin_cidr
}

resource "aws_vpc_security_group_egress_rule" "bastion_to_neptune" {
  security_group_id            = aws_security_group.bastion.id
  description                  = "Tunnel traffic to Neptune"
  ip_protocol                  = "tcp"
  from_port                    = 8182
  to_port                      = 8182
  referenced_security_group_id = aws_security_group.neptune.id
}

resource "aws_vpc_security_group_ingress_rule" "neptune_from_bastion" {
  security_group_id            = aws_security_group.neptune.id
  description                  = "Neptune endpoint from the bastion"
  ip_protocol                  = "tcp"
  from_port                    = 8182
  to_port                      = 8182
  referenced_security_group_id = aws_security_group.bastion.id
}

resource "aws_vpc_security_group_egress_rule" "neptune_to_s3" {
  security_group_id = aws_security_group.neptune.id
  description       = "Bulk loader reads S3 through the gateway endpoint"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  prefix_list_id    = aws_vpc_endpoint.s3.prefix_list_id
}
