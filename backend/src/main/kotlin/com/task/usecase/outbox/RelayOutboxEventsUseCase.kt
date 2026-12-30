package com.task.usecase.outbox

import java.time.Instant
import java.util.UUID

interface RelayOutboxEventsUseCase {
    data class Input(
        val batchSize: Int = 100,
        val eventId: UUID? = null, // Cloud Tasks fast path: business UUID, never the outbox row PK.
        val deadline: Instant? = null, // Legacy mode retains the original unbounded scheduling contract.
    )

    data class Output(
        val publishedCount: Int,
        val failedCount: Int,
        val deferredCount: Int = 0,
    )

    fun execute(input: Input = Input()): Output
}
