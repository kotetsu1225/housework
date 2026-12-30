-- Included by both guarded hardening and read-only verify. Test effective privileges,
-- not merely ACL rows, to catch PUBLIC, column grants and inherited memberships.
DO $$
DECLARE
    expected text[] := ARRAY[
        'tenants','members','task_definitions','task_recurrences','task_executions','task_snapshots',
        'task_execution_participants','push_subscriptions','member_metas','outbox',
        'completed_domain_events','flyway_schema_history'
    ];
    crud CONSTANT text[] := ARRAY['SELECT','INSERT','UPDATE','DELETE'];
    rights CONSTANT text[] := ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER','MAINTAIN'];
    table_name text; role_name text; privilege_name text; table_oid oid; allowed boolean;
BEGIN
    IF current_setting('housework.expected_version')='25' THEN
        expected := expected || ARRAY['scheduled_notification_deliveries'];
    END IF;
    FOREACH table_name IN ARRAY expected LOOP
        table_oid := to_regclass(format('public.%I',table_name));
        IF table_name <> 'flyway_schema_history' THEN
            IF NOT EXISTS (SELECT 1 FROM pg_class WHERE oid=table_oid AND relrowsecurity AND NOT relforcerowsecurity)
               OR (SELECT count(*) FROM pg_policy WHERE polrelid=table_oid) <> 1
               OR NOT EXISTS (SELECT 1 FROM pg_policy WHERE polrelid=table_oid AND polpermissive
                   AND polname=CASE WHEN table_name='tenants' THEN 'tenant_self_select_policy' ELSE 'tenant_isolation_policy' END
                   AND polcmd=CASE WHEN table_name='tenants' THEN 'r'::"char" ELSE '*'::"char" END) THEN
                RAISE EXCEPTION 'RLS configuration drift: %',table_name;
            END IF;
        END IF;
        FOREACH role_name IN ARRAY ARRAY['housework_app','anon','authenticated','service_role'] LOOP
            FOREACH privilege_name IN ARRAY rights LOOP
                allowed := role_name='housework_app' AND table_name<>'flyway_schema_history'
                    AND privilege_name=ANY(crud) AND (table_name<>'tenants' OR privilege_name='SELECT');
                IF has_table_privilege(role_name,table_oid,privilege_name) <> allowed OR
                   has_table_privilege(role_name,table_oid,privilege_name||' WITH GRANT OPTION') THEN
                    RAISE EXCEPTION 'unexpected effective table ACL: % % %',role_name,table_name,privilege_name;
                END IF;
                IF privilege_name IN ('SELECT','INSERT','UPDATE','REFERENCES')
                   AND has_any_column_privilege(role_name,table_oid,privilege_name) <> allowed THEN
                    RAISE EXCEPTION 'unexpected effective column ACL: % % %',role_name,table_name,privilege_name;
                END IF;
            END LOOP;
        END LOOP;
        IF EXISTS (SELECT 1 FROM pg_class c CROSS JOIN LATERAL
                   aclexplode(COALESCE(c.relacl,acldefault('r',c.relowner))) a
                   WHERE c.oid=table_oid AND a.grantee=0)
           OR EXISTS (SELECT 1 FROM pg_attribute col CROSS JOIN LATERAL aclexplode(col.attacl) a
                      WHERE col.attrelid=table_oid AND col.attnum>0 AND NOT col.attisdropped AND a.grantee=0) THEN
            RAISE EXCEPTION 'PUBLIC grant remains on %',table_name;
        END IF;
    END LOOP;
    FOREACH role_name IN ARRAY ARRAY['anon','authenticated','service_role'] LOOP
        IF pg_has_role(role_name,'housework','MEMBER') OR pg_has_role(role_name,'housework_app','MEMBER') THEN
            RAISE EXCEPTION 'API role may assume runtime roles: %',role_name;
        END IF;
    END LOOP;
    -- Future objects made by the dedicated owner default to owner only. Remove the global
    -- implicit PUBLIC function EXECUTE, not just schema defaults.
    IF EXISTS (SELECT 1 FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(d.defaclacl) a
               WHERE d.defaclrole=(SELECT oid FROM pg_roles WHERE rolname='housework')
                 AND d.defaclnamespace IN (0,(SELECT oid FROM pg_namespace WHERE nspname='public'))
                 AND d.defaclobjtype IN ('r','S','f')
                 AND a.grantee<>d.defaclrole)
       OR NOT EXISTS (SELECT 1 FROM pg_default_acl d
                      WHERE d.defaclrole=(SELECT oid FROM pg_roles WHERE rolname='housework')
                        AND d.defaclnamespace=0 AND d.defaclobjtype='f') THEN
        RAISE EXCEPTION 'unsafe Housework owner default ACL remains';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_proc p WHERE p.oid=to_regprocedure('public.uuid_generate_v4()')
               AND p.proowner=(SELECT oid FROM pg_roles WHERE rolname='housework')) THEN
        IF NOT has_function_privilege('housework_app','public.uuid_generate_v4()','EXECUTE') OR
           EXISTS (SELECT 1 FROM pg_proc p CROSS JOIN LATERAL aclexplode(COALESCE(p.proacl,acldefault('f',p.proowner))) a
                   WHERE p.oid=to_regprocedure('public.uuid_generate_v4()') AND a.grantee=0) THEN
            RAISE EXCEPTION 'UUID wrapper app/PUBLIC execute mismatch';
        END IF;
        FOREACH role_name IN ARRAY ARRAY['anon','authenticated','service_role'] LOOP
            IF has_function_privilege(role_name,'public.uuid_generate_v4()','EXECUTE') THEN
                RAISE EXCEPTION 'UUID wrapper exposed to %',role_name;
            END IF;
        END LOOP;
    END IF;
END $$;
