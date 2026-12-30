package com.task.infra.outbox

import com.google.inject.Singleton
import com.task.domain.tenant.TenantId
import com.task.infra.database.jooq.tables.CompletedDomainEvents.Companion.COMPLETED_DOMAIN_EVENTS
import org.jooq.DSLContext
import java.time.OffsetDateTime
import java.util.UUID

@Singleton
class CompletedDomainEventRepositoryImpl : CompletedDomainEventRepository {

    override fun claim(eventId: UUID, eventType: String, tenantId: TenantId, session: DSLContext): Boolean {
        // PostgreSQLの一意制約で同時配信を直列化する。先行transactionのrollback後は後続が予約できる。
        val inserted = session.insertInto(COMPLETED_DOMAIN_EVENTS)
            .set(COMPLETED_DOMAIN_EVENTS.EVENT_ID, eventId)
            .set(COMPLETED_DOMAIN_EVENTS.TENANT_ID, tenantId.value)
            .set(COMPLETED_DOMAIN_EVENTS.EVENT_TYPE, eventType)
            .set(COMPLETED_DOMAIN_EVENTS.PROCESSED_AT, OffsetDateTime.now())
            .onConflict(COMPLETED_DOMAIN_EVENTS.EVENT_ID)
            .doNothing()
            .execute()
        if (inserted == 1) return true

        // PKはtenant横断で一意。RLSで見えない衝突や異なるeventTypeをACKして消してはいけない。
        // READ COMMITTEDの次の文から先行transactionのcommit済み行を参照できる。
        check(session.fetchExists(
            session.selectFrom(COMPLETED_DOMAIN_EVENTS)
                .where(COMPLETED_DOMAIN_EVENTS.EVENT_ID.eq(eventId))
                .and(COMPLETED_DOMAIN_EVENTS.TENANT_ID.eq(tenantId.value))
                .and(COMPLETED_DOMAIN_EVENTS.EVENT_TYPE.eq(eventType))
        )) { "Event claim conflicts with the supplied tenant or event type" }
        return false
    }
}
