package com.task.presentation

import com.google.pubsub.v1.PubsubMessage
import com.task.domain.tenant.TenantId
import com.task.infra.config.WorkerRole
import com.task.infra.outbox.OutboxMessageAttributes
import com.task.infra.pubsub.MAX_PUBSUB_PUSH_BODY_BYTES
import com.task.infra.pubsub.fixturePubSubMessage
import com.task.infra.pubsub.wrappedPushBody
import com.task.usecase.outbox.HandleTaskDefinitionDeletedUseCase
import com.task.usecase.outbox.OutboxEventProcessor
import io.ktor.client.request.post
import io.ktor.client.request.get
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.jooq.DSLContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import java.util.Base64
import java.util.UUID

/** In-memory HTTP delivery contract; no Docker, credentials or external transport. */
class PubSubPushHandlerTest {
    private val dummyHandler = object : HandleTaskDefinitionDeletedUseCase {
        override fun execute(input: HandleTaskDefinitionDeletedUseCase.Input): HandleTaskDefinitionDeletedUseCase.Output =
            error("Real DB handler must not run in unit test")
        override fun executeInSession(input: HandleTaskDefinitionDeletedUseCase.Input, session: DSLContext): HandleTaskDefinitionDeletedUseCase.Output =
            error("Real DB handler must not run in unit test")
    }

    private data class Received(val eventId: UUID, val type: String, val tenantId: TenantId, val payload: String)

    private inner class FakeProcessor(
        private val behavior: (Received) -> OutboxEventProcessor.Result = { OutboxEventProcessor.Result.Processed },
    ) : OutboxEventProcessor(dummyHandler) {
        val received = mutableListOf<Received>()
        override fun process(eventId: UUID, eventType: String, tenantId: TenantId, payload: String): Result =
            Received(eventId, eventType, tenantId, payload).let {
                received.add(it)
                behavior(it)
            }
    }

    private fun ApplicationTestBuilder.setup(processor: OutboxEventProcessor, role: WorkerRole = WorkerRole.EVENTS) {
        // Real #120 WorkerRoutes registration; fake processor only at the
        // database boundary. IAM authorization itself is the staging gate.
        environment { config = MapApplicationConfig() }
        application {
            configureWorkerRoutes(role) { endpoint, call ->
                assertEquals(WorkerEndpoint.PUBSUB_EVENTS, endpoint)
                handlePubSubPush(call, processor)
            }
        }
    }

    private suspend fun ApplicationTestBuilder.send(body: String) =
        client.post("/internal/events/pubsub") {
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    @Test
    fun `events worker exposes health and push but not scheduler relay or customer API paths`() = testApplication {
        val processor = FakeProcessor()
        setup(processor)
        assertEquals(HttpStatusCode.OK, client.get("/health").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/member").status)
        assertEquals(HttpStatusCode.NotFound, client.post("/internal/jobs/daily-generation").status)
        assertEquals(HttpStatusCode.NotFound, client.post("/internal/jobs/outbox-relay").status)
        assertEquals(HttpStatusCode.NoContent, send(wrappedPushBody(fixturePubSubMessage())).status)
        assertEquals(1, processor.received.size)
    }

    @Test
    fun `scheduler worker never registers PubSub push path`() = testApplication {
        val processor = FakeProcessor()
        setup(processor, WorkerRole.SCHEDULER)
        assertEquals(HttpStatusCode.NotFound, send(wrappedPushBody(fixturePubSubMessage())).status)
        assertEquals(0, processor.received.size)
    }

    @Test
    fun `relay worker never registers PubSub push path`() = testApplication {
        val processor = FakeProcessor()
        setup(processor, WorkerRole.RELAY)
        assertEquals(HttpStatusCode.NotFound, send(wrappedPushBody(fixturePubSubMessage())).status)
        assertEquals(0, processor.received.size)
    }

    @Test
    fun `valid wrapped request acknowledges only the business event with 204 and empty response`() = testApplication {
        val processor = FakeProcessor()
        setup(processor)
        val eventId = UUID.randomUUID()
        val tenantId = TenantId.generate()
        val message = fixturePubSubMessage(eventId = eventId, tenantId = tenantId)
        val response = send(wrappedPushBody(message))

        assertEquals(HttpStatusCode.NoContent, response.status)
        assertEquals("", response.bodyAsText())
        assertEquals(
            listOf(Received(eventId, "TaskDefinitionDeleted", tenantId, message.data.toStringUtf8())),
            processor.received,
        )
    }

    @Test
    fun `previously processed event returns 204 even when PubSub transport message ID changes`() = testApplication {
        val processor = FakeProcessor { OutboxEventProcessor.Result.AlreadyProcessed }
        setup(processor)
        val message = fixturePubSubMessage()
        assertEquals(HttpStatusCode.NoContent, send(wrappedPushBody(message)).status)
        val redelivery = message.toBuilder().setMessageId("different-transport-id").build()
        assertEquals(HttpStatusCode.NoContent, send(wrappedPushBody(redelivery)).status)
        assertEquals(2, processor.received.size)
        assertEquals(processor.received.first(), processor.received.last())
    }

    @Test
    fun `either Google message ID alias and extra string attributes are accepted`() = testApplication {
        val processor = FakeProcessor()
        setup(processor)
        val message = fixturePubSubMessage().toBuilder().putAttributes("fixture-extra", "").build()
        assertEquals(HttpStatusCode.NoContent, send(wrappedPushBody(message, snakeMessageId = null)).status)
        assertEquals(HttpStatusCode.NoContent, send(wrappedPushBody(message, messageId = null)).status)
        assertEquals(2, processor.received.size)
    }

    @Test
    fun `missing or malformed wrapped fields and malformed base64 or UTF8 are rejected before processing`() = testApplication {
        val processor = FakeProcessor()
        setup(processor)
        val message = fixturePubSubMessage()
        val invalidBodies = listOf(
            "{",
            "[]",
            "{}",
            """{"message":[],"subscription":"projects/test-project/subscriptions/housework-backend"}""",
            wrappedPushBody(message, messageId = null, snakeMessageId = null),
            wrappedPushBody(message, messageId = "different-id"),
            wrappedPushBody(message, encodedData = null),
            wrappedPushBody(message, encodedData = ""),
            wrappedPushBody(message, encodedData = "not@base64"),
            wrappedPushBody(message, encodedData = "Zh=="), // noncanonical trailing bits
            wrappedPushBody(message, encodedData = Base64.getEncoder().encodeToString(byteArrayOf(0xC3.toByte(), 0x28))),
            wrappedPushBody(message, attributes = null),
            wrappedPushBody(message, subscription = null),
            wrappedPushBody(message, subscription = "not-a-subscription-path"),
        )
        for (body in invalidBodies) {
            assertEquals(HttpStatusCode.BadRequest, send(body).status)
        }
        assertEquals(0, processor.received.size)
    }

    @Test
    fun `missing attributes nonstring attribute values and bad schema event type or UUID get non-ACK`() = testApplication {
        val processor = FakeProcessor()
        setup(processor)
        val message = fixturePubSubMessage()
        // Every member of the fixed 7 attribute contract must be present.
        for (attribute in message.attributesMap.keys) {
            val missing = message.toBuilder().removeAttributes(attribute).build()
            assertEquals(HttpStatusCode.BadRequest, send(wrappedPushBody(missing)).status, attribute)
        }
        val numericTenant = JsonObject(message.attributesMap.mapValues { JsonPrimitive(it.value) } +
            (OutboxMessageAttributes.TENANT_ID to JsonPrimitive(123)))
        assertEquals(HttpStatusCode.BadRequest, send(wrappedPushBody(message, attributes = numericTenant)).status)

        val invalidValues = listOf(
            OutboxMessageAttributes.SCHEMA_VERSION to "2",
            OutboxMessageAttributes.EVENT_TYPE to "TaskDefinitionCreated",
            OutboxMessageAttributes.AGGREGATE_TYPE to "Member",
            OutboxMessageAttributes.EVENT_ID to "not-a-uuid",
            OutboxMessageAttributes.AGGREGATE_ID to "1-1-1-1-1",
            OutboxMessageAttributes.TENANT_ID to "not-a-uuid",
            OutboxMessageAttributes.OCCURRED_AT to "not-a-date",
        )
        for ((key, value) in invalidValues) {
            val invalid = message.toBuilder().putAttributes(key, value).build()
            assertEquals(HttpStatusCode.BadRequest, send(wrappedPushBody(invalid)).status, key)
        }
        assertEquals(0, processor.received.size)
    }

    @Test
    fun `attribute mismatches invalid JSON and wrong payload fields cannot initiate processing`() = testApplication {
        val processor = FakeProcessor()
        setup(processor)
        val message = fixturePubSubMessage()
        for ((key, value) in listOf(
            OutboxMessageAttributes.EVENT_ID to UUID.randomUUID().toString(),
            OutboxMessageAttributes.AGGREGATE_ID to UUID.randomUUID().toString(),
            OutboxMessageAttributes.OCCURRED_AT to "2025-04-01T11:00:00Z",
        )) {
            val invalid = message.toBuilder().putAttributes(key, value).build()
            assertEquals(HttpStatusCode.BadRequest, send(wrappedPushBody(invalid)).status, key)
        }
        val original = Json.parseToJsonElement(message.data.toStringUtf8()).jsonObject
        val invalidPayloads = listOf(
            "{",
            "{}",
            JsonObject(original - "name").toString(),
            JsonObject(original + ("tenantId" to JsonPrimitive(UUID.randomUUID().toString()))).toString(),
            JsonObject(original + ("eventId" to JsonPrimitive(999))).toString(),
        )
        for (payload in invalidPayloads) {
            val modified: PubsubMessage = message.toBuilder()
                .setData(com.google.protobuf.ByteString.copyFromUtf8(payload)).build()
            assertEquals(HttpStatusCode.BadRequest, send(wrappedPushBody(modified)).status)
        }
        assertEquals(0, processor.received.size)
    }

    @Test
    fun `processor exceptions yield 500 without leaking exception contents and retry can succeed`() = testApplication {
        var attempts = 0
        val processor = FakeProcessor {
            attempts++
            if (attempts == 1) error("private-fixture-SQL-payload")
            OutboxEventProcessor.Result.Processed
        }
        setup(processor)
        val body = wrappedPushBody(fixturePubSubMessage())
        val first = send(body)
        assertEquals(HttpStatusCode.InternalServerError, first.status)
        assertFalse("private-fixture-SQL-payload" in first.bodyAsText())
        assertEquals(HttpStatusCode.NoContent, send(body).status)
        assertEquals(2, processor.received.size)
        assertEquals(processor.received.first(), processor.received.last())
    }

    @Test
    fun `unknown processor outcome is not acknowledged`() = testApplication {
        val processor = FakeProcessor { OutboxEventProcessor.Result.UnknownEventType }
        setup(processor)
        assertEquals(HttpStatusCode.BadRequest, send(wrappedPushBody(fixturePubSubMessage())).status)
        assertEquals(1, processor.received.size)
    }

    @Test
    fun `request body larger than transport limit is rejected before parsing or processing`() = testApplication {
        val processor = FakeProcessor()
        setup(processor)
        assertEquals(HttpStatusCode.PayloadTooLarge, send("x".repeat(MAX_PUBSUB_PUSH_BODY_BYTES + 1)).status)
        assertEquals(0, processor.received.size)
    }
}
