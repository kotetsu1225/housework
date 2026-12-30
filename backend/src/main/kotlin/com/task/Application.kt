package com.task

import com.task.domain.member.EmailAlreadyUsedException
import com.task.usecase.pushSubscription.PushEndpointRegisteredByAnotherFamilyException
import com.task.infra.config.DotenvLoader
import com.task.infra.config.InvalidRuntimeConfiguration
import com.task.infra.config.RuntimeMode
import com.task.infra.config.RuntimeSettings
import com.task.infra.config.WorkerRole
import com.task.infra.database.DatabaseConfig
import com.task.infra.cloudtasks.OutboxWakeupEnqueuer
import com.task.infra.database.DatabaseSchemaException
import com.task.infra.pubsub.DomainEventSubscriber
import com.task.infra.pubsub.PubSubClientFactory
import com.task.infra.pubsub.PubSubConfig
import com.task.infra.security.JwtConfig
import com.task.presentation.GuicePlugin
import com.task.presentation.auth
import com.task.presentation.configureJwtAuth
import com.task.presentation.guiceInjectorKey
import com.task.presentation.members
import com.task.presentation.taskDefinitions
import com.task.presentation.taskExecutions
import com.task.presentation.taskGenerations
import com.task.presentation.dashboard
import com.task.presentation.completedTasks
import com.task.presentation.health
import com.task.presentation.pushSubscriptions
import com.task.presentation.configureWorkerRoutes
import com.task.presentation.WorkerHandler
import com.task.presentation.unavailableWorkerHandler
import com.task.presentation.handleSchedulerJob
import com.task.presentation.handleRelayJob
import com.task.presentation.handlePubSubPush
import com.task.usecase.outbox.OutboxEventProcessor
import com.task.scheduler.ScheduledJobDispatcher
import com.task.scheduler.RelayJobDispatcher
import com.task.scheduler.DailyTaskGenerationScheduler
import com.task.scheduler.DailyNotCompletedTaskNotificationScheduler
import com.task.scheduler.NotDailyTomorrowTaskNotificationScheduler
import com.task.scheduler.NotDailyTaskReminderScheduler
import com.task.scheduler.OutboxEventProcessorScheduler
import com.task.usecase.task.GenerateDailyExecutionsUseCase
import com.task.usecase.task.SendDailyNotCompletedTaskNotificationsUseCase
import com.task.usecase.task.SendNotDailyTomorrowTaskNotificationsUseCase
import com.task.usecase.task.SendNotDailyTaskRemindersUseCase
import com.task.usecase.outbox.ProcessOutboxEventsUseCase
import com.task.usecase.batch.TenantBatchRunner
import com.task.usecase.outbox.RelayOutboxEventsUseCase
import com.task.usecase.outbox.RelayOutboxEventsUseCaseImpl
import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.resources.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.authenticate
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlin.system.exitProcess

fun main() {
    try {
        DotenvLoader.loadIfPresent()
        val config = ConfigFactory.load()
        val runtime = RuntimeSettings.from(config)
        runEntrypoint(runtime, migrate = { DatabaseConfig.migrateOnly(runtime, config) }) { port ->
            embeddedServer(Netty, host = "0.0.0.0", port = port, configure = {
                if (runtime.mode != RuntimeMode.LEGACY) {
                    // Cloud Run has a 10s SIGTERM window. Leave time to close DB and relay resources.
                    shutdownGracePeriod = 1_000
                    shutdownTimeout = 5_000
                }
            }) {
                startHttpRuntime(runtime, productionComponents(runtime, config))
            }.start(wait = true)
        }
    } catch (failure: Exception) {
        // Never dump a configuration, connection string or interpolated migration SQL to logs.
        val safeMessage = when (failure) {
            is InvalidRuntimeConfiguration, is DatabaseSchemaException -> failure.message
            else -> failure.javaClass.simpleName
        }
        System.err.println("Housework startup failed: $safeMessage")
        exitProcess(1)
    }
}

/** Dispatch before creating an HTTP server. A failed migration propagates to the process exit code. */
internal fun runEntrypoint(settings: RuntimeSettings, migrate: () -> Unit, serve: (Int) -> Unit) {
    if (settings.mode == RuntimeMode.MIGRATE) migrate() else serve(checkNotNull(settings.port))
}

fun Application.module() {
    DotenvLoader.loadIfPresent()
    val config = ConfigFactory.load()
    val runtime = RuntimeSettings.from(config)
    startHttpRuntime(runtime, productionComponents(runtime, config))
}

/** Registered resources unwind in reverse startup order, once, even after a partially failed startup. */
internal class RuntimeCleanup(private val onFailure: (Exception) -> Unit) : AutoCloseable {
    private val actions = mutableListOf<() -> Unit>()
    private var closed = false

    @Synchronized
    fun add(action: () -> Unit) {
        check(!closed) { "Cannot register a resource after shutdown" }
        actions.add(action)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        for (action in actions.asReversed()) {
            try {
                action()
            } catch (failure: Exception) {
                onFailure(failure)
            }
        }
        actions.clear()
    }
}

/** Dependency/side-effect seam so route and lifecycle tests do not connect to real DB or notification providers. */
internal class HttpRuntimeComponents(
    val initializeDatabase: () -> Unit,
    val closeDatabase: () -> Unit,
    val installDependencies: Application.() -> Unit,
    val jwtConfig: Application.() -> JwtConfig,
    val startLegacy: Application.(RuntimeCleanup) -> Unit,
    val prepareRelayShutdown: Application.(RuntimeCleanup) -> Unit,
    val workerHandler: WorkerHandler = unavailableWorkerHandler,
    val prepareApiShutdown: Application.(RuntimeCleanup) -> Unit = {},
)

private fun productionComponents(runtime: RuntimeSettings, config: Config) = HttpRuntimeComponents(
    initializeDatabase = { DatabaseConfig.initialize(runtime, config) },
    closeDatabase = DatabaseConfig::close,
    installDependencies = {
        install(GuicePlugin) {
            modules = listOf(AppModule(runtime, config))
        }
    },
    jwtConfig = { attributes[guiceInjectorKey].getInstance(JwtConfig::class.java) },
    startLegacy = { cleanup -> startLegacyBackgroundJobs(cleanup) },
    prepareRelayShutdown = { cleanup -> registerPrivateRelayCleanup(cleanup) },
    prepareApiShutdown = { cleanup ->
        val enqueue = attributes[guiceInjectorKey].getInstance(OutboxWakeupEnqueuer::class.java)
        if (enqueue is AutoCloseable) cleanup.add { enqueue.close() }
    },
    workerHandler = { endpoint, call ->
        val injector = call.application.attributes[guiceInjectorKey]
        when (endpoint.role) {
            WorkerRole.SCHEDULER -> handleSchedulerJob(endpoint.path.substringAfterLast('/'), call,
                injector.getInstance(ScheduledJobDispatcher::class.java))
            WorkerRole.RELAY -> handleRelayJob(call, injector.getInstance(RelayJobDispatcher::class.java))
            WorkerRole.EVENTS -> handlePubSubPush(call, injector.getInstance(OutboxEventProcessor::class.java))
        }
    },
)

internal fun Application.startHttpRuntime(runtime: RuntimeSettings, components: HttpRuntimeComponents) {
    check(runtime.mode != RuntimeMode.MIGRATE) { "Migrate mode cannot start an HTTP application" }
    val cleanup = RuntimeCleanup { failure ->
        environment.log.warn("Resource shutdown failed ({})", failure.javaClass.simpleName)
    }
    // Register before any work: a failed DB/DI/legacy startup also releases the initialized subset.
    environment.monitor.subscribe(ApplicationStopped) { cleanup.close() }
    try {
        components.initializeDatabase()
        cleanup.add(components.closeDatabase)
        components.installDependencies(this)
        configureSerialization()
        configureStatusPages()

        if (runtime.servesApi) {
            install(Resources)
            configurePublicApiCachePolicy()
            configurePublicCors()
            configureJwtAuth(components.jwtConfig(this))
            if (runtime.mode == RuntimeMode.API) components.prepareApiShutdown(this, cleanup)
            configureApiRoutes()
        } else {
            // IAM is enforced by the private Cloud Run service; this application registers no customer routes.
            configureWorkerRoutes(checkNotNull(runtime.workerRole), components.workerHandler)
        }

        // No poll loops, pull subscriber or emulator administration in API/worker modes.
        if (runtime.startsLegacyLoops) {
            components.startLegacy(this, cleanup)
        } else if (runtime.workerRole == WorkerRole.RELAY) {
            components.prepareRelayShutdown(this, cleanup)
        }
    } catch (failure: Throwable) {
        cleanup.close()
        throw failure
    }
}

/** The public API may be reached through Hosting CDN or directly via run.app.
 * Set the policy before CORS/auth/routing so preflight, 401, 404 and errors also cannot cache.
 */
private fun Application.configurePublicApiCachePolicy() {
    intercept(ApplicationCallPipeline.Setup) {
        // Cover the whole public service: encoded paths, unknown routes and errors cannot
        // bypass the policy through path normalization.
        call.response.headers.append(HttpHeaders.CacheControl, "private, no-store")
    }
}

private fun Application.configurePublicCors() {
    install(CORS) {
        val allowedOriginsEnv = System.getenv("CORS_ALLOWED_ORIGINS")
        val allowedOrigins = allowedOriginsEnv
            ?.split(",")
            ?.map { it.trim() }
            ?: listOf("http://localhost:3000", "http://127.0.0.1:3000")
        allowedOrigins.forEach { origin ->
            allowHost(
                origin.removePrefix("http://").removePrefix("https://"),
                schemes = listOf(if (origin.startsWith("https")) "https" else "http"),
            )
        }
        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Patch)
        allowMethod(HttpMethod.Delete)
        allowHeader(HttpHeaders.Authorization)
        allowHeader(HttpHeaders.ContentType)
        allowCredentials = true
    }
}

private fun Application.registerPrivateRelayCleanup(cleanup: RuntimeCleanup) {
    val injector = attributes[guiceInjectorKey]
    // Factory and Publisher are lazy. Merely registering their cleanup makes no network calls.
    val factory = injector.getInstance(PubSubClientFactory::class.java)
    cleanup.add { factory.close() }
    val relay = injector.getInstance(RelayOutboxEventsUseCaseImpl::class.java)
    cleanup.add { relay.close(2) }
}

/** Preserve legacy local/Railway scheduling and streaming pull until the old environment is retired. */
private fun Application.startLegacyBackgroundJobs(cleanup: RuntimeCleanup) {
    val injector = attributes[guiceInjectorKey]
    val pubSubConfig = injector.getInstance(PubSubConfig::class.java)
    val factory = injector.getInstance(PubSubClientFactory::class.java)
    cleanup.add { factory.close() }
    val relay = injector.getInstance(RelayOutboxEventsUseCaseImpl::class.java)
    cleanup.add { relay.close() }

    if (pubSubConfig.enabled && pubSubConfig.emulatorHost != null) {
        factory.ensureEmulatorResources()
        environment.log.info("Legacy Pub/Sub emulator resources checked")
    }

    // Start subscriber before relay; pending messages must not be lost.
    if (pubSubConfig.enabled) {
        val subscriber = injector.getInstance(DomainEventSubscriber::class.java)
        cleanup.add { subscriber.stop() }
        subscriber.start()
    }

    val taskGenerationScheduler = DailyTaskGenerationScheduler(
        injector.getInstance(GenerateDailyExecutionsUseCase::class.java),
        injector.getInstance(TenantBatchRunner::class.java),
    )
    cleanup.add { taskGenerationScheduler.stop() }

    val notificationScheduleTime = (
        System.getenv("NOTIFICATION_SCHEDULE_TIME")
            ?: System.getProperty("NOTIFICATION_SCHEDULE_TIME")
    )?.let {
        try {
            val parts = it.split(":")
            java.time.LocalTime.of(parts[0].toInt(), if (parts.size > 1) parts[1].toInt() else 0)
        } catch (_: Exception) {
            java.time.LocalTime.of(19, 0)
        }
    } ?: java.time.LocalTime.of(19, 0)

    val notificationScheduler = DailyNotCompletedTaskNotificationScheduler(
        injector.getInstance(SendDailyNotCompletedTaskNotificationsUseCase::class.java),
        injector.getInstance(TenantBatchRunner::class.java),
        executionTime = notificationScheduleTime,
    )
    cleanup.add { notificationScheduler.stop() }

    val notDailyTomorrowNotificationScheduler = NotDailyTomorrowTaskNotificationScheduler(
        injector.getInstance(SendNotDailyTomorrowTaskNotificationsUseCase::class.java),
        injector.getInstance(TenantBatchRunner::class.java),
    )
    cleanup.add { notDailyTomorrowNotificationScheduler.stop() }

    val notDailyTaskReminderScheduler = NotDailyTaskReminderScheduler(
        injector.getInstance(SendNotDailyTaskRemindersUseCase::class.java),
        injector.getInstance(TenantBatchRunner::class.java),
    )
    cleanup.add { notDailyTaskReminderScheduler.stop() }

    val outboxScheduler = OutboxEventProcessorScheduler(
        pubSubConfig = pubSubConfig,
        relayOutboxEventsUseCase = relay,
        processOutboxEventsUseCase = injector.getInstance(ProcessOutboxEventsUseCase::class.java),
        intervalSeconds = 10,
    )
    cleanup.add { outboxScheduler.stop() }

    launch { taskGenerationScheduler.start(this) }
    launch { notificationScheduler.start(this) }
    launch { notDailyTomorrowNotificationScheduler.start(this) }
    launch { notDailyTaskReminderScheduler.start(this) }
    launch { outboxScheduler.start(this) }
}

/**
 * JSON の (デ)シリアライズ設定。統合テスト(#66)からも同じ設定で呼べるように切り出している。
 */
fun Application.configureSerialization() {
    install(ContentNegotiation) {
        json(Json {
            prettyPrint = true
            isLenient = true
            ignoreUnknownKeys = true
        })
    }
}

/**
 * 例外 → HTTP ステータスの対応。統合テスト(#66)からも同じ対応で呼べるように切り出している。
 */
fun Application.configureStatusPages() {
    install(StatusPages) {
        exception<EmailAlreadyUsedException> { call, cause ->
            call.respond(HttpStatusCode.Conflict, mapOf("error" to cause.message))
        }
        // #48 案 C: 同じ端末が別の家族のアカウントで通知登録済み
        exception<PushEndpointRegisteredByAnotherFamilyException> { call, cause ->
            call.respond(HttpStatusCode.Conflict, mapOf("error" to cause.message))
        }
        exception<IllegalArgumentException> { call, cause ->
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to (cause.message ?: "Bad Request")))
        }
        exception<Throwable> { call, cause ->
            call.respond(HttpStatusCode.InternalServerError, mapOf("error" to (cause.message ?: "Internal Server Error")))
        }
    }
}

/**
 * API のルーティング(認証不要の /health と /api/auth、JWT 必須のそれ以外)。
 * 統合テスト(#66)からも同じルートで呼べるように切り出している。
 */
fun Application.configureApiRoutes() {
    routing {
        get("/health") {
            call.respondText("ok")
        }
        auth()

        authenticate("jwt") {
            health()
            members()
            taskDefinitions()
            taskExecutions()
            taskGenerations()
            dashboard()
            completedTasks()
            pushSubscriptions()
        }

    }
}
