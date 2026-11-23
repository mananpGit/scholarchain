# Alarms and an optional dashboard. Each alarm exists only while the resource it watches exists,
# so with every gate off there are no alarms (first 10 standard alarms per account are free,
# then about USD 0.10 per alarm per month).
#
# Only metrics that are actually published are used:
#   - AWS/ECS, AWS/ApiGateway, AWS/DynamoDB, AWS/Neptune, AWS/ElasticMapReduce, AWS/States,
#     AWS/SQS: published by the services themselves.
#   - LLM usage and errors, S3 Vectors client errors: NOT available. The service publishes no
#     CloudWatch metrics; it exposes Prometheus text on the authenticated GET /metrics, and the
#     names there (scholarchain_http_requests_total, scholarchain_http_request_millis_total,
#     scholarchain_jobs_*, scholarchain_idempotent_replays_total, scholarchain_circuit_breaker_*,
#     scholarchain_evidence_items) include no LLM or S3 Vectors counters. No metric name is
#     invented here; the follow-up belongs to service-engineer and rag-engineer (see report).

resource "aws_sns_topic" "alarms" {
  #checkov:skip=CKV_AWS_26:CloudWatch alarms cannot publish to the AWS-managed aws/sns key, and alarm payloads carry no secrets.
  name = "${local.name}-runtime-alarms"
  # Deliberately unencrypted. CloudWatch alarms cannot publish to a topic encrypted with the
  # AWS-managed key alias/aws/sns, because its key policy cannot be changed to allow the
  # cloudwatch.amazonaws.com principal (SNS Developer Guide, "Enable compatibility between event
  # sources from AWS services and encrypted topics"). A customer managed key would need a key
  # policy statement for that principal, and the storage CMK has none (changing it would be a
  # storage-stack KMS change). Alarm payloads hold only alarm names, metric values and states.
}

resource "aws_sns_topic_subscription" "alarm_email" {
  for_each = toset(var.alarm_email_addresses)

  topic_arn = aws_sns_topic.alarms.arn
  protocol  = "email"
  endpoint  = each.value
}

locals {
  alarm_actions = [aws_sns_topic.alarms.arn]

  ddb_alarm_tables = local.service_on ? merge(
    {
      "researcher-metric-cache" = local.storage_tables["researcher-metric-cache"]
      "entity-link-cache"       = local.storage_tables["entity-link-cache"]
    },
    var.create_query_audit_table ? { "query-audit" = aws_dynamodb_table.query_audit[0].name } : {},
  ) : {}
}

# ------------------------------------------------------------------ ECS service

resource "aws_cloudwatch_metric_alarm" "ecs_cpu" {
  count = local.service_on ? 1 : 0

  alarm_name          = "${local.name}-ecs-cpu-high"
  alarm_description   = "Service CPU above 85 percent for 10 minutes. Missing data means no running task and also alarms."
  namespace           = "AWS/ECS"
  metric_name         = "CPUUtilization"
  dimensions          = { ClusterName = aws_ecs_cluster.this.name, ServiceName = local.service_name }
  statistic           = "Average"
  period              = 300
  evaluation_periods  = 2
  threshold           = 85
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "breaching"
  alarm_actions       = local.alarm_actions
  ok_actions          = local.alarm_actions
}

resource "aws_cloudwatch_metric_alarm" "ecs_memory" {
  count = local.service_on ? 1 : 0

  alarm_name          = "${local.name}-ecs-memory-high"
  alarm_description   = "Service memory above 85 percent (the JVM heap is 75 percent of the task)."
  namespace           = "AWS/ECS"
  metric_name         = "MemoryUtilization"
  dimensions          = { ClusterName = aws_ecs_cluster.this.name, ServiceName = local.service_name }
  statistic           = "Maximum"
  period              = 300
  evaluation_periods  = 2
  threshold           = 85
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "breaching"
  alarm_actions       = local.alarm_actions
  ok_actions          = local.alarm_actions
}

# ------------------------------------------------------------------ API Gateway

resource "aws_cloudwatch_metric_alarm" "api_5xx" {
  count = local.ingress_on ? 1 : 0

  alarm_name          = "${local.name}-api-5xx"
  alarm_description   = "More than 5 server errors in 5 minutes at the API (includes 503 AUDIT_UNAVAILABLE and integration failures)."
  namespace           = "AWS/ApiGateway"
  metric_name         = "5xx"
  dimensions          = { ApiId = aws_apigatewayv2_api.this[0].id, Stage = "$default" }
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 5
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_actions
}

resource "aws_cloudwatch_metric_alarm" "api_count" {
  count = local.ingress_on ? 1 : 0

  alarm_name          = "${local.name}-api-request-spike"
  alarm_description   = "More than ${var.api_count_alarm_threshold} API requests in 5 minutes (traffic or abuse spike; queries can spend LLM budget)."
  namespace           = "AWS/ApiGateway"
  metric_name         = "Count"
  dimensions          = { ApiId = aws_apigatewayv2_api.this[0].id, Stage = "$default" }
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = var.api_count_alarm_threshold
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_actions
}

resource "aws_cloudwatch_metric_alarm" "api_4xx" {
  count = local.ingress_on ? 1 : 0

  alarm_name          = "${local.name}-api-4xx-spike"
  alarm_description   = "More than ${var.api_4xx_alarm_threshold} 4xx in 5 minutes (API-key guessing, throttling 429s, or a broken client)."
  namespace           = "AWS/ApiGateway"
  metric_name         = "4xx"
  dimensions          = { ApiId = aws_apigatewayv2_api.this[0].id, Stage = "$default" }
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = var.api_4xx_alarm_threshold
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_actions
}

resource "aws_cloudwatch_metric_alarm" "api_latency" {
  count = local.ingress_on ? 1 : 0

  alarm_name          = "${local.name}-api-latency-p95"
  alarm_description   = "p95 API latency above 10 s for 15 minutes (sync window is 5 s; slower answers return 202)."
  namespace           = "AWS/ApiGateway"
  metric_name         = "Latency"
  dimensions          = { ApiId = aws_apigatewayv2_api.this[0].id, Stage = "$default" }
  extended_statistic  = "p95"
  period              = 300
  evaluation_periods  = 3
  threshold           = 10000
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_actions
}

# ------------------------------------------------------------------ DynamoDB throttles

resource "aws_cloudwatch_metric_alarm" "ddb_read_throttle" {
  for_each = local.ddb_alarm_tables

  alarm_name          = "${local.name}-ddb-${each.key}-read-throttle"
  alarm_description   = "Read throttling on ${each.value}."
  namespace           = "AWS/DynamoDB"
  metric_name         = "ReadThrottleEvents"
  dimensions          = { TableName = each.value }
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_actions
}

resource "aws_cloudwatch_metric_alarm" "ddb_write_throttle" {
  count = local.service_on && var.create_query_audit_table ? 1 : 0

  alarm_name          = "${local.name}-ddb-query-audit-write-throttle"
  alarm_description   = "Write throttling on QueryAudit (a lost audit write makes the query abstain)."
  namespace           = "AWS/DynamoDB"
  metric_name         = "WriteThrottleEvents"
  dimensions          = { TableName = aws_dynamodb_table.query_audit[0].name }
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_actions
}

# ------------------------------------------------------------------ Neptune

resource "aws_cloudwatch_metric_alarm" "neptune_cpu" {
  count = local.neptune_on ? 1 : 0

  alarm_name          = "${local.name}-rt-neptune-cpu-high"
  alarm_description   = "Runtime Neptune CPU above 80 percent for 15 minutes."
  namespace           = "AWS/Neptune"
  metric_name         = "CPUUtilization"
  dimensions          = { DBClusterIdentifier = aws_neptune_cluster.this[0].cluster_identifier }
  statistic           = "Average"
  period              = 300
  evaluation_periods  = 3
  threshold           = 80
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_actions
}

resource "aws_cloudwatch_metric_alarm" "neptune_memory" {
  count = local.neptune_on ? 1 : 0

  alarm_name          = "${local.name}-rt-neptune-freeable-memory-low"
  alarm_description   = "Runtime Neptune freeable memory below 256 MiB."
  namespace           = "AWS/Neptune"
  metric_name         = "FreeableMemory"
  dimensions          = { DBClusterIdentifier = aws_neptune_cluster.this[0].cluster_identifier }
  statistic           = "Minimum"
  period              = 300
  evaluation_periods  = 2
  threshold           = 268435456
  comparison_operator = "LessThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_actions
}

# ------------------------------------------------------------------ EMR

resource "aws_cloudwatch_metric_alarm" "emr_apps_failed" {
  count = local.emr_on ? 1 : 0

  alarm_name          = "${local.name}-emr-apps-failed"
  alarm_description   = "A YARN application failed on the pipeline cluster."
  namespace           = "AWS/ElasticMapReduce"
  metric_name         = "AppsFailed"
  dimensions          = { JobFlowId = aws_emr_cluster.this[0].id }
  statistic           = "Maximum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_actions
}

resource "aws_cloudwatch_metric_alarm" "emr_idle" {
  count = local.emr_on ? 1 : 0

  alarm_name          = "${local.name}-emr-idle-cost"
  alarm_description   = "Pipeline cluster idle for 30 minutes (it costs money while idle; auto-termination follows at the idle timeout)."
  namespace           = "AWS/ElasticMapReduce"
  metric_name         = "IsIdle"
  dimensions          = { JobFlowId = aws_emr_cluster.this[0].id }
  statistic           = "Minimum"
  period              = 300
  evaluation_periods  = 6
  threshold           = 1
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_actions
}

# ------------------------------------------------------------------ pipeline

resource "aws_cloudwatch_metric_alarm" "pipeline_failed" {
  count = local.pipeline_on ? 1 : 0

  alarm_name          = "${local.name}-pipeline-failed"
  alarm_description   = "A bounded pipeline execution failed, timed out, or was aborted."
  namespace           = "AWS/States"
  metric_name         = "ExecutionsFailed"
  dimensions          = { StateMachineArn = aws_sfn_state_machine.pipeline[0].arn }
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_actions
}

resource "aws_cloudwatch_metric_alarm" "pipeline_dlq_depth" {
  count = local.pipeline_on ? 1 : 0

  alarm_name          = "${local.name}-pipeline-dlq-depth"
  alarm_description   = "Messages in the pipeline DLQ: a consumer failed a notification 3 times."
  namespace           = "AWS/SQS"
  metric_name         = "ApproximateNumberOfMessagesVisible"
  dimensions          = { QueueName = aws_sqs_queue.pipeline_dlq[0].name }
  statistic           = "Maximum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_actions
}

# ------------------------------------------------------------------ dashboard (gated)

locals {
  dashboard_widgets = concat(
    local.service_on ? [{
      type = "metric", width = 12, height = 6
      properties = {
        title  = "Service CPU and memory"
        region = var.region
        stat   = "Average"
        period = 300
        metrics = [
          ["AWS/ECS", "CPUUtilization", "ClusterName", aws_ecs_cluster.this.name, "ServiceName", local.service_name],
          ["AWS/ECS", "MemoryUtilization", "ClusterName", aws_ecs_cluster.this.name, "ServiceName", local.service_name],
        ]
      }
    }] : [],
    local.ingress_on ? [{
      type = "metric", width = 12, height = 6
      properties = {
        title  = "API requests, 4xx, 5xx, p95 latency"
        region = var.region
        period = 300
        metrics = [
          ["AWS/ApiGateway", "Count", "ApiId", aws_apigatewayv2_api.this[0].id, "Stage", "$default", { stat = "Sum" }],
          ["AWS/ApiGateway", "4xx", "ApiId", aws_apigatewayv2_api.this[0].id, "Stage", "$default", { stat = "Sum" }],
          ["AWS/ApiGateway", "5xx", "ApiId", aws_apigatewayv2_api.this[0].id, "Stage", "$default", { stat = "Sum" }],
          ["AWS/ApiGateway", "Latency", "ApiId", aws_apigatewayv2_api.this[0].id, "Stage", "$default", { stat = "p95" }],
        ]
      }
    }] : [],
    [{
      type = "metric", width = 12, height = 6
      properties = {
        title  = "DynamoDB throttles (runtime tables)"
        region = var.region
        stat   = "Sum"
        period = 300
        metrics = [for t in values(merge(
          { a = local.storage_tables["researcher-metric-cache"], b = local.storage_tables["entity-link-cache"] },
          var.create_query_audit_table ? { c = aws_dynamodb_table.query_audit[0].name } : {},
        )) : ["AWS/DynamoDB", "ReadThrottleEvents", "TableName", t]]
      }
    }],
    local.neptune_on ? [{
      type = "metric", width = 12, height = 6
      properties = {
        title   = "Runtime Neptune CPU"
        region  = var.region
        stat    = "Average"
        period  = 300
        metrics = [["AWS/Neptune", "CPUUtilization", "DBClusterIdentifier", aws_neptune_cluster.this[0].cluster_identifier]]
      }
    }] : [],
    local.emr_on ? [{
      type = "metric", width = 12, height = 6
      properties = {
        title  = "EMR apps failed and idle"
        region = var.region
        period = 300
        metrics = [
          ["AWS/ElasticMapReduce", "AppsFailed", "JobFlowId", aws_emr_cluster.this[0].id, { stat = "Maximum" }],
          ["AWS/ElasticMapReduce", "IsIdle", "JobFlowId", aws_emr_cluster.this[0].id, { stat = "Minimum" }],
        ]
      }
    }] : [],
    local.pipeline_on ? [{
      type = "metric", width = 12, height = 6
      properties = {
        title  = "Pipeline executions and DLQ"
        region = var.region
        stat   = "Sum"
        period = 300
        metrics = [
          ["AWS/States", "ExecutionsFailed", "StateMachineArn", aws_sfn_state_machine.pipeline[0].arn],
          ["AWS/States", "ExecutionsSucceeded", "StateMachineArn", aws_sfn_state_machine.pipeline[0].arn],
          ["AWS/SQS", "ApproximateNumberOfMessagesVisible", "QueueName", aws_sqs_queue.pipeline_dlq[0].name, { stat = "Maximum" }],
        ]
      }
    }] : [],
    [{
      type = "text", width = 24, height = 3
      properties = {
        markdown = "LLM usage/errors and S3 Vectors client errors are not shown: the service publishes no CloudWatch metrics for them (Prometheus GET /metrics only). See the Phase 12 infra report."
      }
    }],
  )
}

resource "aws_cloudwatch_dashboard" "runtime" {
  count = var.create_dashboard ? 1 : 0

  dashboard_name = "${local.name}-runtime"
  dashboard_body = jsonencode({ widgets = local.dashboard_widgets })
}
