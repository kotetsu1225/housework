package com.task.usecase.outbox

import com.task.domain.taskDefinition.ScheduledTimeRange
import com.task.domain.taskDefinition.TaskDefinitionDescription
import com.task.domain.taskDefinition.TaskDefinitionId
import com.task.domain.taskDefinition.TaskDefinitionName
import com.task.domain.taskDefinition.TaskSchedule
import com.task.domain.taskDefinition.TaskScope
import com.task.domain.taskDefinition.event.TaskDefinitionDeleted
import com.task.domain.taskExecution.TaskExecution
import com.task.domain.taskExecution.TaskExecutionRepository
import com.task.domain.tenant.TenantId
import com.task.infra.database.Database
import com.task.infra.outbox.CompletedDomainEventRepository
import com.task.infra.outbox.DomainEventSerializer
import com.task.infra.outbox.OutboxRepository
import com.task.infra.outbox.OutboxRepositoryImpl
import com.task.infra.taskExecution.TaskExecutionRepositoryImpl
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.postgresql.ds.PGSimpleDataSource
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** 入出力・観測状態を検証する単体テスト。DB接続は行わず、RLSと予約の実装は実PGテストに任せる。 */
class HandleTaskDefinitionDeletedUnitTest {
    private val tenant = TenantId.generate()
    private val definitionId = TaskDefinitionId.generate()
    private val payload = DomainEventSerializer.serialize(TaskDefinitionDeleted(
        taskDefinitionId = definitionId,
        name = TaskDefinitionName("皿洗い"),
        description = TaskDefinitionDescription("夕食後の皿洗い"),
        scheduledTimeRange = ScheduledTimeRange(
            startTime = Instant.parse("2027-01-01T10:00:00Z"),
            endTime = Instant.parse("2027-01-01T10:30:00Z"),
        ),
        scope = TaskScope.FAMILY,
        ownerMemberId = null,
        schedule = TaskSchedule.OneTime(deadline = LocalDate.of(2027, 1, 1)),
        occurredAt = Instant.parse("2027-01-01T09:00:00Z"),
    ))
    private val input = HandleTaskDefinitionDeletedUseCase.Input(
        DomainEventSerializer.extractEventId(payload), tenant, payload
    )
    private val session = DSL.using(SQLDialect.POSTGRES)
    private val claims = mutableSetOf<UUID>()
    private val lookups = mutableListOf<TaskDefinitionId>()
    private val completed = object : CompletedDomainEventRepository {
        override fun claim(eventId: UUID, eventType: String, tenantId: TenantId, session: DSLContext): Boolean =
            claims.add(eventId)
    }
    private val source = object : OutboxRepository by OutboxRepositoryImpl() {
        override fun matchesSource(
            tenantId: TenantId, eventType: String, aggregateType: String, aggregateId: UUID,
            payload: String, session: DSLContext
        ): Boolean = tenantId == tenant && eventType == "TaskDefinitionDeleted" &&
            aggregateType == "TaskDefinition" && aggregateId == definitionId.value && payload == this@HandleTaskDefinitionDeletedUnitTest.payload
    }
    private val executions = object : TaskExecutionRepository by TaskExecutionRepositoryImpl() {
        override fun findByDefinitionId(definitionId: TaskDefinitionId, session: DSLContext): List<TaskExecution> {
            lookups.add(definitionId)
            return emptyList()
        }
    }
    private val handler = HandleTaskDefinitionDeletedUseCaseImpl(
        Database(PGSimpleDataSource()), completed, executions, source
    )

    @Test
    fun `対象実行が0件の正常eventも処理済みとなる`() {
        assertEquals(HandleTaskDefinitionDeletedUseCase.Outcome.PROCESSED, handler.executeInSession(input, session).outcome)
        assertEquals(setOf(input.eventId), claims)
        assertEquals(listOf(definitionId), lookups)
    }

    @Test
    fun `同一event再受信では状態を変更しない`() {
        handler.executeInSession(input, session)
        assertEquals(HandleTaskDefinitionDeletedUseCase.Outcome.ALREADY_PROCESSED, handler.executeInSession(input, session).outcome)
        assertEquals(setOf(input.eventId), claims)
        assertEquals(listOf(definitionId), lookups)
    }

    @Test
    fun `sourceと一致しないtenantでは予約も業務処理もしない`() {
        assertThrows(IllegalArgumentException::class.java) {
            handler.executeInSession(input.copy(tenantId = TenantId.generate()), session)
        }
        assertEquals(emptySet<UUID>(), claims)
        assertEquals(emptyList<TaskDefinitionId>(), lookups)
    }

    @Test
    fun `payloadとeventIdが一致しない入力では予約しない`() {
        assertThrows(IllegalArgumentException::class.java) {
            handler.executeInSession(input.copy(eventId = UUID.randomUUID()), session)
        }
        assertEquals(emptySet<UUID>(), claims)
        assertEquals(emptyList<TaskDefinitionId>(), lookups)
    }
}
