package com.task.infra.database

import com.task.infra.config.RuntimeMode
import com.task.infra.config.RuntimeSettings
import com.typesafe.config.Config
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

/**
 * Production singleton for the two connections used by Database and DatabaseWithoutRLS.
 * Access before successful startup is an error, not an implicit migration (#120).
 */
object DatabaseConfig {
    @Volatile
    private var runtime: DatabaseRuntime? = null

    val dataSource: HikariDataSource get() = checkNotNull(runtime) { "Database is not initialized" }.ownerDataSource
    val appDataSource: HikariDataSource get() = checkNotNull(runtime) { "Database is not initialized" }.appDataSource

    @Synchronized
    fun initialize(settings: RuntimeSettings, config: Config) {
        check(runtime == null) { "Database is already initialized" }
        val candidate = DatabaseRuntime(settings, config.getConfig("database"))
        candidate.start()
        runtime = candidate
    }

    /** Cloud Run migration Job: no Hikari pools and no HTTP listener. */
    fun migrateOnly(settings: RuntimeSettings, config: Config) {
        check(settings.mode == RuntimeMode.MIGRATE) { "Only migrate mode can run the dedicated migration" }
        DatabaseRuntime(settings, config.getConfig("database")).migrateOnly()
    }

    @Synchronized
    fun close() {
        val previous = runtime ?: return
        runtime = null
        previous.close()
    }
}

/**
 * Explicit DB lifecycle with testable schema and pool factories.
 * - Legacy keeps the original migrate-on-start behavior.
 * - API/worker validates the complete expected schema before either pool starts.
 * - Migrate executes only Flyway and validates the result, without any pool allocation.
 */
internal class DatabaseRuntime(
    private val settings: RuntimeSettings,
    private val dbConfig: Config,
    private val migrationLocation: String = defaultMigrationLocation(),
    private val schema: SchemaOperations = FlywaySchemaOperations(dbConfig, migrationLocation),
    private val poolFactory: (HikariConfig) -> HikariDataSource = ::HikariDataSource,
) : AutoCloseable {
    private var owner: HikariDataSource? = null
    private var app: HikariDataSource? = null

    val ownerDataSource: HikariDataSource get() = checkNotNull(owner) { "Owner pool is not initialized" }
    val appDataSource: HikariDataSource get() = checkNotNull(app) { "App pool is not initialized" }

    fun start() {
        check(settings.mode != RuntimeMode.MIGRATE) { "Migration Job does not open connection pools" }
        check(owner == null && app == null) { "Connection pools already initialized" }
        val ownerConfig = poolConfig(appRole = false)
        val appConfig = poolConfig(appRole = true)
        if (settings.mode == RuntimeMode.LEGACY) schema.migrateAndValidate() else schema.validate()
        try {
            owner = poolFactory(ownerConfig)
            app = poolFactory(appConfig)
        } catch (failure: Throwable) {
            try {
                close()
            } catch (_: Exception) {
                // Preserve the startup failure; pool close attempted for both roles.
            }
            throw failure
        }
    }

    fun migrateOnly() {
        check(settings.mode == RuntimeMode.MIGRATE) { "Dedicated migration requires migrate mode" }
        schema.migrateAndValidate()
    }

    private fun poolConfig(appRole: Boolean): HikariConfig {
        val credentials = if (appRole) dbConfig.getConfig("app") else dbConfig
        return HikariConfig().apply {
            driverClassName = dbConfig.getString("driverClassName")
            jdbcUrl = dbConfig.getString("jdbcUrl")
            username = credentials.getString("username")
            password = credentials.getString("password")
            poolName = if (appRole) "HouseworkAppHikariPool" else "HouseworkHikariPool"
            connectionTestQuery = "SELECT 1"

            if (settings.mode == RuntimeMode.LEGACY) {
                maximumPoolSize = credentials.getInt("maximumPoolSize")
                idleTimeout = 600_000
                maxLifetime = 1_800_000
                connectionTimeout = 30_000
            } else {
                // #123 measured session pool per role=15, 70% rollout cap=10:
                // API app default1, owner1 and workers1+1. API app upper bound3
                // remains explicit-only, with #124 measured plan guards before deployment.
                val approvedMax = if (appRole && settings.mode == RuntimeMode.API) 3 else 1
                val overridePath = if (appRole) "runtime.appMaximumPoolSize" else "runtime.ownerMaximumPoolSize"
                val chosen = if (dbConfig.hasPath(overridePath)) dbConfig.getInt(overridePath) else 1
                require(chosen in 1..approvedMax) { "$overridePath exceeds the ADR connection budget" }
                maximumPoolSize = chosen
                minimumIdle = 0
                idleTimeout = 60_000
                maxLifetime = 600_000
                connectionTimeout = 5_000
                validationTimeout = 2_000
                keepaliveTime = 0
                initializationFailTimeout = 5_000
            }
        }
    }

    override fun close() {
        val previousApp = app
        val previousOwner = owner
        app = null
        owner = null
        try {
            previousApp?.close()
        } finally {
            previousOwner?.close()
        }
    }
}

/** Safe, secret-free schema startup error that the entrypoint can report. */
internal class DatabaseSchemaException(message: String) : IllegalStateException(message)

internal interface SchemaOperations {
    fun migrateAndValidate()
    fun validate()
}

internal class FlywaySchemaOperations(
    private val dbConfig: Config,
    private val location: String,
) : SchemaOperations {
    private val logger = LoggerFactory.getLogger(javaClass)

    private fun flyway(): Flyway = Flyway.configure()
        .dataSource(dbConfig.getString("jdbcUrl"), dbConfig.getString("username"), dbConfig.getString("password"))
        .locations(location)
        .placeholders(mapOf("appRolePassword" to dbConfig.getString("app.password")))
        .load()

    override fun migrateAndValidate() = checked("migration") {
        val flyway = flyway()
        val result = flyway.migrate()
        validateExpectedSchema(flyway)
        logger.info("Flyway migration completed: {} migrations applied", result.migrationsExecuted)
    }

    override fun validate() = checked("validation") {
        validateExpectedSchema(flyway())
    }

    private fun validateExpectedSchema(flyway: Flyway) {
        flyway.validate()
        val info = flyway.info()
        // validate's ignore patterns and version rules must not permit a release with a pending/future schema.
        check(info.current() != null && info.pending().isEmpty() &&
            info.all().none { it.state.name.startsWith("FUTURE") }) {
            "Database schema must match the expected release; run the approved migration Job first"
        }
    }

    /** Flyway failure SQL can contain the resolved password placeholder (V21). Do not log it. */
    private fun checked(action: String, block: () -> Unit) {
        try {
            block()
        } catch (failure: Exception) {
            throw DatabaseSchemaException("Flyway $action failed (${failure.javaClass.simpleName}); verify the expected schema and migration Job in the approved environment")
        }
    }
}

internal fun defaultMigrationLocation(): String {
    // Container image uses /app/db/migration. Local Gradle run/test uses backend/db/migration.
    val candidates = listOf(Path.of("/app/db/migration"), Path.of("db/migration"), Path.of("backend/db/migration"))
    val path = candidates.firstOrNull { Files.isDirectory(it) }
        ?: error("Flyway migration directory is missing")
    return "filesystem:${path.toAbsolutePath()}"
}
