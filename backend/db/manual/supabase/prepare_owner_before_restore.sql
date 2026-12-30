-- #123: run as dedicated housework login, after bootstrap and before scoped restore.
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
SET LOCAL search_path = pg_catalog;
SET LOCAL housework.expected_db = :'expected_db';
SET LOCAL housework.approval = :'approval';
DO $$
BEGIN
    IF current_database() <> current_setting('housework.expected_db') OR
       current_setting('housework.approval') <> 'APPROVED_EMPTY_STAGING' OR
       current_user <> 'housework' THEN
        RAISE EXCEPTION 'verify approved empty staging DB and dedicated housework owner login';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
               WHERE n.nspname='public' AND c.relkind IN ('r','p','v','m','f','S')) THEN
        RAISE EXCEPTION 'target public schema is not empty';
    END IF;
END $$;
\ir remove_default_grants.sql

-- Source V19 dump defaults may name public.uuid_generate_v4(), while Supabase's
-- managed uuid-ossp is typically in extensions. Do not move/drop any extension.
-- The wrapper is only needed if uuid-ossp really resides in extensions.
DO $$
DECLARE ext_schema text;
BEGIN
    SELECT n.nspname INTO ext_schema FROM pg_extension e JOIN pg_namespace n ON n.oid=e.extnamespace
    WHERE e.extname='uuid-ossp';
    IF ext_schema IS NULL THEN
        RAISE EXCEPTION 'uuid-ossp extension missing; reconcile before restoration';
    ELSIF ext_schema='public' THEN
        IF to_regprocedure('public.uuid_generate_v4()') IS NULL THEN
            RAISE EXCEPTION 'public uuid-ossp function missing';
        END IF;
        -- Managed/source extension object is not ours. Leave it alone.
    ELSIF ext_schema='extensions' THEN
        IF to_regprocedure('public.uuid_generate_v4()') IS NULL THEN
            CREATE FUNCTION public.uuid_generate_v4()
                RETURNS uuid LANGUAGE sql VOLATILE SECURITY INVOKER
                SET search_path = pg_catalog
                AS 'SELECT pg_catalog.gen_random_uuid()';
        END IF;
        -- Existing owned wrapper may be reused only if precisely the reviewed implementation.
        IF NOT EXISTS (SELECT 1 FROM pg_proc p JOIN pg_language l ON l.oid=p.prolang
                       WHERE p.oid=to_regprocedure('public.uuid_generate_v4()')
                       AND p.proowner=(SELECT oid FROM pg_roles WHERE rolname='housework')
                       AND l.lanname='sql' AND p.prorettype='uuid'::regtype
                       AND p.prosrc='SELECT pg_catalog.gen_random_uuid()'
                       AND NOT p.prosecdef AND p.provolatile='v'
                       AND p.proconfig=ARRAY['search_path=pg_catalog']) THEN
            RAISE EXCEPTION 'unexpected existing public.uuid_generate_v4; do not replace it';
        END IF;
        REVOKE ALL PRIVILEGES ON FUNCTION public.uuid_generate_v4() FROM PUBLIC,anon,authenticated,service_role,housework_app;
        GRANT EXECUTE ON FUNCTION public.uuid_generate_v4() TO housework_app;
    ELSE
        RAISE EXCEPTION 'unexpected uuid-ossp schema; reconcile archive dependencies';
    END IF;
END $$;
COMMIT;
\echo OWNER_RESTORE_READY
