# Pub/Sub リソース(#70)。名前は #34 の「Pub/Sub 共通契約」に合わせる。
# - topic は 1 つ(domain-events)。イベント種別は message attribute の eventType で区別する
# - subscription は 1 つ(housework-backend)。現時点は旧 pull 互換を保持し、#122/#124 で認証付き push へ切り替える
# - ordering / exactly-once は無効(処理は completed_domain_events で冪等)。基盤単独の apply は禁止
# - 5 回配信に失敗したメッセージは dead-letter topic に送り、人が確認用の subscription で見る

locals {
  # Pub/Sub のサービスエージェント。dead-letter への転送に、DLQ topic への publisher と元 subscription への subscriber が必要
  pubsub_service_agent = "serviceAccount:service-${data.google_project.this.number}@gcp-sa-pubsub.iam.gserviceaccount.com"
}

resource "google_pubsub_topic" "domain_events" {
  name       = "domain-events"
  depends_on = [google_project_service.this]

  # メッセージが滞留する可能性があるため、意図しない置換・削除を拒否する。
  lifecycle {
    prevent_destroy = true
  }
}

resource "google_pubsub_topic" "domain_events_dead_letter" {
  name       = "domain-events-dead-letter"
  depends_on = [google_project_service.this]

  # メッセージが滞留する可能性があるため、意図しない置換・削除を拒否する。
  lifecycle {
    prevent_destroy = true
  }
}

resource "google_pubsub_subscription" "housework_backend" {
  name  = "housework-backend"
  topic = google_pubsub_topic.domain_events.id

  message_retention_duration = "604800s"
  dynamic "push_config" {
    for_each = var.enable_runtime && var.enable_push ? [1] : []
    content {
      push_endpoint = "${google_cloud_run_v2_service.runtime["events"].uri}/internal/events/pubsub"
      oidc_token {
        service_account_email = google_service_account.runtime["push-invoke"].email
        audience              = google_cloud_run_v2_service.runtime["events"].uri
      }
    }
  }
  ack_deadline_seconds         = 60
  enable_message_ordering      = false
  enable_exactly_once_delivery = false

  dead_letter_policy {
    dead_letter_topic     = google_pubsub_topic.domain_events_dead_letter.id
    max_delivery_attempts = 5
  }

  retry_policy {
    minimum_backoff = "10s"
    maximum_backoff = "600s"
  }

  # 既定では 31 日間アクティブでない subscription は削除されるため、無期限にする
  expiration_policy {
    ttl = ""
  }

  # Push credentials and private invoker must be ready before switching delivery.
  # Existing DLQ grants are reconciled in the prior push-disabled phase.
  depends_on = [google_service_account_iam_member.pubsub_push_signer, google_cloud_run_v2_service_iam_member.private_invokers]

  # 旧 pull の backlog / DLQ を失わないよう、置換ではなく in-place 更新を使う。
  lifecycle {
    prevent_destroy = true
  }
}

resource "google_pubsub_subscription" "domain_events_dead_letter_inspect" {
  name  = "domain-events-dead-letter-inspect"
  topic = google_pubsub_topic.domain_events_dead_letter.id

  expiration_policy {
    ttl = ""
  }

  # 旧 pull の backlog / DLQ を失わないよう、置換ではなく in-place 更新を使う。
  lifecycle {
    prevent_destroy = true
  }
}

# アプリ用サービスアカウント。Cloud Run は ADC を使う。JSON キーは新規発行しない。
resource "google_service_account" "housework_backend" {
  account_id   = "housework-backend"
  display_name = "housework backend (Pub/Sub publisher / subscriber)"
  depends_on   = [google_project_service.this]
}

# アプリ SA の権限は、この topic への publish と、移行期間中の旧 pull 用 subscribe だけ。
# プロジェクト全体のロールは付けず、pull 停止・backlog/DLQ 確認後に #124 で subscribe を撤去する。
resource "google_pubsub_topic_iam_member" "backend_publisher" {
  topic  = google_pubsub_topic.domain_events.id
  role   = "roles/pubsub.publisher"
  member = "serviceAccount:${google_service_account.housework_backend.email}"
}

moved {
  from = google_pubsub_subscription_iam_member.backend_subscriber
  to   = google_pubsub_subscription_iam_member.backend_subscriber[0]
}
resource "google_pubsub_subscription_iam_member" "backend_subscriber" {
  count        = var.retire_legacy_subscriber ? 0 : 1
  subscription = google_pubsub_subscription.housework_backend.id
  role         = "roles/pubsub.subscriber"
  member       = "serviceAccount:${google_service_account.housework_backend.email}"
}

# dead-letter 転送のための Pub/Sub サービスエージェントの権限
resource "google_pubsub_topic_iam_member" "service_agent_dead_letter_publisher" {
  topic  = google_pubsub_topic.domain_events_dead_letter.id
  role   = "roles/pubsub.publisher"
  member = local.pubsub_service_agent
}

resource "google_pubsub_subscription_iam_member" "service_agent_subscriber" {
  subscription = google_pubsub_subscription.housework_backend.id
  role         = "roles/pubsub.subscriber"
  member       = local.pubsub_service_agent
}


resource "google_pubsub_topic_iam_member" "relay_publisher" {
  count  = var.enable_runtime ? 1 : 0
  topic  = google_pubsub_topic.domain_events.id
  role   = "roles/pubsub.publisher"
  member = "serviceAccount:${google_service_account.runtime["relay"].email}"
}

resource "google_service_account_iam_member" "pubsub_push_signer" {
  count              = var.enable_runtime ? 1 : 0
  service_account_id = google_service_account.runtime["push-invoke"].name
  role               = "roles/iam.serviceAccountTokenCreator"
  member             = local.pubsub_service_agent
}
