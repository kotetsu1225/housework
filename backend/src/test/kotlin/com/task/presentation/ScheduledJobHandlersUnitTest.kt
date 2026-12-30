package com.task.presentation

import com.task.scheduler.RelayJobDispatcher
import com.task.usecase.outbox.RelayOutboxEventsUseCase
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class ScheduledJobHandlersUnitTest {
    @Test
    fun `relay endpointはeventIdまたは空本文のみ受け付け5xxでretryを要求`() = testApplication {
        environment { config = MapApplicationConfig() }
        val requests = mutableListOf<RelayOutboxEventsUseCase.Input>()
        val relay = object : RelayOutboxEventsUseCase {
            override fun execute(input: RelayOutboxEventsUseCase.Input): RelayOutboxEventsUseCase.Output {
                requests.add(input)
                return if (input.eventId == null) RelayOutboxEventsUseCase.Output(0, 1)
                else RelayOutboxEventsUseCase.Output(0, 0)
            }
        }
        val clock = Clock.fixed(Instant.parse("2027-01-01T00:00:00Z"), ZoneOffset.UTC)
        val worker = RelayJobDispatcher(relay, clock)
        application {
            routing { post("/internal/jobs/outbox-relay") { handleRelayJob(call, worker) } }
        }
        val eventId = UUID.randomUUID()
        assertEquals(HttpStatusCode.NoContent, client.post("/internal/jobs/outbox-relay") { setBody("""{"eventId":"$eventId"}""") }.status)
        assertEquals(HttpStatusCode.ServiceUnavailable, client.post("/internal/jobs/outbox-relay").status)
        assertEquals(HttpStatusCode.BadRequest, client.post("/internal/jobs/outbox-relay") { setBody("""{"eventId":"bad"}""") }.status)
        assertEquals(HttpStatusCode.BadRequest, client.post("/internal/jobs/outbox-relay") {
            setBody("""{"eventId":"$eventId","tenantId":"ignored?"}""")
        }.status)
        assertEquals(listOf(eventId, null), requests.map { it.eventId })
    }
}
