-- #67: Railway V19 source inventory. Run via psql -X with expected_db set.
-- Never run migrations, dumps, role changes, or repair as part of this script.
-- Results are private operational metadata; never paste the raw report in a public issue.
\set ON_ERROR_STOP on
\set VERBOSITY terse
\pset format csv
\pset footer off
\pset null '(null)'

BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '15s';
SET LOCAL lock_timeout = '3s';
SET LOCAL idle_in_transaction_session_timeout = '30s';
-- Prevent an RLS-filtered view from silently undercounting source data.
SET LOCAL row_security = off;
-- Avoid resolving unqualified functions against a user-writable schema.
SET LOCAL search_path = pg_catalog;

\if :{?expected_db}
\else
\set expected_db ''
\endif
SET LOCAL housework.inventory_expected_db = :'expected_db';
DO $$
BEGIN
    IF current_setting('housework.inventory_expected_db') = '' THEN
        RAISE EXCEPTION 'expected_db must be supplied after verifying the target';
    END IF;
    IF current_database() <> current_setting('housework.inventory_expected_db') THEN
        RAISE EXCEPTION 'unexpected database; stop and verify target';
    END IF;
END $$;

\echo [database]
SELECT transaction_timestamp() AS observed_at, current_database() AS database_name,
       current_setting('server_version') AS postgres_version,
       current_setting('transaction_read_only') AS transaction_read_only,
       pg_database_size(current_database()) AS database_bytes,
       current_setting('max_connections')::integer AS max_connections,
       (SELECT numbackends FROM pg_stat_database WHERE datname = current_database()) AS current_connections;

\echo [extensions]
SELECT extname, extversion FROM pg_extension ORDER BY extname;

-- Gate before touching application rows. Distinguish schema drift from a zero-row result.
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND c.relname = 'flyway_schema_history' AND c.relkind = 'r'
    ) THEN
        RAISE EXCEPTION 'Flyway history missing or not a regular table';
    END IF;
END $$;

\echo [flyway]
SELECT installed_rank, version, checksum, success
FROM public.flyway_schema_history ORDER BY installed_rank;
DO $$
BEGIN
    IF NOT (SELECT COALESCE(
        count(*) = 19
        AND count(*) FILTER (WHERE success) = 19
        AND array_agg(version::text ORDER BY installed_rank) =
            ARRAY(SELECT generate_series(1, 19)::text),
        false
    ) FROM public.flyway_schema_history) THEN
        RAISE EXCEPTION 'expected exact successful V1-V19 history; stop and reconcile';
    END IF;
END $$;

-- Fixed application tables only. Do not scan shopping/Supabase/platform tables.
DO $$
DECLARE
    expected CONSTANT text[] := ARRAY[
        'members', 'task_definitions', 'task_recurrences', 'task_executions',
        'task_snapshots', 'task_execution_participants', 'push_subscriptions',
        'member_metas', 'outbox', 'completed_domain_events'
    ];
BEGIN
    IF (SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND c.relname = ANY(expected)) <> 10 THEN
        RAISE EXCEPTION 'one or more expected V19 tables are missing';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND c.relname = ANY(expected)
          AND (c.relkind <> 'r' OR c.relrowsecurity OR c.relforcerowsecurity)
    ) THEN
        RAISE EXCEPTION 'unexpected V19 table kind or RLS state; stop and reconcile';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND c.relname = 'tenants'
    ) THEN
        RAISE EXCEPTION 'unexpected tenants relation at V19; stop and reconcile';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_attribute a JOIN pg_class c ON c.oid = a.attrelid
        JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND c.relname = ANY(expected)
          AND a.attname = 'tenant_id' AND NOT a.attisdropped AND a.attnum > 0
    ) THEN
        RAISE EXCEPTION 'unexpected tenant_id column at V19; stop and reconcile';
    END IF;
END $$;

\echo [schema_scope]
SELECT count(*) AS unexpected_public_tables
FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p', 'f') AND c.relname NOT IN (
    'flyway_schema_history','members','task_definitions','task_recurrences','task_executions',
    'task_snapshots','task_execution_participants','push_subscriptions','member_metas',
    'outbox','completed_domain_events'
);
DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p', 'f') AND c.relname NOT IN (
            'flyway_schema_history','members','task_definitions','task_recurrences','task_executions',
            'task_snapshots','task_execution_participants','push_subscriptions','member_metas',
            'outbox','completed_domain_events'
        )
    ) THEN
        RAISE EXCEPTION 'unexpected public tables; stop and reconcile DB scope';
    END IF;
END $$;

\echo [row_counts]
WITH counts(table_name, row_count) AS (
    SELECT 'members', count(*) FROM public.members
    UNION ALL SELECT 'task_definitions', count(*) FROM public.task_definitions
    UNION ALL SELECT 'task_recurrences', count(*) FROM public.task_recurrences
    UNION ALL SELECT 'task_executions', count(*) FROM public.task_executions
    UNION ALL SELECT 'task_snapshots', count(*) FROM public.task_snapshots
    UNION ALL SELECT 'task_execution_participants', count(*) FROM public.task_execution_participants
    UNION ALL SELECT 'push_subscriptions', count(*) FROM public.push_subscriptions
    UNION ALL SELECT 'member_metas', count(*) FROM public.member_metas
    UNION ALL SELECT 'outbox', count(*) FROM public.outbox
    UNION ALL SELECT 'completed_domain_events', count(*) FROM public.completed_domain_events
)
SELECT table_name, row_count FROM counts ORDER BY table_name;

\echo [table_metadata]
SELECT c.relname AS table_name, pg_get_userbyid(c.relowner) AS owner_role,
       c.relrowsecurity AS rls, c.relforcerowsecurity AS force_rls,
       pg_total_relation_size(c.oid) AS total_bytes
FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname = 'public' AND c.relname IN (
    'flyway_schema_history', 'members', 'task_definitions', 'task_recurrences',
    'task_executions', 'task_snapshots', 'task_execution_participants',
    'push_subscriptions', 'member_metas', 'outbox', 'completed_domain_events'
)
ORDER BY c.relname;

-- Metadata only, no password/hash or real Member, Task or PushSubscription values.
\echo [roles]
WITH relevant_roles AS (
    SELECT c.relowner AS oid FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public' AND c.relname IN (
        'flyway_schema_history','members','task_definitions','task_recurrences','task_executions',
        'task_snapshots','task_execution_participants','push_subscriptions','member_metas',
        'outbox','completed_domain_events'
    )
)
SELECT rolname, rolcanlogin, rolsuper, rolcreaterole, rolbypassrls
FROM pg_roles
WHERE rolname IN (current_user, 'housework_app') OR oid IN (SELECT oid FROM relevant_roles)
ORDER BY rolname;

\echo [role_memberships]
WITH relevant_roles AS (
    SELECT c.relowner AS oid FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public' AND c.relname IN (
        'flyway_schema_history','members','task_definitions','task_recurrences','task_executions',
        'task_snapshots','task_execution_participants','push_subscriptions','member_metas',
        'outbox','completed_domain_events'
    )
    UNION ALL SELECT oid FROM pg_roles WHERE rolname IN (current_user, 'housework_app')
)
SELECT pg_get_userbyid(m.roleid) AS granted_role, pg_get_userbyid(m.member) AS member_role,
       m.admin_option, m.inherit_option, m.set_option
FROM pg_auth_members m
WHERE m.roleid IN (SELECT oid FROM relevant_roles) OR m.member IN (SELECT oid FROM relevant_roles)
ORDER BY granted_role, member_role;

\echo [table_acl]
SELECT c.relname AS table_name,
       CASE WHEN a.grantee = 0 THEN 'PUBLIC' ELSE pg_get_userbyid(a.grantee) END AS grantee,
       a.privilege_type, a.is_grantable
FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
CROSS JOIN LATERAL aclexplode(COALESCE(c.relacl, acldefault('r', c.relowner))) a
WHERE n.nspname = 'public' AND c.relname IN (
    'flyway_schema_history', 'members', 'task_definitions', 'task_recurrences',
    'task_executions', 'task_snapshots', 'task_execution_participants',
    'push_subscriptions', 'member_metas', 'outbox', 'completed_domain_events'
)
ORDER BY table_name, grantee, privilege_type;

\echo [schema_acl]
SELECT CASE WHEN a.grantee = 0 THEN 'PUBLIC' ELSE pg_get_userbyid(a.grantee) END AS grantee,
       a.privilege_type, a.is_grantable
FROM pg_namespace n CROSS JOIN LATERAL aclexplode(COALESCE(n.nspacl, acldefault('n',n.nspowner))) a
WHERE n.nspname = 'public'
ORDER BY grantee, privilege_type;

\echo [default_acl]
SELECT pg_get_userbyid(d.defaclrole) AS object_creator,
       CASE WHEN d.defaclnamespace = 0 THEN '(global)' ELSE 'public' END AS scope,
       d.defaclobjtype AS object_type,
       CASE WHEN a.grantee = 0 THEN 'PUBLIC' ELSE pg_get_userbyid(a.grantee) END AS grantee,
       a.privilege_type, a.is_grantable
FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(d.defaclacl) a
WHERE d.defaclnamespace = 0 OR d.defaclnamespace = (SELECT oid FROM pg_namespace WHERE nspname = 'public')
ORDER BY object_creator, scope, object_type, grantee, privilege_type;

-- Known public-schema sequence metadata, no nextval()/setval() calls.
\echo [sequences]
SELECT sequencename, sequenceowner, start_value, min_value, max_value,
       increment_by, cycle, cache_size
FROM pg_sequences WHERE schemaname = 'public' ORDER BY sequencename;

\echo [foreign_keys]
SELECT c.relname AS table_name, con.conname AS constraint_name, target.relname AS referenced_table,
       con.convalidated AS validated
FROM pg_constraint con JOIN pg_class c ON c.oid = con.conrelid
JOIN pg_namespace n ON n.oid = c.relnamespace
JOIN pg_class target ON target.oid = con.confrelid
WHERE con.contype = 'f' AND n.nspname = 'public' AND c.relname IN (
    'members', 'task_definitions', 'task_recurrences', 'task_executions',
    'task_snapshots', 'task_execution_participants', 'push_subscriptions', 'member_metas',
    'outbox', 'completed_domain_events'
)
ORDER BY table_name, constraint_name;

\echo [orphan_counts]
SELECT 'task_definitions.owner_member_id' AS relation, count(*) AS orphan_count
FROM public.task_definitions t LEFT JOIN public.members m ON m.id = t.owner_member_id
WHERE t.owner_member_id IS NOT NULL AND m.id IS NULL
UNION ALL
SELECT 'task_recurrences.task_definition_id', count(*)
FROM public.task_recurrences r LEFT JOIN public.task_definitions t ON t.id = r.task_definition_id
WHERE t.id IS NULL
UNION ALL
SELECT 'task_executions.task_definition_id', count(*)
FROM public.task_executions e LEFT JOIN public.task_definitions t ON t.id = e.task_definition_id
WHERE t.id IS NULL
UNION ALL
SELECT 'task_snapshots.task_execution_id', count(*)
FROM public.task_snapshots s LEFT JOIN public.task_executions e ON e.id = s.task_execution_id
WHERE e.id IS NULL
UNION ALL
SELECT 'task_execution_participants.task_execution_id', count(*)
FROM public.task_execution_participants p LEFT JOIN public.task_executions e ON e.id = p.task_execution_id
WHERE e.id IS NULL
UNION ALL
SELECT 'task_execution_participants.member_id', count(*)
FROM public.task_execution_participants p LEFT JOIN public.members m ON m.id = p.member_id
WHERE m.id IS NULL
UNION ALL
SELECT 'push_subscriptions.member_id', count(*)
FROM public.push_subscriptions p LEFT JOIN public.members m ON m.id = p.member_id
WHERE m.id IS NULL
UNION ALL
SELECT 'member_metas.member_id', count(*)
FROM public.member_metas e LEFT JOIN public.members m ON m.id = e.member_id
WHERE m.id IS NULL
ORDER BY relation;

-- These are counts, not emails, names, hashes, IDs, Push keys, or other real user data.
\echo [member_email_counts]
SELECT count(*) AS total_members,
       count(*) FILTER (WHERE email LIKE 'dummy-%@example.com') AS dummy_email_count,
       count(*) FILTER (WHERE email IS NULL OR email !~ '^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+$')
           AS invalid_email_count
FROM public.members;

\echo [member_empty_inconsistency]
SELECT NOT EXISTS (SELECT 1 FROM public.members) AND (
    EXISTS (SELECT 1 FROM public.task_definitions)
    OR EXISTS (SELECT 1 FROM public.task_recurrences)
    OR EXISTS (SELECT 1 FROM public.task_executions)
    OR EXISTS (SELECT 1 FROM public.task_snapshots)
    OR EXISTS (SELECT 1 FROM public.task_execution_participants)
    OR EXISTS (SELECT 1 FROM public.push_subscriptions)
    OR EXISTS (SELECT 1 FROM public.member_metas)
    OR EXISTS (SELECT 1 FROM public.outbox)
    OR EXISTS (SELECT 1 FROM public.completed_domain_events)
) AS members_empty_but_other_rows;

-- Do not return payload, error_message, aggregate_id, event_id or a raw unknown status.
\echo [outbox]
SELECT count(*) AS total,
       count(*) FILTER (WHERE status = 'PENDING') AS pending,
       count(*) FILTER (WHERE status = 'PUBLISHED') AS published,
       count(*) FILTER (WHERE status = 'PROCESSED') AS processed,
       count(*) FILTER (WHERE status = 'FAILED') AS failed,
       count(*) FILTER (WHERE status NOT IN ('PENDING','PUBLISHED','PROCESSED','FAILED')) AS other_status,
       count(*) FILTER (WHERE status = 'PUBLISHED' AND NOT EXISTS (
           SELECT 1 FROM public.completed_domain_events c WHERE c.event_id = o.id
       )) AS published_without_completion,
       EXTRACT(EPOCH FROM (transaction_timestamp() - min(created_at) FILTER (WHERE status = 'PENDING')))::bigint
           AS oldest_pending_age_seconds
FROM public.outbox o;

ROLLBACK;
\echo INVENTORY_COMPLETE
