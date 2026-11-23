# VPC flow logs (gated by enable_flow_logs, default false). SECURITY-RELEVANT (IAM role).
#
# Destination: a CloudWatch log group, not S3. An S3 destination needs no role and is cheaper per
# GB, but it needs another bucket with its own policy, encryption, lifecycle, logging and
# replication decisions, and Checkov findings of its own. A log group with bounded retention is
# one resource, is queryable with Logs Insights during a live window, and expires by itself.
# Default traffic type is REJECT: the security-relevant part (refused connections) at a small
# fraction of the volume of ALL.
#
# Cost: CloudWatch Logs ingestion is about USD 0.50 per GB (vended-log tiers can be lower) and
# storage about USD 0.03 per GB-month, both us-east-1 list prices, unverified this session. A
# one-task service with REJECT-only capture should log well under 1 GB a day.

resource "aws_cloudwatch_log_group" "flow_logs" {
  #checkov:skip=CKV_AWS_338:Short retention (log_retention_days, at most 30) for cost; flow logs are for live-window troubleshooting, not long-term audit.
  #checkov:skip=CKV_AWS_158:Encrypted at rest by CloudWatch Logs default encryption; the storage CMK's policy has no logs service statement and changing it is a storage-stack KMS change.
  count = var.enable_flow_logs ? 1 : 0

  name              = "/scholarchain/${var.environment}/vpc-flow-logs"
  retention_in_days = var.log_retention_days
}

data "aws_iam_policy_document" "trust_flow_logs" {
  statement {
    sid     = "VpcFlowLogsAssume"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["vpc-flow-logs.amazonaws.com"]
    }
    # Confused-deputy guard: only flow logs of this account and region.
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }
    condition {
      test     = "ArnLike"
      variable = "aws:SourceArn"
      values   = ["arn:${local.partition}:ec2:${var.region}:${local.account_id}:vpc-flow-log/*"]
    }
  }
}

data "aws_iam_policy_document" "flow_logs" {
  count = var.enable_flow_logs ? 1 : 0

  statement {
    sid       = "WriteThisLogGroupOnly"
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents", "logs:DescribeLogStreams"]
    resources = ["${aws_cloudwatch_log_group.flow_logs[0].arn}:*"]
  }
}

resource "aws_iam_role" "flow_logs" {
  count = var.enable_flow_logs ? 1 : 0

  name                 = "${local.name}-vpc-flow-logs"
  description          = "VPC flow logs delivery to one log group."
  assume_role_policy   = data.aws_iam_policy_document.trust_flow_logs.json
  max_session_duration = 3600
}

resource "aws_iam_role_policy" "flow_logs" {
  count = var.enable_flow_logs ? 1 : 0

  name   = "vpc-flow-logs"
  role   = aws_iam_role.flow_logs[0].id
  policy = data.aws_iam_policy_document.flow_logs[0].json
}

resource "aws_flow_log" "vpc" {
  count = var.enable_flow_logs ? 1 : 0

  vpc_id               = aws_vpc.this.id
  traffic_type         = var.flow_logs_traffic_type
  log_destination_type = "cloud-watch-logs"
  log_destination      = aws_cloudwatch_log_group.flow_logs[0].arn
  iam_role_arn         = aws_iam_role.flow_logs[0].arn

  tags = { Name = "${local.name}-runtime" }
}
