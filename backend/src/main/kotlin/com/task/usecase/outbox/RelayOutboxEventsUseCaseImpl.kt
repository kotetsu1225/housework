package com.task.usecase.outbox

import com.google.cloud.pubsub.v1.Publisher
import com.google.inject.Inject
import com.google.inject.Singleton
import com.google.protobuf.ByteString
import com.google.pubsub.v1.PubsubMessage
import com.task.infra.database.DatabaseWithoutRLS
import com.task.infra.outbox.DomainEventSerializer
import com.task.infra.outbox.OutboxMessageAttributes
import com.task.infra.outbox.OutboxRecord
import com.task.infra.outbox.OutboxRepository
import com.task.infra.outbox.OutboxStatus
import com.task.infra.outbox.RelayMetricReporter
import com.task.infra.outbox.relayMetricsSnapshot
import com.task.infra.outbox.safeRelayPublishFailure
import com.task.infra.pubsub.PubSubClientFactory
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit
import java.time.Clock
import java.time.Duration
import org.jooq.DSLContext

/**
 * outboxの`PENDING`行をPub/Subへpublishし、`PUBLISHED`に更新するリレー(issue #72)。
 *
 * 【旧`ProcessOutboxEventsUseCaseImpl`との違い】
 * 旧実装はoutboxをポーリングしてその場でイベントを処理していた(Polling Publisherとコンシューマが
 * 一体)。このクラスはpublishするだけで、実際の処理はsubscriber側(issue #61)に委ねる。
 * `pubsub.enabled = false`のときはこのクラスを使わず、旧実装(`ProcessOutboxEventsUseCaseImpl`)が
 * そのまま動く(呼び分けは[com.task.scheduler.OutboxEventProcessorScheduler]が行う)。
 *
 * 【DB更新の順序について(at-least-once配信の要)】
 * 必ず「publish成功の確認 → DB更新」の順で行う。逆順(先に`PUBLISHED`にしてからpublish)だと、
 * publish前にプロセスが落ちた場合にイベントがそのまま失われる。この順序では代わりに、
 * publishには成功したがDB更新前に落ちた場合に同じ行が次回のポーリングでまた拾われ
 * 二重publishが起こり得るが、それはsubscriber側の`completed_domain_events`による
 * 冪等判定で吸収する前提(issue #72の受け入れ条件、issue #61)。
 *
 * 【RLSをバイパスする理由】
 * このリレーは全テナントを横断してPENDING行を読む必要があるため、tenantスコープの
 * `Database`ではなく[DatabaseWithoutRLS](オーナー接続)を使う
 * ([DatabaseWithoutRLS]の許可リスト「outboxリレー」、issue #72)。
 *
 * 【Publisherを使い回す理由】
 * [PubSubClientFactory.createPublisher]はチャネル確立などの初期化コストがあるため、
 * `execute`のたびに作らずフィールドに1つだけ保持する。アプリ終了時は[close]でshutdownすること。
 */
@Singleton
class RelayOutboxEventsUseCaseImpl constructor(
    private val databaseWithoutRLS: DatabaseWithoutRLS,
    private val outboxRepository: OutboxRepository,
    private val pubSubClientFactory: PubSubClientFactory,
    private val clock: Clock,
) : RelayOutboxEventsUseCase, AutoCloseable {

    @Inject constructor(databaseWithoutRLS: DatabaseWithoutRLS, outboxRepository: OutboxRepository,
                        pubSubClientFactory: PubSubClientFactory) :
        this(databaseWithoutRLS, outboxRepository, pubSubClientFactory, Clock.systemUTC())

    private val logger = LoggerFactory.getLogger(this::class.java)
    private val metrics = RelayMetricReporter()

    private val publisherLazy: Lazy<Publisher> = lazy { pubSubClientFactory.createPublisher() }
    private val publisher: Publisher get() = publisherLazy.value

    override fun execute(input: RelayOutboxEventsUseCase.Input): RelayOutboxEventsUseCase.Output {
        var publishedCount = 0
        var failedCount = 0
        var deferredCount = 0
        val publishedCreatedAt = mutableListOf<java.time.Instant>()
        val cloudWorker = input.deadline != null

        try {
            // outboxのリレーは全テナントのPENDING行を横断して読むためRLSをバイパスする
            // (DatabaseWithoutRLSの許可リスト「outboxリレー」、issue #72)。
            databaseWithoutRLS.withTransaction { session ->
                if (input.deadline != null) {
                    // Keep DB work within worker's publish/deadline reserve; legacy settings unchanged.
                    session.fetch("select set_config('statement_timeout', ?, true)", "2000")
                }
                val pendingRecords = input.eventId?.let { eventId ->
                    val source = outboxRepository.findByBusinessEventId(eventId, session).singleOrNull()
                        ?: throw RelaySourceUnavailable("No unique outbox source for eventId")
                    when (source.status) {
                        OutboxStatus.PUBLISHED, OutboxStatus.PROCESSED -> emptyList()
                        OutboxStatus.FAILED -> throw RelaySourceUnavailable("Outbox event is FAILED; operator attention required")
                        OutboxStatus.PENDING -> {
                            val locked = outboxRepository.findPendingByIdForUpdateSkipLocked(source.id, session)
                            if (locked == null) {
                                val latest = outboxRepository.findById(source.id, session)
                                if (latest?.status == OutboxStatus.PUBLISHED || latest?.status == OutboxStatus.PROCESSED) emptyList()
                                else throw RelaySourceUnavailable("Outbox event is unavailable or locked")
                            } else {
                                check(locked.tenantId == source.tenantId &&
                                    DomainEventSerializer.extractEventId(locked.payload) == eventId) {
                                    "Outbox source changed while acquiring relay lock"
                                }
                                listOf(locked)
                            }
                        }
                    }
                } ?: outboxRepository.findPendingForUpdateSkipLocked(session, input.batchSize)
                if (pendingRecords.isNotEmpty()) logger.info("Found ${pendingRecords.size} pending outbox events to relay")

                pendingRecords.forEach { record ->
                    // Do not begin a vendor call if insufficient time remains; commit prior successes.
                    if (input.deadline?.let { Duration.between(clock.instant(), it).seconds < PUBLISH_TIMEOUT_SECONDS + 2 } == true) {
                        deferredCount++
                        return@forEach
                    }
                    try {
                        // publishの成功を確認してからDBを更新する(逆順だとイベントが欠落するため)。
                        // 二重publish自体はsubscriber側の冪等判定で吸収する(クラスKDoc参照)。
                        publisher.publish(buildMessage(record))
                            .get(PUBLISH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    } catch (e: Exception) {
                        val failureType = safeRelayPublishFailure(e)
                        // Internal outbox UUID plus attempt/type is actionable without
                        // exposing the SDK exception text, payload, credentials or tenant ID.
                        logger.error("Outbox publish failure rowId={} attempt={} maxAttempts={} type={}",
                            record.id, record.retryCount + 1, record.maxRetries, failureType)
                        outboxRepository.update(record.incrementRetry(failureType), session)
                        failedCount++
                        return@forEach
                    }

                    // publish成功後のDB更新・commitエラーはpublish失敗ではない。
                    // そのままtransactionをrollbackし、PENDINGを再取得する。FAILEDへ進めない。
                    outboxRepository.update(record.markAsPublished(), session)
                    publishedCount++
                    if (cloudWorker) publishedCreatedAt += record.createdAt
                }
            }

            if (cloudWorker) metrics.committed(publishedCreatedAt, clock.instant())
        } finally {
            if (cloudWorker && input.eventId == null) {
                metrics.fallback(clock::instant) {
                    val limit = System.getenv("DB_BACKEND_CONNECTION_LIMIT")?.toIntOrNull()
                        ?.takeIf { it > 0 } ?: error("Missing verified backend connection limit")
                    // Same owner-only outbox relay RLS reason: aggregate PENDING/FAILED across tenants.
                    databaseWithoutRLS.withTransaction { session ->
                        session.fetch("select set_config('statement_timeout', ?, true)", "2000")
                        relayMetricsSnapshot(session, limit)
                    }
                }
            }
        }

        return RelayOutboxEventsUseCase.Output(
            publishedCount = publishedCount,
            failedCount = failedCount,
            deferredCount = deferredCount,
        )
    }

    /**
     * ファクトリから作ったPublisherをshutdownする。アプリ終了時に呼ぶこと。
     * 一度も[execute]が呼ばれておらずPublisherが未生成の場合は何もしない。
     */
    override fun close() = close(CLOSE_TIMEOUT_SECONDS)

    /** Cloud Run gives the process a limited SIGTERM window; leave undelivered rows for retry. */
    fun close(timeoutSeconds: Long) {
        require(timeoutSeconds > 0) { "Publisher shutdown timeout must be positive" }
        if (publisherLazy.isInitialized()) {
            publisher.shutdown()
            if (!publisher.awaitTermination(timeoutSeconds, TimeUnit.SECONDS)) {
                logger.warn("Publisher shutdown did not finish within its shutdown budget")
            }
        }
    }

    /**
     * outbox 1行分をPub/Subのメッセージに変換する
     * (メッセージ契約はissue #34「Pub/Sub共通契約」・issue #72参照)。
     * orderingキーは付けない(subscription側でordering無効のため、issue #71)。
     */
    private fun buildMessage(record: OutboxRecord): PubsubMessage {
        val eventId = DomainEventSerializer.extractEventId(record.payload)
        // occurredAtはpayloadにあればそれを使い、無ければoutbox行のcreated_at(ISO-8601)で代替する。
        val occurredAt = DomainEventSerializer.extractOccurredAt(record.payload)
            ?: record.createdAt.toString()

        return PubsubMessage.newBuilder()
            .setData(ByteString.copyFromUtf8(record.payload))
            .putAttributes(OutboxMessageAttributes.EVENT_ID, eventId.toString())
            .putAttributes(OutboxMessageAttributes.EVENT_TYPE, record.eventType)
            .putAttributes(OutboxMessageAttributes.AGGREGATE_TYPE, record.aggregateType)
            .putAttributes(OutboxMessageAttributes.AGGREGATE_ID, record.aggregateId.toString())
            .putAttributes(OutboxMessageAttributes.TENANT_ID, record.tenantId.value.toString())
            .putAttributes(OutboxMessageAttributes.OCCURRED_AT, occurredAt)
            .putAttributes(OutboxMessageAttributes.SCHEMA_VERSION, OutboxMessageAttributes.CURRENT_SCHEMA_VERSION)
            .build()
    }

    private class RelaySourceUnavailable(message: String) : IllegalStateException(message)

    companion object {
        private const val PUBLISH_TIMEOUT_SECONDS = 10L
        private const val CLOSE_TIMEOUT_SECONDS = 30L

    }
}
