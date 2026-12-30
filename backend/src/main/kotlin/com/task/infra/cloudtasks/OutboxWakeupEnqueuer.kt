package com.task.infra.cloudtasks

import java.util.UUID

/** Commit 後だけ呼ぶ。失敗しても永続 outbox と次回 fallback が回収する。 */
interface OutboxWakeupEnqueuer {
    fun enqueue(eventId: UUID)
}

object NoopOutboxWakeupEnqueuer : OutboxWakeupEnqueuer {
    override fun enqueue(eventId: UUID) = Unit
}
