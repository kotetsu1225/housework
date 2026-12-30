package com.task.scheduler

import com.task.domain.tenant.TenantId
import com.task.usecase.batch.TenantBatchRunner
import com.task.usecase.task.GenerateDailyExecutionsUseCase
import com.task.usecase.task.SendDailyNotCompletedTaskNotificationsUseCase
import com.task.usecase.task.SendNotDailyTaskRemindersUseCase
import com.task.usecase.task.SendNotDailyTomorrowTaskNotificationsUseCase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.LocalDate
import java.time.LocalTime

class ScheduledJobDispatcherUnitTest {
    private val tenantA = TenantId.generate()
    private val tenantB = TenantId.generate()
    private val today = LocalDate.of(2027, 1, 2)
    private val clock = Clock.fixed(Instant.parse("2027-01-02T14:59:00Z"), ZoneOffset.UTC)
    private val generations = mutableListOf<GenerateDailyExecutionsUseCase.Input>()
    private val incomplete = mutableListOf<SendDailyNotCompletedTaskNotificationsUseCase.Input>()
    private val tomorrow = mutableListOf<SendNotDailyTomorrowTaskNotificationsUseCase.Input>()
    private val reminders = mutableListOf<SendNotDailyTaskRemindersUseCase.Input>()
    private val generation = object : GenerateDailyExecutionsUseCase {
        override fun execute(input: GenerateDailyExecutionsUseCase.Input): GenerateDailyExecutionsUseCase.Output {
            generations.add(input)
            return GenerateDailyExecutionsUseCase.Output(0, emptyList())
        }
    }
    private val dailyNotification = object : SendDailyNotCompletedTaskNotificationsUseCase {
        override fun execute(input: SendDailyNotCompletedTaskNotificationsUseCase.Input): SendDailyNotCompletedTaskNotificationsUseCase.ExecutionResult {
            incomplete.add(input)
            return if (input.tenantId == tenantA) SendDailyNotCompletedTaskNotificationsUseCase.ExecutionResult.Failed("test", "test")
                else SendDailyNotCompletedTaskNotificationsUseCase.ExecutionResult.Success
        }
    }
    private val tomorrowNotification = object : SendNotDailyTomorrowTaskNotificationsUseCase {
        override fun execute(input: SendNotDailyTomorrowTaskNotificationsUseCase.Input): SendNotDailyTomorrowTaskNotificationsUseCase.ExecutionResult {
            tomorrow.add(input)
            return SendNotDailyTomorrowTaskNotificationsUseCase.ExecutionResult.Success
        }
    }
    private val reminderNotification = object : SendNotDailyTaskRemindersUseCase {
        override fun execute(input: SendNotDailyTaskRemindersUseCase.Input): SendNotDailyTaskRemindersUseCase.ExecutionResult {
            reminders.add(input)
            return SendNotDailyTaskRemindersUseCase.ExecutionResult.Success
        }
    }
    private val dispatcher = ScheduledJobDispatcher(
        generation, dailyNotification, tomorrowNotification, reminderNotification,
        { name, block -> TenantBatchRunner.Summary(name, listOf(tenantA, tenantB).associateWith { runCatching { block(it) } }) },
        clock, LocalTime.of(19, 0),
    )

    @Test
    fun `6時生成の遅延と再試行はUTC翌日到着でも予定JST日のまま`() {
        val logical = "2027-01-01T21:00:00Z" // JST 1/2 06:00
        repeat(2) { assertEquals(ScheduledJobDispatcher.Result.Finished(2, 0), dispatcher.execute("daily-generation", logical)) }
        assertEquals(listOf(today, today, today, today), generations.map { it.targetDate })
        assertEquals(listOf(tenantA, tenantB, tenantA, tenantB), generations.map { it.tenantId })
    }

    @Test
    fun `19時の未完了通知は一方の失敗を返すが他tenantも処理する`() {
        assertEquals(ScheduledJobDispatcher.Result.Finished(1, 1),
            dispatcher.execute("daily-incomplete", "2027-01-02T10:00:00Z"))
        assertEquals(listOf(tenantA, tenantB), incomplete.map { it.tenantId })
        assertEquals(listOf(today, today), incomplete.map { it.targetDate })
        assertEquals(listOf(clock.instant().plusSeconds(165), clock.instant().plusSeconds(165)), incomplete.map { it.deadline })
    }

    @Test
    fun `20時通知には当日のJST日を渡し翌日算出は既存UseCaseへ委譲`() {
        assertEquals(ScheduledJobDispatcher.Result.Finished(2, 0),
            dispatcher.execute("tomorrow", "2027-01-02T11:00:00Z"))
        assertEquals(listOf(today, today), tomorrow.map { it.targetDate })
    }

    @Test
    fun `リマインダーは日跨ぎを含め実行予定Instantを渡す`() {
        val logical = Instant.parse("2027-01-02T14:55:00Z")
        assertEquals(ScheduledJobDispatcher.Result.Finished(2, 0), dispatcher.execute("reminder", logical.toString()))
        assertEquals(listOf(logical, logical), reminders.map { it.now })
    }

    @Test
    fun `不明jobや不正時刻ではtenant処理を呼ばない`() {
        assertEquals(ScheduledJobDispatcher.Result.UnknownJob, dispatcher.execute("arbitrary", null))
        for (input in listOf(null, "bad", "2027-01-02T14:56:00Z", "2027-01-03T00:00:00Z", "2026-01-02T00:00:00Z")) {
            assertEquals(ScheduledJobDispatcher.Result.InvalidSchedule, dispatcher.execute("reminder", input))
        }
        assertEquals(emptyList<SendNotDailyTaskRemindersUseCase.Input>(), reminders)
    }

    @Test
    fun `ACTIVE tenantが0件なら成功し何も起動しない`() {
        val empty = ScheduledJobDispatcher(
            generation, dailyNotification, tomorrowNotification, reminderNotification,
            { name, _ -> TenantBatchRunner.Summary(name, emptyMap()) }, clock, LocalTime.of(19, 0)
        )
        assertEquals(ScheduledJobDispatcher.Result.Finished(0, 0), empty.execute("daily-generation", "2027-01-01T21:00:00Z"))
        assertEquals(emptyList<GenerateDailyExecutionsUseCase.Input>(), generations)
    }
}
