package com.task

import com.google.inject.AbstractModule
import com.google.inject.ConfigurationException
import com.google.inject.Guice
import com.google.inject.Key
import com.google.inject.util.Modules
import com.task.domain.mail.Mail
import com.task.domain.mail.MailSender
import com.task.infra.config.RuntimeMode
import com.task.infra.config.RuntimeSettings
import com.task.infra.config.WorkerRole
import com.task.infra.database.Database
import com.task.infra.database.DatabaseWithoutRLS
import com.task.infra.pubsub.PubSubClientFactory
import com.task.infra.security.JwtConfig
import com.task.infra.webpush.WebPushSender
import com.task.usecase.auth.LoginUseCase
import com.task.usecase.outbox.OutboxEventProcessor
import com.task.usecase.outbox.RelayOutboxEventsUseCase
import com.task.usecase.outbox.RelayOutboxEventsUseCaseImpl
import com.task.usecase.task.GenerateDailyExecutionsUseCase
import com.task.usecase.task.SendDailyNotCompletedTaskNotificationsUseCase
import com.typesafe.config.ConfigFactory
import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RuntimeBindingsTest {
    // Test with a deliberately minimal config: relay/events do not receive mail, VAPID or JWT secrets.
    private val deliveryConfig = ConfigFactory.parseString(
        """pubsub { enabled = true, projectId = "unit-project", topicId = "domain-events", subscriptionId = "housework-backend" }"""
    )

    private fun fakeDb(): AbstractModule = object : AbstractModule() {
        override fun configure() {
            // No connection can be created by these unconfigured pools; startup must not query them.
            bind(Database::class.java).toInstance(Database(HikariDataSource()))
            bind(DatabaseWithoutRLS::class.java).toInstance(DatabaseWithoutRLS(HikariDataSource()))
        }
    }

    @Test
    fun `relay and event workers can construct their real lazy adapters without customer secrets`() {
        val relayInjector = Guice.createInjector(Modules.override(
            AppModule(RuntimeSettings(RuntimeMode.WORKER, WorkerRole.RELAY, 8080), deliveryConfig)
        ).with(fakeDb()))
        assertNull(relayInjector.getExistingBinding(Key.get(JwtConfig::class.java)))
        assertNull(relayInjector.getExistingBinding(Key.get(MailSender::class.java)))
        assertThrows(ConfigurationException::class.java) { relayInjector.getInstance(LoginUseCase::class.java) }
        val relay = relayInjector.getInstance(RelayOutboxEventsUseCase::class.java)
        assertTrue(relay is RelayOutboxEventsUseCaseImpl)
        (relay as RelayOutboxEventsUseCaseImpl).close(2)
        // Merely shutting down the unused factory must not lazily make a channel or request credentials.
        relayInjector.getInstance(PubSubClientFactory::class.java).close()

        val eventsInjector = Guice.createInjector(Modules.override(
            AppModule(RuntimeSettings(RuntimeMode.WORKER, WorkerRole.EVENTS, 8080), deliveryConfig)
        ).with(fakeDb()))
        assertNull(eventsInjector.getExistingBinding(Key.get(JwtConfig::class.java)))
        assertNull(eventsInjector.getExistingBinding(Key.get(MailSender::class.java)))
        assertNotNull(eventsInjector.getInstance(OutboxEventProcessor::class.java))
        assertThrows(ConfigurationException::class.java) { eventsInjector.getInstance(RelayOutboxEventsUseCase::class.java) }
    }

    @Test
    fun `scheduler has its generation and notification use cases but no JWT login binding`() {
        val config = ConfigFactory.parseString(
            """
            mail.provider = "logging"
            webpush.vapid {
                publicKey = "synthetic-key"
                privateKey = "synthetic-key"
                subject = "mailto:ci@example.invalid"
            }
            """.trimIndent()
        ).withFallback(deliveryConfig)
        val mocks = object : AbstractModule() {
            override fun configure() {
                install(fakeDb())
                bind(MailSender::class.java).toInstance(object : MailSender {
                    override fun send(mail: Mail) { fail<Unit>("Runtime startup must not send mail") }
                })
                bind(WebPushSender::class.java).toInstance(object : WebPushSender {
                    override fun sendWebPushToMember(input: WebPushSender.SendWebPushInput): WebPushSender.SendResult =
                        fail("Runtime startup must not send web push")
                })
            }
        }
        val injector = Guice.createInjector(Modules.override(
            AppModule(RuntimeSettings(RuntimeMode.WORKER, WorkerRole.SCHEDULER, 8080), config)
        ).with(mocks))
        assertNotNull(injector.getInstance(GenerateDailyExecutionsUseCase::class.java))
        assertNotNull(injector.getInstance(SendDailyNotCompletedTaskNotificationsUseCase::class.java))
        assertNull(injector.getExistingBinding(Key.get(JwtConfig::class.java)))
        assertThrows(ConfigurationException::class.java) { injector.getInstance(RelayOutboxEventsUseCase::class.java) }
    }
}
