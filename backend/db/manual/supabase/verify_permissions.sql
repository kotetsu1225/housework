-- Historical V24 / final V25; read-only separate acceptance check.
\set ON_ERROR_STOP on
\if :{?schema_version}
\else
\set schema_version ''
\endif
\if :{?expected_db}
\else
\set expected_db ''
\endif
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL search_path = pg_catalog;
SET LOCAL housework.expected_db = :'expected_db';
SET LOCAL housework.expected_version = :'schema_version';
SET LOCAL row_security = off;
SET LOCAL statement_timeout = '15s';
\ir guard_permissions.sql
\ir assert_permissions.sql
ROLLBACK;
\echo PERMISSION_VERIFICATION_COMPLETE
