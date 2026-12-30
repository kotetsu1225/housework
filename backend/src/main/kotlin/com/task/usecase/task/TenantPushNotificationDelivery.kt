package com.task.usecase.task

import com.google.inject.Inject
import com.task.domain.member.MemberId
import com.task.domain.tenant.TenantId
import com.task.infra.database.Database
import com.task.infra.notification.NotificationDeliveryLedger
import com.task.infra.notification.PostgresNotificationDeliveryLedger
import com.task.infra.pushSubscription.PushSubscription
import com.task.infra.pushSubscription.PushSubscriptionRepository
import com.task.infra.webpush.WebPushSender
import org.slf4j.LoggerFactory
import java.util.UUID
import java.time.Clock
import java.time.Instant
import java.time.Duration

/**
 * 通知バッチ(#58 #59 #60)の「送信」と「後処理」を受け持つ共通部品。
 *
 * 通知バッチはテナントごとに次の 3 段で動く(ADR #19 決定 2):
 * 1. 取得: 各 UseCase が `database.withTransaction(tenantId)` の中で通知対象と購読を取得し、トランザクションを閉じる
 * 2. 送信: [deliver] がトランザクションの**外**で Web Push を送る(外部 HTTP 通信の間 DB 接続を握らない)
 * 3. 後処理: 期限切れ(410 Gone)になった購読の無効化を、別の短い `withTransaction(tenantId)` で行う
 *
 * 1 件の送信が例外を投げても、残りの送信と期限切れの無効化は続ける(結果は失敗として返す)。
 */
class TenantPushNotificationDelivery constructor(
    private val database: Database,
    private val pushSubscriptionRepository: PushSubscriptionRepository,
    private val webPushSender: WebPushSender,
    private val ledger: NotificationDeliveryLedger,
    private val clock: Clock,
) {
    @Inject constructor(database: Database, pushSubscriptionRepository: PushSubscriptionRepository,
                        webPushSender: WebPushSender, ledger: NotificationDeliveryLedger) :
        this(database, pushSubscriptionRepository, webPushSender, ledger, Clock.systemUTC())

    constructor(database: Database, pushSubscriptionRepository: PushSubscriptionRepository, webPushSender: WebPushSender) :
        this(database, pushSubscriptionRepository, webPushSender, PostgresNotificationDeliveryLedger(), Clock.systemUTC())

    private val logger = LoggerFactory.getLogger(this::class.java)

    /** 1 メンバーへの 1 通。購読は取得段階で同じテナントのトランザクションから読んだもの */
    data class Message(
        val memberId: MemberId,
        val subscription: PushSubscription,
        val title: String,
        val body: String,
    )

    /** Item identities survive repeated scheduler calls; text only exists in memory. */
    data class Item(val key: String, val text: String)
    data class ScheduledMessage(
        val memberId: MemberId,
        val subscription: PushSubscription,
        val title: String,
        val items: List<Item>,
    )

    /**
     * Lease per job/member/subscription/channel/item in a short tenant transaction, release DB
     * before send, mark accepted or terminal afterwards. A crash after accepted send and before
     * completion may cause duplicate notification (prefer no missing notification).
     */
    fun deliverScheduled(
        tenantId: TenantId, job: String, messages: List<ScheduledMessage>, deadline: Instant,
    ): List<String> {
        val failures = mutableListOf<String>()
        if (job == "daily-incomplete") {
            // Retention only once per daily job/tenant (not every reminder).
            database.withTransaction(tenantId) { session ->
                ledger.pruneCompletedBefore(tenantId, clock.instant().minus(Duration.ofDays(31)), session)
            }
        }
        for (message in messages) {
            val subscription = message.subscription
            require(subscription.tenantId == tenantId && subscription.memberId == message.memberId)
            if (Duration.between(clock.instant(), deadline).seconds < 12) {
                failures.add("deadline reached before notification")
                break
            }
            val token = UUID.randomUUID()
            val candidates = message.items.distinctBy { it.key }.map { item ->
                item to NotificationDeliveryLedger.Key(tenantId, job, message.memberId, subscription.id, item.key)
            }
            // Refresh endpoint ownership/credentials in the same RLS transaction as claims.
            // An endpoint disabled/reassigned after target selection is no longer this recipient's target.
            val currentAndClaims = database.withTransaction(tenantId) { session ->
                val current = pushSubscriptionRepository.findByMemberId(message.memberId, session)
                    .singleOrNull { it.id == subscription.id && it.tenantId == tenantId && it.isActive }
                    ?: return@withTransaction null
                // Deterministic claim order prevents deadlocks for overlapping item sets.
                current to candidates.sortedBy { it.second.deliveryKey }.associate { (_, key) ->
                    key to ledger.claim(key, token, clock.instant(), session)
                }
            } ?: continue
            val (currentSubscription, claims) = currentAndClaims
            if (claims.values.any { it == NotificationDeliveryLedger.Claim.BUSY }) {
                failures.add("notification claim busy")
            }
            val acquired = candidates.filter { (_, key) ->
                claims[key] == NotificationDeliveryLedger.Claim.ACQUIRED
            }
            if (acquired.isEmpty()) continue

            val result = if (Duration.between(clock.instant(), deadline).seconds < 12) {
                WebPushSender.SendResult.Failed(-1, "deadline reached")
            } else try {
                webPushSender.sendWebPushToMember(WebPushSender.SendWebPushInput(
                    currentSubscription, message.title, acquired.joinToString("\n") { it.first.text }
                ))
            } catch (e: Exception) {
                WebPushSender.SendResult.Failed(-1, e.javaClass.simpleName)
            }

            when (result) {
                WebPushSender.SendResult.Success, WebPushSender.SendResult.SubscriptionExpired -> {
                    // A 410 cannot be retried to this endpoint. Deactivate and mark terminal atomically.
                    database.withTransaction(tenantId) { session ->
                        val expired = result == WebPushSender.SendResult.SubscriptionExpired
                        if (expired && pushSubscriptionRepository.findByMemberId(message.memberId, session)
                                .any { it.id == subscription.id && it.tenantId == tenantId }) {
                            pushSubscriptionRepository.deactivate(subscription.id, session)
                        }
                        acquired.forEach { (_, key) ->
                            ledger.complete(key, token, expired, clock.instant(), session)
                        }
                    }
                }
                is WebPushSender.SendResult.Failed -> {
                    failures.add("notification send failed: status=${result.statusCode}")
                    database.withTransaction(tenantId) { session ->
                        acquired.forEach { (_, key) -> ledger.release(key, token, clock.instant(), session) }
                    }
                }
            }
        }
        return failures
    }

    /**
     * [messages] をトランザクションの外で送り、期限切れの購読を [tenantId] のトランザクションで無効化する。
     *
     * @return 失敗の説明(「memberId=...: 理由」)。全件成功なら空
     */
    fun deliver(tenantId: TenantId, messages: List<Message>): List<String> {
        val failures = mutableListOf<String>()
        val expiredSubscriptionIds = mutableListOf<UUID>()

        for (message in messages) {
            val memberLabel = "memberId=${message.memberId.value}"
            val result = try {
                webPushSender.sendWebPushToMember(
                    WebPushSender.SendWebPushInput(
                        pushSubscription = message.subscription,
                        title = message.title,
                        body = message.body,
                    )
                )
            } catch (e: Exception) {
                logger.error("通知送信で例外: tenantId=${tenantId.value}, $memberLabel", e)
                failures.add("$memberLabel: ${e.message}")
                continue
            }

            when (result) {
                is WebPushSender.SendResult.Success -> logger.info("通知送信成功: tenantId=${tenantId.value}, $memberLabel")
                is WebPushSender.SendResult.SubscriptionExpired -> {
                    expiredSubscriptionIds.add(message.subscription.id)
                    failures.add("$memberLabel: 購読期限切れ")
                }
                is WebPushSender.SendResult.Failed -> failures.add("$memberLabel: ${result.message}")
            }
        }

        if (expiredSubscriptionIds.isNotEmpty()) {
            database.withTransaction(tenantId) { session ->
                expiredSubscriptionIds.forEach { pushSubscriptionRepository.deactivate(it, session) }
            }
        }

        return failures
    }
}
