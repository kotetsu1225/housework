mock_provider "google" {
  override_during = plan

  mock_resource "google_service_account" {
    defaults = {
      email = "synthetic@housework-synthetic-test.iam.gserviceaccount.com"
      name  = "projects/housework-synthetic-test/serviceAccounts/synthetic@housework-synthetic-test.iam.gserviceaccount.com"
    }
  }
  mock_data "google_project" {
    defaults = {
      number = "123456789012"
    }
  }
}

override_resource {
  target          = google_cloud_run_v2_service.runtime["relay"]
  override_during = plan
  values          = { uri = "https://relay-synthetic.run.app" }
}
override_resource {
  target          = google_cloud_run_v2_service.runtime["scheduler"]
  override_during = plan
  values          = { uri = "https://scheduler-synthetic.run.app" }
}
override_resource {
  target          = google_cloud_run_v2_service.runtime["events"]
  override_during = plan
  values          = { uri = "https://events-synthetic.run.app" }
}
override_data {
  target          = data.google_project.this
  override_during = plan
  values          = { number = "123456789012" }
}

variables {
  project_id                        = "housework-synthetic-test"
  billing_account                   = "000000-000000-000000"
  db_backend_connection_limit       = 60
  db_pooler_client_connection_limit = 100
  db_pooler_per_role_backend_limit  = 15
  enable_runtime                    = true
  enable_http_services              = true
  api_allowed_origins               = ["https://housework-synthetic-test.web.app"]
  backend_image                     = "asia-northeast1-docker.pkg.dev/housework-synthetic-test/housework/backend@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
  backup_image                      = "asia-northeast1-docker.pkg.dev/housework-synthetic-test/housework/backup@sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
  backup_bucket_name                = "housework-synthetic-test-backup"
  secret_refs = {
    JDBC_DATABASE_URL            = { secret_id = "jdbc", version = "1" }
    PGUSER                       = { secret_id = "owner-user", version = "1" }
    PGPASSWORD                   = { secret_id = "owner-password", version = "1" }
    APP_PGUSER                   = { secret_id = "app-user", version = "2" }
    APP_PGPASSWORD               = { secret_id = "app-password", version = "2" }
    DB_CA                        = { secret_id = "db-ca", version = "1" }
    VAPID_PUBLIC_KEY             = { secret_id = "vapid-public", version = "1" }
    VAPID_PRIVATE_KEY            = { secret_id = "vapid-private", version = "1" }
    VAPID_SUBJECT                = { secret_id = "vapid-subject", version = "1" }
    JWT_SECRET                   = { secret_id = "jwt", version = "3" }
    BACKUP_PGUSER                = { secret_id = "backup-user", version = "1" }
    BACKUP_PGPASSWORD            = { secret_id = "backup-password", version = "1" }
    BACKUP_ENCRYPTION_PUBLIC_KEY = { secret_id = "backup-public", version = "1" }
  }
}

run "seed_mock_project_services" {
  command = apply
  plan_options {
    target = [google_project_service.this]
  }
}

run "paused_initial_topology" {
  command = plan

  assert {
    condition = (
      length(google_cloud_run_v2_service.runtime) == 3 &&
      google_cloud_run_v2_service.api["api"].ingress == "INGRESS_TRAFFIC_ALL" &&
      alltrue([for svc in values(google_cloud_run_v2_service.runtime) : svc.ingress == "INGRESS_TRAFFIC_INTERNAL_ONLY"]) &&
      google_cloud_run_v2_service_iam_member.api_public[0].member == "allUsers" &&
      alltrue([for binding in values(google_cloud_run_v2_service_iam_member.private_invokers) : startswith(binding.member, "serviceAccount:") && binding.role == "roles/run.invoker"])
    )
    error_message = "Only API public; private services never allUsers."
  }
  assert {
    condition = (
      google_cloud_run_v2_service.api["api"].template[0].scaling[0].min_instance_count == 0 &&
      google_cloud_run_v2_service.api["api"].template[0].scaling[0].max_instance_count == 2 &&
      google_cloud_run_v2_service.api["api"].template[0].max_instance_request_concurrency == 4 &&
      one([for e in google_cloud_run_v2_service.api["api"].template[0].containers[0].env : e.value if e.name == "DB_APP_MAX_POOL_SIZE"]) == "1" &&
      alltrue([for s in values(google_cloud_run_v2_service.runtime) : s.template[0].scaling[0].min_instance_count == 0 && s.template[0].scaling[0].max_instance_count == 1 && s.template[0].max_instance_request_concurrency == 1 && s.template[0].containers[0].resources[0].cpu_idle == true])
    )
    error_message = "ADR request billing, explicit cap and concurrency."
  }
  assert {
    condition = (
      alltrue([for job in values(google_cloud_scheduler_job.runtime) : job.paused && job.time_zone == "Asia/Tokyo"]) &&
      google_cloud_scheduler_job.backup[0].paused &&
      length(google_pubsub_subscription.housework_backend.push_config) == 0 &&
      length(google_pubsub_subscription_iam_member.backend_subscriber) == 1
    )
    error_message = "Existing pull and paused scheduler survive initial plan."
  }
  assert {
    condition = (
      google_cloud_tasks_queue.relay[0].rate_limits[0].max_dispatches_per_second == 2 &&
      google_cloud_tasks_queue.relay[0].rate_limits[0].max_concurrent_dispatches == 1 &&
      google_cloud_tasks_queue.relay[0].retry_config[0].max_attempts == 5 &&
      google_cloud_scheduler_job.runtime["outbox-relay"].schedule == "* * * * *" &&
      google_cloud_scheduler_job.runtime["outbox-relay"].http_target[0].uri == "https://relay-synthetic.run.app/internal/jobs/outbox-relay" &&
      google_cloud_scheduler_job.runtime["outbox-relay"].http_target[0].oidc_token[0].audience == "https://relay-synthetic.run.app"
    )
    error_message = "Bounded queue and fallback with root audience."
  }
  assert {
    condition = (
      contains(keys(google_secret_manager_secret_iam_member.runtime), "api/JWT_SECRET") &&
      contains(keys(google_secret_manager_secret_iam_member.runtime), "scheduler/VAPID_PRIVATE_KEY") &&
      !contains(keys(google_secret_manager_secret_iam_member.runtime), "relay/JWT_SECRET") &&
      !contains(keys(google_secret_manager_secret_iam_member.runtime), "events/VAPID_PRIVATE_KEY") &&
      !contains(keys(google_secret_manager_secret_iam_member.runtime), "backup/PGPASSWORD") &&
      contains(keys(google_secret_manager_secret_iam_member.runtime), "backup/BACKUP_PGPASSWORD")
    )
    error_message = "Secret access separated by execution identity."
  }
  assert {
    condition = (
      google_cloud_run_v2_job.migrate[0].template[0].task_count == 1 &&
      google_cloud_run_v2_job.migrate[0].template[0].template[0].max_retries == 0 &&
      google_storage_bucket.backup[0].public_access_prevention == "enforced" &&
      google_storage_bucket.backup[0].uniform_bucket_level_access &&
      google_storage_bucket.backup[0].soft_delete_policy[0].retention_duration_seconds == 604800 &&
      google_storage_bucket_iam_member.backup_write[0].role == "roles/storage.objectCreator" &&
      google_monitoring_alert_policy.backup_age[0].enabled == false &&
      google_logging_metric.backup_success[0].name == "housework_backup_success" &&
      google_logging_metric.outbox_publish_latency[0].name == "housework_outbox_publish_latency" &&
      google_billing_budget.monthly.amount[0].specified_amount[0].units == "500"
    )
    error_message = "Migration job isolation, private backup and advisory budget."
  }
}

run "verified_push_switch" {
  command = plan
  variables {
    enable_schedule = true
    enable_push     = true
  }
  assert {
    condition = (
      google_pubsub_subscription.housework_backend.push_config[0].push_endpoint == "https://events-synthetic.run.app/internal/events/pubsub" &&
      google_pubsub_subscription.housework_backend.push_config[0].oidc_token[0].audience == "https://events-synthetic.run.app" &&
      google_pubsub_subscription.housework_backend.ack_deadline_seconds == 60 &&
      google_pubsub_subscription.housework_backend.dead_letter_policy[0].max_delivery_attempts == 5 &&
      !google_cloud_scheduler_job.runtime["outbox-relay"].paused
    )
    error_message = "In-place push with root OIDC audience and preserved delivery policy."
  }
}


run "reject_destructive_legacy_switch" {
  command = plan
  variables {
    retire_legacy_subscriber = true
    enable_push              = false
  }
  expect_failures = [terraform_data.runtime_guard[0]]
}
run "reject_missing_connection_measurement" {
  command = plan
  variables {
    db_backend_connection_limit = 0
  }
  expect_failures = [terraform_data.runtime_guard[0]]
}


run "pre_migration_phase" {
  command = plan
  variables {
    enable_http_services = false
  }
  assert {
    condition = (
      length(google_cloud_run_v2_service.runtime) == 0 &&
      length(google_cloud_run_v2_service.api) == 0 &&
      length(google_cloud_scheduler_job.runtime) == 0 &&
      length(google_cloud_run_v2_job.migrate) == 1 &&
      google_cloud_scheduler_job.backup[0].paused
    )
    error_message = "Migration job can be created and executed before HTTP rollout."
  }
}


run "reject_missing_api_origins" {
  command = plan
  variables {
    api_allowed_origins = []
  }
  expect_failures = [terraform_data.runtime_guard[0]]
}


run "reject_rollout_connection_overcommit" {
  command = plan
  variables {
    db_backend_connection_limit       = 30
    db_pooler_client_connection_limit = 100
  }
  expect_failures = [terraform_data.runtime_guard[0]]
}
run "reduced_api_pool_fits_lower_measured_limits" {
  command = plan
  variables {
    db_backend_connection_limit       = 40
    db_pooler_client_connection_limit = 40
    api_app_pool_size                 = 2
    api_max_instances                 = 1
  }
  assert {
    condition     = google_cloud_run_v2_service.api["api"].template[0].scaling[0].max_instance_count == 1
    error_message = "Reduced API cap must be reflected in actual service."
  }
}


run "reject_per_role_session_pool_overcommit" {
  command = plan
  variables {
    api_app_pool_size = 3
  }
  expect_failures = [terraform_data.runtime_guard[0]]
}
