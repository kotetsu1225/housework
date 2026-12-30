package com.task.presentation

import com.task.scheduler.RelayJobDispatcher
import com.task.scheduler.ScheduledJobDispatcher
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import java.util.UUID

private val jobLogger = LoggerFactory.getLogger("ScheduledJobHandlers")

suspend fun handleSchedulerJob(jobName: String, call: ApplicationCall, jobs: ScheduledJobDispatcher) {
    // ScheduleTime comes from the IAM-authorized Scheduler request. Do not use a body/tenant parameter.
    val result = try {
        jobs.execute(jobName, call.request.headers["X-CloudScheduler-ScheduleTime"])
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        jobLogger.warn("Scheduler job failed: {}, {}", jobName, failure.javaClass.simpleName)
        call.respond(HttpStatusCode.ServiceUnavailable)
        return
    }
    when (result) {
        ScheduledJobDispatcher.Result.UnknownJob -> call.respond(HttpStatusCode.NotFound)
        ScheduledJobDispatcher.Result.InvalidSchedule -> call.respond(HttpStatusCode.BadRequest)
        is ScheduledJobDispatcher.Result.Finished -> call.respond(
            if (result.failureCount == 0) HttpStatusCode.NoContent else HttpStatusCode.ServiceUnavailable
        )
    }
}

@Serializable
private data class RelayWakeup(val eventId: String)

suspend fun handleRelayJob(call: ApplicationCall, relay: RelayJobDispatcher) {
    val body = call.receiveText()
    val eventId = if (body.isBlank()) null else try {
        require(body.length <= 256)
        val raw = Json.decodeFromString<RelayWakeup>(body).eventId
        val id = UUID.fromString(raw)
        require(id.toString() == raw.lowercase())
        id
    } catch (_: Exception) {
        call.respond(HttpStatusCode.BadRequest)
        return
    }
    val result = try {
        relay.execute(eventId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        jobLogger.warn("Outbox relay failed: {}", failure.javaClass.simpleName)
        call.respond(HttpStatusCode.ServiceUnavailable)
        return
    }
    call.respond(if (result.failedCount == 0 && result.deferredCount == 0) HttpStatusCode.NoContent
        else HttpStatusCode.ServiceUnavailable)
}
