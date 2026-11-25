# The ScholarChain service: ONE ECS Fargate service, created with desired_count 1. Phase 15 adds
# CPU target-tracking autoscaling (1..ecs_service_max_capacity, end of this file); the
# single-process reasoning below still holds and is why scaling above 1 is a human decision.
#
# Justified consolidation. Query planning, graph access, vector retrieval, ranking, synthesis,
# claim verification and the job workers run in one JVM (modules/services ServicesRuntime). The
# process keeps request state in memory: the job registry, the idempotency store, the evidence
# index, the circuit breakers and the loaded collaboration snapshot (ServicesApp, StateLimits).
# A second task would answer GET /v1/jobs/{id}, Idempotency-Key replays and /v1/evidence/{id}
# from a different memory and return wrong 404s or duplicate workflow runs. So there is exactly
# one service, it is kept at one task by holding ecs_service_max_capacity at 1 (a human decision,
# because of this in-memory state; desired_count = 1 is only the value at creation), and
# deployments stop the old task before starting the new one (maximum_percent 100,
# minimum_healthy_percent 0): a short gap instead of two live states.
# No separate query/graph/vector/ranking/synthesis/verification/worker services are created.

locals {
  service_name    = "${local.name}-services"
  container_name  = "services"
  task_family     = "${local.name}-services"
  image_uri       = var.image_tag == "" ? null : "${aws_ecr_repository.services.repository_url}:${var.image_tag}"
  neptune_host    = local.neptune_on ? aws_neptune_cluster.this[0].endpoint : var.neptune_endpoint_when_disabled
  secret_arn_of   = { for k, s in aws_secretsmanager_secret.this : k => s.arn }
  query_audit_env = try(aws_dynamodb_table.query_audit[0].name, "CHANGE_ME")

  # Every value is a name, ARN or tuning default; no secret value is ever placed here. Secret IDs
  # are ARNs, which core's AwsNames.isSecretId accepts. Names follow modules/core reference.conf.
  service_environment = merge(
    {
      SCHOLARCHAIN_AWS_ACCOUNT_ID      = local.account_id
      SCHOLARCHAIN_AWS_REGION          = var.region
      SCHOLARCHAIN_SERVICES_HTTP_HOST  = "0.0.0.0"
      SCHOLARCHAIN_SERVICES_HTTP_PORT  = tostring(var.container_port)
      SCHOLARCHAIN_S3_BUCKET           = var.artifact_bucket_name
      SCHOLARCHAIN_S3_VECTORS_BUCKET   = var.vector_bucket_name
      SCHOLARCHAIN_NEPTUNE_ENDPOINT    = local.neptune_host
      SCHOLARCHAIN_NEPTUNE_PORT        = "8182"
      SCHOLARCHAIN_NEPTUNE_IAM_AUTH    = "true"
      SCHOLARCHAIN_NEPTUNE_READ_ONLY   = "true"
      SCHOLARCHAIN_GENERATION_MODEL_ID = var.generation_model_id
      SCHOLARCHAIN_OPENSEARCH_ENABLED  = "false"
      SCHOLARCHAIN_SERVICES_SNAPSHOT_MANIFEST_URI = (
        var.snapshot_manifest_key == "" ? "CHANGE_ME" : "s3://${var.artifact_bucket_name}/${var.snapshot_manifest_key}"
      )
      SCHOLARCHAIN_DYNAMODB_TABLE_RUN_LEDGER                  = local.storage_tables["run-ledger"]
      SCHOLARCHAIN_DYNAMODB_TABLE_ENTITY_LINK_CACHE           = local.storage_tables["entity-link-cache"]
      SCHOLARCHAIN_DYNAMODB_TABLE_QUERY_SESSION               = local.storage_tables["query-session"]
      SCHOLARCHAIN_DYNAMODB_TABLE_EVIDENCE_BUNDLE             = local.storage_tables["evidence-bundle"]
      SCHOLARCHAIN_DYNAMODB_TABLE_ARTIFACT_REGISTRY           = local.storage_tables["artifact-registry"]
      SCHOLARCHAIN_DYNAMODB_TABLE_RESEARCHER_METRIC_CACHE     = local.storage_tables["researcher-metric-cache"]
      SCHOLARCHAIN_DYNAMODB_TABLE_QUERY_AUDIT                 = local.query_audit_env
      SCHOLARCHAIN_S3_VECTORS_INDEX_RESEARCHER_PROFILE        = var.vector_index_names["researcher-profile"]
      SCHOLARCHAIN_S3_VECTORS_INDEX_COLLABORATION_COMMUNITY   = var.vector_index_names["collaboration-community"]
      SCHOLARCHAIN_S3_VECTORS_INDEX_PAPER_ABSTRACT            = var.vector_index_names["paper-abstract"]
      SCHOLARCHAIN_S3_VECTORS_INDEX_COLLABORATION_PATH        = var.vector_index_names["collaboration-path"]
      SCHOLARCHAIN_S3_VECTORS_INDEX_TOPIC_INSTITUTION_SUMMARY = var.vector_index_names["topic-institution-summary"]
      SCHOLARCHAIN_LLM_API_KEY_SECRET_ID                      = lookup(local.secret_arn_of, "llm-api-key", "CHANGE_ME")
      SCHOLARCHAIN_SERVICES_API_KEY_SECRET_ID                 = lookup(local.secret_arn_of, "service-api-key", "CHANGE_ME")
      SCHOLARCHAIN_EMBEDDING_API_KEY_SECRET_ID                = lookup(local.secret_arn_of, "embedding-api-key", "CHANGE_ME")
    },
    var.service_extra_environment,
  )
}

resource "aws_cloudwatch_log_group" "service" {
  #checkov:skip=CKV_AWS_338:Short retention (log_retention_days, at most 30) for cost on a course deployment.
  #checkov:skip=CKV_AWS_158:Encrypted at rest by CloudWatch Logs default encryption; the storage CMK's policy has no logs service statement and changing it is a storage-stack KMS change.
  name              = "/scholarchain/${var.environment}/services"
  retention_in_days = var.log_retention_days
  # Encrypted at rest by CloudWatch Logs with an AWS-owned key. The storage CMK is not used:
  # its key policy (storage stack) has no statement for the logs service principal, and adding
  # one would be a KMS key-policy change in the storage stack.
}

resource "aws_ecs_cluster" "this" {
  #checkov:skip=CKV_AWS_65:Container Insights is opt-in (enable_container_insights, default false) because it bills custom metrics; alarms use the free AWS/ECS metrics.
  name = "${local.name}-runtime"

  # Container Insights bills CloudWatch custom metrics and performance-log ingestion, so it is
  # off unless enable_container_insights is set (for example during a live window).
  setting {
    name  = "containerInsights"
    value = var.enable_container_insights ? "enabled" : "disabled"
  }
}

resource "aws_ecs_cluster_capacity_providers" "this" {
  cluster_name       = aws_ecs_cluster.this.name
  capacity_providers = ["FARGATE"]

  default_capacity_provider_strategy {
    capacity_provider = "FARGATE"
    weight            = 1
  }
}

# Registered only when an image tag (git SHA) is given. A new image_tag registers a new revision;
# skip_destroy keeps earlier revisions ACTIVE so rollback.sh can roll back to them.
resource "aws_ecs_task_definition" "services" {
  count = var.image_tag == "" ? 0 : 1

  family                   = local.task_family
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = tostring(var.task_cpu)
  memory                   = tostring(var.task_memory)
  execution_role_arn       = aws_iam_role.ecs_execution.arn
  task_role_arn            = aws_iam_role.ecs_task.arn
  skip_destroy             = true

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = var.cpu_architecture
  }

  # Writable scratch for the JVM while the root filesystem stays read-only.
  volume {
    name = "tmp"
  }

  container_definitions = jsonencode([
    {
      name      = local.container_name
      image     = local.image_uri
      essential = true
      # The Dockerfile's fixed non-root identity (packaging/services/Dockerfile).
      user                   = "10001:10001"
      readonlyRootFilesystem = true
      portMappings = [
        {
          containerPort = var.container_port
          protocol      = "tcp"
          name          = "http"
        }
      ]
      environment = [for k in sort(keys(local.service_environment)) : { name = k, value = local.service_environment[k] }]
      mountPoints = [
        { sourceVolume = "tmp", containerPath = "/tmp", readOnly = false }
      ]
      linuxParameters = {
        initProcessEnabled = true
        capabilities       = { drop = ["ALL"] }
      }
      stopTimeout = 30
      logConfiguration = {
        logDriver = "awslogs"
        options = {
          awslogs-group         = aws_cloudwatch_log_group.service.name
          awslogs-region        = var.region
          awslogs-stream-prefix = "services"
        }
      }
      # No container healthCheck: the runtime image ships no curl or wget (only the JRE), so
      # readiness is checked from outside through GET /readyz (infra/scripts/smoke/smoke-test.sh).
      dockerLabels = {
        "org.opencontainers.image.revision" = var.image_tag
      }
    }
  ])

  tags = { GitSha = var.image_tag }

  lifecycle {
    precondition {
      condition     = !var.enable_service || (var.generation_model_id != "" && var.snapshot_manifest_key != "")
      error_message = "enable_service needs generation_model_id and snapshot_manifest_key."
    }
  }
}

resource "aws_ecs_service" "services" {
  count = local.service_on ? 1 : 0

  # one() gives null instead of an "Invalid index" error when image_tag is empty, so the image_tag
  # variable validation (variables.tf: enable_service needs image_tag) reports the cause.
  name             = local.service_name
  cluster          = aws_ecs_cluster.this.id
  task_definition  = one(aws_ecs_task_definition.services[*].arn)
  launch_type      = "FARGATE"
  platform_version = "LATEST"

  # One process with in-memory state (see the header). desired_count = 1 is only the value at
  # creation; one task is kept by holding ecs_service_max_capacity at 1 (a human decision).
  # maximum_percent 100 keeps a deployment from running two tasks at once.
  desired_count                      = 1
  deployment_minimum_healthy_percent = 0
  deployment_maximum_percent         = 100

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  enable_execute_command = false
  propagate_tags         = "SERVICE"
  wait_for_steady_state  = false

  network_configuration {
    subnets          = aws_subnet.app[*].id
    security_groups  = [aws_security_group.service.id]
    assign_public_ip = false
  }

  dynamic "service_registries" {
    for_each = local.ingress_on ? [1] : []
    content {
      registry_arn   = aws_service_discovery_service.services[0].arn
      container_name = local.container_name
      container_port = var.container_port
    }
  }

  lifecycle {
    # Terraform registers revisions; infra/scripts/deploy/deploy.sh rolls the service to the
    # Terraform-defined revision and infra/scripts/rollback/rollback.sh back to an earlier one.
    # desired_count is owned by Application Auto Scaling once the scalable target below exists
    # (Phase 15), so Terraform sets it only at creation and never resets a scaled count.
    ignore_changes = [task_definition, desired_count]

    # No image_tag precondition here (Phase 12 review 4 N3): the image_tag variable validation
    # in variables.tf already refuses enable_service = true with an empty image_tag, so a
    # precondition on the same condition could never fail.

    precondition {
      condition     = var.enable_nat
      error_message = "enable_service needs enable_nat: the service calls the LLM and embedding APIs on the internet and pulls its image from ECR."
    }
  }

  depends_on = [aws_iam_role_policy.ecs_task, aws_iam_role_policy.ecs_execution]
}

# ------------------------------------------------------------------ service autoscaling (Phase 15)
# Target tracking on the service's average CPU (predefined ECSServiceAverageCPUUtilization):
# Application Auto Scaling keeps average CPU near var.ecs_cpu_target_percent (default 60, 10..80)
# by changing desired_count between 1 and var.ecs_service_max_capacity (default 1, validated
# 1..4, so Fargate cost is bounded at 4 tasks). Scale-out waits 60 s between steps and
# scale-in 300 s, so a short burst does not flap. Created only with the service (same
# local.service_on gate), so nothing exists while the service is off.
# ecs_service_max_capacity = 1 keeps the single-task model of the header.
# Target tracking also creates two AWS-managed CloudWatch alarms (AlarmHigh, AlarmLow) outside
# Terraform, with no SNS action, billed as standard alarms; with max 1, AlarmHigh may sit in
# ALARM with no effect.
#
# HUMAN DECISION (see the header): above 1 task, requests are spread across processes with
# separate in-memory state (jobs, idempotency, evidence index), and deploy.sh and rollback.sh
# verify desiredCount = 1 and runningCount = 1, so they fail verify while scaled out.
resource "aws_appautoscaling_target" "services" {
  count = local.service_on ? 1 : 0

  service_namespace  = "ecs"
  scalable_dimension = "ecs:service:DesiredCount"
  resource_id        = "service/${aws_ecs_cluster.this.name}/${aws_ecs_service.services[0].name}"
  min_capacity       = 1
  max_capacity       = var.ecs_service_max_capacity
}

resource "aws_appautoscaling_policy" "services_cpu" {
  count = local.service_on ? 1 : 0

  name               = "${local.service_name}-cpu-target-tracking"
  policy_type        = "TargetTrackingScaling"
  service_namespace  = aws_appautoscaling_target.services[0].service_namespace
  scalable_dimension = aws_appautoscaling_target.services[0].scalable_dimension
  resource_id        = aws_appautoscaling_target.services[0].resource_id

  target_tracking_scaling_policy_configuration {
    target_value       = var.ecs_cpu_target_percent
    scale_out_cooldown = 60
    scale_in_cooldown  = 300

    predefined_metric_specification {
      predefined_metric_type = "ECSServiceAverageCPUUtilization"
    }
  }
}
