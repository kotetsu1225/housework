package com.task.infra.database

import com.task.infra.config.RuntimeMode
import com.task.infra.config.RuntimeSettings
import com.task.infra.config.WorkerRole
import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class DatabaseRuntimeTest {
    private val db: Config = ConfigFactory.parseString(
        """
        driverClassName = "org.postgresql.Driver"
        jdbcUrl = "jdbc:postgresql://localhost:5432/isolated-test"
        username = "owner-test"
        password = "test-owner-password"
        maximumPoolSize = 10
        app {
            username = "app-test"
            password = "test-app-password"
            maximumPoolSize = 10
        }
        """.trimIndent()
    )

    /** The zero-argument DataSource does not allocate a pool or open a connection. */
    private class RecordingPool : HikariDataSource() {
        var closeCount = 0
        override fun close() {
            closeCount++
            super.close()
        }
    }

    private class FakeSchema : SchemaOperations {
        var migrated = 0
        var validated = 0
        var shouldFail = false
        override fun migrateAndValidate() {
            if (shouldFail) error("migration failed")
            migrated++
        }
        override fun validate() {
            if (shouldFail) error("validation failed")
            validated++
        }
    }

    @Test
    fun `API validates only and uses distinct bounded owner and app pool configurations`() {
        val schema = FakeSchema()
        val configurations = mutableListOf<HikariConfig>()
        val pools = mutableListOf<RecordingPool>()
        val runtime = DatabaseRuntime(RuntimeSettings(RuntimeMode.API, null, 8080), db, schema = schema,
            poolFactory = { config ->
                configurations.add(config)
                RecordingPool().also { pools.add(it) }
            })
        runtime.start()
        assertEquals(0, schema.migrated)
        assertEquals(1, schema.validated)
        assertEquals(listOf("owner-test", "app-test"), configurations.map { it.username })
        assertEquals(listOf(1, 1), configurations.map { it.maximumPoolSize })
        assertTrue(configurations.all { it.minimumIdle == 0 && it.idleTimeout == 60_000L && it.connectionTimeout == 5_000L })
        assertSame(pools[0], runtime.ownerDataSource)
        assertSame(pools[1], runtime.appDataSource)
        runtime.close()
        runtime.close()
        assertTrue(pools.all { it.closeCount == 1 && it.isClosed })
        assertThrows(IllegalStateException::class.java) { runtime.ownerDataSource }
        assertThrows(IllegalStateException::class.java) { runtime.appDataSource }
    }

    @Test
    fun `all worker roles validate only and allocate at most one connection per pool`() {
        for (role in WorkerRole.entries) {
            val schema = FakeSchema()
            val sizes = mutableListOf<Int>()
            DatabaseRuntime(RuntimeSettings(RuntimeMode.WORKER, role, 8080), db, schema = schema,
                poolFactory = { config -> sizes.add(config.maximumPoolSize); RecordingPool() })
                .use { runtime ->
                    runtime.start()
                    assertEquals(0, schema.migrated)
                    assertEquals(1, schema.validated)
                    assertEquals(listOf(1, 1), sizes)
                }
        }
    }

    @Test
    fun `legacy keeps migrate-on-start and its existing pool sizes`() {
        val schema = FakeSchema()
        val sizes = mutableListOf<Int>()
        DatabaseRuntime(RuntimeSettings(RuntimeMode.LEGACY, null, 8080), db, schema = schema,
            poolFactory = { config -> sizes.add(config.maximumPoolSize); RecordingPool() })
            .use { runtime ->
                runtime.start()
                assertEquals(1, schema.migrated)
                assertEquals(0, schema.validated)
                assertEquals(listOf(10, 10), sizes)
            }
    }

    @Test
    fun `migration job never opens pools on success or failure`() {
        val schema = FakeSchema()
        val runtime = DatabaseRuntime(RuntimeSettings(RuntimeMode.MIGRATE, null, null), db, schema = schema,
            poolFactory = { fail<HikariDataSource>("Migration Job must not create a pool") })
        runtime.migrateOnly()
        assertEquals(1, schema.migrated)
        schema.shouldFail = true
        assertThrows(IllegalStateException::class.java) { runtime.migrateOnly() }
        assertThrows(IllegalStateException::class.java) { runtime.start() }
        assertThrows(IllegalStateException::class.java) { runtime.appDataSource }
    }

    @Test
    fun `schema validation failure allocates no connections and second pool failure closes the first`() {
        val invalid = FakeSchema().apply { shouldFail = true }
        val runtime = DatabaseRuntime(RuntimeSettings(RuntimeMode.API, null, 8080), db, schema = invalid,
            poolFactory = { fail<HikariDataSource>("Invalid schema must not create a pool") })
        assertThrows(IllegalStateException::class.java) { runtime.start() }

        val ownerPool = RecordingPool()
        val partial = DatabaseRuntime(RuntimeSettings(RuntimeMode.API, null, 8080), db, schema = FakeSchema(),
            poolFactory = { config ->
                if (config.username == "owner-test") ownerPool else error("cannot connect as app")
            })
        assertThrows(IllegalStateException::class.java) { partial.start() }
        assertEquals(1, ownerPool.closeCount)
        assertThrows(IllegalStateException::class.java) { partial.ownerDataSource }
    }

    @Test
    fun `explicit API app cap up to three remains possible but measured default is one`() {
        for (chosen in listOf(1, 2, 3)) {
            val explicit = ConfigFactory.parseString("runtime.appMaximumPoolSize = $chosen").withFallback(db).resolve()
            val sizes = mutableListOf<Int>()
            DatabaseRuntime(RuntimeSettings(RuntimeMode.API, null, 8080), explicit, schema = FakeSchema(),
                poolFactory = { config -> sizes.add(config.maximumPoolSize); RecordingPool() })
                .use { runtime ->
                    runtime.start()
                    assertEquals(listOf(1, chosen), sizes)
                }
        }
    }

    @Test
    fun `invalid API and worker pool overrides are rejected before any pool creation`() {
        for ((mode, role, override) in listOf(
            Triple(RuntimeMode.API, null, "runtime.ownerMaximumPoolSize = 2"),
            Triple(RuntimeMode.API, null, "runtime.appMaximumPoolSize = 4"),
            Triple(RuntimeMode.API, null, "runtime.appMaximumPoolSize = 0"),
            Triple(RuntimeMode.WORKER, WorkerRole.RELAY, "runtime.appMaximumPoolSize = 2"),
        )) {
            val over = ConfigFactory.parseString(override).withFallback(db).resolve()
            val runtime = DatabaseRuntime(RuntimeSettings(mode, role, 8080), over, schema = FakeSchema(),
                poolFactory = { fail<HikariDataSource>("Oversized pool must not be created") })
            assertThrows(IllegalArgumentException::class.java) { runtime.start() }
        }
    }
}
