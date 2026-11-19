# EC2 bastion for the human's SSH tunnel: localhost:8182 -> <cluster endpoint>:8182.
# SSH only from var.admin_cidr, with an existing key pair (name only; no key material here).
# No instance profile: the bastion holds no AWS credentials. Loader jobs are started from the
# human's own machine through the tunnel, signed with the human's (loader role) credentials.
# SECURITY-RELEVANT (network exposure: public IP, port 22 from one CIDR).

data "aws_ssm_parameter" "al2023_arm64" {
  name = "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-arm64"
}

resource "aws_instance" "bastion" {
  ami                         = data.aws_ssm_parameter.al2023_arm64.insecure_value
  instance_type               = var.bastion_instance_type
  subnet_id                   = aws_subnet.public.id
  vpc_security_group_ids      = [aws_security_group.bastion.id]
  key_name                    = var.bastion_key_pair_name
  associate_public_ip_address = true
  monitoring                  = false

  metadata_options {
    http_endpoint               = "enabled"
    http_tokens                 = "required"
    http_put_response_hop_limit = 1
  }

  root_block_device {
    volume_type           = "gp3"
    volume_size           = 8
    encrypted             = true
    delete_on_termination = true
  }

  credit_specification {
    cpu_credits = "standard"
  }

  tags = { Name = "${local.name}-neptune-bastion" }

  lifecycle {
    # A new AL2023 release must not replace the bastion mid-burst.
    ignore_changes = [ami]
  }
}
