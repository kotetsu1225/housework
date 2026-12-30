-- Historical V24 and explicit owner-approved V25; future schema versions fail closed.
\set ON_ERROR_STOP on
\if :{?schema_version}
\else
\set schema_version ''
\endif
\if :{?expected_db}
\else
\set expected_db ''
\endif
\if :{?approval}
\else
\set approval ''
\endif
BEGIN;
SET LOCAL search_path = pg_catalog;
SET LOCAL housework.expected_db = :'expected_db';
SET LOCAL housework.expected_version = :'schema_version';
SET LOCAL housework.approval = :'approval';
DO $$ BEGIN
    IF current_setting('housework.approval') <> 'APPROVED_STAGING_HARDENING' THEN
        RAISE EXCEPTION 'explicit staging permission approval required';
    END IF;
END $$;
\ir guard_permissions.sql
\ir remove_default_grants.sql

DO $$
DECLARE
    table_name text; column_list text;
    expected text[] := ARRAY[
        'tenants','members','task_definitions','task_recurrences','task_executions','task_snapshots',
        'task_execution_participants','push_subscriptions','member_metas','outbox',
        'completed_domain_events','flyway_schema_history'
    ];
BEGIN
    IF current_setting('housework.expected_version')='25' THEN
        expected := expected || ARRAY['scheduled_notification_deliveries'];
    END IF;
    FOREACH table_name IN ARRAY expected LOOP
        EXECUTE format('REVOKE ALL PRIVILEGES ON TABLE public.%I FROM PUBLIC,anon,authenticated,service_role,housework_app',table_name);
        SELECT string_agg(format('%I',a.attname),', ' ORDER BY a.attnum) INTO column_list
        FROM pg_attribute a WHERE a.attrelid=to_regclass(format('public.%I',table_name)) AND a.attnum>0 AND NOT a.attisdropped;
        EXECUTE format('REVOKE ALL PRIVILEGES (%s) ON TABLE public.%I FROM PUBLIC,anon,authenticated,service_role,housework_app',column_list,table_name);
        IF table_name='tenants' THEN
            GRANT SELECT ON TABLE public.tenants TO housework_app;
        ELSIF table_name<>'flyway_schema_history' THEN
            EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.%I TO housework_app',table_name);
        END IF;
    END LOOP;
    -- No provider extension/other role changes. Only our owned wrapper, if present.
    IF EXISTS (SELECT 1 FROM pg_proc p WHERE p.oid=to_regprocedure('public.uuid_generate_v4()')
               AND p.proowner=(SELECT oid FROM pg_roles WHERE rolname='housework')) THEN
        REVOKE ALL PRIVILEGES ON FUNCTION public.uuid_generate_v4() FROM PUBLIC,anon,authenticated,service_role,housework_app;
        GRANT EXECUTE ON FUNCTION public.uuid_generate_v4() TO housework_app;
    END IF;
END $$;
\ir assert_permissions.sql
COMMIT;
\echo PERMISSION_HARDENING_COMPLETE
