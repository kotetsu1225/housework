package com.task

import com.google.inject.AbstractModule
import com.google.inject.TypeLiteral
import com.google.inject.multibindings.Multibinder
import com.task.domain.event.DomainEventDispatcher
import com.task.domain.event.DomainEventHandler
import com.task.domain.member.MemberRepository
import com.task.domain.taskDefinition.TaskDefinitionRepository
import com.task.domain.tenant.TenantRepository
import com.task.infra.database.Database
import com.task.infra.cloudtasks.OutboxWakeupEnqueuer
import com.task.infra.cloudtasks.CloudTasksOutboxWakeupEnqueuer
import com.task.infra.cloudtasks.NoopOutboxWakeupEnqueuer
import com.task.infra.database.DatabaseWithoutRLS
import com.task.infra.event.InMemoryDomainEventDispatcher
import com.task.infra.member.MemberRepositoryImpl
import com.task.infra.memberMeta.MemberMetaRepository
import com.task.infra.memberMeta.MemberMetaRepositoryImpl
import com.task.infra.pushSubscription.PushSubscriptionRepository
import com.task.infra.pushSubscription.PushSubscriptionRepositoryImpl
import com.task.infra.taskDefinition.TaskDefinitionRepositoryImpl
import com.task.infra.tenant.TenantRepositoryImpl
import com.task.usecase.member.CreateMemberUseCase
import com.task.usecase.member.CreateMemberUseCaseImpl
import com.task.usecase.member.GetMemberUseCase
import com.task.usecase.member.GetMemberUseCaseImpl
import com.task.usecase.member.GetMembersUseCase
import com.task.usecase.member.GetMembersUseCaseImpl
import com.task.usecase.member.UpdateMemberUseCase
import com.task.usecase.member.UpdateMemberUseCaseImpl
import com.task.usecase.taskDefinition.create.CreateTaskDefinitionUseCase
import com.task.usecase.taskDefinition.create.CreateTaskDefinitionUseCaseImpl
import com.task.usecase.taskDefinition.delete.DeleteTaskDefinitionUseCase
import com.task.usecase.taskDefinition.delete.DeleteTaskDefinitionUseCaseImpl
import com.task.usecase.taskDefinition.get.GetTaskDefinitionUseCase
import com.task.usecase.taskDefinition.get.GetTaskDefinitionUseCaseImpl
import com.task.usecase.taskDefinition.get.GetTaskDefinitionsUseCase
import com.task.usecase.taskDefinition.get.GetTaskDefinitionsUseCaseImpl
import com.task.usecase.taskDefinition.handler.CreateTaskExecutionOnTaskDefinitionCreatedHandler
import com.task.usecase.taskDefinition.update.UpdateTaskDefinitionUseCase
import com.task.usecase.taskDefinition.update.UpdateTaskDefinitionUseCaseImpl
import com.task.infra.outbox.OutboxRepository
import com.task.infra.outbox.OutboxRepositoryImpl
import com.task.infra.outbox.CompletedDomainEventRepository
import com.task.infra.outbox.CompletedDomainEventRepositoryImpl
import com.task.usecase.outbox.ProcessOutboxEventsUseCase
import com.task.usecase.outbox.ProcessOutboxEventsUseCaseImpl
import com.task.usecase.outbox.RelayOutboxEventsUseCase
import com.task.usecase.outbox.RelayOutboxEventsUseCaseImpl
import com.task.usecase.outbox.HandleTaskDefinitionDeletedUseCase
import com.task.usecase.outbox.HandleTaskDefinitionDeletedUseCaseImpl
import kotlin.jvm.java

import com.task.infra.security.JwtConfig
import com.task.infra.security.JwtService
import com.task.usecase.auth.LoginUseCase
import com.task.usecase.auth.LoginUseCaseImpl
import com.task.usecase.auth.RegisterFamilyUseCase
import com.task.usecase.auth.RegisterFamilyUseCaseImpl
import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import com.task.infra.config.RuntimeMode
import com.task.infra.config.RuntimeSettings
import com.task.infra.config.WorkerRole
import com.task.domain.mail.MailSender
import com.task.infra.mail.LoggingMailSender
import com.task.infra.mail.SendGridConfig
import com.task.infra.mail.SendGridMailSender
import com.task.infra.mail.SmtpMailSender
import com.task.infra.mail.SmtpConfig
import com.task.infra.event.handler.EmailNotificationHandler
import com.task.infra.event.handler.FamilyTaskCompletedPushNotificationHandler
import com.task.infra.event.handler.FamilyTaskStartedPushNotificationHandler
import com.task.infra.webpush.VapidConfig
import com.task.infra.webpush.WebPushSender
import com.task.infra.webpush.WebPushSenderImpl
import com.task.usecase.query.dashboard.DashboardQueryService
import com.task.infra.query.DashboardQueryServiceImpl
import com.task.usecase.query.member.MemberStatsQueryService
import com.task.infra.query.MemberStatsQueryServiceImpl
import com.task.usecase.query.execution.CompletedTaskQueryService
import com.task.infra.query.CompletedTaskQueryServiceImpl
import com.task.usecase.execution.GetCompletedTasksUseCase
import com.task.usecase.execution.GetCompletedTasksUseCaseImpl
import com.task.usecase.task.SendDailyNotCompletedTaskNotificationsUseCase
import com.task.usecase.task.SendDailyNotCompletedTaskNotificationsUseCaseImpl
import com.task.usecase.pushSubscription.RegisterPushSubscriptionUseCase
import com.task.usecase.pushSubscription.RegisterPushSubscriptionUseCaseImpl
import com.task.usecase.memberMeta.SaveMemberMetaUseCase
import com.task.usecase.memberMeta.SaveMemberMetaUseCaseImpl
import com.task.infra.pubsub.PubSubConfig

class AppModule(
    private val runtime: RuntimeSettings = RuntimeSettings.legacyForTests(),
    private val appConfig: Config = ConfigFactory.load(),
) : AbstractModule() {
    override fun configure() {
        bind(Database::class.java).asEagerSingleton()
        bind(DatabaseWithoutRLS::class.java).asEagerSingleton()

        // Only the relay/event roles get their delivery dependencies. They never require JWT
        // or notification credentials and cannot accidentally start a subscriber.
        bind(PubSubConfig::class.java).toInstance(PubSubConfig.fromConfig(appConfig))
        if (runtime.workerRole == WorkerRole.RELAY) {
            bind(OutboxRepository::class.java).to(OutboxRepositoryImpl::class.java)
            bind(RelayOutboxEventsUseCase::class.java).to(RelayOutboxEventsUseCaseImpl::class.java)
            return
        }
        if (runtime.workerRole == WorkerRole.EVENTS) {
            bind(OutboxRepository::class.java).to(OutboxRepositoryImpl::class.java)
            bind(CompletedDomainEventRepository::class.java).to(CompletedDomainEventRepositoryImpl::class.java)
            bind(HandleTaskDefinitionDeletedUseCase::class.java).to(HandleTaskDefinitionDeletedUseCaseImpl::class.java)
            return
        }

        // API configuration creates only a lazy enqueuer, not an external client. Worker/legacy gets no-op.
        val wakeup = if (runtime.mode == RuntimeMode.API) {
            val settings = mapOf(
                "OUTBOX_TASK_QUEUE" to "outbox.wakeup.queue",
                "OUTBOX_RELAY_URI" to "outbox.wakeup.relayUri",
                "OUTBOX_TASK_INVOKER_EMAIL" to "outbox.wakeup.invokerEmail",
            ).mapNotNull { (env, key) -> appConfig.takeIf { it.hasPath(key) }?.getString(key)?.let { env to it } }
                .toMap() + ("APP_RUNTIME_MODE" to "api")
            CloudTasksOutboxWakeupEnqueuer(checkNotNull(CloudTasksOutboxWakeupEnqueuer.Config.fromEnvironment(settings)))
        } else NoopOutboxWakeupEnqueuer
        bind(OutboxWakeupEnqueuer::class.java).toInstance(wakeup)

        bind(MemberRepository::class.java).to(MemberRepositoryImpl::class.java)
        bind(TaskDefinitionRepository::class.java).to(TaskDefinitionRepositoryImpl::class.java)
        bind(PushSubscriptionRepository::class.java).to(PushSubscriptionRepositoryImpl::class.java)
        bind(MemberMetaRepository::class.java).to(MemberMetaRepositoryImpl::class.java)
        bind(TenantRepository::class.java).to(TenantRepositoryImpl::class.java)

        bind(CreateMemberUseCase::class.java).to(CreateMemberUseCaseImpl::class.java)
        bind(UpdateMemberUseCase::class.java).to(UpdateMemberUseCaseImpl::class.java)
        bind(GetMembersUseCase::class.java).to(GetMembersUseCaseImpl::class.java)
        bind(GetMemberUseCase::class.java).to(GetMemberUseCaseImpl::class.java)

        bind(CreateTaskDefinitionUseCase::class.java).to(CreateTaskDefinitionUseCaseImpl::class.java)
        bind(UpdateTaskDefinitionUseCase::class.java).to(UpdateTaskDefinitionUseCaseImpl::class.java)
        bind(DeleteTaskDefinitionUseCase::class.java).to(DeleteTaskDefinitionUseCaseImpl::class.java)
        bind(GetTaskDefinitionsUseCase::class.java).to(GetTaskDefinitionsUseCaseImpl::class.java)
        bind(GetTaskDefinitionUseCase::class.java).to(GetTaskDefinitionUseCaseImpl::class.java)

        bind(DomainEventDispatcher::class.java).to(InMemoryDomainEventDispatcher::class.java)

        bind(OutboxRepository::class.java).to(OutboxRepositoryImpl::class.java)
        bind(CompletedDomainEventRepository::class.java).to(CompletedDomainEventRepositoryImpl::class.java)
        if (runtime.startsLegacyLoops) {
            bind(ProcessOutboxEventsUseCase::class.java).to(ProcessOutboxEventsUseCaseImpl::class.java)
            bind(RelayOutboxEventsUseCase::class.java).to(RelayOutboxEventsUseCaseImpl::class.java)
        }
        // イベント処理本体(issue #61)。OutboxEventProcessor / DomainEventSubscriberは
        // コンストラクタが@Injectされた具象クラスなのでJITバインディングに任せる
        // (PubSubClientFactoryと同じ扱い)。
        bind(HandleTaskDefinitionDeletedUseCase::class.java).to(HandleTaskDefinitionDeletedUseCaseImpl::class.java)

        bind(SendDailyNotCompletedTaskNotificationsUseCase::class.java)
            .to(SendDailyNotCompletedTaskNotificationsUseCaseImpl::class.java)
        bind(RegisterPushSubscriptionUseCase::class.java).to(RegisterPushSubscriptionUseCaseImpl::class.java)
        bind(SaveMemberMetaUseCase::class.java).to(SaveMemberMetaUseCaseImpl::class.java)

        val mailProvider = appConfig.getString("mail.provider")

        when (mailProvider) {
            "smtp" -> {
                val sslTrust = appConfig.getString("mail.smtp.sslTrust")
                val smtpConfig = SmtpConfig(
                    host = appConfig.getString("mail.smtp.host"),
                    port = appConfig.getInt("mail.smtp.port"),
                    useStartTls = appConfig.getBoolean("mail.smtp.useStartTls"),
                    startTlsRequired = appConfig.getBoolean("mail.smtp.startTlsRequired"),
                    useSsl = appConfig.getBoolean("mail.smtp.useSsl"),
                    sslTrust = sslTrust.takeIf { it.isNotBlank() },
                    connectionTimeoutMs = appConfig.getInt("mail.smtp.connectionTimeoutMs"),
                    timeoutMs = appConfig.getInt("mail.smtp.timeoutMs"),
                    username = appConfig.getString("mail.smtp.username"),
                    password = appConfig.getString("mail.smtp.password"),
                    fromAddress = appConfig.getString("mail.smtp.fromAddress"),
                    fromName = appConfig.getString("mail.smtp.fromName")
                )
                bind(SmtpConfig::class.java).toInstance(smtpConfig)
                bind(MailSender::class.java).to(SmtpMailSender::class.java)
            }
            "sendgrid" -> {
                val sendGridConfig = SendGridConfig(
                    apiKey = appConfig.getString("mail.sendgrid.apiKey"),
                    fromAddress = appConfig.getString("mail.sendgrid.fromAddress"),
                    fromName = appConfig.getString("mail.sendgrid.fromName"),
                )
                bind(SendGridConfig::class.java).toInstance(sendGridConfig)
                bind(MailSender::class.java).to(SendGridMailSender::class.java)
            }
            else -> {
                bind(MailSender::class.java).to(LoggingMailSender::class.java)
            }
        }

        val vapidConfig = VapidConfig(
            publicKey = appConfig.getString("webpush.vapid.publicKey"),
            privateKey = appConfig.getString("webpush.vapid.privateKey"),
            subject = appConfig.getString("webpush.vapid.subject")
        )
        bind(VapidConfig::class.java).toInstance(vapidConfig)
        bind(WebPushSender::class.java).to(WebPushSenderImpl::class.java)

        if (runtime.servesApi) {
            bind(LoginUseCase::class.java).to(LoginUseCaseImpl::class.java)
            bind(RegisterFamilyUseCase::class.java).to(RegisterFamilyUseCaseImpl::class.java)
        }

        bind(DashboardQueryService::class.java).to(DashboardQueryServiceImpl::class.java)
        bind(MemberStatsQueryService::class.java).to(MemberStatsQueryServiceImpl::class.java)
        bind(CompletedTaskQueryService::class.java).to(CompletedTaskQueryServiceImpl::class.java)

        bind(GetCompletedTasksUseCase::class.java).to(GetCompletedTasksUseCaseImpl::class.java)

        val handlerBinder = Multibinder.newSetBinder(
            binder(),
            object : TypeLiteral<DomainEventHandler<*>>() {}
        )
        handlerBinder.addBinding().to(CreateTaskExecutionOnTaskDefinitionCreatedHandler::class.java)
        handlerBinder.addBinding().to(EmailNotificationHandler::class.java)
        handlerBinder.addBinding().to(FamilyTaskStartedPushNotificationHandler::class.java)
        handlerBinder.addBinding().to(FamilyTaskCompletedPushNotificationHandler::class.java)

        if (runtime.servesApi) {
            val jwtConfig = JwtConfig(
                secret = appConfig.getString("jwt.secret"),
                issuer = appConfig.getString("jwt.issuer"),
                audience = appConfig.getString("jwt.audience"),
                realm = appConfig.getString("jwt.realm"),
                expiresInMs = appConfig.getLong("jwt.expiresInMs")
            )
            bind(JwtConfig::class.java).toInstance(jwtConfig)
            bind(JwtService::class.java).toInstance(JwtService(jwtConfig))
        }
    }
}
