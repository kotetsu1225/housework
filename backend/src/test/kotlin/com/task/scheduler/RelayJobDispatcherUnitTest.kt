package com.task.scheduler

import com.task.usecase.outbox.RelayOutboxEventsUseCase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class RelayJobDispatcherUnitTest {
    @Test
    fun `worker fast path対象は業務eventId1件、fallbackは4件と45秒期限`() {
        val recorded = mutableListOf<RelayOutboxEventsUseCase.Input>()
        val relay = object : RelayOutboxEventsUseCase {
            override fun execute(input: RelayOutboxEventsUseCase.Input): RelayOutboxEventsUseCase.Output {
                recorded.add(input)
                return RelayOutboxEventsUseCase.Output(0, 0)
            }
        }
        val now = Instant.parse("2027-01-01T00:00:00Z")
        val dispatcher = RelayJobDispatcher(relay, Clock.fixed(now, ZoneOffset.UTC))
        val eventId = UUID.randomUUID()
        assertEquals(RelayOutboxEventsUseCase.Output(0, 0), dispatcher.execute(eventId))
        assertEquals(RelayOutboxEventsUseCase.Output(0, 0), dispatcher.execute(null))
        assertEquals(listOf(
            RelayOutboxEventsUseCase.Input(1, eventId, now.plusSeconds(45)),
            RelayOutboxEventsUseCase.Input(4, null, now.plusSeconds(45)),
        ), recorded)
    }
}
