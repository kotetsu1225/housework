variable "enable_runtime" {
  description = "Create Cloud Run topology only after approved review; false preserves legacy #69/#70."
  type        = bool
  default     = false
}

variable "environment" {
  type    = string
  default = "staging"
  validation {
    condition     = contains(["staging", "production"], var.environment)
    error_message = "Use separate staging and production projects/states."
  }
}

variable "enable_schedule" {
  type    = bool
  default = false
}

variable "enable_push" {
  type    = bool
  default = false
}

variable "retire_legacy_subscriber" {
  description = "Only after old pull stopped, backlog reconciled and push verified."
  type        = bool
  default     = false
}

variable "backend_image" {
  description = "Immutable Artifact Registry image digest after publication."
  type        = string
  default     = ""
  validation {
    condition     = var.backend_image == "" || can(regex("@sha256:[a-f0-9]{64}$", var.backend_image))
    error_message = "Pin backend image by digest."
  }
}

variable "backup_image" {
  description = "Audited pg_dump encryption/upload image digest; no default image."
  type        = string
  default     = ""
  validation {
    condition     = var.backup_image == "" || can(regex("@sha256:[a-f0-9]{64}$", var.backup_image))
    error_message = "Pin backup image by digest."
  }
}

variable "backup_bucket_name" {
  description = "Unique preapproved backup bucket name (not Terraform state bucket)."
  type        = string
  default     = ""
}

variable "secret_refs" {
  description = "Map environment names to existing Secret Manager secret IDs and numeric versions. Never values."
  type = map(object({
    secret_id = string
    version   = string
  }))
  default = {}
  validation {
    condition     = alltrue([for v in values(var.secret_refs) : can(regex("^[0-9]+$", v.version)) && can(regex("^[A-Za-z0-9_-]+$", v.secret_id))])
    error_message = "Use same-project secret IDs and immutable numeric versions."
  }
}

variable "mail_provider" {
  description = "Confirmed existing no-incremental-cost SMTP; logging only staging."
  type        = string
  default     = "logging"
  validation {
    condition     = contains(["logging", "smtp", "sendgrid"], var.mail_provider)
    error_message = "Choose mail provider after validating budget."
  }
}

variable "smtp_host" {
  type    = string
  default = "smtp.gmail.com"
}

variable "incomplete_job_cron" {
  type    = string
  default = "0 19 * * *"
}

variable "alert_channel_ids" {
  description = "Existing verified notification channel IDs; no PII/email values."
  type        = list(string)
  default     = []
}

variable "db_backend_connection_limit" {
  description = "Measured effective backend connection ceiling from #123, after platform reservations (not pooler client limit)"
  type        = number
  default     = 0
  validation {
    condition     = var.db_backend_connection_limit >= 0 && floor(var.db_backend_connection_limit) == var.db_backend_connection_limit
    error_message = "Use a non-negative integer; zero blocks enabled deployment."
  }
}

variable "enable_backup_schedule" {
  description = "Enable only after runner image, encryption/upload and actual restore evidence"
  type        = bool
  default     = false
}

variable "enable_artifact_registry" {
  description = "Bootstrap approved registry before publishing images; runtime also retains it."
  type        = bool
  default     = false
}

variable "enable_http_services" {
  description = "Deploy API and workers only after migration Job successful and schema validated."
  type        = bool
  default     = false
}

variable "api_allowed_origins" {
  description = "Exact HTTPS Firebase Hosting preview/custom origins; API only, no wildcard."
  type        = list(string)
  default     = []
  validation {
    condition     = alltrue([for origin in var.api_allowed_origins : can(regex("^https://[a-zA-Z0-9.-]+(:[0-9]+)?$", origin)) && !strcontains(origin, "*")])
    error_message = "Use exact HTTPS origin host with no wildcard/path/query."
  }
}

variable "db_pooler_client_connection_limit" {
  description = "Measured effective session-pooler client connection ceiling (after reservations)"
  type        = number
  default     = 0
  validation {
    condition     = var.db_pooler_client_connection_limit >= 0 && floor(var.db_pooler_client_connection_limit) == var.db_pooler_client_connection_limit
    error_message = "Use a non-negative integer; zero blocks runtime."
  }
}

variable "api_max_instances" {
  description = "ADR default 2; may decrease after measured connection limits"
  type        = number
  default     = 2
  validation {
    condition     = contains([1, 2], var.api_max_instances)
    error_message = "API instance cap may only be reduced to one."
  }
}

variable "api_app_pool_size" {
  description = "Measured Supabase default1; explicit up to ADR upper bound3 only if connection guards pass"
  type        = number
  default     = 1
  validation {
    condition     = contains([1, 2, 3], var.api_app_pool_size)
    error_message = "API application pool cap must be 1 through 3."
  }
}

variable "db_pooler_per_role_backend_limit" {
  description = "Measured session pool size per DB role and database, before 70% constraint"
  type        = number
  default     = 0
  validation {
    condition     = var.db_pooler_per_role_backend_limit >= 0 && floor(var.db_pooler_per_role_backend_limit) == var.db_pooler_per_role_backend_limit
    error_message = "Use a non-negative integer; zero blocks runtime."
  }
}
