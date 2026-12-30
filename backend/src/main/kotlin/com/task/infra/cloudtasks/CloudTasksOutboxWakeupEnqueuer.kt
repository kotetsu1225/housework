package com.task.infra.cloudtasks

import com.google.api.gax.rpc.AlreadyExistsException
import com.google.cloud.tasks.v2.CloudTasksClient
import com.google.cloud.tasks.v2.CloudTasksSettings
import com.google.cloud.tasks.v2.HttpMethod
import com.google.cloud.tasks.v2.HttpRequest
import com.google.cloud.tasks.v2.OidcToken
import com.google.cloud.tasks.v2.Task
import com.google.protobuf.ByteString
import com.google.protobuf.Duration
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

class CloudTasksOutboxWakeupEnqueuer internal constructor(
    private val config: Config,
) : OutboxWakeupEnqueuer, AutoCloseable {

    data class Config(val queue: String, val relayUri: String, val invokerEmail: String) {
        init {
            require(Regex("projects/[^/]+/locations/asia-northeast1/queues/[^/]+").matches(queue)) {
                "OUTBOX_TASK_QUEUE must be a full Tokyo queue resource name"
            }
            val uri = URI(relayUri)
            require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null &&
                uri.query == null && uri.fragment == null && uri.path.isNullOrEmpty() && uri.port == -1) {
                "OUTBOX_RELAY_URI must be the HTTPS service root (no trailing slash or path)"
            }
            require(invokerEmail.endsWith(".iam.gserviceaccount.com") && invokerEmail.contains('@')) {
                "OUTBOX_TASK_INVOKER_EMAIL must be the OIDC service account"
            }
        }

        fun task(eventId: UUID): Task {
            // Uniformly distributed, deterministic task name; Cloud Tasks deduplicates recent creates only.
            val key = MessageDigest.getInstance("SHA-256")
                .digest(eventId.toString().toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            return Task.newBuilder()
                .setName("$queue/tasks/$key")
                .setDispatchDeadline(Duration.newBuilder().setSeconds(55))
                .setHttpRequest(HttpRequest.newBuilder()
                    .setHttpMethod(HttpMethod.POST)
                    .setUrl("$relayUri/internal/jobs/outbox-relay")
                    .putHeaders("Content-Type", "application/json")
                    .setBody(ByteString.copyFromUtf8("""{"eventId":"$eventId"}"""))
                    .setOidcToken(OidcToken.newBuilder()
                        .setServiceAccountEmail(invokerEmail)
                        .setAudience(relayUri)))
                .build()
        }

        companion object {
            fun fromEnvironment(env: Map<String, String>): Config? {
                if (env["APP_RUNTIME_MODE"] != "api") return null // Legacy never connects to GCP Tasks.
                fun required(name: String) = requireNotNull(env[name]?.takeIf { it.isNotBlank() }) {
                    "$name is required for API runtime"
                }
                return Config(required("OUTBOX_TASK_QUEUE"), required("OUTBOX_RELAY_URI"), required("OUTBOX_TASK_INVOKER_EMAIL"))
            }
        }
    }

    // ADC only. No local JSON keys or automatic retry. Creation is lazy; first-call cold start measured in staging.
    private val client = lazy {
        val settings = CloudTasksSettings.newBuilder()
        val create = settings.createTaskSettings()
        val oneSecond = java.time.Duration.ofSeconds(1)
        create.setRetryableCodes(emptySet<com.google.api.gax.rpc.StatusCode.Code>())
            .setRetrySettings(create.retrySettings.toBuilder()
                .setMaxAttempts(1)
                .setInitialRpcTimeoutDuration(oneSecond)
                .setMaxRpcTimeoutDuration(oneSecond)
                .setTotalTimeoutDuration(oneSecond)
                .build())
        CloudTasksClient.create(settings.build())
    }

    override fun enqueue(eventId: UUID) {
        try {
            client.value.createTask(config.queue, config.task(eventId))
        } catch (_: AlreadyExistsException) {
            // Stable event ID, queue retries and DB fallback preserve the durable event.
        }
    }

    override fun close() {
        if (client.isInitialized()) {
            client.value.shutdownNow()
            client.value.awaitTermination(2, TimeUnit.SECONDS)
        }
    }
}
