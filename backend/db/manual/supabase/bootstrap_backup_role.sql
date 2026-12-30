-- Dedicated backup reader requires actual all-row read capability without owner runtime secret.
-- Only the explicitly approved staging project; provider-managed role limitations are a stop gate.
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
SET LOCAL housework.approval=:'approval';
DO $$
BEGIN
    IF current_user<>'postgres' OR current_database()<>current_setting('housework.expected_db')
       OR current_setting('housework.approval')<>'APPROVED_STAGING_BACKUP_ROLE' THEN
        RAISE EXCEPTION 'approved staging backup role and managed administrator required';
    END IF;
    IF NOT EXISTS(SELECT 1 FROM pg_roles WHERE rolname='housework_backup') THEN
        -- A dedicated BYPASSRLS reader is required for a complete pg_dump, never a partial
        -- --enable-row-security dump. If managed postgres cannot grant this, STOP for review.
        CREATE ROLE housework_backup LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOREPLICATION BYPASSRLS;
    END IF;
    IF NOT EXISTS(SELECT 1 FROM pg_roles r WHERE rolname='housework_backup' AND rolcanlogin
                  AND NOT rolsuper AND NOT rolcreatedb AND NOT rolcreaterole AND NOT rolinherit
                  AND NOT rolreplication AND rolbypassrls
                  AND NOT EXISTS(SELECT 1 FROM pg_auth_members m WHERE m.member=r.oid)) THEN
        RAISE EXCEPTION 'existing backup role attributes/membership unsafe; do not change them';
    END IF;
END $$;
GRANT USAGE ON SCHEMA public TO housework_backup;
DO $$ BEGIN
    IF has_schema_privilege('housework_backup','public','CREATE') THEN
        RAISE EXCEPTION 'backup role has schema CREATE privilege';
    END IF;
END $$;
COMMIT;
\echo BACKUP_ROLE_READY
-- Separately use approved secure psql interactive \password housework_backup.
