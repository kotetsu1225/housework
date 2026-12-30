package com.task.scheduler

import com.google.inject.Inject
import com.task.usecase.outbox.RelayOutboxEventsUseCase
import java.time.Clock
import java.util.UUID

/** Fast path eventId or fallback (empty body); never accepts tenantId from callers. */
class RelayJobDispatcher constructor(private val relay: RelayOutboxEventsUseCase, private val clock: Clock) {
    @Inject constructor(relay: RelayOutboxEventsUseCase) : this(relay, Clock.systemUTC())

    fun execute(eventId: UUID?): RelayOutboxEventsUseCase.Output =
        relay.execute(RelayOutboxEventsUseCase.Input(
            batchSize = if (eventId == null) 4 else 1,
            eventId = eventId,
            deadline = clock.instant().plusSeconds(45),
        ))
}
