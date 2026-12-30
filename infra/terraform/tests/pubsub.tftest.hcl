# Plan assertions after synthetic mock-only API service setup. Mock provider は実 GCP に接続せず、資格情報や課金を必要としない。
mock_provider "google" {
  override_during = plan

  mock_resource "google_service_account" {
    defaults = {
      email = "housework-backend@housework-synthetic-test.iam.gserviceaccount.com"
    }
  }

  mock_data "google_project" {
    defaults = {
      number = "123456789012"
    }
  }
}

# Resource IDs are computed-only in the Google provider. Supply realistic IDs in
# the planning phase (explicit targets) so the contract can check relationships.
# These synthetic values never touch GCP.
override_resource {
  target          = google_pubsub_topic.domain_events
  override_during = plan
  values = {
    id = "projects/housework-synthetic-test/topics/domain-events"
  }
}

override_resource {
  target          = google_pubsub_topic.domain_events_dead_letter
  override_during = plan
  values = {
    id = "projects/housework-synthetic-test/topics/domain-events-dead-letter"
  }
}

override_resource {
  target          = google_service_account.housework_backend
  override_during = plan
  values = {
    email = "housework-backend@housework-synthetic-test.iam.gserviceaccount.com"
  }
}

override_data {
  target          = data.google_project.this
  override_during = plan
  values = {
    number = "123456789012"
  }
}

variables {
  project_id      = "housework-synthetic-test"
  billing_account = "000000-000000-000000"
}

# The project data source depends on API service resources. On an empty mock
# state its read is deferred; seed only those fake resources first, so the two
# contract runs below stay plan-only and never create the protected topics or
# subscriptions. The mock provider cannot contact GCP.
run "seed_mock_project_services" {
  command = apply

  plan_options {
    target = [google_project_service.this]
  }
}

run "pubsub_delivery_contract" {
  command = plan

  assert {
    condition = (
      output.topic_id == "domain-events" &&
      output.subscription_id == "housework-backend" &&
      output.dead_letter_topic_id == "domain-events-dead-letter" &&
      google_pubsub_subscription.domain_events_dead_letter_inspect.name == "domain-events-dead-letter-inspect"
    )
    error_message = "既存 topic / subscription / DLQ の名前を変更しないこと。"
  }

  assert {
    condition = (
      google_pubsub_subscription.housework_backend.ack_deadline_seconds == 60 &&
      google_pubsub_subscription.housework_backend.enable_message_ordering == false &&
      google_pubsub_subscription.housework_backend.enable_exactly_once_delivery == false
    )
    error_message = "at-least-once / 順序保証なし / ack 60 秒の契約を守ること。"
  }

  assert {
    condition = (
      google_pubsub_subscription.housework_backend.dead_letter_policy[0].max_delivery_attempts == 5 &&
      google_pubsub_subscription.housework_backend.dead_letter_policy[0].dead_letter_topic == google_pubsub_topic.domain_events_dead_letter.id &&
      google_pubsub_subscription.housework_backend.topic == google_pubsub_topic.domain_events.id &&
      google_pubsub_subscription.domain_events_dead_letter_inspect.topic == google_pubsub_topic.domain_events_dead_letter.id &&
      google_pubsub_subscription.housework_backend.retry_policy[0].minimum_backoff == "10s" &&
      google_pubsub_subscription.housework_backend.retry_policy[0].maximum_backoff == "600s"
    )
    error_message = "失敗時の retry/DLQ 契約を守ること。"
  }

  assert {
    condition = (
      google_pubsub_subscription.housework_backend.expiration_policy[0].ttl == "" &&
      google_pubsub_subscription.domain_events_dead_letter_inspect.expiration_policy[0].ttl == ""
    )
    error_message = "滞留メッセージを保持する subscription を不使用期間で失効させないこと。"
  }
}

run "pubsub_iam_contract" {
  command = plan

  assert {
    condition = (
      google_service_account.housework_backend.account_id == "housework-backend" &&
      google_pubsub_topic_iam_member.backend_publisher.role == "roles/pubsub.publisher" &&
      google_pubsub_subscription_iam_member.backend_subscriber[0].role == "roles/pubsub.subscriber" &&
      google_pubsub_topic_iam_member.backend_publisher.member == "serviceAccount:housework-backend@housework-synthetic-test.iam.gserviceaccount.com" &&
      google_pubsub_subscription_iam_member.backend_subscriber[0].member == "serviceAccount:housework-backend@housework-synthetic-test.iam.gserviceaccount.com"
    )
    error_message = "既存アプリ SA の権限を publisher と移行中の pull subscriber に限定すること。"
  }

  assert {
    condition = (
      google_pubsub_topic_iam_member.service_agent_dead_letter_publisher.role == "roles/pubsub.publisher" &&
      google_pubsub_subscription_iam_member.service_agent_subscriber.role == "roles/pubsub.subscriber" &&
      google_pubsub_topic_iam_member.service_agent_dead_letter_publisher.member == "serviceAccount:service-123456789012@gcp-sa-pubsub.iam.gserviceaccount.com" &&
      google_pubsub_subscription_iam_member.service_agent_subscriber.member == "serviceAccount:service-123456789012@gcp-sa-pubsub.iam.gserviceaccount.com"
    )
    error_message = "DLQ 転送に必要な resource-scoped IAM とサービスエージェントを維持すること。"
  }
}
