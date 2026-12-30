-- #123: dedicated EMPTY approved Supabase staging project only. No password literal.
-- Run as the project's managed postgres administrator after disabling Data API.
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
DECLARE
    role_name text;
BEGIN
    IF current_database() <> current_setting('housework.expected_db') OR
       current_setting('housework.approval') <> 'APPROVED_EMPTY_STAGING' OR
       current_user <> 'postgres' THEN
        RAISE EXCEPTION 'verify approved empty staging project, DB name, and postgres administrator first';
    END IF;
    -- V21 grants ON ALL TABLES IN public; a non-Housework public object would jeopardize it.
    IF EXISTS (SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
               WHERE n.nspname='public' AND c.relkind IN ('r','p','v','m','f','S')) THEN
        RAISE EXCEPTION 'public schema has pre-existing relations; do not bootstrap over existing data';
    END IF;
    IF (SELECT count(*) FROM pg_roles WHERE rolname IN ('anon','authenticated','service_role')) <> 3 THEN
        RAISE EXCEPTION 'Supabase API roles not found; reconcile project identity';
    END IF;
    FOREACH role_name IN ARRAY ARRAY['housework','housework_app'] LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname=role_name) THEN
            EXECUTE format('CREATE ROLE %I LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOREPLICATION NOBYPASSRLS', role_name);
        END IF;
        -- Never reset a preexisting role. Validate or fail; roles created by the provider may
        -- have reverse memberships (admin can manage app role), but runtime roles may not
        -- inherit or SET ROLE into any other role.
        IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname=role_name AND
                   (NOT rolcanlogin OR rolsuper OR rolcreatedb OR rolcreaterole OR rolinherit OR rolreplication OR rolbypassrls))
           OR EXISTS (SELECT 1 FROM pg_auth_members m JOIN pg_roles r ON r.oid=m.member WHERE r.rolname=role_name) THEN
            RAISE EXCEPTION 'existing role has unsafe flags or outbound membership: %', role_name;
        END IF;
    END LOOP;
END $$;

-- V21 explicitly repeats GRANT USAGE to app; owner needs grant option on USAGE only.
GRANT USAGE ON SCHEMA public TO housework WITH GRANT OPTION;
GRANT CREATE ON SCHEMA public TO housework;
GRANT USAGE ON SCHEMA public TO housework_app;
-- Do not revoke PUBLIC schema grants or provider-owned ACLs globally. Stop if inherited CREATE leaks.
DO $$ BEGIN
    IF has_schema_privilege('housework_app','public','CREATE') THEN
        RAISE EXCEPTION 'app role can CREATE in public; investigate inherited schema grants';
    END IF;
END $$;
COMMIT;
\echo BOOTSTRAP_ROLES_READY
-- Separately set passwords through psql's interactive \password housework / \password housework_app
-- in the approved secret handling flow. This script never writes a password or opens a session itself.
