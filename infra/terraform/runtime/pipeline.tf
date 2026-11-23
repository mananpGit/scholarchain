# Bounded pipeline orchestration (gated by enable_pipeline_orchestration, default off).
# No hourly charge. Starting an execution SUBMITS EMR STEPS and is human-only:
# infra/scripts/pipeline/run-bounded-pipeline.sh --mode submit is human-only. Its
# mode_gated_scripts entry exists in .claude/hooks/agent-policy.json (submit human-only;
# hadoop-engineer listed for plan and verify), pending human ratification. A human runs submit.
#
# Flow: Hadoop step (addStep.sync) -> Spark step (addStep.sync) -> notify SUCCEEDED; any failure
# or timeout -> notify FAILED -> Fail. Steps use ActionOnFailure=CONTINUE, so a failed step never
# terminates the cluster. The step arguments come from the execution input, which the script
# builds from reviewed constants (bounded parameters). The SQS queue carries the outcome
# messages for the human and for the script's verify mode; its DLQ catches messages a consumer
# fails to process 3 times. EventBridge is not used by this stack: the only rule involved is the
# one Step Functions manages itself for .sync EMR steps.

resource "aws_sqs_queue" "pipeline_dlq" {
  count = local.pipeline_on ? 1 : 0

  name                      = "${local.name}-pipeline-events-dlq"
  message_retention_seconds = 1209600 # 14 days, the maximum
  sqs_managed_sse_enabled   = true
}

resource "aws_sqs_queue" "pipeline" {
  count = local.pipeline_on ? 1 : 0

  name                       = "${local.name}-pipeline-events"
  message_retention_seconds  = 345600 # 4 days
  visibility_timeout_seconds = 60
  receive_wait_time_seconds  = 10
  # SSE-SQS (SQS-owned key): the producer is the Step Functions role and the readers are humans;
  # no message holds a secret. Using the storage CMK would need key-policy changes in the
  # storage stack.
  sqs_managed_sse_enabled = true

  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.pipeline_dlq[0].arn
    maxReceiveCount     = 3
  })
}

resource "aws_sqs_queue_redrive_allow_policy" "pipeline_dlq" {
  count = local.pipeline_on ? 1 : 0

  queue_url = aws_sqs_queue.pipeline_dlq[0].id
  redrive_allow_policy = jsonencode({
    redrivePermission = "byQueue"
    sourceQueueArns   = [aws_sqs_queue.pipeline[0].arn]
  })
}

resource "aws_cloudwatch_log_group" "pipeline" {
  #checkov:skip=CKV_AWS_338:Short retention (log_retention_days, at most 30) for cost on a course deployment.
  #checkov:skip=CKV_AWS_158:Encrypted at rest by CloudWatch Logs default encryption; the storage CMK's policy has no logs service statement and changing it is a storage-stack KMS change.
  count = local.pipeline_on ? 1 : 0

  name              = "/scholarchain/${var.environment}/pipeline-states"
  retention_in_days = var.log_retention_days
}

locals {
  emr_step = {
    Type     = "Task"
    Resource = "arn:${local.partition}:states:::elasticmapreduce:addStep.sync"
  }
  notify = {
    Type     = "Task"
    Resource = "arn:${local.partition}:states:::sqs:sendMessage"
  }
}

resource "aws_sfn_state_machine" "pipeline" {
  count = local.pipeline_on ? 1 : 0

  name     = "${local.name}-bounded-pipeline"
  role_arn = aws_iam_role.states[0].arn
  type     = "STANDARD"

  logging_configuration {
    log_destination        = "${aws_cloudwatch_log_group.pipeline[0].arn}:*"
    include_execution_data = false
    level                  = "ERROR"
  }

  definition = jsonencode({
    Comment        = "ScholarChain bounded pipeline: Hadoop then Spark on an existing tagged EMR cluster. Human-started only."
    StartAt        = "HadoopStage"
    TimeoutSeconds = var.pipeline_timeout_seconds
    States = {
      HadoopStage = merge(local.emr_step, {
        Parameters = {
          "ClusterId.$" = "$.clusterId"
          Step = {
            "Name.$"        = "$.hadoop.name"
            ActionOnFailure = "CONTINUE"
            HadoopJarStep = {
              Jar      = "command-runner.jar"
              "Args.$" = "$.hadoop.args"
            }
          }
        }
        ResultPath = "$.hadoopResult"
        Retry      = []
        Catch      = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "NotifyFailed" }]
        Next       = "SparkStage"
      })
      SparkStage = merge(local.emr_step, {
        Parameters = {
          "ClusterId.$" = "$.clusterId"
          Step = {
            "Name.$"        = "$.spark.name"
            ActionOnFailure = "CONTINUE"
            HadoopJarStep = {
              Jar      = "command-runner.jar"
              "Args.$" = "$.spark.args"
            }
          }
        }
        ResultPath = "$.sparkResult"
        Retry      = []
        Catch      = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "NotifyFailed" }]
        Next       = "NotifySucceeded"
      })
      NotifySucceeded = merge(local.notify, {
        Parameters = {
          QueueUrl = aws_sqs_queue.pipeline[0].id
          MessageBody = {
            outcome          = "SUCCEEDED"
            "runLabel.$"     = "$.runLabel"
            "gitSha.$"       = "$.gitSha"
            "executionArn.$" = "$$.Execution.Id"
          }
        }
        End = true
      })
      NotifyFailed = merge(local.notify, {
        Parameters = {
          QueueUrl = aws_sqs_queue.pipeline[0].id
          MessageBody = {
            outcome          = "FAILED"
            "runLabel.$"     = "$.runLabel"
            "gitSha.$"       = "$.gitSha"
            "executionArn.$" = "$$.Execution.Id"
            "error.$"        = "$.error.Error"
          }
        }
        Next = "Failed"
      })
      Failed = {
        Type  = "Fail"
        Error = "PipelineStageFailed"
        Cause = "A pipeline stage failed or timed out; see the FAILED message on the pipeline queue and the EMR step logs."
      }
    }
  })
}
