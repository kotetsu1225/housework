package com.task.infra.pubsub

import com.task.domain.taskDefinition.ScheduledTimeRange
import com.task.domain.taskDefinition.TaskDefinition
import com.task.domain.taskDefinition.TaskDefinitionDescription
import com.task.domain.taskDefinition.TaskDefinitionName
import com.task.domain.taskDefinition.TaskSchedule
import com.task.domain.taskDefinition.TaskScope
import com.task.domain.taskDefinition.event.TaskDefinitionDeleted
import com.task.domain.taskExecution.TaskExecution
import com.task.domain.taskExecution.TaskExecutionRepository
import com.task.domain.tenant.TenantId
import com.task.infra.config.WorkerRole
import com.task.infra.database.Database
import com.task.infra.database.jooq.tables.references.COMPLETED_DOMAIN_EVENTS
import com.task.infra.database.jooq.tables.references.TASK_EXECUTIONS
import com.task.infra.outbox.CompletedDomainEventRepositoryImpl
import com.task.infra.outbox.DomainEventSerializer
import com.task.infra.outbox.OutboxMessageAttributes
import com.task.infra.outbox.OutboxRecord
import com.task.infra.outbox.OutboxRepositoryImpl
import com.task.infra.taskDefinition.TaskDefinitionRepositoryImpl
import com.task.infra.taskExecution.TaskExecutionRepositoryImpl
import com.task.presentation.handlePubSubPush
import com.task.presentation.WorkerEndpoint
import com.task.presentation.configureWorkerRoutes
import com.task.support.PostgresTestDatabase
import com.task.support.TestFixtures
import com.task.usecase.outbox.HandleTaskDefinitionDeletedUseCaseImpl
import com.task.usecase.outbox.OutboxEventProcessor
import io.ktor.client.request.post
import io.ktor.client.request.setBody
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
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean

/** Wrapped HTTP → shared adapter → real #118 processor/transaction/PG17 RLS. */
@Tag("integration")
class PubSubPushIsolationTest {
    private val database = Database(PostgresTestDatabase.appDataSource)
    private val definitionRepository = TaskDefinitionRepositoryImpl()
    private val executionRepository = TaskExecutionRepositoryImpl()
    private val outboxRepository = OutboxRepositoryImpl()
    private val completedRepository = CompletedDomainEventRepositoryImpl()

    @AfterEach
    fun cleanup() {
        PostgresTestDatabase.truncateAll()
    }

    private data class Family(
        val tenantId: TenantId,
        val definition: TaskDefinition,
        val execution: TaskExecution.NotStarted,
    )

    private fun createFamily(suffix: String): Family {
        val fixture = TestFixtures.createTenantWithMember(
            PostgresTestDatabase.ownerDsl(), "Fixture $suffix", "Member", "fixture-$suffix@example.test"
        )
        val now = Instant.now()
        val definition = TaskDefinition.create(
            tenantId = fixture.tenantId,
            name = TaskDefinitionName("Same-name task"),
            description = TaskDefinitionDescription("Synthetic data only"),
            scheduledTimeRange = ScheduledTimeRange(startTime = now, endTime = now.plusSeconds(1800)),
            scope = TaskScope.FAMILY,
            owner = null,
            schedule = TaskSchedule.OneTime(deadline = LocalDate.now().plusDays(1)),
            point = 10,
        )
        val execution = TaskExecution.create(definition, now).newState
        database.withTransaction(fixture.tenantId) { session ->
            definitionRepository.create(definition, session)
            executionRepository.create(execution, session)
        }
        return Family(fixture.tenantId, definition, execution)
    }

    /** Same source binding as the deletion use case; source is present before delivery. */
    private fun enqueueDeletion(family: Family): OutboxRecord {
        val deleted = family.definition.delete()
        val event = deleted.domainEvents.single() as TaskDefinitionDeleted
        val record = OutboxRecord.create(
            tenantId = family.tenantId,
            eventType = DomainEventSerializer.getEventType(event),
            aggregateType = "TaskDefinition",
            aggregateId = family.definition.id.value,
            payload = DomainEventSerializer.serialize(event),
        )
        database.withTransaction(family.tenantId) { session ->
            definitionRepository.update(deleted, session)
            outboxRepository.save(record, session)
        }
        return record
    }

    private fun processor(repository: TaskExecutionRepository = executionRepository) =
        OutboxEventProcessor(HandleTaskDefinitionDeletedUseCaseImpl(database, completedRepository, repository, outboxRepository))

    private fun ApplicationTestBuilder.setup(processor: OutboxEventProcessor) {
        environment { config = MapApplicationConfig() }
        application {
            configureWorkerRoutes(WorkerRole.EVENTS) { endpoint, call ->
                assertEquals(WorkerEndpoint.PUBSUB_EVENTS, endpoint)
                handlePubSubPush(call, processor)
            }
        }
    }

    private suspend fun ApplicationTestBuilder.send(body: String) =
        client.post("/internal/events/pubsub") {
            contentType(ContentType.Application.Json)
            setBody(body)
        }.status

    private fun executionRow(family: Family) = PostgresTestDatabase.ownerDsl()
        .selectFrom(TASK_EXECUTIONS).where(TASK_EXECUTIONS.ID.eq(family.execution.id.value)).fetchOne()!!

    private fun completedRows() = PostgresTestDatabase.ownerDsl().selectFrom(COMPLETED_DOMAIN_EVENTS).fetch()

    @Test
    fun `forged tenant or mismatched source cannot claim event and legitimate push plus duplicate change only A`() = testApplication {
        setup(processor())
        val a = createFamily("A")
        val b = createFamily("B")
        val record = enqueueDeletion(a)
        val eventId = DomainEventSerializer.extractEventId(record.payload)
        assertNotEquals(record.id, eventId) // outbox row PK is not the event ID
        val message = fixturePubSubMessage(
            eventId = eventId, tenantId = a.tenantId, aggregateId = record.aggregateId, payload = record.payload
        )
        val originalA = executionRow(a)
        val originalB = executionRow(b)

        val forgedTenant = message.toBuilder()
            .putAttributes(OutboxMessageAttributes.TENANT_ID, b.tenantId.value.toString()).build()
        assertEquals(HttpStatusCode.InternalServerError, send(wrappedPushBody(forgedTenant)))
        assertEquals(0, completedRows().size)
        assertEquals(originalA, executionRow(a))
        assertEquals(originalB, executionRow(b))

        // Syntactically valid with matching metadata, but different persisted
        // payload: source admission (#118) must refuse before PK claim.
        val payloadObject = Json.parseToJsonElement(record.payload).jsonObject
        val wrongPayload = JsonObject(payloadObject + ("description" to JsonPrimitive("not-the-persisted-source"))).toString()
        val forgedSource = message.toBuilder()
            .setData(com.google.protobuf.ByteString.copyFromUtf8(wrongPayload)).build()
        assertEquals(HttpStatusCode.InternalServerError, send(wrappedPushBody(forgedSource)))
        assertEquals(0, completedRows().size)
        assertEquals(originalA, executionRow(a))
        assertEquals(originalB, executionRow(b))

        assertEquals(HttpStatusCode.NoContent, send(wrappedPushBody(message)))
        val processedA = executionRow(a)
        assertEquals("CANCELLED", processedA.status)
        assertEquals(originalB, executionRow(b))
        val claim = completedRows().single()
        assertEquals(eventId, claim.eventId)
        assertEquals(a.tenantId.value, claim.tenantId)

        // Same business event may have a new Pub/Sub message ID after a repeat publish.
        assertEquals(HttpStatusCode.NoContent, send(wrappedPushBody(message.toBuilder().setMessageId("redelivery").build())))
        assertEquals(processedA, executionRow(a))
        assertEquals(originalB, executionRow(b))
        assertEquals(listOf(claim), completedRows().toList())
    }

    @Test
    fun `failure after cancellation SQL rolls back claim and state, HTTP retry then completes`() = testApplication {
        val failOnce = AtomicBoolean(true)
        val faultyRepository = object : TaskExecutionRepository by executionRepository {
            override fun update(taskExecution: TaskExecution, session: DSLContext): TaskExecution {
                val result = executionRepository.update(taskExecution, session)
                if (failOnce.getAndSet(false)) error("synthetic failure before DB commit")
                return result
            }
        }
        setup(processor(faultyRepository))
        val a = createFamily("A")
        val record = enqueueDeletion(a)
        val message = fixturePubSubMessage(
            eventId = DomainEventSerializer.extractEventId(record.payload),
            tenantId = a.tenantId, aggregateId = record.aggregateId, payload = record.payload,
        )
        val before = executionRow(a)

        assertEquals(HttpStatusCode.InternalServerError, send(wrappedPushBody(message)))
        assertEquals(before, executionRow(a))
        assertEquals(0, completedRows().size)

        assertEquals(HttpStatusCode.NoContent, send(wrappedPushBody(message)))
        assertEquals("CANCELLED", executionRow(a).status)
        assertEquals(1, completedRows().size)
    }
}
