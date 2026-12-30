package com.task.infra.database

import org.jooq.exception.DataAccessException
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException
import org.postgresql.util.ServerErrorMessage

/**
 * Test the SQL error classification at its boundary. Real unique constraints,
 * API 409 and registration rollback remain covered by integration tests.
 */
class EmailUniqueViolationTest {
    private val emailConstraints = setOf("members_email_key", "tenants_email_key")

    private fun violation(state: String, constraint: String?): DataAccessException {
        // PostgreSQL wire error fields: C=SQLSTATE, M=message, n=constraint.
        val fields = "SERROR\u0000C$state\u0000Mfixture error\u0000" +
            (if (constraint == null) "" else "n$constraint\u0000") + "\u0000"
        return DataAccessException("fixture DB error", PSQLException(ServerErrorMessage(fields)))
    }

    @Test
    fun `both email unique constraint errors are recognized through a nested cause`() {
        for (constraint in emailConstraints) {
            val wrapped = DataAccessException("outer error", violation("23505", constraint))
            assertTrue(wrapped.isUniqueViolationOf(emailConstraints))
        }
    }

    @Test
    fun `unrelated unique constraint or SQL state must not become an email conflict`() {
        assertFalse(violation("23505", "idx_members_tenant_name").isUniqueViolationOf(emailConstraints))
        assertFalse(violation("23503", "members_email_key").isUniqueViolationOf(emailConstraints))
    }

    @Test
    fun `missing PostgreSQL cause or constraint metadata is not an email conflict`() {
        assertFalse(DataAccessException("fixture plain error").isUniqueViolationOf(emailConstraints))
        assertFalse(violation("23505", null).isUniqueViolationOf(emailConstraints))
    }
}
