variable "region" {
  description = "AWS region"
  type        = string
  default     = "ap-northeast-2"
}

variable "account_id" {
  description = "AWS Account ID"
  type        = string
}

variable "vpc_id" {
  description = "VPC ID"
  type        = string
}

variable "subnet_id" {
  description = "Subnet ID for terraform-mcp EC2"
  type        = string
}

variable "github_repo" {
  description = "GitHub repository (owner/repo)"
  type        = string
  default     = "hskhsmm/1milion-campaign-orchestration-system"
}

variable "app_ami_id" {
  description = "앱 ASG Launch Template AMI (Docker + CodeDeploy agent). 잔존 컨테이너 없는 AMI로 교체 시 ops/scripts/rebuild-app-ami.sh 결과로 변경"
  type        = string
  default     = "ami-04256089838fb06c8" # 2026-10-04 재생성, 격리 부팅에서 컨테이너·이미지 0개 검증
}

variable "alb_enabled" {
  description = "테스트 환경의 ALB와 HTTP Listener 생성 여부. Target Group과 ASG 연결은 유지한다."
  type        = bool
  default     = true
}

variable "alb_slow_start_seconds" {
  description = <<-EOT
    앱 대상 그룹 slow start 시간(초). 0이면 끔, 켤 때는 30~900(AWS 허용 범위).
    켜면 헬스는 통과했지만 JIT 예열 전인 새 서버가 바로 1/N 몫을 받아 생기는 꼬리 지연이 줄어든다
    (2026-11-24 JIT 보고서: 60초에서 콜드 1대 투입 시 k6 p95 31% 단축). 대신 그동안 기존 서버가 더 받아
    기존 서버 평균 지연과 투입 1분의 p50이 오른다. 과부하 해소용 scale-out에서는 새 서버가 제 몫을 받기까지 늦어진다.
    측정한 값은 60뿐이다.
  EOT
  type        = number
  default     = 0

  validation {
    condition     = var.alb_slow_start_seconds == 0 || (var.alb_slow_start_seconds >= 30 && var.alb_slow_start_seconds <= 900)
    error_message = "alb_slow_start_seconds는 0(끔) 또는 30~900이어야 합니다."
  }
}
