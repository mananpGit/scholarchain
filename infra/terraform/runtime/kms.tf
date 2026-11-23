# Dedicated CMK for EMR local-disk and EBS encryption (gated by enable_emr). SECURITY-RELEVANT
# (KMS key policy). About USD 1 per month, prorated, while it exists.
#
# Why not the shared storage CMK: local-disk encryption has the node call KMS directly (no
# kms:ViaService is possible), so the node role would hold Decrypt/GenerateDataKey on the key
# that protects every table, the artifact bucket, and the vector bucket. A separate key confines
# that to the cluster's own disks, which are discarded with the cluster, so the key can go when
# EMR is turned off. EMRFS S3 encryption still uses the storage CMK, through S3 only (iam.tf).
#
# Principals (emr-encryption-enable.html, "Providing keys for encrypting data at rest"):
#   - the EMR instance role: key user, for local-disk encryption;
#   - the EMR service role: key user, plus grant creation for AWS resources, for EBS encryption
#     of root and storage volumes (EMR >= 5.24 security configuration EnableEbsEncryption);
#   - the EC2 Spot service-linked role: the task fleet launches Spot instances with encrypted EBS,
#     and EC2 Spot uses AWSServiceRoleForEC2Spot for that. It is matched by aws:PrincipalArn
#     rather than named as a principal, because a key policy naming a role that does not exist
#     yet (the SLR appears on first Spot use) is rejected as malformed.
# The EC2 Auto Scaling service-linked role is NOT added: instance fleets with EMR managed scaling
# launch through EMR and EC2 Fleet, not through an Auto Scaling group.

locals {
  # CHECK ON FIRST EMR RUN (review F9): which service-linked role EC2 uses to create the encrypted
  # EBS volumes of Spot instances launched by an EMR instance fleet is not stated in the EMR docs.
  # Both candidates are listed; neither can use the key outside this account (kms:CallerAccount).
  ec2_spot_slr_arns = [
    "arn:${local.partition}:iam::${local.account_id}:role/aws-service-role/spot.amazonaws.com/AWSServiceRoleForEC2Spot",
    "arn:${local.partition}:iam::${local.account_id}:role/aws-service-role/ec2fleet.amazonaws.com/AWSServiceRoleForEC2Fleet",
  ]
}

data "aws_iam_policy_document" "emr_key" {
  #checkov:skip=CKV_AWS_283:The any-principal statements are restricted by aws:PrincipalArn to two AWS service-linked roles and by kms:CallerAccount to this account; naming the SLRs directly fails while they do not exist yet. Gated with EMR (deferred).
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
    sid       = "Ec2SpotSlrEncryptedEbs"
    actions   = ["kms:Encrypt", "kms:Decrypt", "kms:ReEncrypt*", "kms:GenerateDataKey*", "kms:DescribeKey"]
    resources = ["*"]
    principals {
      type        = "AWS"
      identifiers = ["*"]
    }
    condition {
      test     = "ArnEquals"
      variable = "aws:PrincipalArn"
      values   = local.ec2_spot_slr_arns
    }
    condition {
      test     = "StringEquals"
      variable = "kms:CallerAccount"
      values   = [local.account_id]
    }
  }

  statement {
    sid       = "Ec2SpotSlrGrantsForAwsResourcesOnly"
    actions   = ["kms:CreateGrant"]
    resources = ["*"]
    principals {
      type        = "AWS"
      identifiers = ["*"]
    }
    condition {
      test     = "ArnEquals"
      variable = "aws:PrincipalArn"
      values   = local.ec2_spot_slr_arns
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
