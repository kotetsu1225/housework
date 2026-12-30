package com.task.infra.database

import com.auth0.jwt.JWT
import com.task.domain.member.MemberEmail
import com.task.domain.member.PlainPassword
import com.task.infra.member.MemberRepositoryImpl
import com.task.infra.security.BCryptPasswordHasher
import com.task.infra.security.JwtConfig
import com.task.infra.security.JwtService
import com.task.infra.tenant.TenantRepositoryImpl
import com.task.usecase.auth.LoginUseCase
import com.task.usecase.auth.LoginUseCaseImpl
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.FlywayException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Locale
import java.util.UUID

/**
 * #115: a fresh, dedicated PG17 container per scenario, rather than the shared
 * all-migrations fixture. Populate the genuine V19 schema before applying V20–V24.
 * The migrator owns the database/tables but is not a superuser and does not have
 * BYPASSRLS, mirroring the two-role production contract. No external DB is used.
 */
@Tag("integration")
class LegacyMigrationIntegrityTest {
    private companion object {
        const val DATABASE = "housework_migration_test"
        const val OWNER = "migration_owner"
        const val OWNER_PASSWORD = "fixture_owner_password"
        const val APP = "housework_app"
        const val APP_PASSWORD = "fixture_app_password"
        const val LEGACY_PASSWORD = "fixture_member_password"

        // All ten business tables created by V1–V19 and still present at V24.
        val legacyTables = listOf(
            "members",
            "task_definitions",
            "task_recurrences",
            "task_executions",
            "task_snapshots",
            "task_execution_participants",
            "push_subscriptions",
            "member_metas",
            "outbox",
            "completed_domain_events",
        )
        val allTables = legacyTables + "tenants"
    }

    @Test
    fun `populated V19 upgrades to V24 preserving every original row and both members can log in`() = withDatabase { pg ->
        flyway(pg, "19").migrate()
        ownerConnection(pg).use { owner ->
            val fixture = seedFamily(owner, 1)
            val before = snapshot(owner)
            assertEquals(
                mapOf(
                    "members" to 2,
                    "task_definitions" to 2,
                    "task_recurrences" to 1,
                    "task_executions" to 2,
                    "task_snapshots" to 2,
                    "task_execution_participants" to 2,
                    "push_subscriptions" to 2,
                    "member_metas" to 2,
                    "outbox" to 2,
                    "completed_domain_events" to 1,
                ),
                before.mapValues { it.value.size },
            )
            assertEquals("19", appliedVersion(owner))

            val migrator = flyway(pg, "24")
            migrator.migrate()
            migrator.validate()
            assertEquals("24", appliedVersion(owner))
            // This compares every old field, not just IDs/counts: FKs, status,
            // frozen/earned points, push settings, outbox payloads and retry
            // state, passwords, and timestamps must all survive unchanged.
            assertEquals(before, snapshot(owner, afterMigration = true))

            val tenant = owner.queryStrings("SELECT id::text FROM tenants").single()
            assertEquals(listOf("Member 1Aの家族|member1a@example.test|ACTIVE"), owner.queryStrings(
                "SELECT family_name || '|' || email || '|' || status FROM tenants"
            ))
            for (table in legacyTables) {
                assertEquals(listOf(tenant), owner.queryStrings("SELECT DISTINCT tenant_id::text FROM $table"), table)
                assertEquals(0, owner.count("SELECT count(*) FROM $table WHERE tenant_id IS NULL"))
            }

            // Exercise the real application login flow, not just the hash function.
            HikariDataSource(HikariConfig().apply {
                jdbcUrl = pg.jdbcUrl
                username = OWNER
                password = OWNER_PASSWORD
                maximumPoolSize = 1
                minimumIdle = 0
            }).use { pool ->
                val login = LoginUseCaseImpl(
                    databaseWithoutRLS = DatabaseWithoutRLS(pool),
                    memberRepository = MemberRepositoryImpl(),
                    tenantRepository = TenantRepositoryImpl(),
                    passwordHasher = BCryptPasswordHasher(),
                    jwtService = JwtService(JwtConfig("fixture-secret", "fixture-issuer", "fixture-users", "fixture", 60_000L)),
                )
                for ((email, memberId) in fixture.memberEmails) {
                    val output = login.execute(LoginUseCase.Input(MemberEmail(email), PlainPassword(LEGACY_PASSWORD)))
                    val jwt = JWT.decode(output.token)
                    assertEquals(memberId.toString(), jwt.subject)
                    assertEquals(tenant, jwt.getClaim("tenantId").asString())
                }
            }
        }
    }

    @Test
    fun `all V24 tables enforce isolation for non-owner app role even when a physical connection is reused`() = withDatabase { pg ->
        flyway(pg, "19").migrate()
        ownerConnection(pg).use { owner ->
            val a = seedFamily(owner, 1)
            flyway(pg, "24").migrate()
            val tenantA = owner.queryStrings("SELECT id::text FROM tenants").single()
            val tenantB = UUID.fromString("00000000-0000-0000-0000-0000000000b2")
            owner.execute(
                "INSERT INTO tenants (id, family_name, email) VALUES ('$tenantB', 'Fixture B', 'member2a@example.test')"
            )
            seedFamily(owner, 2, tenantB)

            // Verify role attributes, actual owner, RLS enablement, and table
            // policies for all 11 tables, including V24's three extra policies.
            assertEquals(listOf("false|false|true|false|false|false"), owner.queryStrings(
                """SELECT rolsuper::text || '|' || rolbypassrls::text || '|' || rolcanlogin::text || '|' ||
                   rolcreaterole::text || '|' || rolcreatedb::text || '|' || rolreplication::text FROM pg_roles WHERE rolname = '$APP'"""
            ))
            assertEquals(listOf("false"), owner.queryStrings("SELECT pg_has_role('$APP', '$OWNER', 'MEMBER')::text"))
            assertEquals(listOf("false|false"), owner.queryStrings(
                "SELECT rolsuper::text || '|' || rolbypassrls::text FROM pg_roles WHERE rolname = '$OWNER'"
            ))
            for (table in allTables) {
                assertEquals(listOf("$OWNER|true|false"), owner.queryStrings(
                    """SELECT pg_get_userbyid(c.relowner) || '|' || c.relrowsecurity::text || '|' || c.relforcerowsecurity::text
                       FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                       WHERE n.nspname = 'public' AND c.relname = '$table'"""
                ), table)
                assertEquals(1, owner.count("SELECT count(*) FROM pg_policies WHERE schemaname = 'public' AND tablename = '$table'"))
                assertEquals(listOf("true"), owner.queryStrings("SELECT has_table_privilege('$APP', 'public.$table', 'SELECT')::text"))
                for (privilege in listOf("INSERT", "UPDATE", "DELETE")) {
                    assertEquals(listOf((table != "tenants").toString()), owner.queryStrings(
                        "SELECT has_table_privilege('$APP', 'public.$table', '$privilege')::text"
                    ), "$table $privilege")
                }
                if (table != "tenants") {
                    assertEquals(listOf("NO"), owner.queryStrings(
                        "SELECT is_nullable FROM information_schema.columns WHERE table_schema = 'public' AND table_name = '$table' AND column_name = 'tenant_id'"
                    ), table)
                    assertEquals(1, owner.count(
                        """SELECT count(*) FROM information_schema.table_constraints
                           WHERE table_schema='public' AND table_name='$table' AND constraint_name='fk_${table}_tenant' AND constraint_type='FOREIGN KEY'"""
                    ), table)
                }
            }

            DriverManager.getConnection(pg.jdbcUrl, APP, APP_PASSWORD).use { app ->
                assertEquals(listOf(APP), app.queryStrings("SELECT current_user"))
                val physicalPid = app.queryStrings("SELECT pg_backend_pid()::text")
                // No tenant before first use: every populated RLS table must
                // reject access or expose no rows, never another family's rows.
                for (table in allTables) assertFailClosed(app, table)

                for (tenant in listOf(tenantA, tenantB.toString())) {
                    app.autoCommit = false
                    app.setTenant(tenant)
                    for (table in allTables) {
                        val tenantColumn = if (table == "tenants") "id" else "tenant_id"
                        val expectedCount = owner.count("SELECT count(*) FROM $table WHERE $tenantColumn = '$tenant'")
                        assertTrue(expectedCount > 0, "fixture must populate $table in both tenants")
                        assertEquals(expectedCount, app.count("SELECT count(*) FROM $table"), "$tenant $table")
                        assertEquals(listOf(tenant), app.queryStrings("SELECT DISTINCT $tenantColumn::text FROM $table"), table)
                    }
                    app.commit()
                    app.autoCommit = true
                    assertEquals(physicalPid, app.queryStrings("SELECT pg_backend_pid()::text"))
                    assertTrue(app.queryStrings("SELECT coalesce(current_setting('app.current_tenant_id', true), '')").singleOrNull().isNullOrEmpty())
                    for (table in allTables) assertFailClosed(app, table)
                }

                // The policy's USING hides the other member for UPDATE/DELETE.
                app.autoCommit = false
                app.setTenant(tenantB.toString())
                assertEquals(0, app.execute("UPDATE members SET name = 'overwritten' WHERE id = '${a.memberEmails.values.first()}'"))
                assertEquals(0, app.execute("DELETE FROM members WHERE id = '${a.memberEmails.values.first()}'"))
                app.rollback()
                // WITH CHECK rejects assigning one's visible row to another tenant.
                app.setTenant(tenantB.toString())
                val rejected = assertThrows(SQLException::class.java) {
                    app.execute("UPDATE members SET tenant_id = '$tenantA'")
                }
                assertEquals("42501", rejected.sqlState)
                app.rollback()
                app.autoCommit = true
                assertTrue(app.queryStrings("SELECT coalesce(current_setting('app.current_tenant_id', true), '')").singleOrNull().isNullOrEmpty())
                assertFailClosed(app, "members")
                assertEquals(listOf("Member 1A"), owner.queryStrings("SELECT name FROM members WHERE id = '${a.memberEmails.values.first()}'"))
            }
        }
    }

    @Test
    fun `empty V19 database migrates without inventing a default tenant`() = withDatabase { pg ->
        flyway(pg, "19").migrate()
        val migrator = flyway(pg, "24")
        migrator.migrate()
        migrator.validate()
        ownerConnection(pg).use { owner ->
            assertEquals("24", appliedVersion(owner))
            for (table in allTables) assertEquals(0, owner.count("SELECT count(*) FROM $table"), table)
        }
    }

    @Test
    fun `orphan legacy outbox without members stops V22 without silently losing the row`() = withDatabase { pg ->
        flyway(pg, "19").migrate()
        ownerConnection(pg).use { owner ->
            owner.execute("""
                INSERT INTO outbox (id, event_type, aggregate_type, aggregate_id, payload)
                VALUES ('${id(9, 1)}', 'TaskDefinitionDeleted', 'TaskDefinition', '${id(9, 2)}', '{}')
            """.trimIndent())
            val before = snapshot(owner)
            // V20, V21 are separate transactional migrations. V22 must abort;
            // neither a fake successful migration nor dropping legacy rows is acceptable.
            val ex = assertThrows(FlywayException::class.java) { flyway(pg, "24").migrate() }
            assertTrue(generateSequence<Throwable>(ex) { it.cause }.any { it.message.orEmpty().contains("outbox") })
            assertEquals("21", appliedVersion(owner))
            assertEquals(0, owner.count("SELECT count(*) FROM tenants"))
            assertEquals(before, snapshot(owner, afterMigration = true))
        }
    }

    @Test
    fun `migrator can remove the V21 blanket grants on Flyway metadata and validate as owner`() = withDatabase { pg ->
        val migrator = flyway(pg, "24")
        migrator.migrate()
        ownerConnection(pg).use { owner ->
            // Evidence of the legacy blanket GRANT, not a requirement to keep it:
            // this test pins immutable V1–V24. Production permission hardening
            // belongs to #123/#126, which must verify the final grants separately.
            val privileges = listOf("SELECT", "INSERT", "UPDATE", "DELETE")
            for (privilege in privileges) assertEquals(listOf("true"), owner.queryStrings(
                "SELECT has_table_privilege('$APP', 'public.flyway_schema_history', '$privilege')::text"
            ))
            // Synthetic owner-side mitigation only. Never run against live DB here.
            owner.execute("REVOKE SELECT, INSERT, UPDATE, DELETE ON public.flyway_schema_history FROM $APP")
            for (privilege in privileges) assertEquals(listOf("false"), owner.queryStrings(
                "SELECT has_table_privilege('$APP', 'public.flyway_schema_history', '$privilege')::text"
            ))
            migrator.validate()
            assertEquals("24", appliedVersion(owner))
        }
    }

    private fun withDatabase(block: (PostgreSQLContainer) -> Unit) {
        PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName(DATABASE)
            .withUsername("postgres")
            .withPassword("fixture_admin_password")
            .use { pg ->
                pg.start()
                DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { admin ->
                    admin.execute("CREATE ROLE $OWNER LOGIN CREATEROLE NOSUPERUSER NOBYPASSRLS PASSWORD '$OWNER_PASSWORD'")
                    admin.execute("ALTER DATABASE $DATABASE OWNER TO $OWNER")
                }
                block(pg)
            }
    }

    private fun flyway(pg: PostgreSQLContainer, target: String): Flyway = Flyway.configure()
        .dataSource(pg.jdbcUrl, OWNER, OWNER_PASSWORD)
        .locations("filesystem:db/migration")
        .placeholders(mapOf("appRolePassword" to APP_PASSWORD))
        .target(target)
        .load()

    private fun ownerConnection(pg: PostgreSQLContainer): Connection =
        DriverManager.getConnection(pg.jdbcUrl, OWNER, OWNER_PASSWORD)

    private fun appliedVersion(connection: Connection): String = connection.queryStrings(
        "SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1"
    ).single()

    private fun snapshot(connection: Connection, afterMigration: Boolean = false): Map<String, List<String>> =
        legacyTables.associateWith { table ->
            val row = if (afterMigration) "(to_jsonb(t) - 'tenant_id')::text" else "to_jsonb(t)::text"
            connection.queryStrings("SELECT $row FROM $table t ORDER BY $row")
        }

    private fun Connection.execute(sql: String): Int = createStatement().use { it.executeUpdate(sql) }

    private fun Connection.queryStrings(sql: String): List<String> = createStatement().use { statement ->
        statement.executeQuery(sql).use { rows ->
            buildList { while (rows.next()) add(requireNotNull(rows.getString(1)) { "Unexpected NULL in fixture query" }) }
        }
    }

    private fun Connection.count(sql: String): Int = queryStrings(sql).single().toInt()

    private fun Connection.setTenant(tenantId: String) = queryStrings(
        "SELECT set_config('app.current_tenant_id', '$tenantId', true)"
    )

    private fun assertFailClosed(connection: Connection, table: String) {
        try {
            assertEquals(0, connection.count("SELECT count(*) FROM $table"), table)
        } catch (ex: SQLException) {
            // V21/24 use current_setting(... )::uuid without missing_ok:
            // PG reports an undefined setting, or an empty UUID after SET LOCAL.
            assertTrue(ex.sqlState in setOf("42704", "22P02")) {
                "$table failed for a reason other than missing tenant: ${ex.sqlState}"
            }
        }
    }

    private data class FamilyFixture(val memberEmails: Map<String, UUID>)

    private fun id(family: Int, row: Int): UUID = UUID.fromString(
        String.format(Locale.ROOT, "%08d-0000-0000-0000-%012d", family, row)
    )

    /** Only synthetic values. No prod rows, endpoints or credentials. */
    private fun seedFamily(connection: Connection, family: Int, tenantId: UUID? = null): FamilyFixture {
        val m1 = id(family, 1)
        val m2 = id(family, 2)
        val d1 = id(family, 3)
        val d2 = id(family, 4)
        val e1 = id(family, 5)
        val e2 = id(family, 6)
        val p1 = id(family, 7)
        val p2 = id(family, 8)
        val o1 = id(family, 9)
        val o2 = id(family, 10)
        val email1 = "member${family}a@example.test"
        val email2 = "member${family}b@example.test"
        val hash = BCryptPasswordHasher().hash(PlainPassword(LEGACY_PASSWORD)).value
        val tc = if (tenantId == null) "" else ", tenant_id"
        val tv = if (tenantId == null) "" else ", '$tenantId'"
        // Same created_at, larger UUID inserted first: tests V22's tie-breaker.
        connection.execute("""
            INSERT INTO members (id, name, role, created_at, updated_at, password_hash, email$tc) VALUES
            ('$m2', 'Member ${family}B', 'MOTHER', '2025-01-01T00:00:00Z', '2025-01-01T02:00:00Z', '$hash', '$email2'$tv),
            ('$m1', 'Member ${family}A', 'FATHER', '2025-01-01T00:00:00Z', '2025-01-01T01:00:00Z', '$hash', '$email1'$tv)
        """.trimIndent())
        connection.execute("""
            INSERT INTO task_definitions
                (id, name, description, scope, owner_member_id, schedule_type, one_time_deadline,
                 version, scheduled_start_time, scheduled_end_time, point$tc)
            VALUES
                ('$d1', 'Recurring ${family}', 'new description', 'FAMILY', NULL, 'RECURRING', NULL, 2,
                 '2025-03-01T00:00:00Z', '2025-03-01T01:00:00Z', 10$tv),
                ('$d2', 'Personal ${family}', 'personal description', 'PERSONAL', '$m1', 'ONE_TIME', '2025-03-02', 1,
                 '2025-03-02T00:00:00Z', '2025-03-02T01:00:00Z', 4$tv)
        """.trimIndent())
        connection.execute("""
            INSERT INTO task_recurrences
                (task_definition_id, pattern_type, daily_skip_weekends, start_date$tc)
            VALUES ('$d1', 'DAILY', false, '2025-02-01'$tv)
        """.trimIndent())
        connection.execute("""
            INSERT INTO task_executions
                (id, task_definition_id, scheduled_date, status, started_at, completed_at$tc)
            VALUES
                ('$e1', '$d1', '2025-03-01', 'COMPLETED', '2025-03-01T00:00:00Z', '2025-03-01T00:30:00Z'$tv),
                ('$e2', '$d2', '2025-03-02', 'NOT_STARTED', NULL, NULL$tv)
        """.trimIndent())
        connection.execute("""
            INSERT INTO task_snapshots
                (task_execution_id, name, description, definition_version, scheduled_start_time, scheduled_end_time, frozen_point$tc)
            VALUES
                ('$e1', 'Old recurring ${family}', 'old description', 1, '2025-03-01T00:00:00Z', '2025-03-01T01:00:00Z', 8$tv),
                ('$e2', 'Personal ${family}', 'personal description', 1, '2025-03-02T00:00:00Z', '2025-03-02T01:00:00Z', 4$tv)
        """.trimIndent())
        connection.execute("""
            INSERT INTO task_execution_participants (task_execution_id, member_id, joined_at, earned_point$tc)
            VALUES ('$e1', '$m1', '2025-03-01T00:00:00Z', 4$tv), ('$e1', '$m2', '2025-03-01T00:10:00Z', 4$tv)
        """.trimIndent())
        connection.execute("""
            INSERT INTO push_subscriptions (id, member_id, endpoint, p256dh_key, auth_key, is_active$tc)
            VALUES ('$p1', '$m1', 'https://example.invalid/push/$p1', 'fixture-public', 'fixture-auth', true$tv),
                   ('$p2', '$m2', 'https://example.invalid/push/$p2', 'fixture-public', 'fixture-auth', false$tv)
        """.trimIndent())
        connection.execute("""
            INSERT INTO member_metas (member_id, key, value$tc)
            VALUES ('$m1', 'PUSH_NOTIFICATION_PERMISSION_ANSWERED', true$tv),
                   ('$m2', 'PUSH_NOTIFICATION_PERMISSION_ANSWERED', false$tv)
        """.trimIndent())
        connection.execute("""
            INSERT INTO outbox (id, event_type, aggregate_type, aggregate_id, payload, status, retry_count, processed_at, error_message$tc)
            VALUES ('$o1', 'TaskDefinitionDeleted', 'TaskDefinition', '$d1', '{"taskDefinitionId":"$d1","fixture":true}', 'PROCESSED', 0, '2025-03-01T15:00:00Z', NULL$tv),
                   ('$o2', 'TaskDefinitionDeleted', 'TaskDefinition', '$d2', '{"taskDefinitionId":"$d2","fixture":true}', 'PENDING', 2, NULL, 'fixture retry'$tv)
        """.trimIndent())
        connection.execute("""
            INSERT INTO completed_domain_events (event_id, event_type, processed_at$tc)
            VALUES ('$o1', 'TaskDefinitionDeleted', '2025-03-01T15:00:00Z'$tv)
        """.trimIndent())
        return FamilyFixture(linkedMapOf(email1 to m1, email2 to m2))
    }
}
