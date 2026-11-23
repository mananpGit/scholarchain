# New stateful resources owned by this stack: the QueryAudit table, the empty secrets, the ECR
# repository, and the A5 test vector index. None replaces or changes a storage-stack resource.

# ------------------------------------------------------------------ QueryAudit (DynamoDB)

# Spec: modules/storage TableSchemas.QueryAudit. PK requestId; GSI auditDay-createdAt-index
# (auditDay, createdAt); TTL expiresAt (epoch seconds). All key attributes are strings, as in
# every storage table (STORAGE-DESIGN.md section 14). Writes are create-once PutItem.
# On-demand: no charge while idle. Encrypted with the storage CMK.
resource "aws_dynamodb_table" "query_audit" {
  count = var.create_query_audit_table ? 1 : 0

  name                        = "${local.name}-query-audit"
  billing_mode                = "PAY_PER_REQUEST"
  hash_key                    = "requestId"
  deletion_protection_enabled = local.protect

  attribute {
    name = "requestId"
    type = "S"
  }

  attribute {
    name = "auditDay"
    type = "S"
  }

  attribute {
    name = "createdAt"
    type = "S"
  }

  global_secondary_index {
    name            = "auditDay-createdAt-index"
    projection_type = "ALL"

    key_schema {
      attribute_name = "auditDay"
      key_type       = "HASH"
    }

    key_schema {
      attribute_name = "createdAt"
      key_type       = "RANGE"
    }
  }

  ttl {
    attribute_name = "expiresAt"
    enabled        = true
  }

  server_side_encryption {
    enabled     = true
    kms_key_arn = var.storage_kms_key_arn
  }

  # Audit records are evidence; PITR is on in every environment (Checkov CKV_AWS_28). It costs
  # per GB stored, a few cents a month for this table, and it does not block a cleanup-mode
  # removal: deletion protection is the switch for that.
  point_in_time_recovery {
    enabled = true
  }

  tags = { ConfigKey = "query-audit" }
}

# ------------------------------------------------------------------ Secrets Manager (empty)

# Terraform creates the secret containers only. There is NO aws_secretsmanager_secret_version
# anywhere in this stack: the human sets each value outside Terraform, so no key reaches state,
# plans, or tfvars. The service reads them by ARN at runtime (task role, iam.tf).
locals {
  secrets = var.create_secrets ? {
    # scholarchain.rag.llm.api-key-secret-id (Anthropic Messages API key)
    llm-api-key = "LLM (Anthropic) API key used by the runtime answer synthesis."
    # scholarchain.services.api-key-secret-id (the X-API-Key clients send)
    service-api-key = "ScholarChain REST API key expected in the X-API-Key header."
    # scholarchain.rag.embedding.api-key-secret-id (Voyage). The code requires it for query
    # embeddings (ServicesRuntime builds VoyageClient with this secret).
    embedding-api-key = "Embedding (Voyage) API key used for query embeddings."
  } : {}
}

resource "aws_secretsmanager_secret" "this" {
  #checkov:skip=CKV2_AWS_57:External API keys (Anthropic, Voyage) and the service key are set and rotated by hand; no rotation Lambda can mint provider keys.
  for_each = local.secrets

  name        = "${var.project}/${var.environment}/${each.key}"
  description = each.value
  kms_key_id  = var.storage_kms_key_arn

  # Persistent envs keep a 30-day recovery window; the course cleanup deletes immediately.
  recovery_window_in_days = local.cleanup ? 0 : 30

  tags = { SecretPurpose = each.key }
}

# ------------------------------------------------------------------ ECR

resource "aws_ecr_repository" "services" {
  name                 = "${var.project}/${var.environment}/services"
  image_tag_mutability = "IMMUTABLE"
  force_delete         = local.cleanup

  image_scanning_configuration {
    scan_on_push = true
  }

  encryption_configuration {
    encryption_type = "KMS"
    kms_key         = var.storage_kms_key_arn
  }
}

# Bounded storage: keep the 20 newest images, expire untagged images after 1 day. Old revisions
# stay available for rollback within that window.
resource "aws_ecr_lifecycle_policy" "services" {
  repository = aws_ecr_repository.services.name

  policy = jsonencode({
    rules = [
      {
        rulePriority = 1
        description  = "Expire untagged images after 1 day"
        selection = {
          tagStatus   = "untagged"
          countType   = "sinceImagePushed"
          countUnit   = "days"
          countNumber = 1
        }
        action = { type = "expire" }
      },
      {
        rulePriority = 2
        description  = "Keep the 20 newest images"
        selection = {
          tagStatus   = "any"
          countType   = "imageCountMoreThan"
          countNumber = 20
        }
        action = { type = "expire" }
      },
    ]
  })
}

# ------------------------------------------------------------------ A5 test vector index

# Empty dedicated index for the bounded storage suite A5 (aws-integration-runbook.md section A5,
# SCHOLARCHAIN_STORAGE_IT_VECTOR_INDEX). Same spec as researcher-profile-v1 (float32, 1024,
# cosine, same non-filterable keys; sourceDataset stays filterable for the suite's filter). It
# lives in the storage stack's vector bucket, which is referenced by name only, and inherits that
# bucket's SSE-KMS. It is NOT one of the five runtime indexes, and the runtime task role has no
# access to it. No charge while empty.
resource "aws_s3vectors_index" "it_test" {
  count = var.create_test_vector_index ? 1 : 0

  vector_bucket_name = var.vector_bucket_name
  index_name         = "storage-it-${var.environment}-v1"
  data_type          = "float32"
  dimension          = 1024
  distance_metric    = "cosine"

  metadata_configuration {
    non_filterable_metadata_keys = [
      "textUri",
      "textSha256",
      "embeddingModelVersion",
      "runId",
      "entityId",
      "chunkOrdinal",
      "schemaVersion",
    ]
  }
}
