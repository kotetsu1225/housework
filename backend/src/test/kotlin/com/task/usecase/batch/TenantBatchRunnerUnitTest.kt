package com.task.usecase.batch

import com.task.domain.tenant.TenantId
import com.task.domain.tenant.TenantRepository
import com.task.infra.database.DatabaseWithoutRLS
import io.mockk.every
import io.mockk.mockk
import org.jooq.DSLContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * The unit test checks result semantics with a fake enumeration boundary;
 * the existing TenantBatchRunnerTest covers real PostgreSQL enumeration/RLS.
 */
class TenantBatchRunnerUnitTest {
    private val database: DatabaseWithoutRLS = mockk()
    private val repository: TenantRepository = mockk()
    private val session: DSLContext = mockk()
    private val runner = TenantBatchRunner(database, repository)

    private fun givenActiveTenants(tenants: List<TenantId>) {
        every { database.withSession<List<TenantId>>(any()) } answers {
            firstArg<(DSLContext) -> List<TenantId>>().invoke(session)
        }
        every { repository.findAllActiveIds(session) } returns tenants
    }

    @Test
    fun `empty tenant list returns an empty successful summary`() {
        givenActiveTenants(emptyList())
        val summary = runner.forEachActiveTenant("fixture") { _: TenantId ->
            error("No tenant exists, so no work should run")
        }
        assertEquals(emptyMap<TenantId, Result<Nothing>>(), summary.results)
        assertEquals(0, summary.successCount)
        assertEquals(0, summary.failureCount)
    }

    @Test
    fun `one failure preserves preceding and following successful results`() {
        val first = TenantId.generate()
        val failed = TenantId.generate()
        val last = TenantId.generate()
        givenActiveTenants(listOf(first, failed, last))
        val exception = IllegalStateException("fixture tenant failed")

        val summary = runner.forEachActiveTenant("fixture") { tenant ->
            if (tenant == failed) throw exception
            tenant.value.toString()
        }

        assertEquals(2, summary.successCount)
        assertEquals(1, summary.failureCount)
        assertEquals(first.value.toString(), summary.results.getValue(first).getOrThrow())
        assertSame(exception, summary.results.getValue(failed).exceptionOrNull())
        assertEquals(last.value.toString(), summary.results.getValue(last).getOrThrow())
    }

    @Test
    fun `enumeration failure is propagated and no misleading zero-work summary is returned`() {
        val exception = IllegalStateException("fixture enumeration failed")
        every { database.withSession<List<TenantId>>(any()) } throws exception

        val observed = assertThrows(IllegalStateException::class.java) {
            runner.forEachActiveTenant("fixture") { _: TenantId -> error("Enumeration failed") }
        }
        assertSame(exception, observed)
    }
}
