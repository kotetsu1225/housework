package com.task.infra.notification

import com.task.domain.member.MemberId
import com.task.infra.database.jooq.tables.references.MEMBERS
import com.task.infra.pushSubscription.PushSubscription
import com.task.infra.pushSubscription.PushSubscriptionRepositoryImpl
import com.task.support.PostgresTestDatabase
import com.task.support.TestFixtures
import org.jooq.exception.DataAccessException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.Duration
import java.util.UUID

@Tag("integration")
class NotificationDeliveryLedgerIntegrationTest {
    private val ledger = PostgresNotificationDeliveryLedger()
    private val now = Instant.parse("2027-01-01T00:00:00Z")

    private val subscriptions = PushSubscriptionRepositoryImpl()
    private fun subscribe(family: TestFixtures.TenantWithMember): PushSubscription {
        val sub = PushSubscription(UUID.randomUUID(), family.tenantId, family.memberId,
            "https://example.com/${UUID.randomUUID()}", "p256dh", "auth", null, null, true)
        return PostgresTestDatabase.inTenantTransaction(family.tenantId) { subscriptions.save(sub, it) }
    }

    @AfterEach fun cleanup() { PostgresTestDatabase.truncateAll() }

    @Test
    fun `lease中は重複送信せず期限切れを再取得し旧tokenを拒否する`() {
        val family = TestFixtures.createTenantWithMember(PostgresTestDatabase.ownerDsl(), "家", "太郎", "lease@example.com")
        val key = NotificationDeliveryLedger.Key(family.tenantId, "reminder", family.memberId, subscribe(family).id, "item")
        val tokenA = UUID.randomUUID()
        val tokenB = UUID.randomUUID()
        val later = now.plusSeconds(201)
        fun claim(token: UUID, whenAt: Instant) = PostgresTestDatabase.inTenantTransaction(family.tenantId) {
            ledger.claim(key, token, whenAt, it)
        }
        assertEquals(NotificationDeliveryLedger.Claim.ACQUIRED, claim(tokenA, now))
        assertEquals(NotificationDeliveryLedger.Claim.BUSY, claim(tokenB, now.plusSeconds(199)))
        assertEquals(NotificationDeliveryLedger.Claim.ACQUIRED, claim(tokenB, later))
        assertThrows(IllegalStateException::class.java) {
            PostgresTestDatabase.inTenantTransaction(family.tenantId) { ledger.complete(key, tokenA, false, later, it) }
        }
        PostgresTestDatabase.inTenantTransaction(family.tenantId) { ledger.release(key, tokenA, later, it) }
        assertEquals(NotificationDeliveryLedger.Claim.BUSY, claim(tokenA, later))
        PostgresTestDatabase.inTenantTransaction(family.tenantId) { ledger.complete(key, tokenB, false, later, it) }
        assertEquals(NotificationDeliveryLedger.Claim.COMPLETE, claim(tokenA, later.plusSeconds(1)))
    }

    @Test
    fun `他tenantのledgerを参照書込できず同じ端末以外の別キーは独立して取得できる`() {
        val owner = PostgresTestDatabase.ownerDsl()
        val a = TestFixtures.createTenantWithMember(owner, "A家", "太郎", "ledger-a@example.com")
        val b = TestFixtures.createTenantWithMember(owner, "B家", "次郎", "ledger-b@example.com")
        val subscription = subscribe(a)
        val key = NotificationDeliveryLedger.Key(a.tenantId, "daily-incomplete", a.memberId, subscription.id, "2027-01-01")
        val token = UUID.randomUUID()
        assertEquals(NotificationDeliveryLedger.Claim.ACQUIRED, PostgresTestDatabase.inTenantTransaction(a.tenantId) {
            ledger.claim(key, token, now, it)
        })
        assertEquals(0, PostgresTestDatabase.inTenantTransaction(b.tenantId) {
            it.fetchOne("select count(*) from scheduled_notification_deliveries")!!.get(0, Int::class.java)
        })
        assertThrows(IllegalArgumentException::class.java) {
            PostgresTestDatabase.inTenantTransaction(b.tenantId) { ledger.claim(key, UUID.randomUUID(), now, it) }
        }
        // Direct SQL proves RLS separately from the source check (new unique key, valid CHECK fields).
        assertThrows(DataAccessException::class.java) {
            PostgresTestDatabase.inTenantTransaction(b.tenantId) {
                it.execute("""
                    INSERT INTO scheduled_notification_deliveries(tenant_id,job,recipient_member_id,subscription_id,
                        channel,delivery_key,state,lease_token,lease_until)
                    VALUES (?, 'daily-incomplete', ?, ?, 'webpush', 'other', 'IN_FLIGHT', ?, CURRENT_TIMESTAMP)
                """.trimIndent(), a.tenantId.value, a.memberId.value, subscription.id, UUID.randomUUID())
            }
        }
        val otherSubscription = subscribe(a)
        assertEquals(NotificationDeliveryLedger.Claim.ACQUIRED, PostgresTestDatabase.inTenantTransaction(a.tenantId) {
            ledger.claim(key.copy(subscriptionId = otherSubscription.id), UUID.randomUUID(), now, it)
        })
        assertEquals(NotificationDeliveryLedger.Claim.ACQUIRED, PostgresTestDatabase.inTenantTransaction(a.tenantId) {
            ledger.claim(key.copy(job = "tomorrow"), UUID.randomUUID(), now, it)
        })
        // Forged member or subscription relationships must fail even within a visible tenant.
        assertThrows(IllegalArgumentException::class.java) {
            PostgresTestDatabase.inTenantTransaction(a.tenantId) {
                ledger.claim(key.copy(memberId = b.memberId), UUID.randomUUID(), now, it)
            }
        }
        // A real re-assignment of the same endpoint is a different recipient.
        val newMember = MemberId.generate()
        owner.insertInto(MEMBERS).set(MEMBERS.ID, newMember.value)
            .set(MEMBERS.TENANT_ID, a.tenantId.value).set(MEMBERS.NAME, "new recipient")
            .set(MEMBERS.ROLE, "FATHER").set(MEMBERS.PASSWORD_HASH, "dummy-password-hash")
            .set(MEMBERS.EMAIL, "new-ledger-member@example.com").execute()
        PostgresTestDatabase.inTenantTransaction(a.tenantId) { subscriptions.save(subscription.copy(memberId = newMember), it) }
        assertEquals(NotificationDeliveryLedger.Claim.ACQUIRED, PostgresTestDatabase.inTenantTransaction(a.tenantId) {
            ledger.claim(key.copy(memberId = newMember), UUID.randomUUID(), now, it)
        })
        assertThrows(IllegalArgumentException::class.java) {
            PostgresTestDatabase.inTenantTransaction(a.tenantId) { ledger.claim(key, UUID.randomUUID(), now, it) }
        }
    }

    @Test
    fun `保持期間より古い完了だけ削除し失敗解決待ちのleaseを捨てない`() {
        val family = TestFixtures.createTenantWithMember(PostgresTestDatabase.ownerDsl(), "家", "太郎", "ledger-retention@example.com")
        val key = NotificationDeliveryLedger.Key(family.tenantId, "tomorrow", family.memberId, subscribe(family).id, "old")
        val old = now.minus(Duration.ofDays(32))
        val token = UUID.randomUUID()
        PostgresTestDatabase.inTenantTransaction(family.tenantId) {
            ledger.claim(key, token, old, it)
            ledger.complete(key, token, false, old, it)
            ledger.claim(key.copy(deliveryKey = "pending-old"), token, old, it)
            ledger.claim(key.copy(deliveryKey = "new"), token, now, it)
            ledger.complete(key.copy(deliveryKey = "new"), token, true, now, it)
            assertEquals(1, ledger.pruneCompletedBefore(family.tenantId, now.minus(Duration.ofDays(31)), it))
            assertEquals(setOf("pending-old", "new"),
                it.fetch("SELECT delivery_key FROM scheduled_notification_deliveries")
                    .map { row -> row.get(0, String::class.java) }.toSet())
        }
    }
}
