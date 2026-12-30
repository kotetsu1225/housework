-- Included from an already guarded owner transaction. V21's blanket future app grants
-- are not part of the final allowlist; later migrations must grant their new tables explicitly.
ALTER DEFAULT PRIVILEGES FOR ROLE housework
    REVOKE ALL ON TABLES FROM PUBLIC, anon, authenticated, service_role, housework_app;
ALTER DEFAULT PRIVILEGES FOR ROLE housework IN SCHEMA public
    REVOKE ALL ON TABLES FROM PUBLIC, anon, authenticated, service_role, housework_app;
ALTER DEFAULT PRIVILEGES FOR ROLE housework
    REVOKE ALL ON SEQUENCES FROM PUBLIC, anon, authenticated, service_role, housework_app;
ALTER DEFAULT PRIVILEGES FOR ROLE housework IN SCHEMA public
    REVOKE ALL ON SEQUENCES FROM PUBLIC, anon, authenticated, service_role, housework_app;
-- PostgreSQL's built-in PUBLIC EXECUTE default is GLOBAL; a per-schema REVOKE alone does not remove it.
ALTER DEFAULT PRIVILEGES FOR ROLE housework
    REVOKE ALL ON FUNCTIONS FROM PUBLIC, anon, authenticated, service_role, housework_app;
ALTER DEFAULT PRIVILEGES FOR ROLE housework IN SCHEMA public
    REVOKE ALL ON FUNCTIONS FROM PUBLIC, anon, authenticated, service_role, housework_app;
