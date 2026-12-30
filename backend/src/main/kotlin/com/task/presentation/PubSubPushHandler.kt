package com.task.presentation

import com.task.infra.pubsub.InvalidPubSubEnvelope
import com.task.infra.pubsub.MAX_PUBSUB_PUSH_BODY_BYTES
import com.task.infra.pubsub.PubSubDeliveryOutcome
import com.task.infra.pubsub.PubSubEventDelivery
import com.task.infra.pubsub.PubSubPushEnvelopeCodec
import com.task.usecase.outbox.OutboxEventProcessor
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.utils.io.core.readBytes
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * POST /internal/events/pubsub — registered only in the events worker.
 * Cloud Run IAM / dedicated Pub/Sub OIDC service account is the external
 * authentication boundary (#124); this handler does not trust a body claim,
 * user JWT or header as proof of identity. Do not register elsewhere.
 *
 * Only a committed/previously processed event produces HTTP 204. Every other
 * response is non-2xx so Pub/Sub can retry and eventually send it to the DLQ.
 */
internal suspend fun handlePubSubPush(call: ApplicationCall, processor: OutboxEventProcessor) {
    // Bound allocation even if the transport omits/forges Content-Length.
    // Base64 expands the underlying 10 MB Pub/Sub limit.
    val body = try {
        call.receiveChannel().readRemaining(MAX_PUBSUB_PUSH_BODY_BYTES.toLong() + 1).use { it.readBytes() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        call.application.environment.log.warn("Pub/Sub request read failed: {}", e.javaClass.simpleName)
        call.respond(HttpStatusCode.BadRequest)
        return
    }
    if (body.size > MAX_PUBSUB_PUSH_BODY_BYTES) {
        call.respond(HttpStatusCode.PayloadTooLarge)
        return
    }
    val envelope = try {
        PubSubPushEnvelopeCodec.decode(body)
    } catch (e: InvalidPubSubEnvelope) {
        call.application.environment.log.warn("Pub/Sub push envelope rejected: {}", e.reason)
        call.respond(HttpStatusCode.BadRequest)
        return
    }

    val result = withContext(Dispatchers.IO) {
        PubSubEventDelivery(processor).deliver(envelope)
    }
    call.respond(when (result) {
        PubSubDeliveryOutcome.ACK -> HttpStatusCode.NoContent
        PubSubDeliveryOutcome.INVALID -> HttpStatusCode.BadRequest
        PubSubDeliveryOutcome.RETRY -> HttpStatusCode.InternalServerError
    })
}
