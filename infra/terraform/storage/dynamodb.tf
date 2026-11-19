# The six DynamoDB tables of STORAGE-DESIGN.md sections 5 and 14. All key and index attributes
# are strings. On-demand billing, SSE with the stack CMK, PITR on RunLedger, EvidenceBundle and
# ArtifactRegistry, TTL only on QuerySession (expiresAt).

locals {
  dynamodb_tables = {
    run-ledger = {
      hash_key  = "runId"
      range_key = null
      pitr      = true
      ttl_attr  = null
      gsis = {
        "stage-startedKey-index" = { hash = "stage", range = "startedKey" }
      }
    }
    entity-link-cache = {
      hash_key  = "mentionId"
      range_key = null
      pitr      = false
      ttl_attr  = null
      gsis = {
        "researcherId-index" = { hash = "researcherId", range = "mentionId" }
      }
    }
    query-session = {
      hash_key  = "sessionId"
      range_key = "turnKey"
      pitr      = false
      ttl_attr  = "expiresAt"
      gsis      = {}
    }
    evidence-bundle = {
      hash_key  = "bundleId"
      range_key = "recordKey"
      pitr      = true
      ttl_attr  = null
      gsis      = {}
    }
    artifact-registry = {
      hash_key  = "artifactName"
      range_key = "runId"
      pitr      = true
      ttl_attr  = null
      gsis = {
        "runId-index"                      = { hash = "runId", range = "artifactName" }
        "artifactName-runStartedKey-index" = { hash = "artifactName", range = "runStartedKey" }
      }
    }
    researcher-metric-cache = {
      hash_key  = "researcherId"
      range_key = "windowKey"
      pitr      = false
      ttl_attr  = null
      gsis      = {}
    }
  }

  # Every attribute used as a table or index key, per table, deduplicated.
  dynamodb_key_attributes = {
    for t, cfg in local.dynamodb_tables : t => distinct(compact(concat(
      [cfg.hash_key, cfg.range_key],
      flatten([for g in values(cfg.gsis) : [g.hash, g.range]]),
    )))
  }
}

resource "aws_dynamodb_table" "this" {
  for_each = local.dynamodb_tables

  name                        = "${local.name}-${each.key}"
  billing_mode                = "PAY_PER_REQUEST"
  hash_key                    = each.value.hash_key
  range_key                   = each.value.range_key
  deletion_protection_enabled = var.dynamodb_deletion_protection

  dynamic "attribute" {
    for_each = local.dynamodb_key_attributes[each.key]
    content {
      name = attribute.value
      type = "S"
    }
  }

  dynamic "global_secondary_index" {
    for_each = each.value.gsis
    content {
      name            = global_secondary_index.key
      projection_type = "ALL"

      key_schema {
        attribute_name = global_secondary_index.value.hash
        key_type       = "HASH"
      }

      key_schema {
        attribute_name = global_secondary_index.value.range
        key_type       = "RANGE"
      }
    }
  }

  server_side_encryption {
    enabled     = true
    kms_key_arn = aws_kms_key.storage.arn
  }

  point_in_time_recovery {
    enabled = each.value.pitr
  }

  dynamic "ttl" {
    for_each = each.value.ttl_attr == null ? [] : [each.value.ttl_attr]
    content {
      attribute_name = ttl.value
      enabled        = true
    }
  }

  tags = {
    ConfigKey = each.key
  }
}
