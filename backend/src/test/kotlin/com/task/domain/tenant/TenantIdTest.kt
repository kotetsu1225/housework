package com.task.domain.tenant

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class TenantIdTest {
    @Test
    fun `UUID string round trips without altering tenant identity`() {
        val uuid = UUID.fromString("12345678-1234-4321-8765-123456789abc")
        assertEquals(uuid, TenantId.from(uuid.toString()).value)
        assertEquals(TenantId(uuid), TenantId.from(uuid.toString()))
    }

    @Test
    fun `generated IDs are independent and round trip`() {
        val first = TenantId.generate()
        val second = TenantId.generate()
        assertNotEquals(first, second)
        assertEquals(first, TenantId.from(first.value.toString()))
    }

    @Test
    fun `invalid and empty values are rejected`() {
        assertThrows(IllegalArgumentException::class.java) { TenantId.from("not-a-uuid") }
        assertThrows(IllegalArgumentException::class.java) { TenantId.from("") }
    }
}
