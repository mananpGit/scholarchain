# Temporary Neptune loader host (gated by enable_neptune_loader_host, default off). COSTS MONEY
# while it exists. SECURITY-RELEVANT (new compute in the VPC, IAM role, security-group rules).
#
# Why it exists (human decision B1 (a), Phase 15): the runtime Neptune cluster admits 8182 only
# from inside the VPC (security_groups.tf), and IAM database authentication is on (neptune.tf), so
# every loader call must be SigV4-signed for neptune-db from a host that can reach the cluster.
# This host is that place. A human opens an SSM Session Manager shell on it and runs
# `aws neptunedata start-loader-job` / `get-loader-job-status`, signed with the host's own role.
#
# Boundaries:
#   - private app subnet, no public IP, no key pair, no inbound rule at all; IMDSv2 only (hop 1);
#     encrypted root volume (AWS-managed EBS key); standard CPU credits (no unlimited surcharge).
#   - reached only through Session Manager. The SSM agent and the AWS CLI v2 come with the AL2023
#     default AMI (AL2023 release notes: amazon-ssm-agent, awscli-2). SSM and AWS API traffic leave
#     through the NAT gateway on 443 (enable_nat required); no interface endpoints are added.
#   - egress: 443 to the internet through the NAT (the ssm and ssmmessages endpoints for Session
#     Manager) and 8182 to the Neptune security group only; the loader calls go to the cluster
#     endpoint on 8182.
#   - IAM, all inline on the host's own role (no AWS managed policy):
#       * Session Manager agent minimum (review finding 1): the actions of the documented minimal
#         Session Manager policy without KMS session encryption (Systems Manager User Guide,
#         getting-started-create-iam-instance-profile.html), each on its narrowest documented
#         resource: ssmmessages:CreateControlChannel, CreateDataChannel and OpenControlChannel on
#         "*" (no resource type), ssm:UpdateInstanceInformation on this account's EC2 instances
#         (instance/*), ssmmessages:OpenDataChannel on this account's sessions (session/*); see
#         the policy document below. No ec2messages:* (the docs say it can
#         be removed: agent 3.3.40.0 and later uses ssmmessages; systems-manager-setting-up-
#         messageAPIs.html), no ssm:GetParameter*, no S3 or KMS (session logging and KMS session
#         encryption are not configured), no State Manager (ssm:ListInstanceAssociations).
#       * on this cluster only: neptune-db:StartLoaderJob, GetLoaderJobStatus, ListLoaderJobs and
#         CancelLoaderJob, and neptune-db:ReadDataViaQuery limited to openCypher for the post-load
#         counts. No WriteDataViaQuery or DeleteDataViaQuery in this stack; bulk-load jobs
#         (StartLoaderJob) are the only write path granted here. CancelLoaderJob can also cancel a
#         load that another principal started (an availability and integrity effect). Outside dev
#         (neptune_loader_grant true) the storage-loader role also starts loads; account
#         administrators with neptune-db:* sit outside this stack.
#     No S3, KMS, DynamoDB or iam:PassRole: Neptune reads the load files itself through
#     aws_iam_role.neptune_load (iam.tf). The host never assumes the storage-loader role.
#   - Who can act as this role (review finding 2): anyone allowed ssm:StartSession on this
#     instance; anyone allowed ssm:SendCommand (Run Command) or an Automation that runs commands on
#     it, because the docs list Run Command among the operations the agent receives over
#     ssmmessages, so removing ec2messages does not disable it; and anyone holding iam:PassRole on
#     this role together with ec2:RunInstances or ec2:AssociateIamInstanceProfile. No role in this
#     stack grants any of these. The human's account check (Phase 15): AdministratorAccess is held
#     by the human's CLI user and by an organisation-provided role named AccountFullAccessRole; no
#     group holds it, and PowerUserAccess has no holders. ACCEPTED RISK: AccountFullAccessRole is
#     provided by the organisation, is not controlled by the human, and can act as this role through
#     StartSession, SendCommand or PassRole. The human will detach the CLI user's
#     AdministratorAccess at the end of the project.
#
# Turn it off (enable_neptune_loader_host = false) after the load. Turning it off removes the
# instance, its role, inline policy and instance profile, its security group and three rules (two
# egress rules on the host group and one ingress rule on the Neptune group); nothing else depends
# on it.

locals {
  loader_host_on = var.enable_neptune_loader_host && local.neptune_on
}

data "aws_ssm_parameter" "loader_host_al2023_arm64" {
  count = local.loader_host_on ? 1 : 0

  name = "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-arm64"
}

# ------------------------------------------------------------------ IAM

resource "aws_iam_role" "neptune_loader_host" {
  count = local.loader_host_on ? 1 : 0

  name                 = "${local.name}-rt-neptune-loader-host"
  description          = "Neptune loader host: Session Manager plus bulk-loader job calls on the runtime cluster only."
  assume_role_policy   = data.aws_iam_policy_document.trust_ec2.json
  max_session_duration = 3600
}

data "aws_iam_policy_document" "neptune_loader_host" {
  #checkov:skip=CKV_AWS_111:Only statement SessionManagerAgentMinimum uses "*", and only for the three ssmmessages actions that define no resource type (CreateControlChannel, CreateDataChannel, OpenControlChannel; Service Authorization Reference, list_ssmmessages.html). ssm:UpdateInstanceInformation is scoped to instance/* and OpenDataChannel to session/* (list_ssm.html, list_ssmmessages.html). The role has no S3, KMS, ec2messages, ssm:GetParameter* or State Manager permissions. Run Command still reaches the agent over ssmmessages for ssm:SendCommand holders (accepted risk, README "Who can act as the host role").
  #checkov:skip=CKV_AWS_356:"*" is used only in statement SessionManagerAgentMinimum, for the three ssmmessages actions with no documented resource type (CreateControlChannel, CreateDataChannel, OpenControlChannel; list_ssmmessages.html). UpdateInstanceInformation is scoped to this account's EC2 instances, OpenDataChannel to this account's sessions, and the neptune-db actions to this cluster. Run Command still reaches the agent for ssm:SendCommand holders (accepted risk, README).
  count = local.loader_host_on ? 1 : 0

  # Session Manager agent minimum (replaces AmazonSSMManagedInstanceCore; review finding 1): the
  # documented minimal Session Manager policy without KMS session encryption
  # (getting-started-create-iam-instance-profile.html), split by resource type (Service
  # Authorization Reference):
  #   - ssmmessages:CreateControlChannel, CreateDataChannel and OpenControlChannel define no
  #     resource type (list_ssmmessages.html), so "*" is the only form. Only these three stay on "*".
  #   - ssm:UpdateInstanceInformation (Write) supports the resource types instance and
  #     managed-instance, neither required (list_ssm.html, "Actions defined by AWS Systems
  #     Manager"), so it is scoped to EC2 instances in this account and region
  #     (arn:<partition>:ec2:<region>:<account>:instance/*). ARN format from list_ssm.html,
  #     "Resource types defined by AWS Systems Manager", row instance:
  #     arn:${Partition}:ec2:${Region}:${Account}:instance/${InstanceId}; second source: EC2 User
  #     Guide, iam-policies-for-amazon-ec2.html. Not pinned to the host's instance ID, which would make
  #     the role policy depend on the instance that depends on the role.
  #   - ssmmessages:OpenDataChannel requires the session resource type
  #     (arn:<partition>:ssm:<region>:<account>:session/<id>, list_ssmmessages.html), so it is scoped
  #     to this account's sessions in this region.
  # The two scoped statements are not exercised yet. If the instance never reaches PingStatus
  # Online in `aws ssm describe-instance-information`, or `aws ssm start-session` cannot open a
  # data channel, STOP and report; the fix is a reviewed revert of the scoped resource(s) to "*"
  # (README first-run checks). Never widen silently.
  statement {
    sid = "SessionManagerAgentMinimum"
    actions = [
      "ssmmessages:CreateControlChannel",
      "ssmmessages:CreateDataChannel",
      "ssmmessages:OpenControlChannel",
    ]
    resources = ["*"]
  }

  statement {
    sid       = "SessionManagerInstanceInformationThisAccount"
    actions   = ["ssm:UpdateInstanceInformation"]
    resources = ["arn:${local.partition}:ec2:${var.region}:${local.account_id}:instance/*"]
  }

  statement {
    sid       = "SessionManagerDataChannelThisAccount"
    actions   = ["ssmmessages:OpenDataChannel"]
    resources = ["arn:${local.partition}:ssm:${var.region}:${local.account_id}:session/*"]
  }

  # The same set as the storage-loader operator grant (iam.tf, BulkLoaderJobsOnRuntimeCluster),
  # plus CancelLoaderJob to stop a wrong load (human decision, Phase 15).
  statement {
    sid = "BulkLoaderJobsOnRuntimeCluster"
    actions = [
      "neptune-db:StartLoaderJob",
      "neptune-db:GetLoaderJobStatus",
      "neptune-db:ListLoaderJobs",
      "neptune-db:CancelLoaderJob",
    ]
    resources = [local.neptune_data_arn]
  }

  # Post-load node and relationship counts (human decision, Phase 15). Read only:
  # ReadDataViaQuery never allows a mutating query, and the condition limits it to openCypher.
  statement {
    sid       = "ReadViaOpenCypherOnly"
    actions   = ["neptune-db:ReadDataViaQuery"]
    resources = [local.neptune_data_arn]
    condition {
      test     = "StringEquals"
      variable = "neptune-db:QueryLanguage"
      values   = ["OpenCypher"]
    }
  }
}

resource "aws_iam_role_policy" "neptune_loader_host" {
  count = local.loader_host_on ? 1 : 0

  name   = "rt-neptune-loader-host-jobs"
  role   = aws_iam_role.neptune_loader_host[0].id
  policy = data.aws_iam_policy_document.neptune_loader_host[0].json
}

resource "aws_iam_instance_profile" "neptune_loader_host" {
  count = local.loader_host_on ? 1 : 0

  name = "${local.name}-rt-neptune-loader-host"
  role = aws_iam_role.neptune_loader_host[0].name
}

# ------------------------------------------------------------------ network

# No ingress rule exists for this group. The AWS provider removes the default allow-all egress
# of a new group, so only the two egress rules below apply.
resource "aws_security_group" "neptune_loader_host" {
  count = local.loader_host_on ? 1 : 0

  name        = "${local.name}-rt-neptune-loader-host"
  description = "Neptune loader host: no ingress; egress 443 (SSM, AWS APIs via NAT) and 8182 to Neptune"
  vpc_id      = aws_vpc.this.id

  tags = { Name = "${local.name}-rt-neptune-loader-host" }
}

# ACCEPTED (trivy AWS-0104; README "Security scan", trivy table): egress to 0.0.0.0/0, port 443
# only, the same pattern as service_https. Session Manager (ssm, ssmmessages) is
# reached through the NAT because this stack has no SSM interface endpoints; those would add
# hourly cost and an endpoint security-group change for a one-load host. The neptunedata calls
# do not use this rule: they go to the cluster endpoint on 8182 (loader_host_to_neptune). The host
# has no inbound rule and exists only while enable_neptune_loader_host is true (turned off in the
# D2 scaling apply of the Neptune window).
resource "aws_vpc_security_group_egress_rule" "loader_host_https" {
  count = local.loader_host_on ? 1 : 0

  security_group_id = aws_security_group.neptune_loader_host[0].id
  description       = "HTTPS to SSM and AWS APIs through the NAT gateway"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  cidr_ipv4         = "0.0.0.0/0"
}

resource "aws_vpc_security_group_egress_rule" "loader_host_to_neptune" {
  count = local.loader_host_on ? 1 : 0

  security_group_id            = aws_security_group.neptune_loader_host[0].id
  description                  = "Neptune data API (loader jobs) on the runtime cluster"
  ip_protocol                  = "tcp"
  from_port                    = 8182
  to_port                      = 8182
  referenced_security_group_id = aws_security_group.neptune.id
}

resource "aws_vpc_security_group_ingress_rule" "neptune_from_loader_host" {
  count = local.loader_host_on ? 1 : 0

  security_group_id            = aws_security_group.neptune.id
  description                  = "Temporary Neptune loader host only"
  ip_protocol                  = "tcp"
  from_port                    = 8182
  to_port                      = 8182
  referenced_security_group_id = aws_security_group.neptune_loader_host[0].id
}

# ------------------------------------------------------------------ instance

resource "aws_instance" "neptune_loader_host" {
  #checkov:skip=CKV_AWS_126:Detailed monitoring costs extra per metric; a temporary loader host for a single load needs none.
  count = local.loader_host_on ? 1 : 0

  ami                         = data.aws_ssm_parameter.loader_host_al2023_arm64[0].insecure_value
  instance_type               = var.neptune_loader_host_instance_type
  subnet_id                   = aws_subnet.app[0].id
  vpc_security_group_ids      = [aws_security_group.neptune_loader_host[0].id]
  iam_instance_profile        = aws_iam_instance_profile.neptune_loader_host[0].name
  associate_public_ip_address = false
  monitoring                  = false
  ebs_optimized               = true

  metadata_options {
    http_endpoint               = "enabled"
    http_tokens                 = "required"
    http_put_response_hop_limit = 1
  }

  root_block_device {
    volume_type           = "gp3"
    volume_size           = 8
    encrypted             = true
    delete_on_termination = true
  }

  credit_specification {
    cpu_credits = "standard"
  }

  tags = { Name = "${local.name}-rt-neptune-loader-host" }

  lifecycle {
    # A new AL2023 release must not replace the host in the middle of a load.
    ignore_changes = [ami]

    precondition {
      condition     = var.enable_neptune && var.enable_nat
      error_message = "The Neptune loader host needs enable_neptune (the cluster to load) and enable_nat (SSM and AWS API traffic through the NAT)."
    }
  }

  depends_on = [
    aws_iam_role_policy.neptune_loader_host,
    aws_vpc_security_group_egress_rule.loader_host_https,
    aws_vpc_security_group_egress_rule.loader_host_to_neptune,
  ]
}
