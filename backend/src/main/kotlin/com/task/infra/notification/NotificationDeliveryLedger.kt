package com.task.infra.notification

import com.google.inject.ImplementedBy
import com.task.domain.member.MemberId
import com.task.domain.tenant.TenantId
import org.jooq.DSLContext
import java.time.Instant
import java.util.UUID

@ImplementedBy(PostgresNotificationDeliveryLedger::class)
interface NotificationDeliveryLedger {
    data class Key(
        val tenantId: TenantId, val job: String, val memberId: MemberId,
        val subscriptionId: UUID, val deliveryKey: String,
    )

    enum class Claim { ACQUIRED, COMPLETE, BUSY }
    /** A transaction commits the lease before any network send; another worker skips completed items. */
    fun claim(key: Key, token: UUID, now: Instant, session: DSLContext): Claim
    fun complete(key: Key, token: UUID, terminal: Boolean, now: Instant, session: DSLContext)
    /** Only release our own lease: a late worker must not clear a newer owner's claim. */
    fun release(key: Key, token: UUID, now: Instant, session: DSLContext)
    fun pruneCompletedBefore(tenant: TenantId, cutoff: Instant, session: DSLContext): Int
}
