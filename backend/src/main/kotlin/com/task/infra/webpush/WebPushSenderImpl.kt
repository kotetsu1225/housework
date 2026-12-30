package com.task.infra.webpush

import com.google.inject.Inject
import nl.martijndwars.webpush.Notification
import nl.martijndwars.webpush.Encoding
import java.util.concurrent.TimeUnit
import nl.martijndwars.webpush.PushService
import org.slf4j.LoggerFactory
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.Security
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json


class WebPushSenderImpl @Inject constructor(
    private val vapidConfig: VapidConfig
): WebPushSender {
    private val logger = LoggerFactory.getLogger(WebPushSenderImpl::class.java)
    private val pushService: PushService

    init {

        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(BouncyCastleProvider())
        }

        pushService = PushService(
            vapidConfig.publicKey,
            vapidConfig.privateKey,
            vapidConfig.subject
        )
    }

    override fun sendWebPushToMember(input: WebPushSender.SendWebPushInput): WebPushSender.SendResult{
        return try {
            val payload = buildPayload(input.title, input.body)

            val notification = Notification(
                input.pushSubscription.endpoint,
                input.pushSubscription.p256dhKey,
                input.pushSubscription.authKey,
                payload.toByteArray()
            )
            // Same AESGCM encoding as PushService.send; bound external call duration.
            val pending = pushService.sendAsync(notification, Encoding.AESGCM)
            val response = try {
                pending.get(10, TimeUnit.SECONDS)
            } finally {
                if (!pending.isDone) pending.cancel(true)
            }
            val statusCode = response.statusLine.statusCode

            when (statusCode) {
                201 -> {
                    logger.debug("Push送信成功: subscriptionId=${input.pushSubscription.id}")
                    WebPushSender.SendResult.Success
                }
                410 -> {
                    // 購読が期限切れ or ユーザー許可取り消し
                    logger.info("購読が無効化 (410 Gone): subscriptionId=${input.pushSubscription.id}")
                    WebPushSender.SendResult.SubscriptionExpired
                }
                else -> {
                    logger.warn("Push送信失敗 ($statusCode): subscriptionId=${input.pushSubscription.id}")
                    WebPushSender.SendResult.Failed(statusCode, "Push HTTP $statusCode")
                }
            }
        } catch (e: Exception) {
            logger.error("Push送信中に例外発生: subscriptionId={}, error={}", input.pushSubscription.id, e.javaClass.simpleName)
            WebPushSender.SendResult.Failed(-1, e.javaClass.simpleName)
        }

    }

    private fun buildPayload(title: String, body: String): String {
        return Json.encodeToString(WebPushSender.WebPushPayload(title = title, body = body))
    }
}