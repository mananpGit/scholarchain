output "neptune_cluster_endpoint" {
  description = "storage.neptune.endpoint (SCHOLARCHAIN_NEPTUNE_ENDPOINT, host name only)."
  value       = aws_neptune_cluster.this.endpoint
}

output "neptune_port" {
  value = aws_neptune_cluster.this.port
}

output "neptune_cluster_identifier" {
  value = aws_neptune_cluster.this.cluster_identifier
}

output "neptune_cluster_resource_id" {
  description = "Resource ID used in neptune-db IAM ARNs."
  value       = aws_neptune_cluster.this.cluster_resource_id
}

output "neptune_bulk_load_role_arn" {
  description = "storage.neptune.bulk-load-role-arn (SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN)."
  value       = aws_iam_role.bulk_load.arn
}

output "bastion_public_dns" {
  value = aws_instance.bastion.public_dns
}

output "ssh_tunnel_command" {
  description = "Run on the human's machine; the key file path is the human's own and is never stored here. Then map the cluster host name to 127.0.0.1 in /etc/hosts."
  value       = "ssh -i <path-to-your-key> -N -L 8182:${aws_neptune_cluster.this.endpoint}:8182 ec2-user@${aws_instance.bastion.public_dns}"
}

output "vpc_id" {
  value = aws_vpc.this.id
}

output "s3_gateway_endpoint_id" {
  value = aws_vpc_endpoint.s3.id
}
