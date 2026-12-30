package com.task.infra.outbox

import com.task.domain.tenant.TenantId
import org.jooq.DSLContext
import java.util.UUID

interface OutboxRepository {
    fun save(record: OutboxRecord, session: DSLContext): OutboxRecord
    fun findPending(session: DSLContext, limit: Int = 100): List<OutboxRecord>

    /**
     * `PENDING`行を`created_at`昇順で`FOR UPDATE SKIP LOCKED`付きで取得する(issue #72)。
     * リレーを複数プロセス同時に動かしても、他プロセスが既に掴んでいる行はスキップされるため
     * 同じ行を二重にpublishしない。呼び出し側は必ずトランザクション内([session]がトランザクション中の
     * `DSLContext`であること)で呼び、行のロックが取得中の処理の間だけ保持されるようにすること。
     */
    fun findPendingForUpdateSkipLocked(session: DSLContext, limit: Int = 100): List<OutboxRecord>

    /**
     * 受信したイベントのtenant、集約、payloadが永続化済みのoutbox行と一致するか。
     * tenant transactionの通常SELECTで確認し、リレーが保持する行ロックを取得しない。
     * PENDING/PUBLISHED/PROCESSED/FAILEDいずれも再送され得るのでstatusでは絞らない。
     */
    fun matchesSource(
        tenantId: TenantId,
        eventType: String,
        aggregateType: String,
        aggregateId: UUID,
        payload: String,
        session: DSLContext,
    ): Boolean

    /** Business eventId is stored inside payload; it is NOT outbox.id. Owner-only relay read. */
    fun findByBusinessEventId(eventId: UUID, session: DSLContext): List<OutboxRecord>

    /** Attempt to lock only this row if still PENDING. Null means contention or state changed. */
    fun findPendingByIdForUpdateSkipLocked(id: UUID, session: DSLContext): OutboxRecord?

    fun update(record: OutboxRecord, session: DSLContext): OutboxRecord
    fun findById(id: UUID, session: DSLContext): OutboxRecord?
}
