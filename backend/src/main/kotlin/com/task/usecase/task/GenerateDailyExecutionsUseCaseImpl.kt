package com.task.usecase.task

import com.google.inject.Inject
import com.task.domain.task.service.TaskGenerationService
import com.task.infra.database.Database

class GenerateDailyExecutionsUseCaseImpl @Inject constructor(
    private val database: Database,
    private val taskGenerationService: TaskGenerationService
) : GenerateDailyExecutionsUseCase {
    override fun execute(input: GenerateDailyExecutionsUseCase.Input): GenerateDailyExecutionsUseCase.Output {
        // 1テナント分だけをtenantスコープのtransactionで生成する(issue #57)。
        // RLSにより、このsessionではinput.tenantId自身の定義しか見えない/書けない。
        return database.withTransaction(input.tenantId) { session ->
            // check-then-insertの既存日次生成を同tenant・同日単位に直列化する。
            // 手動CreateTaskExecutionの複数実行を禁止するUNIQUEは追加しない。
            val locked = session.fetchOne(
                "select pg_try_advisory_xact_lock(hashtextextended(?, 0))",
                "daily-generation:${input.tenantId.value}:${input.targetDate}",
            )?.get(0, Boolean::class.java) == true
            check(locked) { "Daily generation already running; retry" }
            val generatedExecutions = taskGenerationService.generateDailyTaskExecution(
                input.targetDate,
                session
            )

            GenerateDailyExecutionsUseCase.Output(
                generatedCount = generatedExecutions.size,
                taskExecutionIds = generatedExecutions.map { it.id }
            )
        }
    }
}