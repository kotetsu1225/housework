package com.task.usecase.task

import com.google.inject.Inject
import com.task.domain.taskExecution.TaskExecutionRepository
import com.task.infra.database.Database
import com.task.infra.pushSubscription.PushSubscriptionRepository
import com.task.usecase.query.notifications.TomorrowNotDailyTaskQueryService
import com.task.usecase.task.SendNotDailyTomorrowTaskNotificationsUseCase.ExecutionResult

/**
 * 明日実行すべき非毎日タスクの通知を、1 テナント分送るUseCase実装(#60)
 *
 * フロー:
 * 1. 取得: テナントのトランザクションで、メンバーごとの非Daily明日タスクを取得し、
 *    既に実行が存在するタスクを除外して、Push 購読を取得する
 * 2. 送信: トランザクションの外でメンバーごとに WebPush 通知を送る([TenantPushNotificationDelivery])
 * 3. 後処理: 期限切れ購読を別の短いトランザクションで無効化する
 */
class SendNotDailyTomorrowTaskNotificationsUseCaseImpl @Inject constructor(
    private val database: Database,
    private val tomorrowNotDailyTaskQueryService: TomorrowNotDailyTaskQueryService,
    private val taskExecutionRepository: TaskExecutionRepository,
    private val pushSubscriptionRepository: PushSubscriptionRepository,
    private val delivery: TenantPushNotificationDelivery,
) : SendNotDailyTomorrowTaskNotificationsUseCase {

    override fun execute(
        input: SendNotDailyTomorrowTaskNotificationsUseCase.Input
    ): ExecutionResult {
        val tomorrow = input.targetDate.plusDays(1)

        // 1. 取得(tenant スコープ)
        val messages = database.withTransaction(input.tenantId) { session ->
            val tasksByMember = tomorrowNotDailyTaskQueryService
                .fetchNotDailyTasksByMember(session, tomorrow)

            val definitionIdsWithExecution = tasksByMember
                .flatMap { it.taskDefinitions }
                .map { it.id }
                .distinct()
                .filter { id ->
                    taskExecutionRepository.findByDefinitionAndDate(id, tomorrow, session) != null
                }
                .toSet()

            val targets = tasksByMember.map { memberTasks ->
                SendNotDailyTomorrowTaskNotificationsUseCase.NotificationForMember(
                    memberId = memberTasks.memberId,
                    tomorrowTaskNames = memberTasks.taskDefinitions
                        .filter { it.id !in definitionIdsWithExecution }
                        .map { it.name }
                )
            }.filter { it.tomorrowTaskNames.isNotEmpty() }

            val subscriptionsByMember = pushSubscriptionRepository
                .findActiveByMemberIds(targets.map { it.memberId }, session)
                .groupBy { it.memberId }

            targets.flatMap { target ->
                val subscriptions = subscriptionsByMember[target.memberId].orEmpty()
                // Legacy previously picked one subscription. Worker addresses every active endpoint.
                val selected = if (input.deadline == null) subscriptions.takeLast(1) else subscriptions
                selected.map { subscription ->
                    TenantPushNotificationDelivery.ScheduledMessage(
                        memberId = target.memberId,
                        subscription = subscription,
                        title = "明日のタスクを確認しておきましょう！",
                        items = listOf(TenantPushNotificationDelivery.Item(input.targetDate.toString(), target.tomorrowTaskNames.joinToString("\n") { "・${it.value}" })),
                    )
                }
            }
        }

        val deadline = input.deadline
        val failures = if (deadline == null) {
            delivery.deliver(input.tenantId, messages.map { message ->
                TenantPushNotificationDelivery.Message(
                    message.memberId, message.subscription, message.title,
                    message.items.joinToString("\n") { it.text },
                )
            })
        } else {
            delivery.deliverScheduled(input.tenantId, "tomorrow", messages, deadline)
        }
        return if (failures.isEmpty()) {
            ExecutionResult.Success
        } else {
            ExecutionResult.Failed(status = "PARTIAL_FAILURE", message = failures.joinToString("; "))
        }
    }
}
