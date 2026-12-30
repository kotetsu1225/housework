package com.task.infra.config

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RuntimeSettingsTest {
    private val secure = ConfigFactory.parseString(
        """
        database {
            jdbcUrl = "jdbc:postgresql://localhost:5432/housework"
            username = "test_owner"
            password = "test-owner-secret"
            app { username = "housework_app", password = "test-app-secret" }
        }
        jwt.secret = "test-jwt-signing-secret-not-for-production"
        webpush.vapid {
            publicKey = "test-public"
            privateKey = "test-private"
            subject = "mailto:example.test@example.org"
        }
        mail.provider = "logging"
        pubsub { enabled = true, projectId = "test-project" }
        """.trimIndent()
    )

    private fun parse(vararg settings: Pair<String, String>, config: Config = secure): RuntimeSettings {
        val env = mapOf(*settings)
        return RuntimeSettings.from(config) { env[it] }
    }

    private fun override(hocon: String) = ConfigFactory.parseString(hocon).withFallback(secure).resolve()

    @Test
    fun `unspecified mode permits only local legacy entrypoint`() {
        assertEquals(RuntimeMode.LEGACY, parse().mode)
        assertEquals(8080, parse().port)
        assertThrows(InvalidRuntimeConfiguration::class.java) { parse("K_SERVICE" to "api") }
        assertThrows(InvalidRuntimeConfiguration::class.java) { parse("RAILWAY_PROJECT_ID" to "project") }
        assertThrows(InvalidRuntimeConfiguration::class.java) {
            parse(config = override("""database.jdbcUrl = "jdbc:postgresql://remote.example:5432/db""""))
        }
    }

    @Test
    fun `managed HTTP services cannot opt into legacy loops`() {
        assertThrows(InvalidRuntimeConfiguration::class.java) {
            parse("APP_RUNTIME_MODE" to "legacy", "K_SERVICE" to "api")
        }
        assertTrue(parse("APP_RUNTIME_MODE" to "legacy").startsLegacyLoops)
        assertFalse(parse("APP_RUNTIME_MODE" to "api").startsLegacyLoops)
    }

    @Test
    fun `unknown blank or mismatched worker settings fail before startup`() {
        for (mode in listOf("", "API", "garbage")) {
            assertThrows(InvalidRuntimeConfiguration::class.java) { parse("APP_RUNTIME_MODE" to mode) }
        }
        for (state in listOf(emptyArray(), arrayOf("APP_WORKER_ROLE" to ""), arrayOf("APP_WORKER_ROLE" to "api"))) {
            assertThrows(InvalidRuntimeConfiguration::class.java) { parse("APP_RUNTIME_MODE" to "worker", *state) }
        }
        for (mode in listOf("legacy", "api", "migrate")) {
            assertThrows(InvalidRuntimeConfiguration::class.java) {
                parse("APP_RUNTIME_MODE" to mode, "APP_WORKER_ROLE" to "scheduler")
            }
        }
        assertEquals(WorkerRole.SCHEDULER, parse("APP_RUNTIME_MODE" to "worker", "APP_WORKER_ROLE" to "scheduler").workerRole)
        assertEquals(WorkerRole.RELAY, parse("APP_RUNTIME_MODE" to "worker", "APP_WORKER_ROLE" to "relay").workerRole)
        assertEquals(WorkerRole.EVENTS, parse("APP_RUNTIME_MODE" to "worker", "APP_WORKER_ROLE" to "events").workerRole)
    }

    @Test
    fun `PORT validates HTTP boundary and migration has no listening port`() {
        for (port in listOf("0", "-1", "65536", "oops")) {
            assertThrows(InvalidRuntimeConfiguration::class.java) { parse("APP_RUNTIME_MODE" to "api", "PORT" to port) }
        }
        assertEquals(1, parse("APP_RUNTIME_MODE" to "api", "PORT" to "1").port)
        assertEquals(65535, parse("APP_RUNTIME_MODE" to "api", "PORT" to "65535").port)
        assertNull(parse("APP_RUNTIME_MODE" to "migrate", "PORT" to "ignored").port)
    }

    @Test
    fun `new modes reject development DB passwords merged role and secret in URL`() {
        for (bad in listOf(
            """database.password = "housework_password"""",
            """database.app.password = "housework_app_password"""",
            """database.app.username = "test_owner"""",
            """database.app.password = "test-owner-secret"""",
            """database.jdbcUrl = "jdbc:postgresql://localhost:5432/db?password=private-example"""",
        )) {
            val error = assertThrows(InvalidRuntimeConfiguration::class.java) {
                parse("APP_RUNTIME_MODE" to "api", config = override(bad))
            }
            assertFalse(error.message.orEmpty().contains("private-example"))
        }
    }

    @Test
    fun `API and scheduler need operational credentials but relay events and migrate do not`() {
        val noJwt = override("""jwt.secret = "your-256-bit-secret-key-for-development"""")
        assertThrows(InvalidRuntimeConfiguration::class.java) {
            parse("APP_RUNTIME_MODE" to "api", config = override("""jwt.secret = "change-me""""))
        }
        assertThrows(InvalidRuntimeConfiguration::class.java) {
            parse("APP_RUNTIME_MODE" to "api", config = override("""jwt.secret = "short-test-key""""))
        }
        assertThrows(InvalidRuntimeConfiguration::class.java) { parse("APP_RUNTIME_MODE" to "api", config = noJwt) }
        assertEquals(WorkerRole.SCHEDULER, parse("APP_RUNTIME_MODE" to "worker", "APP_WORKER_ROLE" to "scheduler", config = noJwt).workerRole)
        val noVapid = override("""webpush.vapid.privateKey = "" """)
        assertThrows(InvalidRuntimeConfiguration::class.java) {
            parse("APP_RUNTIME_MODE" to "api", config = override("""webpush.vapid.privateKey = "change-me""""))
        }
        assertThrows(InvalidRuntimeConfiguration::class.java) {
            parse("APP_RUNTIME_MODE" to "worker", "APP_WORKER_ROLE" to "scheduler", config = noVapid)
        }
        assertThrows(InvalidRuntimeConfiguration::class.java) { parse("APP_RUNTIME_MODE" to "api", config = noVapid) }
        for (role in listOf("relay", "events")) {
            assertFalse(parse("APP_RUNTIME_MODE" to "worker", "APP_WORKER_ROLE" to role, config = noVapid).usesNotifications)
        }
        assertFalse(parse("APP_RUNTIME_MODE" to "migrate", config = noVapid).usesNotifications)
        assertThrows(InvalidRuntimeConfiguration::class.java) {
            parse("APP_RUNTIME_MODE" to "worker", "APP_WORKER_ROLE" to "relay", config = override("pubsub.enabled = false"))
        }
    }

    @Test
    fun `cloud runtime requires explicit mail provider and rejects legacy auth emulator and wrong job mode`() {
        assertThrows(InvalidRuntimeConfiguration::class.java) {
            parse("K_SERVICE" to "api", "APP_RUNTIME_MODE" to "api")
        }
        assertTrue(parse("K_SERVICE" to "api", "APP_RUNTIME_MODE" to "api", "MAIL_PROVIDER" to "logging").servesApi)
        for (credential in listOf("GOOGLE_CREDENTIALS_JSON", "GOOGLE_APPLICATION_CREDENTIALS")) {
            assertThrows(InvalidRuntimeConfiguration::class.java) {
                parse("K_SERVICE" to "relay", "APP_RUNTIME_MODE" to "worker", "APP_WORKER_ROLE" to "relay", credential to "dummy")
            }
        }
        assertThrows(InvalidRuntimeConfiguration::class.java) {
            parse("K_SERVICE" to "relay", "APP_RUNTIME_MODE" to "worker", "APP_WORKER_ROLE" to "relay",
                config = override("""pubsub.emulatorHost = "localhost:8085""""))
        }
        assertThrows(InvalidRuntimeConfiguration::class.java) {
            parse("CLOUD_RUN_JOB" to "migration", "APP_RUNTIME_MODE" to "worker", "APP_WORKER_ROLE" to "events")
        }
        assertThrows(InvalidRuntimeConfiguration::class.java) {
            parse("K_SERVICE" to "api", "APP_RUNTIME_MODE" to "migrate")
        }
        assertEquals(RuntimeMode.MIGRATE, parse("CLOUD_RUN_JOB" to "migration", "APP_RUNTIME_MODE" to "migrate").mode)
    }
}
