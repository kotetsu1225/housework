package com.task.infra.pubsub

import com.google.protobuf.ByteString
import com.google.pubsub.v1.PubsubMessage
import com.task.domain.taskDefinition.ScheduledTimeRange
import com.task.domain.taskDefinition.TaskDefinitionDescription
import com.task.domain.taskDefinition.TaskDefinitionId
import com.task.domain.taskDefinition.TaskDefinitionName
import com.task.domain.taskDefinition.TaskSchedule
import com.task.domain.taskDefinition.TaskScope
import com.task.domain.taskDefinition.event.TaskDefinitionDeleted
import com.task.domain.tenant.TenantId
import com.task.infra.outbox.DomainEventSerializer
import com.task.infra.outbox.OutboxMessageAttributes
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDate
import java.util.Base64
import java.util.UUID

private val occurredAt = Instant.parse("2025-04-01T10:00:00Z")

/** A real serialized production event, with an optional fixed event ID for boundary tests. */
internal fun fixturePayload(eventId: UUID = UUID.randomUUID(), aggregateId: UUID = UUID.randomUUID()): String {
    val event = TaskDefinitionDeleted(
        taskDefinitionId = TaskDefinitionId(aggregateId),
        name = TaskDefinitionName("Synthetic test task"),
        description = TaskDefinitionDescription("Synthetic event, no user data"),
        scheduledTimeRange = ScheduledTimeRange(occurredAt, occurredAt.plusSeconds(60)),
        scope = TaskScope.FAMILY,
        schedule = TaskSchedule.OneTime(LocalDate.parse("2025-04-02")),
        occurredAt = occurredAt,
    )
    // Serializer generates the event ID independently of the aggregate ID.
    // Preserve every other production payload field while making the test ID predictable.
    val original = Json.parseToJsonElement(DomainEventSerializer.serialize(event)).jsonObject
    return JsonObject(original + ("eventId" to JsonPrimitive(eventId.toString()))).toString()
}

internal fun fixturePubSubMessage(
    eventId: UUID = UUID.randomUUID(),
    eventType: String? = "TaskDefinitionDeleted",
    tenantId: TenantId? = TenantId.generate(),
    aggregateId: UUID = UUID.randomUUID(),
    payload: String = fixturePayload(eventId, aggregateId),
    messageId: String = "2070443601311540",
    occurredTime: String = DomainEventSerializer.extractOccurredAt(payload) ?: occurredAt.toString(),
): PubsubMessage {
    val builder = PubsubMessage.newBuilder()
        .setMessageId(messageId)
        .setData(ByteString.copyFromUtf8(payload))
        .putAttributes(OutboxMessageAttributes.EVENT_ID, eventId.toString())
        .putAttributes(OutboxMessageAttributes.AGGREGATE_TYPE, "TaskDefinition")
        .putAttributes(OutboxMessageAttributes.AGGREGATE_ID, aggregateId.toString())
        .putAttributes(OutboxMessageAttributes.OCCURRED_AT, occurredTime)
        .putAttributes(OutboxMessageAttributes.SCHEMA_VERSION, OutboxMessageAttributes.CURRENT_SCHEMA_VERSION)
    eventType?.let { builder.putAttributes(OutboxMessageAttributes.EVENT_TYPE, it) }
    tenantId?.let { builder.putAttributes(OutboxMessageAttributes.TENANT_ID, it.value.toString()) }
    return builder.build()
}

/** Wrapped Pub/Sub request (Google documents both message ID aliases). */
internal fun wrappedPushBody(
    message: PubsubMessage,
    messageId: String? = message.messageId,
    snakeMessageId: String? = message.messageId,
    encodedData: String? = Base64.getEncoder().encodeToString(message.data.toByteArray()),
    attributes: JsonObject? = JsonObject(message.attributesMap.mapValues { JsonPrimitive(it.value) }),
    subscription: String? = "projects/test-project/subscriptions/housework-backend",
): String = buildJsonObject {
    put("deliveryAttempt", 1)
    put("message", buildJsonObject {
        messageId?.let { put("messageId", it) }
        snakeMessageId?.let { put("message_id", it) }
        encodedData?.let { put("data", it) }
        attributes?.let { put("attributes", it) }
        put("publishTime", "2025-04-01T10:00:01Z")
    })
    subscription?.let { put("subscription", it) }
}.toString()
