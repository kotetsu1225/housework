package com.task.infra.outbox

import com.task.infra.database.jooq.tables.Outbox.Companion.OUTBOX
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.time.Duration
import java.time.Instant

/** Aggregate read only. Caller must already be the approved owner outbox relay;
 * never accept a tenant, raw sender input, event payload, ID or error string. */
internal data class RelayMetricsSnapshot(
    val failed: Int,
    val oldestPending: Instant?,
    val backendConnections: Long,
    val effectiveBackendLimit: Int,
) {
    fun samples(now: Instant): List<RelayMetricSample> {
        require(failed >= 0 && backendConnections >= 0 && effectiveBackendLimit > 0)
        val oldestAge = oldestPending?.let {
            require(!it.isAfter(now)) { "Clock skew in aggregate" }
            Duration.between(it, now).toMillis() / 1000.0
        } ?: 0.0
        return listOf(
            RelayMetricSample(RelayMetric.OUTBOX_FAILED, failed.toDouble()),
            RelayMetricSample(RelayMetric.OUTBOX_PENDING_OLDEST_SECONDS, oldestAge),
            RelayMetricSample(RelayMetric.DB_CONNECTION_UTILIZATION_RATIO, backendConnections.toDouble() / effectiveBackendLimit),
        )
    }
}

internal enum class RelayMetric(val field: String) {
    OUTBOX_FAILED("outbox_failed"),
    OUTBOX_PENDING_OLDEST_SECONDS("outbox_pending_oldest_seconds"),
    DB_CONNECTION_UTILIZATION_RATIO("db_connection_utilization_ratio"),
    OUTBOX_PUBLISH_LATENCY_SECONDS("outbox_publish_latency_seconds"),
    OUTBOX_MONITOR_ERROR("outbox_monitor_error")
}

internal data class RelayMetricSample(val metric: RelayMetric, val value: Double) {
    init { require(value.isFinite() && value >= 0.0) }
    // Cloud Run stdout parses single-line objects as jsonPayload.
    // No arbitrary text or dimensions can enter this log format.
    fun json(): String = """{"metric":"${metric.field}","value":$value}"""
}

internal class RelayMetricReporter(
    private val emit: (RelayMetricSample) -> Unit = { println(it.json()) },
) {
    fun fallback(now: () -> Instant, snapshot: () -> RelayMetricsSnapshot) {
        try {
            // Construct ALL samples first: query/validation failure must not
            // look like zero FAILED/PENDING or successful monitoring.
            snapshot().samples(now()).forEach(emit)
        } catch (_: Exception) {
            emit(RelayMetricSample(RelayMetric.OUTBOX_MONITOR_ERROR, 1.0))
        }
    }

    fun committed(createdAt: List<Instant>, committedAt: Instant) {
        try {
            val samples = createdAt.map {
                require(!it.isAfter(committedAt))
                RelayMetricSample(RelayMetric.OUTBOX_PUBLISH_LATENCY_SECONDS,
                    Duration.between(it, committedAt).toMillis() / 1000.0)
            }
            samples.forEach(emit)
        } catch (_: Exception) {
            emit(RelayMetricSample(RelayMetric.OUTBOX_MONITOR_ERROR, 1.0))
        }
    }
}

internal fun relayMetricsSnapshot(session: DSLContext, effectiveBackendLimit: Int): RelayMetricsSnapshot {
    // Query aggregate columns only. Count both PENDING and FAILED without
    // materializing payload, tenant ID, business ID or exception text.
    val failed = DSL.count().filterWhere(OUTBOX.STATUS.eq(OutboxStatus.FAILED.name))
    val oldest = DSL.min(OUTBOX.CREATED_AT).filterWhere(OUTBOX.STATUS.eq(OutboxStatus.PENDING.name))
    val aggregates = session.select(failed, oldest).from(OUTBOX)
        .where(OUTBOX.STATUS.`in`(OutboxStatus.FAILED.name, OutboxStatus.PENDING.name))
        .fetchSingle()
    // Current database backend connections (including this monitoring read).
    // Not Supavisor client connections; that limit is a distinct staging/dashboard gate.
    val connections = session.fetchSingle(
        "select count(*) as connection_count from pg_stat_activity " +
            "where datname = current_database() and backend_type = 'client backend'"
    ).get("connection_count", Long::class.javaObjectType)
        ?: error("Missing connection count")
    return RelayMetricsSnapshot(
        failed = aggregates.value1() ?: error("Missing failed count"),
        oldestPending = aggregates.value2()?.toInstant(),
        backendConnections = connections,
        effectiveBackendLimit = effectiveBackendLimit,
    )
}

/** Fixed metadata only: nested SDK exceptions can include message bodies, URLs,
 * credentials or request attributes; never persist/print exception.message. */
internal fun safeRelayPublishFailure(error: Exception): String {
    val cause = (error as? java.util.concurrent.ExecutionException)?.cause ?: error
    return if (cause is com.google.api.gax.rpc.ApiException) {
        "ApiException:${cause.statusCode.code.name}"
    } else {
        cause.javaClass.simpleName.takeIf { it.matches(Regex("[A-Za-z_][A-Za-z0-9_]{0,79}")) }
            ?: "Exception"
    }
}
