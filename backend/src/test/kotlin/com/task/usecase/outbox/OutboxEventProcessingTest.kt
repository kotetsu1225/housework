package com.task.usecase.outbox

import com.task.infra.member.MemberRepositoryImpl
import com.task.domain.taskDefinition.ScheduledTimeRange
import com.task.domain.taskDefinition.TaskDefinition
import com.task.domain.taskDefinition.TaskDefinitionDescription
import com.task.domain.taskDefinition.TaskDefinitionName
import com.task.domain.taskDefinition.TaskDefinitionId
import com.task.domain.taskDefinition.TaskSchedule
import com.task.domain.taskDefinition.TaskScope
import com.task.domain.taskDefinition.event.TaskDefinitionDeleted
import com.task.domain.taskExecution.TaskExecution
import com.task.domain.taskExecution.TaskExecutionRepository
import com.task.domain.tenant.TenantId
import com.task.infra.database.Database
import com.task.infra.database.DatabaseWithoutRLS
import com.task.infra.database.jooq.tables.references.COMPLETED_DOMAIN_EVENTS
import com.task.infra.database.jooq.tables.references.OUTBOX
import com.task.infra.outbox.CompletedDomainEventRepository
import com.task.infra.outbox.CompletedDomainEventRepositoryImpl
import com.task.infra.outbox.DomainEventSerializer
import com.task.infra.outbox.OutboxRecord
import com.task.infra.outbox.OutboxRepositoryImpl
import com.task.infra.outbox.OutboxStatus
import com.task.infra.taskDefinition.TaskDefinitionRepositoryImpl
import com.task.infra.taskExecution.TaskExecutionRepositoryImpl
import com.task.support.PostgresTestDatabase
import com.task.support.TestFixtures
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * issue #61の受け入れ条件を実DB(Testcontainers)で確かめる(Pub/Subエミュレータは使わない)。
 *
 * - [HandleTaskDefinitionDeletedUseCaseImpl]: tenant分離と冪等性(同じeventIdを2回処理しても
 *   2回目は何もしない)
 * - [ProcessOutboxEventsUseCaseImpl](アプリ内処理モード): 正常イベントの処理とoutbox更新が
 *   同じトランザクションで完結すること、未知のeventTypeはPROCESSEDにせずretryに回ること
 *
 * 【前提】Dockerが必要([PostgresTestDatabase]参照)。
 */
@Tag("integration")
class OutboxEventProcessingTest {

    private val database = Database(PostgresTestDatabase.appDataSource)
    private val databaseWithoutRLS = DatabaseWithoutRLS(PostgresTestDatabase.ownerDataSource)
    private val taskExecutionRepository = TaskExecutionRepositoryImpl()
    private val taskDefinitionRepository = TaskDefinitionRepositoryImpl()
    private val completedDomainEventRepository = CompletedDomainEventRepositoryImpl()
    private val outboxRepository = OutboxRepositoryImpl()

    private val handleTaskDefinitionDeletedUseCase: HandleTaskDefinitionDeletedUseCase =
        HandleTaskDefinitionDeletedUseCaseImpl(database, completedDomainEventRepository, taskExecutionRepository, outboxRepository)
    private val outboxEventProcessor = OutboxEventProcessor(handleTaskDefinitionDeletedUseCase)
    private val processOutboxEventsUseCase: ProcessOutboxEventsUseCase =
        ProcessOutboxEventsUseCaseImpl(database, databaseWithoutRLS, outboxRepository, outboxEventProcessor)

    @AfterEach
    fun cleanup() {
        PostgresTestDatabase.truncateAll()
    }

    /** tenant + member + 1つのTaskDefinitionと、その配下のNotStarted 1件・InProgress 1件を作る。 */
    private data class TenantFixture(
        val tenantId: TenantId,
        val definition: TaskDefinition,
        val notStarted: TaskExecution.NotStarted,
        val inProgress: TaskExecution.InProgress,
    )

    private fun setUpTenantWithExecutions(familyName: String, memberName: String, email: String): TenantFixture {
        val owner = PostgresTestDatabase.ownerDsl()
        val family = TestFixtures.createTenantWithMember(owner, familyName, memberName, email)
        val tenantId = family.tenantId

        val now = Instant.now()
        val definition = TaskDefinition.create(
            tenantId = tenantId,
            name = TaskDefinitionName("皿洗い"),
            description = TaskDefinitionDescription("夕食後の皿洗い"),
            scheduledTimeRange = ScheduledTimeRange(startTime = now, endTime = now.plus(30, ChronoUnit.MINUTES)),
            scope = TaskScope.FAMILY,
            owner = null,
            schedule = TaskSchedule.OneTime(deadline = LocalDate.now().plusDays(1)),
            point = 10,
        )
        PostgresTestDatabase.inTenantTransaction(tenantId) { session ->
            taskDefinitionRepository.create(definition, session)
        }

        val notStarted = TaskExecution.create(definition, now).newState
        PostgresTestDatabase.inTenantTransaction(tenantId) { session ->
            taskExecutionRepository.create(notStarted, session)
        }

        val toStart = TaskExecution.create(definition, now.plus(1, ChronoUnit.DAYS)).newState
        PostgresTestDatabase.inTenantTransaction(tenantId) { session ->
            taskExecutionRepository.create(toStart, session)
        }
        val assignee = PostgresTestDatabase.inTenantTransaction(tenantId) { session ->
            MemberRepositoryImpl().findById(family.memberId, session)!!
        }
        val inProgress = toStart.start(listOf(assignee), definition).newState
        PostgresTestDatabase.inTenantTransaction(tenantId) { session ->
            taskExecutionRepository.update(inProgress, session)
        }

        return TenantFixture(tenantId, definition, notStarted, inProgress)
    }

    private fun buildDeletedPayload(definition: TaskDefinition): String {
        val event = TaskDefinitionDeleted(
            taskDefinitionId = definition.id,
            name = definition.name,
            description = definition.description,
            scheduledTimeRange = definition.scheduledTimeRange,
            scope = definition.scope,
            ownerMemberId = definition.ownerMemberId,
            schedule = definition.schedule,
            occurredAt = Instant.now(),
        )
        return DomainEventSerializer.serialize(event)
    }

    private fun enqueueSource(fixture: TenantFixture, payload: String): OutboxRecord {
        val record = OutboxRecord.create(
            tenantId = fixture.tenantId,
            eventType = "TaskDefinitionDeleted",
            aggregateType = "TaskDefinition",
            aggregateId = fixture.definition.id.value,
            payload = payload,
        )
        PostgresTestDatabase.inTenantTransaction(fixture.tenantId) { session ->
            outboxRepository.save(record, session)
        }
        return record
    }

    private fun reloadExecution(tenantId: TenantId, execution: TaskExecution): TaskExecution {
        return PostgresTestDatabase.inTenantTransaction(tenantId) { session ->
            taskExecutionRepository.findById(execution.id, session)
        }!!
    }

    private fun completedDomainEventCount(eventId: UUID): Int {
        return PostgresTestDatabase.ownerDsl().selectCount().from(COMPLETED_DOMAIN_EVENTS)
            .where(COMPLETED_DOMAIN_EVENTS.EVENT_ID.eq(eventId))
            .fetchOne(0, Int::class.java) ?: 0
    }

    @Test
    fun `HandleTaskDefinitionDeletedUseCaseはAの実行だけキャンセルしBには影響しない`() {
        val tenantA = setUpTenantWithExecutions("田中家", "太郎", "tanaka-a@example.com")
        val tenantB = setUpTenantWithExecutions("鈴木家", "次郎", "suzuki-b@example.com")

        val payload = buildDeletedPayload(tenantA.definition)
        val eventId = DomainEventSerializer.extractEventId(payload)
        enqueueSource(tenantA, payload)

        val output = handleTaskDefinitionDeletedUseCase.execute(
            HandleTaskDefinitionDeletedUseCase.Input(eventId, tenantA.tenantId, payload)
        )
        assertEquals(HandleTaskDefinitionDeletedUseCase.Outcome.PROCESSED, output.outcome)

        val reloadedANotStarted = reloadExecution(tenantA.tenantId, tenantA.notStarted)
        val reloadedAInProgress = reloadExecution(tenantA.tenantId, tenantA.inProgress)
        assertTrue(reloadedANotStarted is TaskExecution.Cancelled) { "Aの NotStarted がキャンセルされていない" }
        assertTrue(reloadedAInProgress is TaskExecution.Cancelled) { "Aの InProgress がキャンセルされていない" }

        val reloadedBNotStarted = reloadExecution(tenantB.tenantId, tenantB.notStarted)
        val reloadedBInProgress = reloadExecution(tenantB.tenantId, tenantB.inProgress)
        assertTrue(reloadedBNotStarted is TaskExecution.NotStarted) { "Bの NotStarted が変更されてしまった" }
        assertTrue(reloadedBInProgress is TaskExecution.InProgress) { "Bの InProgress が変更されてしまった" }

        assertEquals(1, completedDomainEventCount(eventId))
        val storedTenantId = PostgresTestDatabase.ownerDsl()
            .select(COMPLETED_DOMAIN_EVENTS.TENANT_ID).from(COMPLETED_DOMAIN_EVENTS)
            .where(COMPLETED_DOMAIN_EVENTS.EVENT_ID.eq(eventId))
            .fetchOne(COMPLETED_DOMAIN_EVENTS.TENANT_ID)
        assertEquals(tenantA.tenantId.value, storedTenantId)
    }

    @Test
    fun `同じeventIdで2回目を呼んでも何もしない(冪等)`() {
        val tenantA = setUpTenantWithExecutions("佐藤家", "花子", "sato-idempotent@example.com")
        val payload = buildDeletedPayload(tenantA.definition)
        val eventId = DomainEventSerializer.extractEventId(payload)
        enqueueSource(tenantA, payload)

        val firstOutput = handleTaskDefinitionDeletedUseCase.execute(
            HandleTaskDefinitionDeletedUseCase.Input(eventId, tenantA.tenantId, payload)
        )
        assertEquals(HandleTaskDefinitionDeletedUseCase.Outcome.PROCESSED, firstOutput.outcome)

        val cancelledAfterFirst = reloadExecution(tenantA.tenantId, tenantA.inProgress) as TaskExecution.Cancelled

        val secondOutput = handleTaskDefinitionDeletedUseCase.execute(
            HandleTaskDefinitionDeletedUseCase.Input(eventId, tenantA.tenantId, payload)
        )
        assertEquals(HandleTaskDefinitionDeletedUseCase.Outcome.ALREADY_PROCESSED, secondOutput.outcome)

        val cancelledAfterSecond = reloadExecution(tenantA.tenantId, tenantA.inProgress) as TaskExecution.Cancelled
        assertEquals(cancelledAfterFirst.cancelledAt, cancelledAfterSecond.cancelledAt)
        assertEquals(1, completedDomainEventCount(eventId))
    }

    @Test
    fun `2つの独立transactionで同じeventを受信しても業務処理は1回だけ実行される`() {
        val family = setUpTenantWithExecutions("並行家", "太郎", "concurrent@example.com")
        val payload = buildDeletedPayload(family.definition)
        enqueueSource(family, payload)
        val input = HandleTaskDefinitionDeletedUseCase.Input(
            DomainEventSerializer.extractEventId(payload), family.tenantId, payload
        )
        val firstLookupEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondClaimStarted = CountDownLatch(1)
        val lookups = AtomicInteger()
        val claimAttempts = AtomicInteger()
        val synchronizedRepository = object : TaskExecutionRepository by taskExecutionRepository {
            override fun findByDefinitionId(definitionId: TaskDefinitionId, session: DSLContext): List<TaskExecution>? {
                if (lookups.incrementAndGet() == 1) {
                    firstLookupEntered.countDown()
                    check(releaseFirst.await(10, TimeUnit.SECONDS))
                }
                return taskExecutionRepository.findByDefinitionId(definitionId, session)
            }
        }
        val recordingClaim = object : CompletedDomainEventRepository by completedDomainEventRepository {
            override fun claim(eventId: UUID, eventType: String, tenantId: TenantId, session: DSLContext): Boolean {
                if (claimAttempts.incrementAndGet() == 2) secondClaimStarted.countDown()
                return completedDomainEventRepository.claim(eventId, eventType, tenantId, session)
            }
        }
        val handler = HandleTaskDefinitionDeletedUseCaseImpl(database, recordingClaim, synchronizedRepository, outboxRepository)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit<HandleTaskDefinitionDeletedUseCase.Output> { handler.execute(input) }
            assertTrue(firstLookupEntered.await(10, TimeUnit.SECONDS))
            val second = executor.submit<HandleTaskDefinitionDeletedUseCase.Output> { handler.execute(input) }
            assertTrue(secondClaimStarted.await(10, TimeUnit.SECONDS))
            releaseFirst.countDown()

            assertEquals(HandleTaskDefinitionDeletedUseCase.Outcome.PROCESSED, first.get(10, TimeUnit.SECONDS).outcome)
            assertEquals(HandleTaskDefinitionDeletedUseCase.Outcome.ALREADY_PROCESSED, second.get(10, TimeUnit.SECONDS).outcome)
            assertEquals(1, lookups.get())
            assertEquals(1, completedDomainEventCount(input.eventId))
            assertTrue(reloadExecution(family.tenantId, family.notStarted) is TaskExecution.Cancelled)
            assertTrue(reloadExecution(family.tenantId, family.inProgress) is TaskExecution.Cancelled)
        } finally {
            releaseFirst.countDown()
            executor.shutdown()
            check(executor.awaitTermination(20, TimeUnit.SECONDS)) { "Concurrent event test did not finish" }
        }
    }

    @Test
    fun `予約後の処理途中で失敗すると予約と業務更新がrollbackされ再配信で処理できる`() {
        val family = setUpTenantWithExecutions("再試行家", "太郎", "retry@example.com")
        val payload = buildDeletedPayload(family.definition)
        enqueueSource(family, payload)
        val input = HandleTaskDefinitionDeletedUseCase.Input(
            DomainEventSerializer.extractEventId(payload), family.tenantId, payload
        )
        val brokenRepository = object : TaskExecutionRepository by taskExecutionRepository {
            override fun update(taskExecution: TaskExecution, session: DSLContext): TaskExecution {
                taskExecutionRepository.update(taskExecution, session)
                throw IllegalStateException("test fault after write")
            }
        }
        val brokenHandler = HandleTaskDefinitionDeletedUseCaseImpl(
            database, completedDomainEventRepository, brokenRepository, outboxRepository
        )
        assertThrows(IllegalStateException::class.java) { brokenHandler.execute(input) }
        assertEquals(0, completedDomainEventCount(input.eventId))
        assertTrue(reloadExecution(family.tenantId, family.notStarted) is TaskExecution.NotStarted)
        assertTrue(reloadExecution(family.tenantId, family.inProgress) is TaskExecution.InProgress)

        assertEquals(HandleTaskDefinitionDeletedUseCase.Outcome.PROCESSED, handleTaskDefinitionDeletedUseCase.execute(input).outcome)
        assertEquals(1, completedDomainEventCount(input.eventId))
        assertTrue(reloadExecution(family.tenantId, family.notStarted) is TaskExecution.Cancelled)
        assertTrue(reloadExecution(family.tenantId, family.inProgress) is TaskExecution.Cancelled)
    }

    @Test
    fun `誤tenantやpayloadとattributeの不一致は先に到着しても正しいeventを妨げない`() {
        val familyA = setUpTenantWithExecutions("A家", "太郎", "wrong-tenant-a@example.com")
        val familyB = setUpTenantWithExecutions("B家", "次郎", "wrong-tenant-b@example.com")
        val payload = buildDeletedPayload(familyA.definition)
        enqueueSource(familyA, payload)
        val eventId = DomainEventSerializer.extractEventId(payload)
        val forgedId = UUID.randomUUID()
        val mismatchedTenant = HandleTaskDefinitionDeletedUseCase.Input(eventId, familyB.tenantId, payload)
        val mismatchedEventId = HandleTaskDefinitionDeletedUseCase.Input(forgedId, familyA.tenantId, payload)
        val tampered = payload.replace(familyA.definition.id.value.toString(), familyB.definition.id.value.toString())
        assertNotEquals(payload, tampered)
        assertThrows(IllegalArgumentException::class.java) { handleTaskDefinitionDeletedUseCase.execute(mismatchedTenant) }
        assertThrows(IllegalArgumentException::class.java) { handleTaskDefinitionDeletedUseCase.execute(mismatchedEventId) }
        assertThrows(IllegalArgumentException::class.java) {
            handleTaskDefinitionDeletedUseCase.execute(HandleTaskDefinitionDeletedUseCase.Input(eventId, familyA.tenantId, tampered))
        }
        assertEquals(0, completedDomainEventCount(eventId))
        assertEquals(0, completedDomainEventCount(forgedId))
        assertTrue(reloadExecution(familyA.tenantId, familyA.notStarted) is TaskExecution.NotStarted)
        assertTrue(reloadExecution(familyB.tenantId, familyB.notStarted) is TaskExecution.NotStarted)

        val correct = HandleTaskDefinitionDeletedUseCase.Input(eventId, familyA.tenantId, payload)
        assertEquals(HandleTaskDefinitionDeletedUseCase.Outcome.PROCESSED, handleTaskDefinitionDeletedUseCase.execute(correct).outcome)
        assertThrows(IllegalArgumentException::class.java) { handleTaskDefinitionDeletedUseCase.execute(mismatchedTenant) }
        assertEquals(1, completedDomainEventCount(eventId))
        assertTrue(reloadExecution(familyA.tenantId, familyA.notStarted) is TaskExecution.Cancelled)
        assertTrue(reloadExecution(familyB.tenantId, familyB.notStarted) is TaskExecution.NotStarted)
    }

    @Test
    fun `アプリ内処理モードでは正常イベントはPROCESSEDになり未知のeventTypeはretryに回る`() {
        val tenantA = setUpTenantWithExecutions("山本家", "一郎", "yamamoto-inprocess@example.com")
        val payload = buildDeletedPayload(tenantA.definition)

        val knownRecord = OutboxRecord.create(
            tenantId = tenantA.tenantId,
            eventType = "TaskDefinitionDeleted",
            aggregateType = "TaskDefinition",
            aggregateId = tenantA.definition.id.value,
            payload = payload,
        )
        PostgresTestDatabase.inTenantTransaction(tenantA.tenantId) { session ->
            outboxRepository.save(knownRecord, session)
        }

        // 未知のeventTypeの行は、業務上のテナントに紐づく必然性が無いテストデータなので
        // owner接続(RLSバイパス)で直接投入する。
        val unknownRecord = OutboxRecord.create(
            tenantId = tenantA.tenantId,
            eventType = "SomeFutureEvent",
            aggregateType = "TaskDefinition",
            aggregateId = UUID.randomUUID(),
            payload = """{"eventId":"${UUID.randomUUID()}"}""",
        )
        outboxRepository.save(unknownRecord, PostgresTestDatabase.ownerDsl())

        val output = processOutboxEventsUseCase.execute(ProcessOutboxEventsUseCase.Input(batchSize = 10))
        assertEquals(1, output.processedCount)
        assertEquals(1, output.failedCount)

        val knownStatus = PostgresTestDatabase.ownerDsl()
            .select(OUTBOX.STATUS).from(OUTBOX).where(OUTBOX.ID.eq(knownRecord.id))
            .fetchOne(OUTBOX.STATUS)
        assertEquals(OutboxStatus.PROCESSED.name, knownStatus)

        val cancelled = reloadExecution(tenantA.tenantId, tenantA.inProgress)
        assertTrue(cancelled is TaskExecution.Cancelled) { "既知イベントの実行がキャンセルされていない" }

        val unknownStatus = PostgresTestDatabase.ownerDsl()
            .select(OUTBOX.STATUS).from(OUTBOX).where(OUTBOX.ID.eq(unknownRecord.id))
            .fetchOne(OUTBOX.STATUS)
        assertNotEquals(OutboxStatus.PROCESSED.name, unknownStatus)
        val unknownRetryCount = PostgresTestDatabase.ownerDsl()
            .select(OUTBOX.RETRY_COUNT).from(OUTBOX).where(OUTBOX.ID.eq(unknownRecord.id))
            .fetchOne(OUTBOX.RETRY_COUNT)
        assertEquals(1, unknownRetryCount)
    }
}
