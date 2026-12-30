package com.task.infra.config

import com.typesafe.config.Config
import java.net.URI

enum class RuntimeMode {
    LEGACY, API, WORKER, MIGRATE
}

enum class WorkerRole {
    SCHEDULER, RELAY, EVENTS
}

/** Entry point contract (#120). No network work or secret values in this object. */
data class RuntimeSettings(
    val mode: RuntimeMode,
    val workerRole: WorkerRole?,
    val port: Int?,
) {
    val servesApi: Boolean get() = mode == RuntimeMode.LEGACY || mode == RuntimeMode.API
    val startsLegacyLoops: Boolean get() = mode == RuntimeMode.LEGACY
    val usesNotifications: Boolean get() = servesApi || workerRole == WorkerRole.SCHEDULER

    companion object {
        internal fun legacyForTests() = RuntimeSettings(RuntimeMode.LEGACY, null, 8080)

        fun from(
            config: Config,
            value: (String) -> String? = { System.getenv(it) ?: System.getProperty(it) },
        ): RuntimeSettings {
            val managedRun = listOf("K_SERVICE", "K_REVISION", "CLOUD_RUN_JOB", "CLOUD_RUN_EXECUTION")
                .any { !value(it).isNullOrBlank() }
            val railway = listOf("RAILWAY_PROJECT_ID", "RAILWAY_ENVIRONMENT_ID")
                .any { !value(it).isNullOrBlank() }
            val localDb = isLocalDatabase(config.getString("database.jdbcUrl"))
            val configuredMode = value("APP_RUNTIME_MODE") ?: optional(config, "runtime.mode")
            val mode = when (configuredMode) {
                null -> {
                    requireSetting(!managedRun && !railway && localDb, "APP_RUNTIME_MODE must be explicit outside local development")
                    RuntimeMode.LEGACY
                }
                "legacy" -> RuntimeMode.LEGACY
                "api" -> RuntimeMode.API
                "worker" -> RuntimeMode.WORKER
                "migrate" -> RuntimeMode.MIGRATE
                else -> invalid("APP_RUNTIME_MODE must be legacy, api, worker, or migrate")
            }
            requireSetting(!managedRun || mode != RuntimeMode.LEGACY, "Cloud Run must not start legacy background loops")
            val roleValue = value("APP_WORKER_ROLE") ?: optional(config, "runtime.workerRole")
            val workerRole = if (mode == RuntimeMode.WORKER) {
                when (roleValue) {
                    "scheduler" -> WorkerRole.SCHEDULER
                    "relay" -> WorkerRole.RELAY
                    "events" -> WorkerRole.EVENTS
                    else -> invalid("APP_WORKER_ROLE must be scheduler, relay, or events in worker mode")
                }
            } else {
                requireSetting(roleValue == null, "APP_WORKER_ROLE is only allowed in worker mode")
                null
            }

            // A migration Job never opens a listener, even if PORT is accidentally present.
            val port = if (mode == RuntimeMode.MIGRATE) null else {
                val raw = value("PORT")
                val parsed = if (raw == null) 8080 else raw.toIntOrNull() ?: invalid("PORT must be an integer")
                requireSetting(parsed in 1..65535, "PORT must be between 1 and 65535")
                parsed
            }

            val runtime = RuntimeSettings(mode, workerRole, port)
            if (managedRun || railway || !localDb || mode != RuntimeMode.LEGACY) {
                validateDatabase(config)
                if (runtime.servesApi) {
                    requiredSecret(config, "jwt.secret", "JWT_SECRET", setOf("your-256-bit-secret-key-for-development"))
                    if (mode == RuntimeMode.API) {
                        requireSetting(config.getString("jwt.secret").toByteArray(Charsets.UTF_8).size >= 32,
                            "JWT_SECRET must be at least 32 bytes")
                    }
                }
                if (runtime.usesNotifications) {
                    requiredSecret(config, "webpush.vapid.publicKey", "VAPID_PUBLIC_KEY")
                    requiredSecret(config, "webpush.vapid.privateKey", "VAPID_PRIVATE_KEY")
                    val subject = config.getString("webpush.vapid.subject")
                    requireSetting(subject.isNotBlank() && subject != "mailto:example@example.com" &&
                        (subject.startsWith("mailto:") || subject.startsWith("https://")), "VAPID_SUBJECT must be configured")
                    validateMail(config, value, managedRun || railway || !localDb)
                }
                if (runtime.workerRole == WorkerRole.RELAY) {
                    requireSetting(config.getBoolean("pubsub.enabled"), "PUBSUB_ENABLED must be true for relay")
                    requireSetting(config.getString("pubsub.projectId").let { it.isNotBlank() && (!managedRun || it != "housework-local") },
                        "PUBSUB_PROJECT_ID must be configured for relay")
                }
            }

            if (managedRun) {
                // Cloud Run runtime must use ADC/service identity. Never silently prefer a legacy JSON key.
                requireSetting(value("GOOGLE_CREDENTIALS_JSON") == null, "Legacy GOOGLE_CREDENTIALS_JSON is not allowed in Cloud Run")
                requireSetting(value("GOOGLE_APPLICATION_CREDENTIALS") == null, "Explicit GOOGLE_APPLICATION_CREDENTIALS is not allowed in Cloud Run")
                requireSetting(optional(config, "pubsub.emulatorHost") == null, "PUBSUB_EMULATOR_HOST is not allowed in Cloud Run")
                requireSetting(value("CLOUD_RUN_JOB").isNullOrBlank() || mode == RuntimeMode.MIGRATE,
                    "Cloud Run migration Job must use migrate mode")
                requireSetting(value("K_SERVICE").isNullOrBlank() || mode != RuntimeMode.MIGRATE,
                    "Cloud Run HTTP services cannot use migrate mode")
            }
            return runtime
        }

        private fun validateDatabase(config: Config) {
            val db = config.getConfig("database")
            val url = db.getString("jdbcUrl")
            val uri = if (url.startsWith("jdbc:postgresql://")) runCatching { URI(url.removePrefix("jdbc:")) }.getOrNull() else null
            requireSetting(uri?.host != null && uri.userInfo == null, "JDBC_DATABASE_URL must use a single PostgreSQL host and no embedded credentials")
            val ownerUser = db.getString("username")
            val appUser = db.getString("app.username")
            requireSetting(ownerUser.isNotBlank() && appUser.isNotBlank() && ownerUser != appUser,
                "PGUSER and APP_PGUSER must identify separate roles")
            requireSetting(Regex("^housework_app(?:\\.[A-Za-z0-9]+)?$").matches(appUser),
                "APP_PGUSER must use the non-owner housework_app role (session pooler suffix allowed)")
            requiredSecret(db, "password", "PGPASSWORD", setOf("housework_password"))
            requiredSecret(db, "app.password", "APP_PGPASSWORD", setOf("housework_app_password"))
            requireSetting(db.getString("password") != db.getString("app.password"),
                "PGPASSWORD and APP_PGPASSWORD must be separate")
            // Passwords live in their separate settings, not a URL that drivers may log.
            val queryKeys = uri?.query.orEmpty().split('&', ';').map { it.substringBefore('=').lowercase() }
            requireSetting(queryKeys.none { it == "password" || it == "user" },
                "JDBC_DATABASE_URL must not include a username or password")
        }

        private fun validateMail(config: Config, value: (String) -> String?, remote: Boolean) {
            when (config.getString("mail.provider")) {
                "smtp" -> {
                    requiredSecret(config, "mail.smtp.username", "SMTP_USER")
                    requiredSecret(config, "mail.smtp.password", "SMTP_PASSWORD")
                    requiredSecret(config, "mail.smtp.fromAddress", "SMTP_FROM_ADDRESS")
                    if (remote) {
                        requireSetting(config.getBoolean("mail.smtp.useSsl") ||
                            (config.getBoolean("mail.smtp.useStartTls") && config.getBoolean("mail.smtp.startTlsRequired")),
                            "Production SMTP must require TLS")
                    }
                }
                "sendgrid" -> {
                    requiredSecret(config, "mail.sendgrid.apiKey", "SENDGRID_API_KEY")
                    requiredSecret(config, "mail.sendgrid.fromAddress", "SENDGRID_FROM_ADDRESS")
                }
                "logging" -> requireSetting(!remote || value("MAIL_PROVIDER") == "logging",
                    "MAIL_PROVIDER must be explicitly selected; logging is allowed only for controlled tests/staging")
                else -> invalid("MAIL_PROVIDER must be smtp, sendgrid, or explicitly configured logging")
            }
        }

        private fun requiredSecret(config: Config, path: String, name: String, rejected: Set<String> = emptySet()) {
            val setting = optional(config, path)
            val knownPlaceholders = setOf("change-me", "change-me@example.com", "replace-me")
            requireSetting(!setting.isNullOrBlank() && setting !in rejected && setting !in knownPlaceholders,
                "$name must be configured (development default is not allowed)")
        }

        private fun optional(config: Config, path: String): String? =
            if (config.hasPath(path)) config.getString(path) else null

        /** Match only a single local host: a malformed/multi-host URL is not proof of a local database. */
        private fun isLocalDatabase(jdbcUrl: String): Boolean {
            if (!jdbcUrl.startsWith("jdbc:postgresql://")) return false
            val uri = runCatching { URI(jdbcUrl.removePrefix("jdbc:")) }.getOrNull() ?: return false
            if (uri.userInfo != null) return false
            return uri.host in setOf("localhost", "127.0.0.1", "[::1]", "::1", "postgres",
                "housework-db", "housework-mt-db", "host.docker.internal")
        }

        private fun requireSetting(condition: Boolean, message: String) {
            if (!condition) invalid(message)
        }

        private fun invalid(message: String): Nothing = throw InvalidRuntimeConfiguration(message)
    }
}

/** Messages contain setting names only, never the input/secret value. */
class InvalidRuntimeConfiguration(message: String) : IllegalArgumentException(message)
