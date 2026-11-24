# Ingress: API Gateway HTTP API -> VPC link (V2) -> Cloud Map service -> the single task.
# SECURITY-RELEVANT (network exposure: a public HTTPS endpoint). Gated by enable_ingress and
# effective only with enable_service.
#
# Why this and not an ALB (details in the Phase 12 infra report):
#   - The execute-api endpoint is HTTPS with an AWS certificate, without owning a domain. An ALB
#     without a domain and ACM certificate serves plain HTTP on the internet, so X-API-Key would
#     cross the internet in clear text.
#   - No hourly charge: HTTP APIs bill per request, VPC links for HTTP APIs have no hourly charge;
#     an ALB bills per hour plus LCUs and needs a public IPv4 address per AZ.
#   - Cloud Map as the integration target removes the load balancer entirely: ECS registers the
#     task's IP and port (SRV record), API Gateway calls DiscoverInstances and connects through
#     the VPC link ENIs, and the service SG admits only the VPC link SG.
#   - Stage throttling caps abuse cost in front of the LLM calls ($default carries the query
#     limits; see the throttle design note above the routes).
# Limits accepted: HTTP API integration timeout is at most 30 s (the service answers within its
# 5 s sync window or returns 202 with a job ID, so this holds); traffic from the VPC link to the
# task is plain HTTP inside the private subnet; no WAF on HTTP APIs.

resource "aws_service_discovery_private_dns_namespace" "this" {
  count = local.ingress_on ? 1 : 0

  # Creates a Route 53 private hosted zone (billed monthly).
  name        = "${var.environment}.${var.project}.internal"
  description = "ScholarChain ${var.environment} service discovery"
  vpc         = aws_vpc.this.id
}

resource "aws_service_discovery_service" "services" {
  count = local.ingress_on ? 1 : 0

  name = "services"

  dns_config {
    namespace_id   = aws_service_discovery_private_dns_namespace.this[0].id
    routing_policy = "MULTIVALUE"

    # API Gateway needs AWS_INSTANCE_IPV4 and AWS_INSTANCE_PORT; ECS registers the port only with
    # SRV records (http-api-develop-integrations-private.html).
    dns_records {
      ttl  = 10
      type = "SRV"
    }
  }

  # ECS reports task health to Cloud Map. The provider does not store the empty block, so
  # without ignore_changes every plan proposes replacing a service that has registered
  # instances. ignore_changes does not affect first creation, only later diffs.
  health_check_custom_config {}

  lifecycle {
    ignore_changes = [health_check_custom_config]
  }

  # Lets a human-run destroy remove the service while ECS-registered instances remain.
  force_destroy = true
}

resource "aws_apigatewayv2_vpc_link" "this" {
  count = local.ingress_on ? 1 : 0

  name               = "${local.name}-services"
  subnet_ids         = aws_subnet.app[*].id
  security_group_ids = [aws_security_group.vpc_link.id]
}

resource "aws_apigatewayv2_api" "this" {
  count = local.ingress_on ? 1 : 0

  name          = "${local.name}-services"
  protocol_type = "HTTP"
  description   = "ScholarChain REST API. The service enforces X-API-Key on every /v1 route."
  # No CORS configuration: browser clients are out of scope (Phase 10 decision).
}

resource "aws_apigatewayv2_integration" "services" {
  count = local.ingress_on ? 1 : 0

  api_id                 = aws_apigatewayv2_api.this[0].id
  integration_type       = "HTTP_PROXY"
  integration_method     = "ANY"
  connection_type        = "VPC_LINK"
  connection_id          = aws_apigatewayv2_vpc_link.this[0].id
  integration_uri        = aws_service_discovery_service.services[0].arn
  payload_format_version = "1.0"
  timeout_milliseconds   = 30000
}

# One catch-all route: the service owns routing, authentication and 404s. Explicit routes exist
# only so the stage can throttle them separately (route_settings below); they go to the same
# integration, and the path reaches the service unchanged ($default stage, no prefix).
#
# Throttle design (Phase 12 review 2 F5, human-gate open item 1). The service's router splits the
# path on "/" and drops empty segments, and upper-cases the method, so "POST /v1/query/",
# "POST //v1//query" and similar variants all reach the query handler. API Gateway matches route
# keys exactly, so each such variant falls to $default. Therefore:
#   - There is NO explicit "POST /v1/query" route. Every request that can reach the query
#     handler (the only handler that starts an LLM and embedding workflow) goes through
#     $default, and $default is throttled at the query limits. One shared bucket covers the
#     canonical path and all of its variants, so a variant can neither avoid the query limit
#     nor add a second query-sized bucket.
#   - Explicit GET routes exist only for the read-only, non-LLM handlers (health, readiness,
#     metrics, jobs, results, evidence, graph, explain) and get the general limits, so result
#     polling on the canonical paths does not spend the query allowance. A GET route cannot
#     reach the POST-only query handler.
# Stage and route throttles are shared token buckets for the whole route across ALL clients;
# they are not per client, per key or per source IP. So the $default bucket is spent by every
# request that matches no explicit route: queries and their variants, but also 404 scans, HEAD
# and OPTIONS requests, GET path variants (case, trailing slash), and unauthenticated requests
# (the service checks X-API-Key only after API Gateway has counted them). Anyone on the internet
# can therefore keep $default throttled (429) and starve legitimate POST /v1/query calls, and a
# variant of a GET path is throttled together with the queries.
# RESIDUAL RISK for human acceptance: this design caps model spend (the goal of F5) but does not
# protect query availability against a cheap flood. Per-client limits would need an authorizer
# or a REST API with usage plans (alternatives listed in the README, edge authentication).
# No behaviour change in Phase 13 repair; text only.
resource "aws_apigatewayv2_route" "default" {
  #checkov:skip=CKV_AWS_309:Accepted human decision (README, edge auth): the service enforces X-API-Key; API Gateway provides TLS and throttling.
  count = local.ingress_on ? 1 : 0

  api_id    = aws_apigatewayv2_api.this[0].id
  route_key = "$default"
  target    = "integrations/${aws_apigatewayv2_integration.services[0].id}"
}

locals {
  # Read-only GET routes of modules/services (ServicesApp.routes). Path parameters use the API
  # Gateway {name} form and match one segment. None of these handlers calls a model. POST
  # /v1/query is deliberately absent: it goes through $default at the query limits (see above).
  general_limit_routes = [
    "GET /healthz",
    "GET /readyz",
    "GET /metrics",
    "GET /v1/jobs/{jobId}",
    "GET /v1/jobs/{jobId}/result",
    "GET /v1/evidence/{evidenceId}",
    "GET /v1/graph/nodes/{nodeId}",
    "GET /v1/graph/nodes/{nodeId}/neighbors",
    "GET /v1/explain/{queryId}",
  ]

  throttled_routes = local.ingress_on ? {
    for k in local.general_limit_routes : k => {
      rate  = var.api_throttle_rate_limit
      burst = var.api_throttle_burst_limit
    }
  } : {}
}

resource "aws_apigatewayv2_route" "throttled" {
  #checkov:skip=CKV_AWS_309:Accepted human decision (README, edge auth): the service enforces X-API-Key; these routes exist for per-route throttling.
  for_each = local.throttled_routes

  api_id    = aws_apigatewayv2_api.this[0].id
  route_key = each.key
  target    = "integrations/${aws_apigatewayv2_integration.services[0].id}"
}

resource "aws_cloudwatch_log_group" "api_access" {
  #checkov:skip=CKV_AWS_338:Short retention (log_retention_days, at most 30) for cost on a course deployment.
  #checkov:skip=CKV_AWS_158:Encrypted at rest by CloudWatch Logs default encryption; the storage CMK's policy has no logs service statement and changing it is a storage-stack KMS change.
  count = local.ingress_on ? 1 : 0

  name              = "/scholarchain/${var.environment}/apigw-access"
  retention_in_days = var.log_retention_days
}

resource "aws_apigatewayv2_stage" "default" {
  count = local.ingress_on ? 1 : 0

  # $default stage: no stage prefix in the path, so /healthz reaches the service unchanged.
  api_id      = aws_apigatewayv2_api.this[0].id
  name        = "$default"
  auto_deploy = true

  # $default carries POST /v1/query, every route-key variant of it, and all other unmatched
  # traffic (404s, HEAD, OPTIONS, GET variants), so it gets the query limits. The explicit
  # read-only routes override it with the general limits below. Each limit is one bucket
  # shared by all clients of that route, not a per-client limit (residual risk noted above the
  # routes).
  default_route_settings {
    throttling_rate_limit  = var.api_query_throttle_rate_limit
    throttling_burst_limit = var.api_query_throttle_burst_limit
  }

  dynamic "route_settings" {
    for_each = local.throttled_routes
    content {
      route_key              = route_settings.key
      throttling_rate_limit  = route_settings.value.rate
      throttling_burst_limit = route_settings.value.burst
    }
  }

  # Access log fields exclude headers, query strings and bodies, so neither the API key nor a
  # question text is logged. The source IP is logged (abuse tracing); it is personal data for
  # a human caller, kept only for log_retention_days.
  access_log_settings {
    destination_arn = aws_cloudwatch_log_group.api_access[0].arn
    format = jsonencode({
      requestId          = "$context.requestId"
      sourceIp           = "$context.identity.sourceIp"
      requestTime        = "$context.requestTime"
      httpMethod         = "$context.httpMethod"
      routeKey           = "$context.routeKey"
      status             = "$context.status"
      responseLength     = "$context.responseLength"
      responseLatency    = "$context.responseLatency"
      integrationStatus  = "$context.integrationStatus"
      integrationLatency = "$context.integrationLatency"
      integrationError   = "$context.integrationErrorMessage"
    })
  }

  # route_settings may name only routes that exist.
  depends_on = [aws_apigatewayv2_route.throttled]
}
