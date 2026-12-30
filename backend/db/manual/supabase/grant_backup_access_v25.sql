-- Run as dedicated Housework owner after exact approved V25 migration/hardening.
\set ON_ERROR_STOP on
\if :{?expected_db}
\else
\set expected_db ''
\endif
\if :{?approval}
\else
\set approval ''
\endif
BEGIN;
SET LOCAL search_path=pg_catalog;
SET LOCAL housework.expected_db=:'expected_db';
SET LOCAL housework.expected_version='25';
SET LOCAL housework.approval=:'approval';
DO $$ BEGIN
    IF current_setting('housework.approval')<>'APPROVED_STAGING_BACKUP_ROLE' THEN
        RAISE EXCEPTION 'approved staging backup role required';
    END IF;
END $$;
\ir guard_permissions.sql
DO $$
DECLARE t text; cols text;
BEGIN
    IF NOT EXISTS(SELECT 1 FROM pg_roles r WHERE rolname='housework_backup' AND rolcanlogin
                  AND NOT rolsuper AND NOT rolcreatedb AND NOT rolcreaterole AND NOT rolinherit
                  AND NOT rolreplication AND rolbypassrls
                  AND NOT EXISTS(SELECT 1 FROM pg_auth_members m WHERE m.member=r.oid))
       OR has_schema_privilege('housework_backup','public','CREATE') THEN
        RAISE EXCEPTION 'backup role not safely provisioned';
    END IF;
    FOREACH t IN ARRAY ARRAY[
        'members','task_definitions','task_recurrences','task_executions','task_snapshots',
        'task_execution_participants','push_subscriptions','member_metas','outbox','completed_domain_events',
        'flyway_schema_history','tenants','scheduled_notification_deliveries'
    ] LOOP
        EXECUTE format('REVOKE ALL PRIVILEGES ON TABLE public.%I FROM housework_backup',t);
        SELECT string_agg(format('%I',attname),', ' ORDER BY attnum) INTO cols FROM pg_attribute
        WHERE attrelid=to_regclass(format('public.%I',t)) AND attnum>0 AND NOT attisdropped;
        EXECUTE format('REVOKE ALL PRIVILEGES (%s) ON TABLE public.%I FROM housework_backup',cols,t);
        EXECUTE format('GRANT SELECT ON TABLE public.%I TO housework_backup',t);
    END LOOP;
END $$;
-- No changes to owner/app/API roles or global default grants.
\ir assert_permissions.sql
COMMIT;
\echo BACKUP_SELECT_GRANTS_READY
