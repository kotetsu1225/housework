resource "google_cloud_tasks_queue" "relay" {
  count    = var.enable_runtime ? 1 : 0
  name     = "housework-outbox-relay"
  location = var.region
  rate_limits {
    max_dispatches_per_second = 2
    max_concurrent_dispatches = 1
  }
  retry_config {
    max_attempts       = 5
    max_retry_duration = "600s"
    min_backoff        = "10s"
    max_backoff        = "60s"
    max_doublings      = 3
  }
  depends_on = [google_project_service.this]
}

resource "google_cloud_tasks_queue_iam_member" "api_enqueuer" {
  count    = var.enable_runtime ? 1 : 0
  location = var.region
  name     = google_cloud_tasks_queue.relay[0].name
  role     = "roles/cloudtasks.enqueuer"
  member   = "serviceAccount:${google_service_account.runtime["api"].email}"
}

resource "google_service_account_iam_member" "api_tasks_act_as" {
  count              = var.enable_runtime ? 1 : 0
  service_account_id = google_service_account.runtime["tasks-invoke"].name
  role               = "roles/iam.serviceAccountUser"
  member             = "serviceAccount:${google_service_account.runtime["api"].email}"
}

locals {
  scheduler_jobs = var.enable_runtime && var.enable_http_services ? {
    daily-generation = { role = "scheduler", schedule = "0 6 * * *" }
    daily-incomplete = { role = "scheduler", schedule = var.incomplete_job_cron }
    tomorrow         = { role = "scheduler", schedule = "0 20 * * *" }
    reminder         = { role = "scheduler", schedule = "*/5 * * * *" }
    outbox-relay     = { role = "relay", schedule = "* * * * *" }
  } : {}
  service_invokers = var.enable_runtime && var.enable_http_services ? {
    schedule = { role = "scheduler", account = "schedule-invoke" }
    fallback = { role = "relay", account = "schedule-invoke" }
    tasks    = { role = "relay", account = "tasks-invoke" }
    push     = { role = "events", account = "push-invoke" }
  } : {}
}

resource "google_cloud_run_v2_service_iam_member" "api_public" {
  count    = var.enable_runtime && var.enable_http_services ? 1 : 0
  name     = google_cloud_run_v2_service.api["api"].name
  location = var.region
  role     = "roles/run.invoker"
  member   = "allUsers"
}

resource "google_cloud_run_v2_service_iam_member" "private_invokers" {
  for_each = local.service_invokers
  name     = google_cloud_run_v2_service.runtime[each.value.role].name
  location = var.region
  role     = "roles/run.invoker"
  member   = "serviceAccount:${google_service_account.runtime[each.value.account].email}"
}

resource "google_cloud_scheduler_job" "runtime" {
  for_each         = local.scheduler_jobs
  name             = "housework-${each.key}"
  region           = var.region
  schedule         = each.value.schedule
  time_zone        = "Asia/Tokyo"
  paused           = !var.enable_schedule
  attempt_deadline = each.value.role == "relay" ? "55s" : "180s"
  retry_config {
    retry_count          = each.value.role == "relay" ? 1 : 3
    max_retry_duration   = each.value.role == "relay" ? "60s" : "300s"
    min_backoff_duration = each.value.role == "relay" ? "10s" : "15s"
    max_backoff_duration = each.value.role == "relay" ? "30s" : "60s"
    max_doublings        = 2
  }
  http_target {
    http_method = "POST"
    uri         = "${google_cloud_run_v2_service.runtime[each.value.role].uri}/internal/jobs/${each.key}"
    oidc_token {
      service_account_email = google_service_account.runtime["schedule-invoke"].email
      audience              = google_cloud_run_v2_service.runtime[each.value.role].uri
    }
  }
  depends_on = [google_cloud_run_v2_service_iam_member.private_invokers]
}

resource "google_cloud_run_v2_job" "migrate" {
  count               = var.enable_runtime ? 1 : 0
  name                = "housework-migrate"
  location            = var.region
  deletion_protection = true
  template {
    task_count  = 1
    parallelism = 1
    template {
      service_account = google_service_account.runtime["migrate"].email
      timeout         = "600s"
      max_retries     = 0
      containers {
        image = var.backend_image
        resources { limits = { cpu = "1", memory = "1Gi" } }
        env {
          name  = "APP_RUNTIME_MODE"
          value = "migrate"
        }
        dynamic "env" {
          for_each = { for k in local.account_secrets.migrate : k => var.secret_refs[k] if k != "DB_CA" && contains(keys(var.secret_refs), k) }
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
  }
  depends_on = [terraform_data.runtime_guard, google_secret_manager_secret_iam_member.runtime, google_project_service.this]
}

resource "google_storage_bucket" "backup" {
  count                       = var.enable_runtime ? 1 : 0
  name                        = var.backup_bucket_name
  location                    = var.region
  uniform_bucket_level_access = true
  public_access_prevention    = "enforced"
  force_destroy               = false
  lifecycle_rule {
    action { type = "Delete" }
    condition { age = 7 }
  }
  soft_delete_policy { retention_duration_seconds = 604800 }
  lifecycle { prevent_destroy = true }
  depends_on = [terraform_data.runtime_guard, google_project_service.this]
}

resource "google_storage_bucket_iam_member" "backup_write" {
  count  = var.enable_runtime ? 1 : 0
  bucket = google_storage_bucket.backup[0].name
  role   = "roles/storage.objectCreator"
  member = "serviceAccount:${google_service_account.runtime["backup"].email}"
}

resource "google_cloud_run_v2_job" "backup" {
  count               = var.enable_runtime ? 1 : 0
  name                = "housework-backup"
  location            = var.region
  deletion_protection = true
  template {
    task_count  = 1
    parallelism = 1
    template {
      service_account = google_service_account.runtime["backup"].email
      timeout         = "600s"
      max_retries     = 1
      containers {
        image = var.backup_image
        resources { limits = { cpu = "1", memory = "1Gi" } }
        env {
          name  = "BACKUP_BUCKET"
          value = google_storage_bucket.backup[0].name
        }
        dynamic "env" {
          for_each = { for k in local.account_secrets.backup : k => var.secret_refs[k] if k != "DB_CA" && contains(keys(var.secret_refs), k) }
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
  }
  depends_on = [terraform_data.runtime_guard, google_secret_manager_secret_iam_member.runtime, google_storage_bucket_iam_member.backup_write]
}

resource "google_cloud_run_v2_job_iam_member" "backup_invoke" {
  count    = var.enable_runtime ? 1 : 0
  name     = google_cloud_run_v2_job.backup[0].name
  location = var.region
  role     = "roles/run.invoker"
  member   = "serviceAccount:${google_service_account.runtime["backup-invoke"].email}"
}

resource "google_cloud_scheduler_job" "backup" {
  count            = var.enable_runtime ? 1 : 0
  name             = "housework-backup"
  region           = var.region
  schedule         = "0 3 * * *"
  time_zone        = "Asia/Tokyo"
  paused           = !var.enable_backup_schedule
  attempt_deadline = "180s"
  retry_config { retry_count = 1 }
  http_target {
    http_method = "POST"
    uri         = "https://run.googleapis.com/v2/projects/${var.project_id}/locations/${var.region}/jobs/${google_cloud_run_v2_job.backup[0].name}:run"
    oauth_token {
      service_account_email = google_service_account.runtime["backup-invoke"].email
      scope                 = "https://www.googleapis.com/auth/cloud-platform"
    }
  }
  depends_on = [google_cloud_run_v2_job_iam_member.backup_invoke]
}
