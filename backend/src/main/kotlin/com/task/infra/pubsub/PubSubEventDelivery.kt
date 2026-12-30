package com.task.infra.pubsub

import com.task.domain.tenant.TenantId
import com.task.infra.outbox.DomainEventSerializer
import com.task.infra.outbox.OutboxMessageAttributes
import com.task.usecase.outbox.OutboxEventProcessor
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.UUID

/** Pub/Sub has a 10 MB message limit; wrapped JSON adds base64 and metadata. */
internal const val MAX_PUBSUB_DATA_BYTES = 10 * 1024 * 1024
internal const val MAX_PUBSUB_PUSH_BODY_BYTES = 16 * 1024 * 1024

/** Never put message contents, raw attributes or exception causes carrying payloads in logs. */
internal enum class InvalidPubSubReason {
    WRAPPER, MESSAGE_ID, DATA, ATTRIBUTES, SCHEMA, EVENT_TYPE, UUID, OCCURRED_AT, PAYLOAD, MISMATCH
}

internal class InvalidPubSubEnvelope(val reason: InvalidPubSubReason) : IllegalArgumentException(reason.name)

internal class RawPubSubEnvelope(
    val messageId: String,
    val attributes: Map<String, String>,
    val data: ByteArray,
)

/**
 * Transport-only conversion for Google's wrapped HTTPS push message. The
 * messageId/message_id are transport metadata and never business eventId.
 * Extra Google metadata (deliveryAttempt, publishTime, etc.) is not
 * authorization. Cloud Run IAM authorizes this service separately.
 */
internal object PubSubPushEnvelopeCodec {
    fun decode(body: ByteArray): RawPubSubEnvelope {
        if (body.size > MAX_PUBSUB_PUSH_BODY_BYTES) invalid(InvalidPubSubReason.WRAPPER)
        val wrapper = parseObject(decodeUtf8(body, InvalidPubSubReason.WRAPPER), InvalidPubSubReason.WRAPPER)
        val subscription = wrapper["subscription"].string(InvalidPubSubReason.WRAPPER)
        if (!subscription.matches(Regex("projects/[^/]+/subscriptions/[^/]+"))) {
            invalid(InvalidPubSubReason.WRAPPER)
        }
        val message = wrapper["message"] as? JsonObject ?: invalid(InvalidPubSubReason.WRAPPER)
        // Google sends both aliases in wrapped deliveries; reject conflicts,
        // support either alias alone. The publisher/processor never sees them.
        val camelId = message["messageId"]?.string(InvalidPubSubReason.MESSAGE_ID)
        val snakeId = message["message_id"]?.string(InvalidPubSubReason.MESSAGE_ID)
        if (camelId != null && snakeId != null && camelId != snakeId) {
            invalid(InvalidPubSubReason.MESSAGE_ID)
        }
        val messageId = camelId ?: snakeId ?: invalid(InvalidPubSubReason.MESSAGE_ID)
        val attributes = message["attributes"] as? JsonObject ?: invalid(InvalidPubSubReason.ATTRIBUTES)
        val stringAttributes = attributes.mapValues { (_, value) ->
            value.string(InvalidPubSubReason.ATTRIBUTES, allowBlank = true)
        }
        val encoded = message["data"].string(InvalidPubSubReason.DATA)
        val data = try {
            Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            invalid(InvalidPubSubReason.DATA)
        }
        // Reject whitespace, malformed alphabet/padding, and noncanonical
        // trailing bits. Accept valid standard base64, with or without padding.
        val canonical = Base64.getEncoder().encodeToString(data)
        if (encoded != canonical && encoded != canonical.trimEnd('=')) invalid(InvalidPubSubReason.DATA)
        return RawPubSubEnvelope(messageId, stringAttributes, data)
    }
}

internal enum class PubSubDeliveryOutcome { ACK, INVALID, RETRY }

private class ValidatedEvent(
    val eventId: UUID,
    val eventType: String,
    val tenantId: TenantId,
    val payload: String,
)

/**
 * Shared admission, validation and acknowledgement decision for streaming
 * pull and wrapped HTTP push. All 7 required attributes follow #34; the
 * tenant comes only from the authenticated messaging envelope, not a user
 * body/header. The actual handler (#118) additionally checks the persisted
 * outbox source inside the tenant-scoped DB transaction before atomic claim.
 */
internal class PubSubEventDelivery(private val processor: OutboxEventProcessor) {
    private val logger = LoggerFactory.getLogger(PubSubEventDelivery::class.java)

    fun deliver(raw: RawPubSubEnvelope): PubSubDeliveryOutcome {
        val event = try {
            validate(raw)
        } catch (e: InvalidPubSubEnvelope) {
            logger.warn("Pub/Sub envelope rejected: {}", e.reason)
            return PubSubDeliveryOutcome.INVALID
        }
        return try {
            // process() returns only after its transaction commits. A retry
            // after losing that ACK is safe via completed_domain_events.
            when (processor.process(event.eventId, event.eventType, event.tenantId, event.payload)) {
                OutboxEventProcessor.Result.Processed,
                OutboxEventProcessor.Result.AlreadyProcessed -> PubSubDeliveryOutcome.ACK
                OutboxEventProcessor.Result.UnknownEventType -> {
                    logger.warn("Pub/Sub event processor rejected unsupported event type")
                    PubSubDeliveryOutcome.INVALID
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Exception messages/SQL can embed the payload or credentials.
            logger.warn("Pub/Sub processing failed: {}", e.javaClass.simpleName)
            PubSubDeliveryOutcome.RETRY
        }
    }

    private fun validate(raw: RawPubSubEnvelope): ValidatedEvent {
        if (raw.messageId.isBlank() || raw.messageId.length > 1024) invalid(InvalidPubSubReason.MESSAGE_ID)
        if (raw.data.isEmpty() || raw.data.size > MAX_PUBSUB_DATA_BYTES) invalid(InvalidPubSubReason.DATA)
        val attributes = raw.attributes
        fun attribute(name: String): String = attributes[name]?.takeIf { it.isNotBlank() }
            ?: invalid(InvalidPubSubReason.ATTRIBUTES)

        if (attribute(OutboxMessageAttributes.SCHEMA_VERSION) != OutboxMessageAttributes.CURRENT_SCHEMA_VERSION) {
            invalid(InvalidPubSubReason.SCHEMA)
        }
        val eventType = attribute(OutboxMessageAttributes.EVENT_TYPE)
        // #34 moves only the existing outbox event, not other synchronous events.
        if (eventType != "TaskDefinitionDeleted" || attribute(OutboxMessageAttributes.AGGREGATE_TYPE) != "TaskDefinition") {
            invalid(InvalidPubSubReason.EVENT_TYPE)
        }
        val eventId = strictUuid(attribute(OutboxMessageAttributes.EVENT_ID))
        val tenantId = TenantId(strictUuid(attribute(OutboxMessageAttributes.TENANT_ID)))
        val aggregateId = strictUuid(attribute(OutboxMessageAttributes.AGGREGATE_ID))
        val occurredAt = strictInstant(attribute(OutboxMessageAttributes.OCCURRED_AT))

        val payload = decodeUtf8(raw.data, InvalidPubSubReason.PAYLOAD)
        val payloadObject = parseObject(payload, InvalidPubSubReason.PAYLOAD)
        // tenantId is intentionally NOT a field of the version-1 event payload.
        if ("tenantId" in payloadObject) invalid(InvalidPubSubReason.PAYLOAD)
        val payloadEventId = strictUuid(payloadObject["eventId"].string(InvalidPubSubReason.PAYLOAD))
        val payloadAggregateId = strictUuid(payloadObject["taskDefinitionId"].string(InvalidPubSubReason.PAYLOAD))
        val payloadOccurredAt = strictInstant(payloadObject["occurredAt"].string(InvalidPubSubReason.PAYLOAD))
        if (eventId != payloadEventId || aggregateId != payloadAggregateId || occurredAt != payloadOccurredAt) {
            invalid(InvalidPubSubReason.MISMATCH)
        }
        // Also check the remaining event fields/types and domain values, not
        // only the matching attribute subset, before starting any transaction.
        try {
            DomainEventSerializer.deserializeTaskDefinitionDeleted(payload)
        } catch (_: Exception) {
            invalid(InvalidPubSubReason.PAYLOAD)
        }
        return ValidatedEvent(eventId, eventType, tenantId, payload)
    }
}

private fun invalid(reason: InvalidPubSubReason): Nothing = throw InvalidPubSubEnvelope(reason)

private fun JsonElement?.string(reason: InvalidPubSubReason, allowBlank: Boolean = false): String =
    (this as? JsonPrimitive)?.takeIf { it.isString && (allowBlank || it.content.isNotBlank()) }?.content ?: invalid(reason)

private fun parseObject(raw: String, reason: InvalidPubSubReason): JsonObject {
    val parsed = try {
        Json.parseToJsonElement(raw)
    } catch (_: IllegalArgumentException) {
        invalid(reason)
    }
    return parsed as? JsonObject ?: invalid(reason)
}

private fun decodeUtf8(bytes: ByteArray, reason: InvalidPubSubReason): String = try {
    // A decoder with REPORT (the default) refuses invalid UTF-8 instead of
    // substituting U+FFFD, which would change the persisted source payload.
    StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
} catch (_: CharacterCodingException) {
    invalid(reason)
}

private fun strictUuid(raw: String): UUID {
    val value = try {
        UUID.fromString(raw)
    } catch (_: IllegalArgumentException) {
        invalid(InvalidPubSubReason.UUID)
    }
    // Java UUID.fromString accepts some abbreviated noncanonical forms.
    if (!value.toString().equals(raw, ignoreCase = true)) invalid(InvalidPubSubReason.UUID)
    return value
}

private fun strictInstant(raw: String): Instant = try {
    Instant.parse(raw)
} catch (_: DateTimeParseException) {
    invalid(InvalidPubSubReason.OCCURRED_AT)
}
