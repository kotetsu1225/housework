package com.task.infra.notification

import com.google.inject.Singleton
import com.task.domain.tenant.TenantId
import com.task.infra.database.jooq.tables.references.MEMBERS
import com.task.infra.database.jooq.tables.references.PUSH_SUBSCRIPTIONS
import org.jooq.DSLContext
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Parameterized SQL for the new V25 table. No generated schema rewrite or owner connection.
 * PostgreSQL uses the same PK to atomically acquire/renew a lease on contention.
 * Plain-SQL jOOQ binds OffsetDateTime as varchar; explicit timestamptz casts preserve the offset.

 */
@Singleton
class PostgresNotificationDeliveryLedger : NotificationDeliveryLedger {
    private fun Instant.offset(): OffsetDateTime = atOffset(ZoneOffset.UTC)
    private fun NotificationDeliveryLedger.Key.args(): Array<Any> =
        arrayOf(tenantId.value, job, memberId.value, subscriptionId, "webpush", deliveryKey)

    override fun claim(
        key: NotificationDeliveryLedger.Key, token: UUID, now: Instant, session: DSLContext,
    ): NotificationDeliveryLedger.Claim {
        // RLS scopes visibility, but validate the relationship as well: an internal key may never
        // name another tenant's member or a subscription currently owned by another member.
        require(session.fetchExists(
            session.selectOne().from(PUSH_SUBSCRIPTIONS).join(MEMBERS)
                .on(MEMBERS.ID.eq(PUSH_SUBSCRIPTIONS.MEMBER_ID))
                .where(PUSH_SUBSCRIPTIONS.ID.eq(key.subscriptionId))
                .and(PUSH_SUBSCRIPTIONS.MEMBER_ID.eq(key.memberId.value))
                .and(PUSH_SUBSCRIPTIONS.TENANT_ID.eq(key.tenantId.value))
                .and(MEMBERS.TENANT_ID.eq(key.tenantId.value))
                .and(PUSH_SUBSCRIPTIONS.IS_ACTIVE.eq(true))
        )) { "Delivery recipient and active subscription do not match the tenant" }

        val acquired = session.execute(
            """
            INSERT INTO scheduled_notification_deliveries
                (tenant_id, job, recipient_member_id, subscription_id, channel, delivery_key,
                 state, lease_token, lease_until, created_at)
            VALUES (?, ?, ?, ?, ?, ?, 'IN_FLIGHT', ?, CAST(? AS timestamptz), CAST(? AS timestamptz))
            ON CONFLICT (tenant_id, job, recipient_member_id, subscription_id, channel, delivery_key)
            DO UPDATE SET lease_token = EXCLUDED.lease_token, lease_until = EXCLUDED.lease_until
            WHERE scheduled_notification_deliveries.state = 'IN_FLIGHT'
              AND scheduled_notification_deliveries.lease_until <= CAST(? AS timestamptz)
            """.trimIndent(),
            *key.args(), token, now.plusSeconds(200).offset(), now.offset(), now.offset(),
        )
        if (acquired == 1) return NotificationDeliveryLedger.Claim.ACQUIRED

        val state = session.fetchOne(
            "SELECT state FROM scheduled_notification_deliveries WHERE $KEY_WHERE", *key.args()
        )?.get(0, String::class.java)
        return when (state) {
            "SENT", "TERMINAL" -> NotificationDeliveryLedger.Claim.COMPLETE
            "IN_FLIGHT" -> NotificationDeliveryLedger.Claim.BUSY
            else -> error("Delivery claim is not visible within the tenant")
        }
    }

    override fun complete(
        key: NotificationDeliveryLedger.Key, token: UUID, terminal: Boolean, now: Instant, session: DSLContext,
    ) {
        check(session.execute(
            """
            UPDATE scheduled_notification_deliveries
            SET state = ?, sent_at = CAST(? AS timestamptz), lease_token = NULL, lease_until = NULL
            WHERE $KEY_WHERE AND state = 'IN_FLIGHT' AND lease_token = ?
            """.trimIndent(),
            if (terminal) "TERMINAL" else "SENT", now.offset(), *key.args(), token,
        ) == 1) { "Delivery claim expired or was replaced" }
    }

    override fun release(key: NotificationDeliveryLedger.Key, token: UUID, now: Instant, session: DSLContext) {
        session.execute(
            // Keep a durable pending record for monitoring/manual replay, available immediately.
            "UPDATE scheduled_notification_deliveries SET lease_until = CAST(? AS timestamptz) WHERE $KEY_WHERE AND state = 'IN_FLIGHT' AND lease_token = ?",
            now.offset(), *key.args(), token,
        )
    }

    override fun pruneCompletedBefore(tenant: TenantId, cutoff: Instant, session: DSLContext): Int =
        session.execute(
            """
            DELETE FROM scheduled_notification_deliveries
            WHERE tenant_id = ? AND created_at < CAST(? AS timestamptz) AND state IN ('SENT','TERMINAL')
            """.trimIndent(), tenant.value, cutoff.offset()
        )

    companion object {
        private const val KEY_WHERE =
            "tenant_id = ? AND job = ? AND recipient_member_id = ? AND subscription_id = ? AND channel = ? AND delivery_key = ?"
    }
}
