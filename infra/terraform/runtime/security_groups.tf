# Security groups, chained by role. SECURITY-RELEVANT (network exposure). No rule anywhere
# allows ingress from 0.0.0.0/0.
#
#   API Gateway VPC link SG  --8080-->  service SG  --8182-->  Neptune SG
#                                       service SG  --443--->  interface endpoints SG
#                                       service SG  --443--->  0.0.0.0/0 (egress only: Anthropic,
#                                                              Voyage, AWS APIs through NAT)
#   (no ingress)                    loader-host SG  --8182-->  Neptune SG   (only while
#                                   loader-host SG  --443--->  0.0.0.0/0     enable_neptune_loader_host;
#                                                              Session Manager through NAT;
#                                                              neptune_loader_host.tf)
#
# Groups are created even with every gate off (no charge) so the chain is stable across live
# windows; rules that point at a gated group exist only with that gate.

resource "aws_security_group" "vpc_link" {
  name        = "${local.name}-apigw-vpclink"
  description = "API Gateway VPC link ENIs: no ingress; egress only to the service port"
  vpc_id      = aws_vpc.this.id

  tags = { Name = "${local.name}-apigw-vpclink" }
}

resource "aws_security_group" "service" {
  name        = "${local.name}-service"
  description = "ScholarChain service task: ingress only from the VPC link SG"
  vpc_id      = aws_vpc.this.id

  tags = { Name = "${local.name}-service" }
}

# The description below is STALE (it predates the loader host, which also reaches 8182 through
# neptune_from_loader_host in neptune_loader_host.tf). It is deliberately left unchanged: changing
# a security group's description forces Terraform to replace the group, and with it every rule
# that references it (review finding 5). The README records this.
resource "aws_security_group" "neptune" {
  name        = "${local.name}-rt-neptune"
  description = "Runtime Neptune: 8182 only from the service SG"
  vpc_id      = aws_vpc.this.id

  tags = { Name = "${local.name}-rt-neptune" }
}

resource "aws_security_group" "endpoints" {
  name        = "${local.name}-endpoints"
  description = "Interface VPC endpoints: 443 only from the service SG"
  vpc_id      = aws_vpc.this.id

  tags = { Name = "${local.name}-endpoints" }
}

# ------------------------------------------------------------------ VPC link -> service

resource "aws_vpc_security_group_egress_rule" "vpc_link_to_service" {
  security_group_id            = aws_security_group.vpc_link.id
  description                  = "Forward API requests to the service port"
  ip_protocol                  = "tcp"
  from_port                    = var.container_port
  to_port                      = var.container_port
  referenced_security_group_id = aws_security_group.service.id
}

resource "aws_vpc_security_group_ingress_rule" "service_from_vpc_link" {
  security_group_id            = aws_security_group.service.id
  description                  = "API Gateway VPC link only"
  ip_protocol                  = "tcp"
  from_port                    = var.container_port
  to_port                      = var.container_port
  referenced_security_group_id = aws_security_group.vpc_link.id
}

# ------------------------------------------------------------------ service egress

# HTTPS out: the LLM and embedding APIs are on the public internet, so a destination CIDR
# narrower than 0.0.0.0/0 is not possible without a proxy. Egress only; nothing can connect in.
resource "aws_vpc_security_group_egress_rule" "service_https" {
  security_group_id = aws_security_group.service.id
  description       = "HTTPS to model APIs and AWS APIs (through NAT, gateway or interface endpoints)"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  cidr_ipv4         = "0.0.0.0/0"
}

resource "aws_vpc_security_group_egress_rule" "service_to_neptune" {
  security_group_id            = aws_security_group.service.id
  description                  = "openCypher to the runtime Neptune cluster"
  ip_protocol                  = "tcp"
  from_port                    = 8182
  to_port                      = 8182
  referenced_security_group_id = aws_security_group.neptune.id
}

# ------------------------------------------------------------------ Neptune

resource "aws_vpc_security_group_ingress_rule" "neptune_from_service" {
  security_group_id            = aws_security_group.neptune.id
  description                  = "Service task only"
  ip_protocol                  = "tcp"
  from_port                    = 8182
  to_port                      = 8182
  referenced_security_group_id = aws_security_group.service.id
}

resource "aws_vpc_security_group_egress_rule" "neptune_to_s3" {
  security_group_id = aws_security_group.neptune.id
  description       = "Bulk loader reads S3 through the gateway endpoint"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  prefix_list_id    = aws_vpc_endpoint.s3.prefix_list_id
}

# ------------------------------------------------------------------ interface endpoints

resource "aws_vpc_security_group_ingress_rule" "endpoints_from_service" {
  security_group_id            = aws_security_group.endpoints.id
  description                  = "HTTPS from the service task"
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
  referenced_security_group_id = aws_security_group.service.id
}

# ------------------------------------------------------------------ EMR (gated)

# EMR-managed groups. EMR adds the ingress rules it needs between these three groups when the
# cluster starts. Egress is NOT left to EMR: the AWS provider removes the default allow-all
# egress rule from every security group it creates, so without the explicit egress rules below
# the nodes could not reach the EMR control plane, S3, or each other (review risk a). Rules are
# separate resources (no inline blocks), so Terraform never removes the rules EMR adds.
# revoke_rules_on_delete lets a human-run destroy remove the cross-references. The EMR managed
# policy acts only on groups carrying for-use-with-amazon-emr-managed-policies=true.
resource "aws_security_group" "emr_primary" {
  count = local.emr_on ? 1 : 0

  name                   = "${local.name}-emr-primary"
  description            = "EMR-managed: primary node (rules added by EMR)"
  vpc_id                 = aws_vpc.this.id
  revoke_rules_on_delete = true

  tags = { Name = "${local.name}-emr-primary", for-use-with-amazon-emr-managed-policies = "true" }
}

resource "aws_security_group" "emr_core" {
  count = local.emr_on ? 1 : 0

  name                   = "${local.name}-emr-core-task"
  description            = "EMR-managed: core and task nodes (rules added by EMR)"
  vpc_id                 = aws_vpc.this.id
  revoke_rules_on_delete = true

  tags = { Name = "${local.name}-emr-core-task", for-use-with-amazon-emr-managed-policies = "true" }
}

resource "aws_security_group" "emr_service_access" {
  count = local.emr_on ? 1 : 0

  name                   = "${local.name}-emr-service-access"
  description            = "EMR-managed: service access for clusters in private subnets"
  vpc_id                 = aws_vpc.this.id
  revoke_rules_on_delete = true

  tags = { Name = "${local.name}-emr-service-access", for-use-with-amazon-emr-managed-policies = "true" }
}

# ------------------------------------------------------------------ EMR egress (gated)

locals {
  emr_node_sgs = local.emr_on ? {
    primary = aws_security_group.emr_primary[0].id
    core    = aws_security_group.emr_core[0].id
  } : {}

  # Every (from, to) pair among the primary and core/task groups: YARN, HDFS, Spark shuffle.
  emr_intra_pairs = {
    for p in setproduct(keys(local.emr_node_sgs), keys(local.emr_node_sgs)) :
    "${p[0]}-to-${p[1]}" => { from = local.emr_node_sgs[p[0]], to = local.emr_node_sgs[p[1]] }
  }
}

resource "aws_vpc_security_group_egress_rule" "emr_intra_cluster" {
  for_each = local.emr_intra_pairs

  security_group_id            = each.value.from
  description                  = "EMR intra-cluster traffic (${each.key})"
  ip_protocol                  = "-1"
  referenced_security_group_id = each.value.to
}

# HTTPS out: EMR control plane, S3 (gateway endpoint), KMS, CloudWatch, through NAT or the
# interface endpoints. Egress only.
resource "aws_vpc_security_group_egress_rule" "emr_https" {
  for_each = local.emr_node_sgs

  security_group_id = each.value
  description       = "HTTPS to AWS APIs from EMR ${each.key} nodes"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  cidr_ipv4         = "0.0.0.0/0"
}

# Service access group (private subnets): EMR reaches the instance controller on 8443
# (EMR Management Guide, "Amazon EMR-managed security group for service access").
resource "aws_vpc_security_group_egress_rule" "emr_service_access" {
  for_each = local.emr_node_sgs

  security_group_id            = aws_security_group.emr_service_access[0].id
  description                  = "EMR service access to ${each.key} instance controller"
  ip_protocol                  = "tcp"
  from_port                    = 8443
  to_port                      = 8443
  referenced_security_group_id = each.value
}

# EMR 5.30-7.x in private subnets: the primary instance talks to the service-access group on
# 9443 (emr-man-sec-groups.html: inbound 9443 on service access from the primary group is
# "required"; the matching primary egress rule "Amazon EMR does not add ... when you use a
# custom managed security group"). Review F3b.
resource "aws_vpc_security_group_egress_rule" "emr_primary_to_service_access" {
  count = local.emr_on ? 1 : 0

  security_group_id            = aws_security_group.emr_primary[0].id
  description                  = "EMR primary to service access (9443)"
  ip_protocol                  = "tcp"
  from_port                    = 9443
  to_port                      = 9443
  referenced_security_group_id = aws_security_group.emr_service_access[0].id
}

resource "aws_vpc_security_group_ingress_rule" "emr_service_access_from_primary" {
  count = local.emr_on ? 1 : 0

  security_group_id            = aws_security_group.emr_service_access[0].id
  description                  = "Service access from the EMR primary (9443)"
  ip_protocol                  = "tcp"
  from_port                    = 9443
  to_port                      = 9443
  referenced_security_group_id = aws_security_group.emr_primary[0].id
}

# EMR 8.x and emr-spark-8.x in private subnets: EMR creates an interface VPC endpoint for the EMR
# service (aws.api.<region>.emr-service-cell01) and attaches the service-access group to it. That
# group must admit HTTPS (443) from the cluster's VPC CIDR (emr-man-sec-groups.html, "Amazon
# EMR-managed security group for service access (private subnets)"). The 8443/9443 rules above are
# kept on 8.x as well: the auto-termination considerations still require 9443 when the primary
# group has no allow-all egress (emr-auto-termination-policy.html). SECURITY-RELEVANT.
resource "aws_vpc_security_group_ingress_rule" "emr_service_access_https_from_vpc" {
  count = local.emr_on && local.emr_is_spark8 ? 1 : 0

  security_group_id = aws_security_group.emr_service_access[0].id
  description       = "HTTPS from the VPC to the EMR service endpoint (emr-spark-8.x)"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  cidr_ipv4         = var.vpc_cidr
}

# Interface endpoints admit EMR nodes when both gates are on (review risk e).
resource "aws_vpc_security_group_ingress_rule" "endpoints_from_emr" {
  for_each = local.endpoints_on ? local.emr_node_sgs : {}

  security_group_id            = aws_security_group.endpoints.id
  description                  = "HTTPS from EMR ${each.key} nodes"
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
  referenced_security_group_id = each.value
}
