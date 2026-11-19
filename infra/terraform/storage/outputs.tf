output "artifact_bucket_name" {
  description = "storage.s3.bucket (SCHOLARCHAIN_S3_BUCKET)."
  value       = aws_s3_bucket.artifacts.bucket
}

output "neptune_load_source_uri" {
  description = "storage.neptune.load-source-uri (SCHOLARCHAIN_NEPTUNE_LOAD_SOURCE_URI)."
  value       = "s3://${aws_s3_bucket.artifacts.bucket}/${var.neptune_load_source_prefix}"
}

output "neptune_load_source_prefix" {
  description = "Pass to the neptune-burst stack as load_source_prefix."
  value       = var.neptune_load_source_prefix
}

output "vector_bucket_name" {
  description = "storage.s3-vectors.bucket (SCHOLARCHAIN_S3_VECTORS_BUCKET)."
  value       = aws_s3vectors_vector_bucket.this.vector_bucket_name
}

output "vector_index_arns" {
  description = "ARNs of the five S3 Vectors indexes."
  value       = { for k, i in aws_s3vectors_index.this : k => i.index_arn }
}

output "dynamodb_table_names" {
  description = "storage.dynamodb.tables.<config key> (SCHOLARCHAIN_DYNAMODB_TABLE_*)."
  value       = { for k, t in aws_dynamodb_table.this : k => t.name }
}

output "storage_kms_key_arn" {
  description = "CMK for the artifact bucket, tables and vector bucket. Pass to the neptune-burst stack as artifact_kms_key_arn."
  value       = aws_kms_key.storage.arn
}

output "runtime_role_name" {
  description = "Pass to the neptune-burst stack as runtime_role_name."
  value       = aws_iam_role.runtime.name
}

output "runtime_role_arn" {
  value = aws_iam_role.runtime.arn
}

output "loader_role_name" {
  description = "Pass to the neptune-burst stack as loader_role_name."
  value       = aws_iam_role.loader.name
}

output "loader_role_arn" {
  value = aws_iam_role.loader.arn
}

output "integration_role_name" {
  description = "Pass to the neptune-burst stack as integration_role_name."
  value       = aws_iam_role.integration.name
}

output "integration_role_arn" {
  value = aws_iam_role.integration.arn
}

output "post_apply_read_only_checks" {
  description = "Read-only commands the human runs after apply to confirm index mode and table shape."
  value = concat(
    ["aws s3vectors get-vector-bucket --region ${var.region} --vector-bucket-name ${aws_s3vectors_vector_bucket.this.vector_bucket_name}"],
    [for k in sort(keys(aws_s3vectors_index.this)) : "aws s3vectors get-index --region ${var.region} --vector-bucket-name ${aws_s3vectors_vector_bucket.this.vector_bucket_name} --index-name ${k}"],
    [for k in sort(keys(aws_dynamodb_table.this)) : "aws dynamodb describe-table --region ${var.region} --table-name ${aws_dynamodb_table.this[k].name}"],
  )
}
