package com.task.infra.cloudtasks

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class OutboxWakeupUnitTest {
    private val environment = mapOf(
        "APP_RUNTIME_MODE" to "api",
        "OUTBOX_TASK_QUEUE" to "projects/example/locations/asia-northeast1/queues/housework-outbox-relay",
        "OUTBOX_RELAY_URI" to "https://relay-example.run.app",
        "OUTBOX_TASK_INVOKER_EMAIL" to "tasks-invoker@example.iam.gserviceaccount.com",
    )
    @Test
    fun `安定task名とOIDC audienceと業務イベントIDのみの本文`() {
        val config = CloudTasksOutboxWakeupEnqueuer.Config.fromEnvironment(environment)!!
        val eventId = UUID.randomUUID()
        val task = config.task(eventId)
        assertEquals(task.name, config.task(eventId).name)
        assertNotEquals(task.name, config.task(UUID.randomUUID()).name)
        assertEquals("https://relay-example.run.app/internal/jobs/outbox-relay", task.httpRequest.url)
        assertEquals("https://relay-example.run.app", task.httpRequest.oidcToken.audience)
        assertEquals("tasks-invoker@example.iam.gserviceaccount.com", task.httpRequest.oidcToken.serviceAccountEmail)
        assertEquals("""{"eventId":"$eventId"}""", task.httpRequest.body.toStringUtf8())
        assertEquals(55L, task.dispatchDeadline.seconds)
    }

    @Test
    fun `legacy worker migrateではqueueを有効化しない`() {
        listOf("legacy", "worker", "migrate").forEach {
            assertNull(CloudTasksOutboxWakeupEnqueuer.Config.fromEnvironment(environment + ("APP_RUNTIME_MODE" to it)))
        }
        assertNull(CloudTasksOutboxWakeupEnqueuer.Config.fromEnvironment(emptyMap()))
    }

    @Test
    fun `apiの必須項目欠落や非HTTPSのtargetを拒否`() {
        assertThrows(IllegalArgumentException::class.java) {
            CloudTasksOutboxWakeupEnqueuer.Config.fromEnvironment(environment - "OUTBOX_TASK_QUEUE")
        }
        assertThrows(IllegalArgumentException::class.java) {
            CloudTasksOutboxWakeupEnqueuer.Config.fromEnvironment(environment + ("OUTBOX_RELAY_URI" to "http://relay.example.com"))
        }
    }
}
