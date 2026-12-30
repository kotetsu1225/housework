package com.task.infra.outbox

import com.task.domain.tenant.TenantId
import org.jooq.DSLContext
import java.util.UUID

interface CompletedDomainEventRepository {
    /**
     * event_idのグローバルPKを使い、処理開始前に同一tenant transaction内で予約する。
     * trueならこのtransactionが処理する。falseなら同じtenant・eventTypeで完了済み。
     * 処理失敗時は予約もrollbackすること。別tenant/typeとの衝突は成功とみなさない。
     */
    fun claim(eventId: UUID, eventType: String, tenantId: TenantId, session: DSLContext): Boolean
}
