# IAM for the runtime stack. EVERY STATEMENT IN THIS FILE IS SECURITY-RELEVANT and needs human
# approval before apply.
#
# Roles (separate runtime and deployment identities; no role here can change IAM):
#   1. ecs-execution      ECS agent: pull this repo's image, write this service's log stream.
#   2. ecs-task-runtime   The service process: read-only stores, QueryAudit PutItem/GetItem, the
#                         three runtime secrets, read-only Neptune (when enabled).
#   3. deploy             ECR push to this repo and ECS UpdateService on this service. No IAM,
#                         no RegisterTaskDefinition, no PassRole (Terraform registers revisions).
#   4. live-test-readonly ReadOnlyAwsSuite A1-A4: S3 GetObject semantic-context/*, GetItem on the
#                         metric cache, S3 Vectors Get/Query/List on the five indexes.
#   5. states             Step Functions (gated): EMR AddJobFlowSteps on clusters tagged for this
#                         project and environment, SQS SendMessage to the notification queue.
#   6. emr-service / emr-instance (gated): EMR service role and the node instance profile.
#   7. neptune-bulk-load  (gated): assumed by Neptune to read the load-source prefix.
#   + inline policies on two storage-stack roles (by name, like the neptune-burst stack does):
#     the integration-test role gets the A5 test index; the loader role gets bulk-loader actions
#     on the runtime Neptune cluster (gated).
# No statement grants a wildcard action, DeleteTable, s3:DeleteObject on the artifact bucket,
# neptune-db write or delete actions, or secretsmanager:PutSecretValue.

# ==================================================================== shared

data "aws_iam_policy_document" "trust_ecs_tasks" {
  statement {
    sid     = "EcsTasksAssume"
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["ecs-tasks.amazonaws.com"]
    }

    # Confused-deputy guard: only tasks in this account.
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }

    condition {
      test     = "ArnLike"
      variable = "aws:SourceArn"
      values   = ["arn:${local.partition}:ecs:${var.region}:${local.account_id}:*"]
    }
  }
}

locals {
  secret_arns           = [for s in aws_secretsmanager_secret.this : s.arn]
  query_audit_arn       = try(aws_dynamodb_table.query_audit[0].arn, null)
  service_log_group_arn = aws_cloudwatch_log_group.service.arn
  ecs_cluster_arn       = aws_ecs_cluster.this.arn
  ecs_service_arn       = "arn:${local.partition}:ecs:${var.region}:${local.account_id}:service/${aws_ecs_cluster.this.name}/${local.service_name}"
  neptune_data_arn      = local.neptune_on ? "arn:${local.partition}:neptune-db:${var.region}:${local.account_id}:${aws_neptune_cluster.this[0].cluster_resource_id}/*" : null
}

# ==================================================================== 1. ECS task execution role

data "aws_iam_policy_document" "ecs_execution" {
  statement {
    sid       = "EcrAuthToken"
    actions   = ["ecr:GetAuthorizationToken"]
    resources = ["*"] # GetAuthorizationToken has no resource-level permissions.
  }

  statement {
    sid       = "PullThisRepositoryOnly"
    actions   = ["ecr:BatchCheckLayerAvailability", "ecr:GetDownloadUrlForLayer", "ecr:BatchGetImage"]
    resources = [aws_ecr_repository.services.arn]
  }

  statement {
    sid       = "WriteThisServiceLogStream"
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = ["${local.service_log_group_arn}:log-stream:*"]
  }
}

resource "aws_iam_role" "ecs_execution" {
  name                 = "${local.name}-ecs-execution"
  description          = "ECS agent for the ScholarChain service: image pull and log delivery only."
  assume_role_policy   = data.aws_iam_policy_document.trust_ecs_tasks.json
  max_session_duration = 3600
}

resource "aws_iam_role_policy" "ecs_execution" {
  name   = "ecs-execution"
  role   = aws_iam_role.ecs_execution.id
  policy = data.aws_iam_policy_document.ecs_execution.json
}

# ==================================================================== 2. ECS task role (runtime reader)

data "aws_iam_policy_document" "ecs_task" {
  # Request-path reads (STORAGE-DESIGN.md section 17.1, the RequestPathReads builders that
  # ServicesRuntime wires): metric cache GetItem/Query, entity-link cache GetItem/Query on the
  # table and its researcherId index. No other storage table is read on the request path.
  statement {
    sid     = "DynamoDbRequestPathReads"
    actions = ["dynamodb:GetItem", "dynamodb:Query"]
    resources = [
      local.storage_table_arns["researcher-metric-cache"],
      local.storage_table_arns["entity-link-cache"],
      "${local.storage_table_arns["entity-link-cache"]}/index/*",
    ]
  }

  # QueryAudit: create-once PutItem, plus the one GetItem after a refused condition. Nothing else.
  dynamic "statement" {
    for_each = local.query_audit_arn == null ? [] : [1]
    content {
      sid       = "QueryAuditCreateOnce"
      actions   = ["dynamodb:PutItem", "dynamodb:GetItem"]
      resources = [local.query_audit_arn]
    }
  }

  statement {
    sid       = "S3VectorsQueryRuntimeIndexes"
    actions   = ["s3vectors:QueryVectors", "s3vectors:GetVectors", "s3vectors:GetIndex"]
    resources = values(local.vector_index_arns)
  }

  # Semantic-context text objects (size-capped reads) and, inside the same prefix, the
  # collaboration snapshot run directories (manifest and parts, HeadObject + GetObject).
  statement {
    sid       = "S3ReadSemanticContextAndSnapshot"
    actions   = ["s3:GetObject"]
    resources = ["${local.artifacts_arn}/semantic-context/*"]
  }

  dynamic "statement" {
    for_each = length(local.secret_arns) > 0 ? [1] : []
    content {
      sid       = "ReadTheThreeRuntimeSecrets"
      actions   = ["secretsmanager:GetSecretValue"]
      resources = local.secret_arns
    }
  }

  statement {
    sid       = "UseStorageKeyViaRuntimeServices"
    actions   = ["kms:Decrypt"]
    resources = [var.storage_kms_key_arn]
    condition {
      test     = "StringEquals"
      variable = "kms:ViaService"
      values   = [local.kms_via.s3, local.kms_via.dynamodb, local.kms_via.s3vectors, local.kms_via.secrets]
    }
  }

  # PutItem on the CMK-encrypted QueryAudit table.
  statement {
    sid       = "GenerateDataKeyViaDynamoDb"
    actions   = ["kms:GenerateDataKey"]
    resources = [var.storage_kms_key_arn]
    condition {
      test     = "StringEquals"
      variable = "kms:ViaService"
      values   = [local.kms_via.dynamodb]
    }
  }

  dynamic "statement" {
    for_each = local.neptune_on ? [1] : []
    content {
      sid       = "NeptuneReadViaOpenCypherOnly"
      actions   = ["neptune-db:ReadDataViaQuery"]
      resources = [local.neptune_data_arn]
      condition {
        test     = "StringEquals"
        variable = "neptune-db:QueryLanguage"
        values   = ["OpenCypher"]
      }
    }
  }

  dynamic "statement" {
    for_each = local.neptune_on ? [1] : []
    content {
      sid       = "NeptuneQueryStatus"
      actions   = ["neptune-db:GetQueryStatus"]
      resources = [local.neptune_data_arn]
    }
  }
}

resource "aws_iam_role" "ecs_task" {
  name                 = "${local.name}-ecs-task-runtime"
  description          = "ScholarChain service process: read-only stores, QueryAudit create-once, three runtime secrets."
  assume_role_policy   = data.aws_iam_policy_document.trust_ecs_tasks.json
  max_session_duration = 3600
}

resource "aws_iam_role_policy" "ecs_task" {
  name   = "ecs-task-runtime"
  role   = aws_iam_role.ecs_task.id
  policy = data.aws_iam_policy_document.ecs_task.json
}

# ==================================================================== 3. deployment role

data "aws_iam_policy_document" "trust_deploy" {
  statement {
    sid     = "AssumeByNamedPrincipals"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "AWS"
      identifiers = length(var.deploy_trusted_principal_arns) > 0 ? var.deploy_trusted_principal_arns : ["arn:${local.partition}:iam::${local.account_id}:root"]
    }
  }
}

data "aws_iam_policy_document" "deploy" {
  statement {
    sid       = "EcrAuthToken"
    actions   = ["ecr:GetAuthorizationToken"]
    resources = ["*"] # no resource-level permissions
  }

  statement {
    sid = "PushToThisRepositoryOnly"
    actions = [
      "ecr:BatchCheckLayerAvailability",
      "ecr:InitiateLayerUpload",
      "ecr:UploadLayerPart",
      "ecr:CompleteLayerUpload",
      "ecr:PutImage",
      "ecr:BatchGetImage",
      # SECURITY-RELEVANT (Phase 13, review 4 N4): read-only. deploy.sh downloads the image
      # config blob of an already-pushed SHA tag to check its OCI revision and dirty labels
      # before trusting it. Same single repository; no write is added.
      "ecr:GetDownloadUrlForLayer",
      "ecr:DescribeImages",
      "ecr:DescribeImageScanFindings",
    ]
    resources = [aws_ecr_repository.services.arn]
  }

  # Roll only to a revision of this service's own task-definition family, and never turn on ECS
  # Exec. deploy.sh and rollback.sh always pass --task-definition <family:rev> and
  # --disable-execute-command, so both condition keys are present in every request they make
  # (a Bool condition on an absent key does not match, so a call without the flag is refused).
  statement {
    sid       = "RollThisServiceToOwnFamilyOnly"
    actions   = ["ecs:UpdateService"]
    resources = [local.ecs_service_arn]
    condition {
      test     = "ArnLike"
      variable = "ecs:task-definition"
      values   = ["arn:${local.partition}:ecs:${var.region}:${local.account_id}:task-definition/${local.task_family}:*"]
    }
    condition {
      test     = "Bool"
      variable = "ecs:enable-execute-command"
      values   = ["false"]
    }
  }

  statement {
    sid       = "DescribeThisServiceOnly"
    actions   = ["ecs:DescribeServices"]
    resources = [local.ecs_service_arn]
  }

  # Describe/List calls on task definitions and tasks have no resource-level permissions or
  # are scoped by cluster condition. Read-only.
  statement {
    sid       = "ReadTaskDefinitions"
    actions   = ["ecs:DescribeTaskDefinition", "ecs:ListTaskDefinitions"]
    resources = ["*"]
  }

  statement {
    sid       = "ListTasksInThisCluster"
    actions   = ["ecs:ListTasks"]
    resources = ["*"]
    condition {
      test     = "ArnEquals"
      variable = "ecs:cluster"
      values   = [local.ecs_cluster_arn]
    }
  }

  statement {
    sid       = "DescribeTasksInThisCluster"
    actions   = ["ecs:DescribeTasks"]
    resources = ["arn:${local.partition}:ecs:${var.region}:${local.account_id}:task/${aws_ecs_cluster.this.name}/*"]
  }
}

resource "aws_iam_role" "deploy" {
  count = length(var.deploy_trusted_principal_arns) > 0 ? 1 : 0

  name                 = "${local.name}-deploy"
  description          = "ScholarChain deployment: ECR push to the services repo and ECS UpdateService. No IAM."
  assume_role_policy   = data.aws_iam_policy_document.trust_deploy.json
  max_session_duration = 3600
}

resource "aws_iam_role_policy" "deploy" {
  count = length(aws_iam_role.deploy)

  name   = "deploy"
  role   = aws_iam_role.deploy[0].id
  policy = data.aws_iam_policy_document.deploy.json
}

# ==================================================================== 4. live-test read-only role

data "aws_iam_policy_document" "trust_live_test" {
  statement {
    sid     = "AssumeByNamedPrincipals"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "AWS"
      identifiers = length(var.live_test_trusted_principal_arns) > 0 ? var.live_test_trusted_principal_arns : ["arn:${local.partition}:iam::${local.account_id}:root"]
    }
  }
}

data "aws_iam_policy_document" "live_test" {
  statement {
    sid       = "S3GetSemanticContext"
    actions   = ["s3:GetObject"]
    resources = ["${local.artifacts_arn}/semantic-context/*"]
  }

  statement {
    sid       = "DynamoDbGetMetricCache"
    actions   = ["dynamodb:GetItem"]
    resources = [local.storage_table_arns["researcher-metric-cache"]]
  }

  statement {
    sid       = "S3VectorsReadOnly"
    actions   = ["s3vectors:GetIndex", "s3vectors:GetVectors", "s3vectors:QueryVectors", "s3vectors:ListVectors"]
    resources = values(local.vector_index_arns)
  }

  statement {
    sid       = "DecryptViaReadServices"
    actions   = ["kms:Decrypt"]
    resources = [var.storage_kms_key_arn]
    condition {
      test     = "StringEquals"
      variable = "kms:ViaService"
      values   = [local.kms_via.s3, local.kms_via.dynamodb, local.kms_via.s3vectors]
    }
  }
}

resource "aws_iam_role" "live_test" {
  count = length(var.live_test_trusted_principal_arns) > 0 ? 1 : 0

  name                 = "${local.name}-live-test-readonly"
  description          = "ReadOnlyAwsSuite A1-A4: read-only, no write, no secret read."
  assume_role_policy   = data.aws_iam_policy_document.trust_live_test.json
  max_session_duration = 3600
}

resource "aws_iam_role_policy" "live_test" {
  count = length(aws_iam_role.live_test)

  name   = "live-test-readonly"
  role   = aws_iam_role.live_test[0].id
  policy = data.aws_iam_policy_document.live_test.json
}

# ==================================================================== storage-role attachments

data "aws_iam_role" "storage_integration" {
  count = var.create_test_vector_index && var.grant_integration_role_test_index ? 1 : 0

  name = local.integration_role_name
}

# A5 against the dedicated test index only. Same action set the role already has on the five
# runtime indexes (storage/iam.tf), including the exact-key DeleteVectors cleanup.
data "aws_iam_policy_document" "integration_test_index" {
  count = length(data.aws_iam_role.storage_integration)

  statement {
    sid = "TestIndexReadWriteAndExactKeyCleanup"
    actions = [
      "s3vectors:GetIndex",
      "s3vectors:QueryVectors",
      "s3vectors:GetVectors",
      "s3vectors:PutVectors",
      "s3vectors:DeleteVectors",
    ]
    resources = [aws_s3vectors_index.it_test[0].index_arn]
  }
}

resource "aws_iam_role_policy" "integration_test_index" {
  count = length(data.aws_iam_role.storage_integration)

  name   = "runtime-${var.environment}-a5-test-index"
  role   = data.aws_iam_role.storage_integration[0].name
  policy = data.aws_iam_policy_document.integration_test_index[0].json
}

# ==================================================================== 5. Step Functions (gated)

data "aws_iam_policy_document" "trust_states" {
  statement {
    sid     = "StatesAssume"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["states.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }
    # Only this environment's bounded-pipeline state machine (confused-deputy guard).
    condition {
      test     = "ArnLike"
      variable = "aws:SourceArn"
      values   = ["arn:${local.partition}:states:${var.region}:${local.account_id}:stateMachine:${local.name}-bounded-pipeline"]
    }
  }
}

data "aws_iam_policy_document" "states" {
  count = local.pipeline_on ? 1 : 0

  # addStep.sync (connect-emr.html): only on clusters tagged for this project and environment.
  statement {
    sid       = "EmrStepsOnTaggedClusters"
    actions   = ["elasticmapreduce:AddJobFlowSteps", "elasticmapreduce:DescribeStep", "elasticmapreduce:CancelSteps"]
    resources = ["arn:${local.partition}:elasticmapreduce:${var.region}:${local.account_id}:cluster/*"]
    condition {
      test     = "StringEquals"
      variable = "aws:ResourceTag/Project"
      values   = [var.project]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:ResourceTag/Environment"
      values   = [var.environment]
    }
  }

  # The managed rule Step Functions uses to observe .sync EMR steps.
  statement {
    sid       = "SyncEventRule"
    actions   = ["events:PutTargets", "events:PutRule", "events:DescribeRule"]
    resources = ["arn:${local.partition}:events:${var.region}:${local.account_id}:rule/StepFunctionsGetEventForEMRAddJobFlowStepsRule"]
  }

  statement {
    sid       = "NotifyQueue"
    actions   = ["sqs:SendMessage"]
    resources = [aws_sqs_queue.pipeline[0].arn]
  }

  # CloudWatch Logs vended delivery for state-machine logging; these actions have no
  # resource-level permissions (cw-logs.html in the Step Functions guide).
  statement {
    sid = "StateMachineLogDelivery"
    actions = [
      "logs:CreateLogDelivery",
      "logs:GetLogDelivery",
      "logs:UpdateLogDelivery",
      "logs:DeleteLogDelivery",
      "logs:ListLogDeliveries",
      "logs:PutResourcePolicy",
      "logs:DescribeResourcePolicies",
      "logs:DescribeLogGroups",
    ]
    resources = ["*"]
  }
}

resource "aws_iam_role" "states" {
  count = local.pipeline_on ? 1 : 0

  name                 = "${local.name}-pipeline-states"
  description          = "Step Functions bounded pipeline: EMR steps on tagged clusters, SQS notify."
  assume_role_policy   = data.aws_iam_policy_document.trust_states.json
  max_session_duration = 3600
}

resource "aws_iam_role_policy" "states" {
  count = local.pipeline_on ? 1 : 0

  name   = "pipeline-states"
  role   = aws_iam_role.states[0].id
  policy = data.aws_iam_policy_document.states[0].json
}

# ==================================================================== 6. EMR (gated)

data "aws_iam_policy_document" "trust_emr_service" {
  statement {
    sid     = "EmrAssume"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["elasticmapreduce.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }
    # EMR's documented confused-deputy guard: clusters in this account and region.
    condition {
      test     = "ArnLike"
      variable = "aws:SourceArn"
      values   = ["arn:${local.partition}:elasticmapreduce:${var.region}:${local.account_id}:*"]
    }
  }
}

resource "aws_iam_role" "emr_service" {
  count = local.emr_on ? 1 : 0

  name                 = "${local.name}-emr-service"
  description          = "EMR service role (AmazonEMRServicePolicy_v2; acts only on resources tagged for-use-with-amazon-emr-managed-policies)."
  assume_role_policy   = data.aws_iam_policy_document.trust_emr_service.json
  max_session_duration = 3600
}

# AWS managed policy: EMR's own control-plane permissions. v2 is the scoped version that requires
# the for-use-with-amazon-emr-managed-policies tag on subnets and security groups (network.tf,
# security_groups.tf) and on the cluster itself (emr.tf), from which EMR propagates it to the
# EC2 resources it creates. SECURITY-RELEVANT: broad EC2 actions on tagged resources.
resource "aws_iam_role_policy_attachment" "emr_service" {
  count = local.emr_on ? 1 : 0

  role       = aws_iam_role.emr_service[0].name
  policy_arn = "arn:${local.partition}:iam::aws:policy/service-role/AmazonEMRServicePolicy_v2"
}

# EMR passes the instance-profile role to EC2.
data "aws_iam_policy_document" "emr_service_pass" {
  count = local.emr_on ? 1 : 0

  statement {
    sid       = "PassInstanceRoleToEc2"
    actions   = ["iam:PassRole"]
    resources = [aws_iam_role.emr_instance[0].arn]
    condition {
      test     = "StringEquals"
      variable = "iam:PassedToService"
      values   = ["ec2.amazonaws.com"]
    }
  }
}

resource "aws_iam_role_policy" "emr_service_pass" {
  count = local.emr_on ? 1 : 0

  name   = "emr-pass-instance-role"
  role   = aws_iam_role.emr_service[0].id
  policy = data.aws_iam_policy_document.emr_service_pass[0].json
}

# Read-only EC2 calls that AmazonEMRServicePolicy_v2 does not grant. CloudTrail showed the service
# role denied ec2:DescribePrefixLists while creating an emr-spark-8.1.0 cluster in the private app
# subnets (Phase 15, A's first EMR-on); the likely caller is EMR's check of the S3 gateway
# endpoint route, whose destination is a prefix list (UNVERIFIED; no AWS page names it). EC2
# Describe actions take no resource-level permissions, so Resource is "*" (IAM User Guide,
# troubleshoot_policies.html; EC2 User Guide, ExamplePolicies_EC2.html). No write action.
# SECURITY-RELEVANT.
data "aws_iam_policy_document" "emr_service_ec2_read" {
  count = local.emr_on ? 1 : 0

  statement {
    sid       = "DescribePrefixListsForPrivateSubnetChecks"
    actions   = ["ec2:DescribePrefixLists"]
    resources = ["*"]
  }

  # Optional hunk (d), pre-emptive: read-only calls not in AmazonEMRServicePolicy_v2 that an
  # emr-spark-8.x cluster plausibly makes. None was seen denied in CloudTrail (UNVERIFIED that
  # EMR calls them). Describe actions take no resource-level permissions, so "*".
  statement {
    sid = "OtherEc2DescribeForClusterChecks"
    actions = [
      "ec2:DescribeInstanceTypes",
      "ec2:DescribeManagedPrefixLists",
    ]
    resources = ["*"]
  }

  # DescribeLaunchTemplateVersions returns LaunchTemplateData, including UserData, for every
  # launch template in the account and region. Low exposure: only elasticmapreduce can assume
  # this role, limited by aws:SourceAccount and aws:SourceArn (trust_emr_service above), and this
  # stack defines no non-EMR launch templates. Revisit if one is added. SECURITY-RELEVANT.
  statement {
    sid       = "DescribeLaunchTemplateVersionsForClusterChecks"
    actions   = ["ec2:DescribeLaunchTemplateVersions"]
    resources = ["*"]
  }

  # GetManagedPrefixListEntries takes the prefix-list resource (VPC User Guide,
  # managed-prefix-lists.html, "Identity and access management for prefix lists"). Any owner,
  # because the S3 gateway endpoint's prefix list is AWS-owned; this region only.
  statement {
    sid       = "ReadPrefixListEntriesInRegion"
    actions   = ["ec2:GetManagedPrefixListEntries"]
    resources = ["arn:${local.partition}:ec2:${var.region}:*:prefix-list/*"]
  }
}

resource "aws_iam_role_policy" "emr_service_ec2_read" {
  count = local.emr_on ? 1 : 0

  name   = "emr-service-ec2-read"
  role   = aws_iam_role.emr_service[0].id
  policy = data.aws_iam_policy_document.emr_service_ec2_read[0].json
}

data "aws_iam_policy_document" "trust_ec2" {
  statement {
    sid     = "Ec2Assume"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["ec2.amazonaws.com"]
    }
  }
}

data "aws_iam_policy_document" "emr_instance" {
  count = local.emr_on ? 1 : 0

  # Pipeline inputs and outputs in the artifact bucket: read raw/ and curated/, write curated/
  # and graph/. No delete: run outputs are immutable and keyed by run ID.
  statement {
    sid       = "ArtifactRead"
    actions   = ["s3:GetObject"]
    resources = ["${local.artifacts_arn}/raw/*", "${local.artifacts_arn}/curated/*", "${local.artifacts_arn}/graph/*"]
  }

  statement {
    sid       = "ArtifactWriteOutputs"
    actions   = ["s3:PutObject"]
    resources = ["${local.artifacts_arn}/curated/*", "${local.artifacts_arn}/graph/*"]
  }

  statement {
    sid       = "ArtifactList"
    actions   = ["s3:ListBucket"]
    resources = [local.artifacts_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["raw/*", "curated/*", "graph/*"]
    }
  }

  # The EMR work bucket. Nodes READ everything but WRITE only run outputs and logs:
  #   logs/                    EMR log pusher (log_uri), put only
  #   smoke/<env>/hadoop/      emr-hadoop-smoke.sh output root (ROOT_KEY), put and delete (the
  #                            Hadoop driver removes its own working directories there)
  #   pipeline/<env>/          output root of the Spark rounds (human add-steps) and of
  #                            run-bounded-pipeline.sh: put, delete, and multipart abort/list
  # Everything a step EXECUTES or TRUSTS stays read-only for nodes: bootstrap/, jars/, and the
  # smoke script's uploads smoke/<env>/artifacts/ (step jar), smoke/<env>/manifests/ (dataset
  # manifest) and smoke/<env>/inputs/ (verified inputs). The bucket policy (emr.tf) also denies
  # node writes there (review S3 and F1). SECURITY-RELEVANT.
  # F2 CLOSED (Phase 15, human decision): the Spark rounds write under pipeline/<env>/ with the
  # S3A magic committer, partitionOverwriteMode=dynamic and checkpoint directories under the
  # output URI (modules/spark/PHASE6-EMR-RUNBOOK.md, sections 3.1, 3.4 and 6.1). Dynamic
  # overwrite deletes the partitions it replaces, the committer deletes its __magic staging
  # objects and aborts pending multipart uploads it finds under the destination, so the prefix
  # needs DeleteObject, AbortMultipartUpload, ListMultipartUploadParts, and
  # ListBucketMultipartUploads on the bucket. Delete stays scoped to pipeline/<env>/ and
  # smoke/<env>/hadoop/; nothing a step executes or trusts gains it.
  statement {
    sid       = "EmrBucketRead"
    actions   = ["s3:GetObject"]
    resources = ["${local.emr_bucket_arn}/*"]
  }

  statement {
    sid       = "EmrBucketWriteLogs"
    actions   = ["s3:PutObject"]
    resources = ["${local.emr_bucket_arn}/logs/*"]
  }

  statement {
    sid       = "EmrBucketWriteRunOutputs"
    actions   = ["s3:PutObject"]
    resources = ["${local.emr_bucket_arn}/smoke/${var.environment}/hadoop/*", "${local.emr_bucket_arn}/pipeline/${var.environment}/*"]
  }

  statement {
    sid       = "EmrBucketDeleteSmokeWorkingDirsOnly"
    actions   = ["s3:DeleteObject"]
    resources = ["${local.emr_bucket_arn}/smoke/${var.environment}/hadoop/*"]
  }

  statement {
    sid       = "EmrBucketPipelineOutputLifecycle"
    actions   = ["s3:DeleteObject", "s3:AbortMultipartUpload", "s3:ListMultipartUploadParts"]
    resources = ["${local.emr_bucket_arn}/pipeline/${var.environment}/*"]
  }

  # Bucket-level, because the action applies to the bucket ARN. It reveals only the keys of
  # in-progress uploads, which EmrBucketList (ListBucket on the whole bucket) already exceeds.
  statement {
    sid       = "EmrBucketListMultipartUploads"
    actions   = ["s3:ListBucketMultipartUploads"]
    resources = [local.emr_bucket_arn]
  }

  # AWS-owned buckets EMR nodes use (network.tf locals; private-subnet-iampolicy.html). A signed
  # request needs an identity-policy allow as well as the bucket's own policy; the S3 gateway
  # endpoint policy (network.tf) lists the same buckets with the same actions.
  statement {
    sid       = "AwsOwnedEmrRepositoriesRead"
    actions   = ["s3:GetObject"]
    resources = local.emr_aws_owned_read_objects
  }

  statement {
    sid       = "AwsOwnedEmrSystemLogsWrite"
    actions   = ["s3:PutObject"]
    resources = local.emr_system_log_objects
  }

  statement {
    sid       = "AwsOwnedEmrPersistentAppUi"
    actions   = local.emr_appinfo_actions
    resources = local.emr_appinfo_objects
  }

  statement {
    sid       = "EmrBucketList"
    actions   = ["s3:ListBucket", "s3:GetBucketLocation"]
    resources = [local.emr_bucket_arn]
  }

  statement {
    sid       = "StorageKeyViaS3"
    actions   = ["kms:Decrypt", "kms:GenerateDataKey"]
    resources = [var.storage_kms_key_arn]
    condition {
      test     = "StringEquals"
      variable = "kms:ViaService"
      values   = [local.kms_via.s3]
    }
  }

  # Local-disk and EBS encryption use the dedicated EMR CMK (kms.tf). Its key policy grants the
  # node role directly; no statement here touches the shared storage CMK without ViaService.

  # Nodes describe their own cluster (EMR on-cluster agents and the smoke script's checks).
  statement {
    sid       = "DescribeOwnCluster"
    actions   = ["elasticmapreduce:DescribeCluster", "elasticmapreduce:ListInstances", "elasticmapreduce:ListInstanceFleets"]
    resources = ["arn:${local.partition}:elasticmapreduce:${var.region}:${local.account_id}:cluster/*"]
    condition {
      test     = "StringEquals"
      variable = "aws:ResourceTag/Project"
      values   = [var.project]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:ResourceTag/Environment"
      values   = [var.environment]
    }
  }
}

resource "aws_iam_role" "emr_instance" {
  count = local.emr_on ? 1 : 0

  name                 = "${local.name}-emr-instance"
  description          = "EMR node role: pipeline prefixes of the artifact bucket (no delete) and the EMR work bucket."
  assume_role_policy   = data.aws_iam_policy_document.trust_ec2.json
  max_session_duration = 3600
}

resource "aws_iam_role_policy" "emr_instance" {
  count = local.emr_on ? 1 : 0

  name   = "emr-instance"
  role   = aws_iam_role.emr_instance[0].id
  policy = data.aws_iam_policy_document.emr_instance[0].json
}

resource "aws_iam_instance_profile" "emr_instance" {
  count = local.emr_on ? 1 : 0

  name = "${local.name}-emr-instance"
  role = aws_iam_role.emr_instance[0].name
}

# ==================================================================== 7. Neptune (gated)

data "aws_iam_policy_document" "trust_neptune_load" {
  statement {
    sid     = "NeptuneAssumesForBulkLoad"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["rds.amazonaws.com"]
    }
  }
}

data "aws_iam_policy_document" "neptune_load" {
  count = local.neptune_on ? 1 : 0

  statement {
    sid       = "ReadLoadSourceObjects"
    actions   = ["s3:GetObject"]
    resources = ["${local.artifacts_arn}/${var.neptune_load_source_prefix}*"]
  }

  statement {
    sid       = "ListLoadSourcePrefix"
    actions   = ["s3:ListBucket"]
    resources = [local.artifacts_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["${var.neptune_load_source_prefix}*"]
    }
  }

  statement {
    sid       = "GetArtifactBucketLocation"
    actions   = ["s3:GetBucketLocation"]
    resources = [local.artifacts_arn]
  }

  statement {
    sid       = "DecryptLoadSourceViaS3"
    actions   = ["kms:Decrypt"]
    resources = [var.storage_kms_key_arn]
    condition {
      test     = "StringEquals"
      variable = "kms:ViaService"
      values   = [local.kms_via.s3]
    }
  }
}

resource "aws_iam_role" "neptune_load" {
  count = local.neptune_on ? 1 : 0

  # Distinct from the neptune-burst stack's <name>-neptune-bulk-load.
  name                 = "${local.name}-rt-neptune-bulk-load"
  description          = "Assumed by the runtime Neptune cluster to read the load-source prefix."
  assume_role_policy   = data.aws_iam_policy_document.trust_neptune_load.json
  max_session_duration = 3600
}

resource "aws_iam_role_policy" "neptune_load" {
  count = local.neptune_on ? 1 : 0

  name   = "rt-neptune-bulk-load-s3-read"
  role   = aws_iam_role.neptune_load[0].id
  policy = data.aws_iam_policy_document.neptune_load[0].json
}

data "aws_iam_role" "storage_loader" {
  count = local.neptune_on && var.neptune_loader_grant ? 1 : 0

  name = local.loader_role_name
}

data "aws_iam_policy_document" "neptune_load_operator" {
  count = length(data.aws_iam_role.storage_loader)

  statement {
    sid       = "BulkLoaderJobsOnRuntimeCluster"
    actions   = ["neptune-db:StartLoaderJob", "neptune-db:GetLoaderJobStatus", "neptune-db:ListLoaderJobs"]
    resources = [local.neptune_data_arn]
  }
}

resource "aws_iam_role_policy" "loader_neptune_load" {
  count = length(data.aws_iam_role.storage_loader)

  name   = "runtime-${var.environment}-neptune-load-operator"
  role   = data.aws_iam_role.storage_loader[0].name
  policy = data.aws_iam_policy_document.neptune_load_operator[0].json
}
