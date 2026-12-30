locals {
  runtime_services = var.enable_runtime && var.enable_http_services ? {
    api       = { mode = "api", role = "", max = var.api_max_instances, concurrency = 4, timeout = "55s", app_pool = tostring(var.api_app_pool_size) }
    scheduler = { mode = "worker", role = "scheduler", max = 1, concurrency = 1, timeout = "180s", app_pool = "1" }
    relay     = { mode = "worker", role = "relay", max = 1, concurrency = 1, timeout = "55s", app_pool = "1" }
    events    = { mode = "worker", role = "events", max = 1, concurrency = 1, timeout = "55s", app_pool = "1" }
  } : {}
  runtime_accounts = var.enable_runtime ? toset(["api", "scheduler", "relay", "events", "migrate", "backup", "schedule-invoke", "tasks-invoke", "push-invoke", "backup-invoke"]) : toset([])
  # During a rollout old/new revisions can overlap: twice steady pools,
  # plus migration, backup, and two admin/operator connections.
  steady_connections  = var.api_max_instances * (1 + var.api_app_pool_size) + 6
  rollout_connections = 2 * local.steady_connections + 4
  # Supavisor session backend pools are per role + database, separately
  # measured. Rollout old/new revisions overlap for each role independently.
  owner_rollout_connections = 2 * (var.api_max_instances + 3)
  app_rollout_connections   = 2 * (var.api_max_instances * var.api_app_pool_size + 3)
  db_keys                   = toset(["JDBC_DATABASE_URL", "PGUSER", "PGPASSWORD", "APP_PGUSER", "APP_PGPASSWORD", "DB_CA"])
  mail_keys                 = var.mail_provider == "smtp" ? toset(["SMTP_USER", "SMTP_PASSWORD", "SMTP_FROM_ADDRESS"]) : var.mail_provider == "sendgrid" ? toset(["SENDGRID_API_KEY", "SENDGRID_FROM_ADDRESS"]) : toset([])
  notification_keys         = setunion(toset(["VAPID_PUBLIC_KEY", "VAPID_PRIVATE_KEY", "VAPID_SUBJECT"]), local.mail_keys)
  account_secrets = {
    api       = setunion(local.db_keys, local.notification_keys, toset(["JWT_SECRET"]))
    scheduler = setunion(local.db_keys, local.notification_keys)
    relay     = local.db_keys
    events    = local.db_keys
    migrate   = local.db_keys
    backup    = toset(["JDBC_DATABASE_URL", "BACKUP_PGUSER", "BACKUP_PGPASSWORD", "DB_CA", "BACKUP_ENCRYPTION_PUBLIC_KEY"])
  }
  secret_iam = var.enable_runtime ? merge([for account, secret_keys in local.account_secrets : { for key in secret_keys : "${account}/${key}" => { account = account, key = key } if contains(keys(var.secret_refs), key) }]...) : {}
}

resource "terraform_data" "runtime_guard" {
  count = 1
  lifecycle {
    precondition {
      condition     = !var.enable_http_services || length(var.api_allowed_origins) > 0
      error_message = "HTTP rollout requires explicit HTTPS CORS allowlist."
    }
    precondition {
      condition     = var.enable_runtime || (!var.enable_http_services && !var.enable_schedule && !var.enable_backup_schedule && !var.enable_push && !var.retire_legacy_subscriber)
      error_message = "Cannot switch push, schedules, or retire legacy IAM without runtime topology."
    }
    precondition {
      condition     = var.enable_http_services || (!var.enable_schedule && !var.enable_push && !var.retire_legacy_subscriber)
      error_message = "Migrate and validate before enabling HTTP services and their callers."
    }
    precondition {
      condition     = !var.retire_legacy_subscriber || var.enable_push
      error_message = "Do not retire legacy pull before switching and verifying push."
    }
    precondition {
      condition     = !var.enable_runtime || (var.region == "asia-northeast1" && var.backend_image != "" && var.backup_image != "" && var.backup_bucket_name != "" && var.db_backend_connection_limit > 0)
      error_message = "Tokyo, immutable images and audited backup configuration are required."
    }
    precondition {
      condition = !var.enable_runtime || (
        local.rollout_connections <= floor(0.7 * min(var.db_backend_connection_limit, var.db_pooler_client_connection_limit))
      )
      error_message = "Measured backend and pooler client effective limits must each cover rollout peak at <=70%. Reduce API instance/app pool cap or obtain owner decision."
    }
    precondition {
      condition = !var.enable_runtime || (
        max(local.owner_rollout_connections, local.app_rollout_connections) <= floor(0.7 * var.db_pooler_per_role_backend_limit)
      )
      error_message = "Each owner/app role rollout peak must be <=70% of measured session backend pool size per role/DB."
    }
    precondition {
      condition     = !var.enable_runtime || alltrue([for k in setunion(values(local.account_secrets)...) : contains(keys(var.secret_refs), k)])
      error_message = "Missing secret references; register versions outside Terraform."
    }
    precondition {
      condition     = !var.enable_runtime || var.environment != "production" || (var.mail_provider != "logging" && length(var.alert_channel_ids) > 0)
      error_message = "Production requires functioning mail and verified alert channels."
    }
  }
}

resource "google_service_account" "runtime" {
  for_each     = local.runtime_accounts
  account_id   = "housework-${each.key}"
  display_name = "Housework ${each.key}"
  depends_on   = [google_project_service.this]
}

resource "google_secret_manager_secret_iam_member" "runtime" {
  for_each   = local.secret_iam
  secret_id  = var.secret_refs[each.value.key].secret_id
  role       = "roles/secretmanager.secretAccessor"
  member     = "serviceAccount:${google_service_account.runtime[each.value.account].email}"
  depends_on = [terraform_data.runtime_guard]
}

resource "google_artifact_registry_repository" "backend" {
  count                  = var.enable_runtime || var.enable_artifact_registry ? 1 : 0
  location               = var.region
  repository_id          = "housework"
  format                 = "DOCKER"
  cleanup_policy_dry_run = true
  cleanup_policies {
    id     = "delete-old"
    action = "DELETE"
    condition {
      older_than = "2592000s"
    }
  }
  cleanup_policies {
    id     = "keep-recent"
    action = "KEEP"
    most_recent_versions {
      keep_count = 5
    }
  }
  depends_on = [google_project_service.this]
}

resource "google_cloud_run_v2_service" "runtime" {
  for_each            = { for k, v in local.runtime_services : k => v if k != "api" }
  name                = "housework-${each.key}"
  location            = var.region
  ingress             = "INGRESS_TRAFFIC_INTERNAL_ONLY"
  deletion_protection = true
  template {
    service_account                  = google_service_account.runtime[each.key].email
    timeout                          = each.value.timeout
    max_instance_request_concurrency = each.value.concurrency
    scaling {
      min_instance_count = 0
      max_instance_count = each.value.max
    }
    containers {
      image = var.backend_image
      ports { container_port = 8080 }
      resources {
        limits            = { cpu = "1", memory = "1Gi" }
        cpu_idle          = true
        startup_cpu_boost = false
      }
      startup_probe {
        timeout_seconds   = 2
        period_seconds    = 5
        failure_threshold = 12
        http_get { path = "/health" }
      }
      dynamic "env" {
        for_each = merge({
          APP_RUNTIME_MODE       = each.value.mode
          DB_OWNER_MAX_POOL_SIZE = "1"
          DB_APP_MAX_POOL_SIZE   = each.value.app_pool
          }, each.value.role != "" ? { APP_WORKER_ROLE = each.value.role } : {},
          contains(["api", "scheduler"], each.key) ? { MAIL_PROVIDER = var.mail_provider, SMTP_HOST = var.smtp_host, SMTP_PORT = "587", SMTP_USE_STARTTLS = "true", SMTP_STARTTLS_REQUIRED = "true" } : {},
        each.key == "relay" ? { PUBSUB_ENABLED = "true", PUBSUB_PROJECT_ID = var.project_id, DB_BACKEND_CONNECTION_LIMIT = tostring(var.db_backend_connection_limit) } : {})
        content {
          name  = env.key
          value = env.value
        }
      }
      dynamic "env" {
        for_each = { for k in local.account_secrets[each.key] : k => var.secret_refs[k] if k != "DB_CA" && contains(keys(var.secret_refs), k) }
        content {
          name = env.key
          value_source {
            secret_key_ref {
              secret  = env.value.secret_id
              version = env.value.version
            }
          }
        }
      }
      volume_mounts {
        name       = "db-ca"
        mount_path = "/etc/housework-ca"
      }
    }
    volumes {
      name = "db-ca"
      secret {
        secret = try(var.secret_refs["DB_CA"].secret_id, "missing")
        items {
          version = try(var.secret_refs["DB_CA"].version, "1")
          path    = "root.crt"
        }
      }
    }
  }
  depends_on = [terraform_data.runtime_guard, google_secret_manager_secret_iam_member.runtime, google_project_service.this, google_pubsub_topic_iam_member.relay_publisher]
}

resource "google_cloud_run_v2_service" "api" {
  for_each            = { for k, v in local.runtime_services : k => v if k == "api" }
  name                = "housework-${each.key}"
  location            = var.region
  ingress             = "INGRESS_TRAFFIC_ALL"
  deletion_protection = true
  template {
    service_account                  = google_service_account.runtime[each.key].email
    timeout                          = each.value.timeout
    max_instance_request_concurrency = each.value.concurrency
    scaling {
      min_instance_count = 0
      max_instance_count = each.value.max
    }
    containers {
      image = var.backend_image
      ports { container_port = 8080 }
      resources {
        limits            = { cpu = "1", memory = "1Gi" }
        cpu_idle          = true
        startup_cpu_boost = false
      }
      startup_probe {
        timeout_seconds   = 2
        period_seconds    = 5
        failure_threshold = 12
        http_get { path = "/health" }
      }
      dynamic "env" {
        for_each = merge({
          APP_RUNTIME_MODE       = each.value.mode
          DB_OWNER_MAX_POOL_SIZE = "1"
          DB_APP_MAX_POOL_SIZE   = each.value.app_pool
          }, each.value.role != "" ? { APP_WORKER_ROLE = each.value.role } : {},
          contains(["api", "scheduler"], each.key) ? { MAIL_PROVIDER = var.mail_provider, SMTP_HOST = var.smtp_host, SMTP_PORT = "587", SMTP_USE_STARTTLS = "true", SMTP_STARTTLS_REQUIRED = "true" } : {},
          each.key == "relay" ? { PUBSUB_ENABLED = "true", PUBSUB_PROJECT_ID = var.project_id, DB_BACKEND_CONNECTION_LIMIT = tostring(var.db_backend_connection_limit) } : {},
          each.key == "api" ? {
            CORS_ALLOWED_ORIGINS      = join(",", var.api_allowed_origins)
            OUTBOX_TASK_QUEUE         = "projects/${var.project_id}/locations/${var.region}/queues/housework-outbox-relay"
            OUTBOX_RELAY_URI          = google_cloud_run_v2_service.runtime["relay"].uri
            OUTBOX_TASK_INVOKER_EMAIL = google_service_account.runtime["tasks-invoke"].email
        } : {})
        content {
          name  = env.key
          value = env.value
        }
      }
      dynamic "env" {
        for_each = { for k in local.account_secrets[each.key] : k => var.secret_refs[k] if k != "DB_CA" && contains(keys(var.secret_refs), k) }
        content {
          name = env.key
          value_source {
            secret_key_ref {
              secret  = env.value.secret_id
              version = env.value.version
            }
          }
        }
      }
      volume_mounts {
        name       = "db-ca"
        mount_path = "/etc/housework-ca"
      }
    }
    volumes {
      name = "db-ca"
      secret {
        secret = try(var.secret_refs["DB_CA"].secret_id, "missing")
        items {
          version = try(var.secret_refs["DB_CA"].version, "1")
          path    = "root.crt"
        }
      }
    }
  }
  depends_on = [terraform_data.runtime_guard, google_secret_manager_secret_iam_member.runtime, google_project_service.this, google_cloud_tasks_queue_iam_member.api_enqueuer, google_service_account_iam_member.api_tasks_act_as, google_cloud_run_v2_service_iam_member.private_invokers]
}
