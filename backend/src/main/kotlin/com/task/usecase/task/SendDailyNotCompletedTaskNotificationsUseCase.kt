package com.task.usecase.task

import com.task.domain.tenant.TenantId
import com.google.inject.ImplementedBy
import com.task.domain.member.MemberId
import com.task.domain.taskDefinition.TaskDefinitionName
import java.time.Instant
import java.time.LocalDate

@ImplementedBy(SendDailyNotCompletedTaskNotificationsUseCaseImpl::class)
interface SendDailyNotCompletedTaskNotificationsUseCase {
    data class Input(
        val tenantId: TenantId,
        val targetDate: LocalDate,
        val deadline: Instant? = null,
    )

    data class NotificationTasksOutput(
        val notificationsForMember: List<NotificationForMember>
    )

    data class NotificationForMember(
        val memberId: MemberId,
        val notCompletedDailyTaskNames: List<TaskDefinitionName>
    )

    sealed class ExecutionResult {
        data object Success : ExecutionResult()
        data class Failed(val status: String, val message: String) : ExecutionResult()
    }

    fun execute(input: Input): ExecutionResult

}
