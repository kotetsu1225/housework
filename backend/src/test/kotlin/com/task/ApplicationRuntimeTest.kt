package com.task

import com.task.infra.config.RuntimeMode
import com.task.infra.config.RuntimeSettings
import com.task.infra.config.WorkerRole
import com.task.infra.security.JwtConfig
import com.task.presentation.WorkerEndpoint
import com.task.presentation.WorkerHandler
import com.task.presentation.unavailableWorkerHandler
import io.ktor.client.request.get
import io.ktor.client.request.options
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.routing.routing
import io.ktor.server.routing.get
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ApplicationRuntimeTest {
    private val jwt = JwtConfig("test-secret", "issuer", "audience", "realm", 1000)
    private class Counters {
        var dbStart = 0
        var dbClose = 0
        var legacyStart = 0
        var legacyClose = 0
        var relayPrepare = 0
        var relayClose = 0
        var jwtRead = 0
    }

    private fun components(counts: Counters, handler: WorkerHandler = unavailableWorkerHandler) =
        HttpRuntimeComponents(
            initializeDatabase = { counts.dbStart++ },
            closeDatabase = { counts.dbClose++ },
            installDependencies = {},
            jwtConfig = { counts.jwtRead++; jwt },
            startLegacy = { cleanup -> counts.legacyStart++; cleanup.add { counts.legacyClose++ } },
            prepareRelayShutdown = { cleanup -> counts.relayPrepare++; cleanup.add { counts.relayClose++ } },
            workerHandler = handler,
        )

    @Test
    fun `legacy starts the existing background path and stops it then the database`() {
        val counts = Counters()
        testApplication {
            environment { config = MapApplicationConfig() }
            application { startHttpRuntime(RuntimeSettings(RuntimeMode.LEGACY, null, 8080), components(counts)) }
            assertEquals(HttpStatusCode.OK, client.get("/health").status)
            assertEquals(1, counts.legacyStart)
            assertEquals(1, counts.jwtRead)
            assertEquals(1, counts.dbStart)
            assertEquals(HttpStatusCode.NotFound, client.post(WorkerEndpoint.OUTBOX_RELAY.path).status)
        }
        assertEquals(1, counts.legacyClose)
        assertEquals(1, counts.dbClose)
    }

    @Test
    fun `API is JWT protected and has no internal worker routes or loops`() {
        val counts = Counters()
        testApplication {
            environment { config = MapApplicationConfig() }
            application { startHttpRuntime(RuntimeSettings(RuntimeMode.API, null, 8080), components(counts)) }
            assertEquals(HttpStatusCode.OK, client.get("/health").status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/member").status)
            for (endpoint in WorkerEndpoint.entries) {
                assertEquals(HttpStatusCode.NotFound, client.post(endpoint.path).status, endpoint.path)
            }
            assertEquals(0, counts.legacyStart)
            assertEquals(0, counts.relayPrepare)
        }
        assertEquals(1, counts.dbClose)
        assertEquals(1, counts.jwtRead)
        assertEquals(0, counts.legacyClose)
    }

    @Test
    fun `public API never caches even auth failure missing path conflict or CORS preflight`() = testApplication {
        environment { config = MapApplicationConfig() }
        application {
            startHttpRuntime(RuntimeSettings(RuntimeMode.API, null, 8080), components(Counters()))
            routing {
                get("/api/cache-contract-ok") { call.respond(HttpStatusCode.OK) }
                get("/api/cache-contract-conflict") { call.respond(HttpStatusCode.Conflict) }
            }
        }
        val expected = "private, no-store"
        val responses = listOf(
            client.get("/api/member") to HttpStatusCode.Unauthorized,
            client.get("/api/internal") to HttpStatusCode.NotFound,
            client.get("/api") to HttpStatusCode.NotFound,
            client.get("/api/cache-contract-ok") to HttpStatusCode.OK,
            client.get("/api/cache-contract-conflict") to HttpStatusCode.Conflict,
        )
        for ((response, status) in responses) {
            assertEquals(status, response.status)
            assertEquals(expected, response.headers[HttpHeaders.CacheControl])
        }
        val preflight = client.options("/api/member") {
            header(HttpHeaders.Origin, "http://localhost:3000")
            header(HttpHeaders.AccessControlRequestMethod, "GET")
            header(HttpHeaders.AccessControlRequestHeaders, "Authorization, Content-Type")
        }
        assertEquals(HttpStatusCode.OK, preflight.status)
        assertEquals(expected, preflight.headers[HttpHeaders.CacheControl])
        assertEquals("http://localhost:3000", preflight.headers[HttpHeaders.AccessControlAllowOrigin])
        val invalidOrigin = client.options("/api/member") {
            header(HttpHeaders.Origin, "https://untrusted.invalid")
            header(HttpHeaders.AccessControlRequestMethod, "GET")
        }
        assertEquals(HttpStatusCode.Forbidden, invalidOrigin.status)
        assertEquals(expected, invalidOrigin.headers[HttpHeaders.CacheControl])
        assertNull(invalidOrigin.headers[HttpHeaders.AccessControlAllowOrigin])
        assertEquals(expected, client.get("/health").headers[HttpHeaders.CacheControl])
        assertEquals(expected, client.get("/apiary").headers[HttpHeaders.CacheControl])
    }

    @Test
    fun `each worker registers only its allowed HTTP paths and no customer API or loops`() {
        for (role in WorkerRole.entries) {
            val counts = Counters()
            val received = mutableListOf<WorkerEndpoint>()
            val handler: WorkerHandler = { endpoint, call ->
                received.add(endpoint)
                call.respond(HttpStatusCode.Accepted)
            }
            testApplication {
                environment { config = MapApplicationConfig() }
                application { startHttpRuntime(RuntimeSettings(RuntimeMode.WORKER, role, 8080), components(counts, handler)) }
                assertEquals(HttpStatusCode.OK, client.get("/health").status)
                val missingApi = client.get("/api/member")
                assertEquals(HttpStatusCode.NotFound, missingApi.status)
                assertNull(missingApi.headers[HttpHeaders.CacheControl])
                assertEquals(HttpStatusCode.NotFound, client.post("/api/auth/login").status)
                for (endpoint in WorkerEndpoint.entries) {
                    val expected = if (endpoint.role == role) HttpStatusCode.Accepted else HttpStatusCode.NotFound
                    assertEquals(expected, client.post(endpoint.path).status, endpoint.path)
                }
                assertEquals(HttpStatusCode.NotFound, client.post("/internal/jobs/unknown").status)
                assertEquals(0, counts.legacyStart)
                assertEquals(0, counts.jwtRead)
            }
            assertEquals(WorkerEndpoint.entries.filter { it.role == role }, received)
            assertEquals(1, counts.dbClose)
            assertEquals(if (role == WorkerRole.RELAY) 1 else 0, counts.relayPrepare)
            assertEquals(if (role == WorkerRole.RELAY) 1 else 0, counts.relayClose)
        }
    }

    @Test
    fun `missing worker adapters are explicitly unavailable never incorrectly ACKed`() = testApplication {
        environment { config = MapApplicationConfig() }
        application { startHttpRuntime(RuntimeSettings(RuntimeMode.WORKER, WorkerRole.EVENTS, 8080), components(Counters())) }
        assertEquals(HttpStatusCode.ServiceUnavailable, client.post(WorkerEndpoint.PUBSUB_EVENTS.path).status)
    }

    @Test
    fun `migrate entrypoint never builds HTTP and failures propagate for nonzero process exit`() {
        val runtime = RuntimeSettings(RuntimeMode.MIGRATE, null, null)
        var migrated = 0
        var port: Int? = null
        runEntrypoint(runtime, migrate = { migrated++ }, serve = { port = it })
        assertEquals(1, migrated)
        assertNull(port)
        assertThrows(IllegalStateException::class.java) {
            runEntrypoint(runtime, migrate = { error("migration failed") }, serve = { port = it })
        }
        assertNull(port)
        runEntrypoint(RuntimeSettings(RuntimeMode.API, null, 8099), migrate = { fail<Unit>("Unexpected migration") }, serve = { port = it })
        assertEquals(8099, port)
    }

    @Test
    fun `cleanup unwinds remaining resources even when one close fails and is idempotent`() {
        val closed = mutableListOf<String>()
        var failures = 0
        val cleanup = RuntimeCleanup { failures++ }
        cleanup.add { closed.add("database") }
        cleanup.add { closed.add("publisher"); error("simulated shutdown failure") }
        cleanup.add { closed.add("subscriber") }
        cleanup.close()
        cleanup.close()
        assertEquals(listOf("subscriber", "publisher", "database"), closed)
        assertEquals(1, failures)
    }
}
