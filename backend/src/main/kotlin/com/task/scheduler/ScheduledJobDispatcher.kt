package com.task.scheduler

import com.google.inject.Inject
import com.task.domain.AppTimeZone
import com.task.domain.tenant.TenantId
import com.task.usecase.batch.TenantBatchRunner
import com.task.usecase.task.GenerateDailyExecutionsUseCase
import com.task.usecase.task.SendDailyNotCompletedTaskNotificationsUseCase
import com.task.usecase.task.SendNotDailyTaskRemindersUseCase
import com.task.usecase.task.SendNotDailyTomorrowTaskNotificationsUseCase
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalTime

/** Auth and role boundary are Cloud Run IAM + WorkerEndpoint registration, not caller-supplied data. */
class ScheduledJobDispatcher constructor(
    private val generation: GenerateDailyExecutionsUseCase,
    private val incomplete: SendDailyNotCompletedTaskNotificationsUseCase,
    private val tomorrow: SendNotDailyTomorrowTaskNotificationsUseCase,
    private val reminder: SendNotDailyTaskRemindersUseCase,
    private val runTenants: (String, (TenantId) -> Boolean) -> TenantBatchRunner.Summary<Boolean>,
    private val clock: Clock,
    private val notificationTime: LocalTime,
) {
    @Inject constructor(
        generation: GenerateDailyExecutionsUseCase,
        incomplete: SendDailyNotCompletedTaskNotificationsUseCase,
        tomorrow: SendNotDailyTomorrowTaskNotificationsUseCase,
        reminder: SendNotDailyTaskRemindersUseCase,
        tenants: TenantBatchRunner,
    ) : this(generation, incomplete, tomorrow, reminder, { name, block -> tenants.forEachActiveTenant(name, block) },
        Clock.systemUTC(), (System.getenv("NOTIFICATION_SCHEDULE_TIME") ?: System.getProperty("NOTIFICATION_SCHEDULE_TIME"))?.let {
            val parts = it.split(":")
            require(parts.size in 1..2)
            LocalTime.of(parts[0].toInt(), parts.getOrNull(1)?.toInt() ?: 0)
        } ?: LocalTime.of(19, 0))

    private val logger = LoggerFactory.getLogger(javaClass)
    enum class Job(val pathSuffix: String) {
        GENERATION("daily-generation"), INCOMPLETE("daily-incomplete"), TOMORROW("tomorrow"), REMINDER("reminder")
    }

    sealed class Result {
        data object UnknownJob : Result()
        data object InvalidSchedule : Result()
        data class Finished(val successCount: Int, val failureCount: Int) : Result()
    }

    fun execute(name: String, scheduleTime: String?): Result {
        val job = Job.entries.firstOrNull { it.pathSuffix == name } ?: return Result.UnknownJob
        val logicalTime = try {
            Instant.parse(scheduleTime ?: return Result.InvalidSchedule)
        } catch (_: Exception) {
            return Result.InvalidSchedule
        }
        val now = clock.instant()
        // Bound manual replay to retained ledger horizon. Use schedule instant, not receipt time.
        if (logicalTime.isAfter(now.plusSeconds(60)) || logicalTime.isBefore(now.minus(Duration.ofDays(30)))) {
            return Result.InvalidSchedule
        }
        val jst = logicalTime.atZone(AppTimeZone.ZONE)
        val time = jst.toLocalTime()
        val valid = time.second == 0 && time.nano == 0 && when (job) {
            Job.GENERATION -> time == LocalTime.of(6, 0)
            Job.INCOMPLETE -> time == notificationTime
            Job.TOMORROW -> time == LocalTime.of(20, 0)
            Job.REMINDER -> time.minute % 5 == 0
        }
        if (!valid) return Result.InvalidSchedule
        val targetDate = jst.toLocalDate()
        val deadline = now.plusSeconds(165)
        val summary = runTenants(name) { tenantId ->
            check(clock.instant().isBefore(deadline)) { "Scheduler deadline reached" }
            val succeeded = when (job) {
                Job.GENERATION -> {
                    generation.execute(GenerateDailyExecutionsUseCase.Input(tenantId, targetDate))
                    true
                }
                Job.INCOMPLETE -> incomplete.execute(
                    SendDailyNotCompletedTaskNotificationsUseCase.Input(tenantId, targetDate, deadline)
                ) == SendDailyNotCompletedTaskNotificationsUseCase.ExecutionResult.Success
                Job.TOMORROW -> tomorrow.execute(
                    SendNotDailyTomorrowTaskNotificationsUseCase.Input(tenantId, targetDate, deadline)
                ) == SendNotDailyTomorrowTaskNotificationsUseCase.ExecutionResult.Success
                Job.REMINDER -> reminder.execute(
                    SendNotDailyTaskRemindersUseCase.Input(tenantId, logicalTime, deadline)
                ) == SendNotDailyTaskRemindersUseCase.ExecutionResult.Success
            }
            check(succeeded) { "Notification batch partial failure" }
            true
        }
        val successes = summary.results.values.count { it.getOrNull() == true }
        val failures = summary.results.size - successes
        if (failures > 0) {
            // Internal tenant IDs only, no notification body/endpoint/credentials.
            val failed = summary.results.filterValues { it.getOrNull() != true }.keys
            logger.warn("Scheduled job {} partial failure: {}", name, failed.map { it.value })
        }
        return Result.Finished(successes, failures)
    }
}
