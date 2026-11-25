# Outputs read by infra/scripts (deploy, smoke, rollback, pipeline, cleanup). No secret value is
# ever output: secrets are referenced by ARN only.

output "region" {
  value = var.region
}

output "environment" {
  value = var.environment
}

output "vpc_id" {
  value = aws_vpc.this.id
}

output "ecr_repository_url" {
  description = "Push target for deploy.sh (image tag = git SHA)."
  value       = aws_ecr_repository.services.repository_url
}

output "ecr_repository_name" {
  value = aws_ecr_repository.services.name
}

output "ecs_cluster_name" {
  value = aws_ecs_cluster.this.name
}

output "ecs_service_name" {
  description = "Empty when enable_service is false."
  value       = local.service_on ? aws_ecs_service.services[0].name : ""
}

output "ecs_autoscaling_min_capacity" {
  description = "Autoscaling lower bound. null when enable_service is false."
  value       = local.service_on ? aws_appautoscaling_target.services[0].min_capacity : null
}

output "ecs_autoscaling_max_capacity" {
  description = "Autoscaling upper bound (ecs_service_max_capacity). null when enable_service is false."
  value       = local.service_on ? aws_appautoscaling_target.services[0].max_capacity : null
}

output "ecs_autoscaling_cpu_target_percent" {
  description = "Target-tracking average CPU percent. null when enable_service is false."
  value       = local.service_on ? aws_appautoscaling_policy.services_cpu[0].target_tracking_scaling_policy_configuration[0].target_value : null
}

output "task_definition_arn" {
  description = "The Terraform-defined revision that deploy.sh rolls the service to. Empty without image_tag."
  value       = var.image_tag == "" ? "" : aws_ecs_task_definition.services[0].arn
}

output "task_definition_family" {
  value = local.task_family
}

output "cpu_architecture" {
  description = "Task CPU architecture; deploy.sh refuses an image built for another one."
  value       = var.cpu_architecture
}

output "image_tag" {
  description = "Git SHA the Terraform-defined revision runs."
  value       = var.image_tag
}

output "service_url" {
  description = "HTTPS base URL of the API (execute-api). Empty when ingress is off."
  value       = local.ingress_on ? aws_apigatewayv2_api.this[0].api_endpoint : ""
}

output "service_log_group" {
  value = aws_cloudwatch_log_group.service.name
}

output "query_audit_table_name" {
  value = try(aws_dynamodb_table.query_audit[0].name, "")
}

output "secret_arns" {
  description = "Empty secrets the human fills (ARNs only; values are never in Terraform)."
  value       = { for k, s in aws_secretsmanager_secret.this : k => s.arn }
}

output "test_vector_index_name" {
  description = "SCHOLARCHAIN_STORAGE_IT_VECTOR_INDEX for the A5 suite."
  value       = try(aws_s3vectors_index.it_test[0].index_name, "")
}

output "live_test_role_arn" {
  value = try(aws_iam_role.live_test[0].arn, "")
}

output "deploy_role_arn" {
  value = try(aws_iam_role.deploy[0].arn, "")
}

output "ecs_task_role_arn" {
  value = aws_iam_role.ecs_task.arn
}

output "neptune_endpoint" {
  value = local.neptune_on ? aws_neptune_cluster.this[0].endpoint : ""
}

# The role Neptune assumes to read the load files (the iamRoleArn of a loader job). null when
# Neptune is off.
output "neptune_bulk_load_role_arn" {
  value = local.neptune_on ? aws_iam_role.neptune_load[0].arn : null
}

# The instance to open a Session Manager session on (neptune_loader_host.tf). null when off.
output "neptune_loader_host_instance_id" {
  value = local.loader_host_on ? aws_instance.neptune_loader_host[0].id : null
}

output "emr_cluster_id" {
  value = local.emr_on ? aws_emr_cluster.this[0].id : ""
}

output "emr_bucket_name" {
  value = local.emr_bucket_on ? aws_s3_bucket.emr[0].id : ""
}

output "pipeline_state_machine_arn" {
  value = local.pipeline_on ? aws_sfn_state_machine.pipeline[0].arn : ""
}

output "pipeline_queue_url" {
  value = local.pipeline_on ? aws_sqs_queue.pipeline[0].id : ""
}

output "cost_gates" {
  description = "Which money-costing gates are on in this configuration."
  value = {
    nat                 = local.nat_on
    interface_endpoints = local.endpoints_on
    service             = local.service_on
    ingress             = local.ingress_on
    neptune             = local.neptune_on
    emr                 = local.emr_on
    pipeline            = local.pipeline_on
    dashboard           = var.create_dashboard
  }
}

output "cleanup_mode" {
  value = local.cleanup
}
