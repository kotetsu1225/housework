package com.task.infra.database

import com.task.infra.config.RuntimeMode
import com.task.infra.config.RuntimeSettings
import com.typesafe.config.ConfigFactory
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.DriverManager

/** Dedicated PostgreSQL 17 instance; never points to the shared local or production database. */
@Tag("integration")
class DatabaseRuntimeIntegrationTest {
    @Test
    fun `API rejects a pending schema without DDL then migration job applies and validates it`() {
        PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("runtime_test")
            .withUsername("runtime_owner")
            .withPassword("runtime-owner-test-password")
            .use { postgres ->
                postgres.start()
                val appPassword = "runtime-app-test-password"
                val dbConfig = ConfigFactory.parseMap(mapOf(
                    "driverClassName" to "org.postgresql.Driver",
                    "jdbcUrl" to postgres.jdbcUrl,
                    "username" to postgres.username,
                    "password" to postgres.password,
                    "maximumPoolSize" to 10,
                    "app.username" to "housework_app",
                    "app.password" to appPassword,
                    "app.maximumPoolSize" to 10,
                ))
                val migrationLocation = "filesystem:db/migration"
                Flyway.configure()
                    .dataSource(postgres.jdbcUrl, postgres.username, postgres.password)
                    .locations(migrationLocation)
                    .placeholders(mapOf("appRolePassword" to appPassword))
                    .target("19")
                    .load()
                    .migrate()

                fun schemaHistory(): List<String> =
                    DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
                        connection.createStatement().use { statement ->
                            statement.executeQuery("SELECT version FROM public.flyway_schema_history WHERE success ORDER BY installed_rank").use { result ->
                                buildList { while (result.next()) add(result.getString(1)) }
                            }
                        }
                    }

                fun tenantsExists(): Boolean =
                    DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
                        connection.createStatement().use { statement ->
                            statement.executeQuery("SELECT to_regclass('public.tenants') IS NOT NULL").use { result ->
                                check(result.next())
                                result.getBoolean(1)
                            }
                        }
                    }

                val before = schemaHistory()
                assertEquals("19", before.last())
                assertFalse(tenantsExists())

                val api = RuntimeSettings(RuntimeMode.API, null, 8080)
                DatabaseRuntime(api, dbConfig, migrationLocation,
                    poolFactory = { fail("Invalid schema must not allocate a pool") }).use { runtime ->
                    assertThrows(IllegalStateException::class.java) { runtime.start() }
                }
                assertEquals(before, schemaHistory())
                assertFalse(tenantsExists())

                // Dedicated Job applies all migrations in the release (not a hard-coded final version).
                DatabaseRuntime(RuntimeSettings(RuntimeMode.MIGRATE, null, null), dbConfig, migrationLocation,
                    poolFactory = { fail("Migration Job must not allocate a pool") }).use { runtime ->
                    runtime.migrateOnly()
                }
                assertTrue(tenantsExists())
                val after = schemaHistory()
                assertTrue(after.size > before.size)
                assertTrue("24" in after)

                // Validate-only startup now passes. Opening a service does not add a Flyway history entry.
                DatabaseRuntime(api, dbConfig, migrationLocation).use { runtime ->
                    runtime.start()
                    assertEquals("runtime_owner", runtime.ownerDataSource.connection.use { c ->
                        c.createStatement().use { s -> s.executeQuery("SELECT current_user").use { r -> check(r.next()); r.getString(1) } }
                    })
                    assertEquals("housework_app", runtime.appDataSource.connection.use { c ->
                        c.createStatement().use { s -> s.executeQuery("SELECT current_user").use { r -> check(r.next()); r.getString(1) } }
                    })
                    assertEquals(after, schemaHistory())
                }
                assertEquals(after, schemaHistory())
            }
    }
}
