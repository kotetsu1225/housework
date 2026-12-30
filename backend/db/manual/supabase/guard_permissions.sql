-- Explicit historical V24 or approved final V25 notification-ledger contract.
DO $$
DECLARE
    expected text[] := ARRAY[
        'tenants','members','task_definitions','task_recurrences','task_executions','task_snapshots',
        'task_execution_participants','push_subscriptions','member_metas','outbox',
        'completed_domain_events','flyway_schema_history'
    ];
    role_name text;
    expected_version integer;
BEGIN
    IF current_setting('housework.expected_version') NOT IN ('24','25') THEN
        RAISE EXCEPTION 'explicit schema_version 24 or 25 required; other versions require approved allowlist';
    END IF;
    expected_version := current_setting('housework.expected_version')::integer;
    IF expected_version=25 THEN
        expected := expected || ARRAY['scheduled_notification_deliveries'];
    END IF;
    IF current_user <> 'housework' OR current_database() <> current_setting('housework.expected_db') THEN
        RAISE EXCEPTION 'wrong DB or dedicated owner required';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
                   WHERE n.nspname='public' AND c.relname='flyway_schema_history' AND c.relkind='r') THEN
        RAISE EXCEPTION 'Flyway history missing';
    END IF;
    IF NOT (SELECT COALESCE(count(*)=expected_version AND count(*) FILTER (WHERE success)=expected_version
                  AND array_agg(version::text ORDER BY installed_rank)=ARRAY(SELECT generate_series(1,expected_version)::text),false)
            FROM public.flyway_schema_history) THEN
        RAISE EXCEPTION 'exact successful Flyway history required for approved version %',expected_version;
    END IF;
    IF (SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
        WHERE n.nspname='public' AND c.relname=ANY(expected) AND c.relkind='r'
           AND c.relowner=(SELECT oid FROM pg_roles WHERE rolname='housework')) <> cardinality(expected)
       OR EXISTS (SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
                  WHERE n.nspname='public' AND c.relkind IN ('r','p','v','m','f','S')
                    AND NOT c.relname=ANY(expected)) THEN
        RAISE EXCEPTION 'unexpected schema, ownership or relation set; no blanket ACL changes';
    END IF;
    IF (SELECT count(*) FROM pg_roles WHERE rolname IN ('anon','authenticated','service_role')) <> 3 THEN
        RAISE EXCEPTION 'Supabase API role contract missing';
    END IF;
    FOREACH role_name IN ARRAY ARRAY['housework','housework_app'] LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname=role_name AND rolcanlogin
                       AND NOT rolsuper AND NOT rolcreatedb AND NOT rolcreaterole AND NOT rolinherit
                       AND NOT rolreplication AND NOT rolbypassrls)
           OR EXISTS (SELECT 1 FROM pg_auth_members m JOIN pg_roles r ON r.oid=m.member WHERE r.rolname=role_name) THEN
            RAISE EXCEPTION 'runtime role flags or outbound membership unsafe: %',role_name;
        END IF;
    END LOOP;
    IF NOT has_schema_privilege('housework_app','public','USAGE') OR
       has_schema_privilege('housework_app','public','CREATE') THEN
        RAISE EXCEPTION 'app schema privileges unexpected';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_publication_tables
               WHERE schemaname='public' AND tablename=ANY(expected)) THEN
        RAISE EXCEPTION 'Housework relation in publication; verify Realtime disabled';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
               WHERE n.nspname='public' AND p.proowner=(SELECT oid FROM pg_roles WHERE rolname='housework')
               AND p.oid IS DISTINCT FROM to_regprocedure('public.uuid_generate_v4()')) THEN
        RAISE EXCEPTION 'unexpected owner function; explicit approval and allowlist required';
    END IF;
END $$;
