# Dedicated CMK for EMR local-disk and EBS encryption (gated by enable_emr). SECURITY-RELEVANT
# (KMS key policy). About USD 1 per month, prorated, while it exists.
#
# Why not the shared storage CMK: local-disk encryption has the node call KMS directly (no
# kms:ViaService is possible), so the node role would hold Decrypt/GenerateDataKey on the key
# that protects every table, the artifact bucket, and the vector bucket. A separate key confines
# that to the cluster's own disks, which are discarded with the cluster, so the key can go when
# EMR is turned off. S3 encryption (S3A SSE-KMS on emr-spark-8.x, EMRFS on older 7.x) still uses
# the storage CMK, through S3 only (iam.tf, emr.tf core-site).
#
# Principals (emr-encryption-enable.html, "Providing keys for encrypting data at rest"):
#   - the EMR instance role: key user, for local-disk encryption;
#   - the EMR service role: key user, plus grant creation for AWS resources, for EBS encryption
#     of root and storage volumes (EMR >= 5.24 security configuration EnableEbsEncryption);
#   - the EC2 Fleet service-linked role (AWSServiceRoleForEC2Fleet): EMR instance fleets launch
#     through EC2 Fleet (CreateFleet), all On-Demand, with encrypted EBS. It is matched by
#     aws:PrincipalArn rather than named as a principal, because a key policy naming a role that
#     does not exist yet (the SLR appears on first EC2 Fleet use) is rejected as malformed.
# The EC2 Spot service-linked role is NOT added: no fleet in this stack uses Spot (emr.tf).
# The EC2 Auto Scaling service-linked role is NOT added: instance fleets with EMR managed scaling
# launch through EMR and EC2 Fleet, not through an Auto Scaling group.

locals {
  # CHECK ON FIRST EMR RUN (review F9): that the EC2 Fleet service-linked role is the one EC2 uses
  # to create the encrypted EBS volumes of On-Demand instance-fleet nodes is not stated in the EMR
  # docs. It cannot use the key outside this account (kms:CallerAccount). A fleet that never
  # provisions, with a KMS error, points here.
  ec2_fleet_slr_arns = [
    "arn:${local.partition}:iam::${local.account_id}:role/aws-service-role/ec2fleet.amazonaws.com/AWSServiceRoleForEC2Fleet",
  ]
}

data "aws_iam_policy_document" "emr_key" {
  #checkov:skip=CKV_AWS_283:The any-principal statements are restricted by aws:PrincipalArn to the EC2 Fleet service-linked role and by kms:CallerAccount to this account; naming the SLR directly fails while it does not exist yet. Gated with EMR.
  #checkov:skip=CKV_AWS_111:Key policy: Resource "*" means this key only. EnableIamPoliciesInThisAccount is the account root (prevents lockout); EmrNodesLocalDiskEncryption is the EMR node role; EmrServiceEbsEncryption is the EMR service role; EmrServiceEbsGrantsForAwsResourcesOnly is the EMR service role with kms:GrantIsForAWSResource; Ec2FleetSlrEncryptedEbs is limited by aws:PrincipalArn (EC2 Fleet SLR) and kms:CallerAccount; Ec2FleetSlrGrantsForAwsResourcesOnly adds kms:GrantIsForAWSResource to those (see CKV_AWS_109). Gated with EMR.
  #checkov:skip=CKV_AWS_356:Key policy: Resource "*" means this key only, not every resource. Each statement is limited by its principal (account root; EMR node role; EMR service role) or, for the two any-principal EC2 Fleet SLR statements, by aws:PrincipalArn and kms:CallerAccount. Gated with EMR.
  #checkov:skip=CKV_AWS_109:Key policy: Resource "*" means this key only. kms:* is held only by the account root (EnableIamPoliciesInThisAccount, prevents lockout). Grant actions are limited by kms:GrantIsForAWSResource = true: EmrServiceEbsGrantsForAwsResourcesOnly (EMR service role) and Ec2FleetSlrGrantsForAwsResourcesOnly (aws:PrincipalArn EC2 Fleet SLR, kms:CallerAccount). No kms:PutKeyPolicy outside the root. Gated with EMR.
  count = local.emr_on ? 1 : 0

  # Standard account-root statement so IAM in this account can manage the key; without it the
  # key becomes unmanageable.
  statement {
    sid       = "EnableIamPoliciesInThisAccount"
    actions   = ["kms:*"]
    resources = ["*"]
    principals {
      type        = "AWS"
      identifiers = ["arn:${local.partition}:iam::${local.account_id}:root"]
    }
  }

  statement {
    sid       = "EmrNodesLocalDiskEncryption"
    actions   = ["kms:Encrypt", "kms:Decrypt", "kms:ReEncrypt*", "kms:GenerateDataKey*", "kms:DescribeKey"]
    resources = ["*"]
    principals {
      type        = "AWS"
      identifiers = [aws_iam_role.emr_instance[0].arn]
    }
  }

  statement {
    sid       = "EmrServiceEbsEncryption"
    actions   = ["kms:Encrypt", "kms:Decrypt", "kms:ReEncrypt*", "kms:GenerateDataKey*", "kms:DescribeKey"]
    resources = ["*"]
    principals {
      type        = "AWS"
      identifiers = [aws_iam_role.emr_service[0].arn]
    }
  }

  statement {
    sid       = "EmrServiceEbsGrantsForAwsResourcesOnly"
    actions   = ["kms:CreateGrant", "kms:ListGrants", "kms:RevokeGrant"]
    resources = ["*"]
    principals {
      type        = "AWS"
      identifiers = [aws_iam_role.emr_service[0].arn]
    }
    condition {
      test     = "Bool"
      variable = "kms:GrantIsForAWSResource"
      values   = ["true"]
    }
  }

  statement {
    sid       = "Ec2FleetSlrEncryptedEbs"
    actions   = ["kms:Encrypt", "kms:Decrypt", "kms:ReEncrypt*", "kms:GenerateDataKey*", "kms:DescribeKey"]
    resources = ["*"]
    principals {
      type        = "AWS"
      identifiers = ["*"]
    }
    condition {
      test     = "ArnEquals"
      variable = "aws:PrincipalArn"
      values   = local.ec2_fleet_slr_arns
    }
    condition {
      test     = "StringEquals"
      variable = "kms:CallerAccount"
      values   = [local.account_id]
    }
  }

  statement {
    sid       = "Ec2FleetSlrGrantsForAwsResourcesOnly"
    actions   = ["kms:CreateGrant"]
    resources = ["*"]
    principals {
      type        = "AWS"
      identifiers = ["*"]
    }
    condition {
      test     = "ArnEquals"
      variable = "aws:PrincipalArn"
      values   = local.ec2_fleet_slr_arns
    }
    condition {
      test     = "StringEquals"
      variable = "kms:CallerAccount"
      values   = [local.account_id]
    }
    condition {
      test     = "Bool"
      variable = "kms:GrantIsForAWSResource"
      values   = ["true"]
    }
  }
}

resource "aws_kms_key" "emr" {
  count = local.emr_on ? 1 : 0

  description             = "${local.name} EMR local-disk and EBS encryption"
  enable_key_rotation     = true
  rotation_period_in_days = 365
  # Shortest allowed window: nothing outlives the cluster's disks, and EMR is a live-window gate.
  deletion_window_in_days = 7
  policy                  = data.aws_iam_policy_document.emr_key[0].json
}

resource "aws_kms_alias" "emr" {
  count = local.emr_on ? 1 : 0

  name          = "alias/${local.name}-emr"
  target_key_id = aws_kms_key.emr[0].key_id
}
