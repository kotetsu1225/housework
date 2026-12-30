package com.task.presentation

import com.task.infra.config.WorkerRole
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing

/** Fixed target paths from the ADR. IAM grants invocation at the service boundary, not per-path. */
internal enum class WorkerEndpoint(val role: WorkerRole, val path: String) {
    DAILY_GENERATION(WorkerRole.SCHEDULER, "/internal/jobs/daily-generation"),
    DAILY_INCOMPLETE(WorkerRole.SCHEDULER, "/internal/jobs/daily-incomplete"),
    TOMORROW(WorkerRole.SCHEDULER, "/internal/jobs/tomorrow"),
    REMINDER(WorkerRole.SCHEDULER, "/internal/jobs/reminder"),
    OUTBOX_RELAY(WorkerRole.RELAY, "/internal/jobs/outbox-relay"),
    PUBSUB_EVENTS(WorkerRole.EVENTS, "/internal/events/pubsub"),
}

internal typealias WorkerHandler = suspend (WorkerEndpoint, ApplicationCall) -> Unit

/** Until #121/#122 supply adapters, never acknowledge unprocessed work as successful. */
internal val unavailableWorkerHandler: WorkerHandler = { _, call ->
    call.respond(HttpStatusCode.ServiceUnavailable)
}

internal fun Application.configureWorkerRoutes(
    role: WorkerRole,
    handler: WorkerHandler = unavailableWorkerHandler,
) {
    routing {
        get("/health") { call.respondText("ok") }
        // Deliberately no wildcard dispatch route and no public/authenticated customer API here.
        WorkerEndpoint.entries.filter { it.role == role }.forEach { endpoint ->
            post(endpoint.path) { handler(endpoint, call) }
        }
    }
}
