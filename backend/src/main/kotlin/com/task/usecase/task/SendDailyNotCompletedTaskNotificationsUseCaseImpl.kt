package com.task.usecase.task

import com.google.inject.Inject
import com.task.infra.database.Database
import com.task.infra.pushSubscription.PushSubscriptionRepository
import com.task.usecase.query.notifications.NotificationTargetQueryService
import com.task.usecase.task.SendDailyNotCompletedTaskNotificationsUseCase.ExecutionResult

/**
 * 毎日タスクの未完了通知を、1 テナント分送るUseCase実装(#58)。
 *
 * 取得は [input] のテナントのトランザクション(RLS で自テナントに絞られる)で行い、
 * 送信と期限切れ購読の無効化は [TenantPushNotificationDelivery] がトランザクションの外 / 別トランザクションで行う。
 * 全テナントへの反復はスケジューラが TenantBatchRunner で行う。
 */
class SendDailyNotCompletedTaskNotificationsUseCaseImpl @Inject constructor(
    private val database: Database,
    private val notificationTargetQueryService: NotificationTargetQueryService,
    private val pushSubscriptionRepository: PushSubscriptionRepository,
    private val delivery: TenantPushNotificationDelivery,
) : SendDailyNotCompletedTaskNotificationsUseCase {

    override fun execute(
        input: SendDailyNotCompletedTaskNotificationsUseCase.Input
    ): ExecutionResult {
        // 1. 取得(tenant スコープ)
        val messages = database.withTransaction(input.tenantId) { session ->
            val targets = notificationTargetQueryService
                .fetchNotCompletedDailyTasks(session, input.targetDate)
                .filter { it.notCompletedDailyTaskNames.isNotEmpty() }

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
                        title = "未完了の毎日タスクが残っています!!",
                        items = listOf(TenantPushNotificationDelivery.Item(input.targetDate.toString(), target.notCompletedDailyTaskNames.joinToString("\n") { "・${it.value}" })),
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
            delivery.deliverScheduled(input.tenantId, "daily-incomplete", messages, deadline)
        }
        return if (failures.isEmpty()) {
            ExecutionResult.Success
        } else {
            ExecutionResult.Failed(status = "PARTIAL_FAILURE", message = failures.joinToString("; "))
        }
    }
}
