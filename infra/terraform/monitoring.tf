# Standard metrics are available without emitting customer data. No external paid
# uptime check or high-cardinality tenant identifiers.
locals {
  alert_specs = var.enable_runtime ? {
    pubsub_oldest_warning = {
      display   = "Pub/Sub oldest unacked > 2min"
      filter    = "metric.type = \"pubsub.googleapis.com/subscription/oldest_unacked_message_age\" AND resource.type = \"pubsub_subscription\" AND resource.labels.subscription_id = \"housework-backend\""
      threshold = 120
      aligner   = "ALIGN_MAX"
      duration  = "60s"
    }
    pubsub_oldest_critical = {
      display   = "Pub/Sub oldest unacked > 5min"
      filter    = "metric.type = \"pubsub.googleapis.com/subscription/oldest_unacked_message_age\" AND resource.type = \"pubsub_subscription\" AND resource.labels.subscription_id = \"housework-backend\""
      threshold = 300
      aligner   = "ALIGN_MAX"
      duration  = "60s"
    }
    pubsub_dlq = {
      display   = "Pub/Sub DLQ backlog"
      filter    = "metric.type = \"pubsub.googleapis.com/subscription/num_undelivered_messages\" AND resource.type = \"pubsub_subscription\" AND resource.labels.subscription_id = \"domain-events-dead-letter-inspect\""
      threshold = 0
      aligner   = "ALIGN_MAX"
      duration  = "60s"
    }
    api_5xx = {
      display   = "API 5xx"
      filter    = "metric.type = \"run.googleapis.com/request_count\" AND resource.type = \"cloud_run_revision\" AND resource.labels.service_name = \"housework-api\" AND metric.labels.response_code_class = \"5xx\""
      threshold = 0
      aligner   = "ALIGN_SUM"
      duration  = "60s"
    }
    api_latency = {
      display   = "API request p95 > 2s"
      filter    = "metric.type = \"run.googleapis.com/request_latencies\" AND resource.type = \"cloud_run_revision\" AND resource.labels.service_name = \"housework-api\""
      threshold = 2000
      aligner   = "ALIGN_PERCENTILE_95"
      duration  = "180s"
    }
  } : {}
  log_alerts = var.enable_runtime ? {
    scheduler_failure = {
      display = "Scheduler delivery failure"
      filter  = "resource.type=\"cloud_scheduler_job\" AND severity>=ERROR AND log_id(\"cloudscheduler.googleapis.com/executions\")"
    }
    backup_failure = {
      display = "Backup execution failure"
      filter  = "resource.type=\"cloud_run_job\" AND resource.labels.job_name=\"housework-backup\" AND severity>=ERROR"
    }
    telemetry_error = {
      display = "Relay aggregate monitoring failed"
      filter  = "resource.type=\"cloud_run_revision\" AND resource.labels.service_name=\"housework-relay\" AND jsonPayload.metric=\"outbox_monitor_error\" AND jsonPayload.value=1"
    }
    outbox_failed = {
      display = "Outbox failed rows"
      filter  = "resource.type=\"cloud_run_revision\" AND resource.labels.service_name=\"housework-relay\" AND jsonPayload.metric=\"outbox_failed\" AND jsonPayload.value>0"
    }
    outbox_oldest_warning = {
      display = "Outbox pending oldest >2min"
      filter  = "resource.type=\"cloud_run_revision\" AND resource.labels.service_name=\"housework-relay\" AND jsonPayload.metric=\"outbox_pending_oldest_seconds\" AND jsonPayload.value>120"
    }
    outbox_oldest_critical = {
      display = "Outbox pending oldest >5min"
      filter  = "resource.type=\"cloud_run_revision\" AND resource.labels.service_name=\"housework-relay\" AND jsonPayload.metric=\"outbox_pending_oldest_seconds\" AND jsonPayload.value>300"
    }
    db_capacity = {
      display = "DB size >350MB"
      filter  = "resource.type=\"cloud_run_job\" AND resource.labels.job_name=\"housework-backup\" AND jsonPayload.metric=\"db_size_bytes\" AND jsonPayload.value>350000000"
    }
    db_connections = {
      display = "DB connection usage >70%"
      filter  = "resource.type=\"cloud_run_revision\" AND jsonPayload.metric=\"db_connection_utilization_ratio\" AND jsonPayload.value>0.7"
    }
  } : {}
}

resource "google_monitoring_alert_policy" "threshold" {
  for_each              = local.alert_specs
  display_name          = "Housework ${each.value.display}"
  combiner              = "OR"
  notification_channels = var.alert_channel_ids
  conditions {
    display_name = each.value.display
    condition_threshold {
      filter          = each.value.filter
      comparison      = "COMPARISON_GT"
      threshold_value = each.value.threshold
      duration        = each.value.duration
      aggregations {
        alignment_period   = "60s"
        per_series_aligner = each.value.aligner
      }
      trigger { count = 1 }
    }
  }
  depends_on = [google_project_service.this]
}

resource "google_monitoring_alert_policy" "logs" {
  for_each              = local.log_alerts
  display_name          = "Housework ${each.value.display}"
  combiner              = "OR"
  notification_channels = var.alert_channel_ids
  conditions {
    display_name = each.value.display
    condition_matched_log { filter = each.value.filter }
  }
  alert_strategy {
    notification_rate_limit { period = "300s" }
    auto_close = "1800s"
  }
  depends_on = [google_project_service.this]
}

# Success is emitted only after encrypted archive + manifest creation, never on
# Scheduler HTTP accepted or mere pg_dump exit. No per-object/tenant labels.
resource "google_logging_metric" "backup_success" {
  count       = var.enable_runtime ? 1 : 0
  name        = "housework_backup_success"
  description = "Count completed encrypted backup manifests"
  filter      = "resource.type=\"cloud_run_job\" AND resource.labels.job_name=\"housework-backup\" AND jsonPayload.metric=\"backup_success\" AND jsonPayload.value=1"
  metric_descriptor {
    metric_kind = "DELTA"
    value_type  = "INT64"
  }
  depends_on = [google_project_service.this]
}

resource "google_monitoring_alert_policy" "backup_age" {
  count                 = var.enable_runtime ? 1 : 0
  display_name          = "Housework no successful backup manifest in 24h"
  combiner              = "OR"
  enabled               = var.enable_backup_schedule
  notification_channels = var.alert_channel_ids
  conditions {
    display_name = "Missing backup success 24h"
    condition_prometheus_query_language {
      query                     = "sum(sum_over_time(logging_googleapis_com:user_housework_backup_success{monitored_resource=\"cloud_run_job\",job_name=\"housework-backup\"}[24h])) == 0 or absent_over_time(logging_googleapis_com:user_housework_backup_success{monitored_resource=\"cloud_run_job\",job_name=\"housework-backup\"}[24h])"
      evaluation_interval       = "300s"
      duration                  = "300s"
      disable_metric_validation = true
    }
  }
  depends_on = [google_logging_metric.backup_success]
}

resource "google_logging_metric" "outbox_publish_latency" {
  count       = var.enable_runtime ? 1 : 0
  name        = "housework_outbox_publish_latency"
  description = "Committed outbox publish latency seconds (from persisted event creation; conservative commit-to-publish proxy)"
  filter      = "resource.type=\"cloud_run_revision\" AND resource.labels.service_name=\"housework-relay\" AND jsonPayload.metric=\"outbox_publish_latency_seconds\""
  metric_descriptor {
    metric_kind = "DELTA"
    value_type  = "DISTRIBUTION"
    unit        = "s"
  }
  value_extractor = "EXTRACT(jsonPayload.value)"
  bucket_options {
    explicit_buckets {
      bounds = [1, 5, 10, 14, 15, 16, 30, 60, 120, 300]
    }
  }
  depends_on = [google_project_service.this]
}

resource "google_monitoring_alert_policy" "outbox_latency" {
  count                 = var.enable_runtime ? 1 : 0
  display_name          = "Housework outbox publication p95 > 15s"
  combiner              = "OR"
  notification_channels = var.alert_channel_ids
  conditions {
    display_name = "p95 > 15 seconds"
    condition_threshold {
      filter          = "metric.type = \"logging.googleapis.com/user/housework_outbox_publish_latency\" AND resource.type = \"cloud_run_revision\" AND resource.labels.service_name = \"housework-relay\""
      comparison      = "COMPARISON_GT"
      threshold_value = 15
      duration        = "60s"
      aggregations {
        alignment_period   = "300s"
        per_series_aligner = "ALIGN_PERCENTILE_95"
      }
      trigger { count = 1 }
    }
  }
  depends_on = [google_logging_metric.outbox_publish_latency]
}
