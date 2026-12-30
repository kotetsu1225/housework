package com.task.infra.outbox

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant

class RelayMetricsUnitTest {
    private val now = Instant.parse("2027-01-01T00:00:00Z")
    private val samples = mutableListOf<RelayMetricSample>()
    private val reporter = RelayMetricReporter { samples += it }

    @Test
    fun `healthy empty outbox does not produce false failure or overdue signal`() {
        reporter.fallback({ now }) { RelayMetricsSnapshot(0, null, 1, 10) }
        assertEquals(listOf(
            RelayMetricSample(RelayMetric.OUTBOX_FAILED, 0.0),
            RelayMetricSample(RelayMetric.OUTBOX_PENDING_OLDEST_SECONDS, 0.0),
            RelayMetricSample(RelayMetric.DB_CONNECTION_UTILIZATION_RATIO, 0.1),
        ), samples)
    }

    @Test
    fun `existing failed row and overdue pending age are not hidden by a successful relay batch`() {
        reporter.fallback({ now }) { RelayMetricsSnapshot(2, now.minusSeconds(301), 8, 10) }
        assertEquals(listOf(
            RelayMetricSample(RelayMetric.OUTBOX_FAILED, 2.0),
            RelayMetricSample(RelayMetric.OUTBOX_PENDING_OLDEST_SECONDS, 301.0),
            RelayMetricSample(RelayMetric.DB_CONNECTION_UTILIZATION_RATIO, 0.8),
        ), samples)
        assertEquals("""{"metric":"outbox_pending_oldest_seconds","value":301.0}""", samples[1].json())
    }

    @Test
    fun `monitor query failure reports error only and never zero counts or sensitive exception text`() {
        reporter.fallback({ now }) { error("secret synthetic value") }
        assertEquals(listOf(RelayMetricSample(RelayMetric.OUTBOX_MONITOR_ERROR, 1.0)), samples)
        assertEquals("""{"metric":"outbox_monitor_error","value":1.0}""", samples.single().json())
    }

    @Test
    fun `invalid limit and future clock are failures not healthy zero`() {
        reporter.fallback({ now }) { RelayMetricsSnapshot(0, null, 0, 0) }
        reporter.fallback({ now }) { RelayMetricsSnapshot(0, now.plusSeconds(1), 1, 10) }
        assertEquals(List(2) { RelayMetricSample(RelayMetric.OUTBOX_MONITOR_ERROR, 1.0) }, samples)
    }

    @Test
    fun `nested publish diagnostics preserve exception type and never the message or credentials`() {
        val hidden = "apiKey=SECRET synthetic payload"
        assertEquals("TimeoutException", safeRelayPublishFailure(java.util.concurrent.TimeoutException(hidden)))
        assertEquals("IllegalArgumentException", safeRelayPublishFailure(
            java.util.concurrent.ExecutionException(IllegalArgumentException(hidden))))
        assertEquals("Exception", safeRelayPublishFailure(object : Exception(hidden) {}))
    }

    @Test
    fun `sample clock is read after query to avoid false future timestamp during concurrent insert`() {
        var queryFinished = false
        reporter.fallback({
            check(queryFinished)
            now.plusSeconds(2)
        }) {
            queryFinished = true
            RelayMetricsSnapshot(0, now.plusSeconds(1), 1, 10)
        }
        assertEquals(RelayMetricSample(RelayMetric.OUTBOX_PENDING_OLDEST_SECONDS, 1.0), samples[1])
    }

    @Test
    fun `committed publication latency produces one numerical observation per committed row`() {
        reporter.committed(listOf(now.minusMillis(1250), now.minusSeconds(15)), now)
        assertEquals(listOf(
            RelayMetricSample(RelayMetric.OUTBOX_PUBLISH_LATENCY_SECONDS, 1.25),
            RelayMetricSample(RelayMetric.OUTBOX_PUBLISH_LATENCY_SECONDS, 15.0),
        ), samples)
    }
}
