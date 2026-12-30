"""Real PG17 + pg_dump/pg_restore rehearsal, private synthetic cluster only.

This emulates provider roles and extension placement; actual managed Supabase
permissions, TLS, REST/GraphQL and pool limits remain external acceptance gates.
"""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest
import sys
from archive_plan import dump_arguments, restore_arguments, tables, validate_toc

HERE=Path(__file__).resolve().parent
MIGRATIONS=HERE.parent.parent / "migration"
sys.path.insert(0,str(HERE.parents[3]/"infra/backup"))
from runner import parse_copy_counts,preflight_sql,checked_preflight,Config
PORT="55468"
SCHEMA_VERSION=int(os.getenv("HW_REHEARSAL_SCHEMA_VERSION","24"))
if SCHEMA_VERSION not in (24,25):
    raise ValueError("only explicit V24/V25 test contract supported")
MEMBER="11111111-1111-4111-8111-111111111111"
DEFINITION="22222222-2222-4222-8222-222222222222"
EXECUTION="33333333-3333-4333-8333-333333333333"
EVENT="44444444-4444-4444-8444-444444444444"


class SupabaseRehearsalTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if SCHEMA_VERSION==25 and not (MIGRATIONS/"V25__create_scheduled_notification_deliveries.sql").is_file():
            raise RuntimeError("V25 contract cannot be tested until the real #121 migration exists")
        cls.env={k:v for k,v in os.environ.items() if not k.startswith("PG")}
        temp=tempfile.TemporaryDirectory(prefix="hw123-rehearsal-")
        cls.addClassCleanup(temp.cleanup)
        cls.root=Path(temp.name); cls.data=cls.root/"data"
        cls.command(["initdb","-D",str(cls.data),"-U","fixture_super","-A","trust","--no-locale","--encoding=UTF8"])
        try:
            cls.command(["pg_ctl","-D",str(cls.data),"-l",str(cls.root/"pg.log"),
                     "-o",f"-k {cls.root} -p {PORT} -c listen_addresses=''","-w","start"])
        except AssertionError as exc:
            log=cls.root/"pg.log"
            raise AssertionError(str(exc)+(log.read_text() if log.exists() else "")) from exc
        cls.addClassCleanup(lambda: cls.command(["pg_ctl","-D",str(cls.data),"-w","stop","-m","fast"]))
        cls.psql("postgres","-c","""
            CREATE ROLE postgres LOGIN NOSUPERUSER CREATEROLE BYPASSRLS;
            CREATE ROLE anon NOLOGIN;
            CREATE ROLE authenticated NOLOGIN;
            CREATE ROLE service_role NOLOGIN BYPASSRLS;
        """)
        cls.create_db("source_v19","fixture_super")
        cls.migrate("source_v19","fixture_super",1,19)
        cls.psql("source_v19","-c",f"""
            CREATE TABLE flyway_schema_history(installed_rank integer PRIMARY KEY, version varchar(50),
                checksum integer, success boolean NOT NULL);
            INSERT INTO flyway_schema_history SELECT i,i::text,i*10,true FROM generate_series(1,19) i;
            INSERT INTO members(id,name,role,password_hash,email) VALUES
                ('{MEMBER}','fixture-member','FATHER','fake-hash','fixture@example.invalid');
            INSERT INTO task_definitions(id,name,scope,schedule_type,scheduled_start_time,scheduled_end_time)
                VALUES ('{DEFINITION}','fixture-task','FAMILY','RECURRING','2026-01-01 09:00Z','2026-01-01 09:30Z');
            INSERT INTO task_recurrences(task_definition_id,pattern_type,daily_skip_weekends,start_date)
                VALUES ('{DEFINITION}','DAILY',false,'2026-01-01');
            INSERT INTO task_executions(id,task_definition_id,scheduled_date) VALUES
                ('{EXECUTION}','{DEFINITION}','2026-01-01');
            INSERT INTO task_snapshots(task_execution_id,name,definition_version,scheduled_start_time,scheduled_end_time)
                VALUES ('{EXECUTION}','fixture-snapshot',1,'2026-01-01 09:00Z','2026-01-01 09:30Z');
            INSERT INTO task_execution_participants(task_execution_id,member_id) VALUES ('{EXECUTION}','{MEMBER}');
            INSERT INTO push_subscriptions(member_id,endpoint,p256dh_key,auth_key)
                VALUES ('{MEMBER}','fixture-endpoint','fixture-p256','fixture-auth');
            INSERT INTO member_metas(member_id,key,value) VALUES ('{MEMBER}','fixture-key',true);
            INSERT INTO outbox(id,event_type,aggregate_type,aggregate_id,payload,status)
                VALUES ('{EVENT}','TaskDefinitionDeleted','TaskDefinition','{DEFINITION}','{{"fixture":true}}','PROCESSED');
            INSERT INTO completed_domain_events(event_id,event_type) VALUES ('{EVENT}','TaskDefinitionDeleted');
            CREATE SCHEMA outside_scope;
            CREATE TABLE outside_scope.private_marker(value text);
            INSERT INTO outside_scope.private_marker VALUES ('fixture-only-marker');
        """)
        cls.prepare_target("target_v19")
        cls.prepare_target("recovery_v24")
        service=cls.root/"pg_service.conf"
        service.write_text("".join(
            f"[{name}]\nhost={cls.root}\nport={PORT}\ndbname={name}\nuser={user}\n"
            for name,user in (("source_v19","fixture_super"),("target_v19","housework"),("recovery_v24","housework"))
        ))
        cls.env["PGSERVICEFILE"]=str(service)
        cls.archive19=cls.root/"source-v19.dump"
        cls.archive24=cls.root/"source-v24.dump"
        cls.command(dump_arguments("source_v19",cls.archive19,19))
        cls.toc19=cls.command(["pg_restore","--list",str(cls.archive19)]).stdout
        validate_toc(cls.toc19,19)
        cls.command(restore_arguments("target_v19",cls.archive19))
        # Verify V19 restore exact synthetic row contents before any migration.
        cls.source19=cls.fingerprints("source_v19","fixture_super",19)
        cls.target19=cls.fingerprints("target_v19","housework",19)
        cls.migrate("target_v19","housework",20,SCHEMA_VERSION)
        cls.psql("target_v19","-c",f"INSERT INTO flyway_schema_history SELECT i,i::text,i*10,true FROM generate_series(20,{SCHEMA_VERSION}) i;",user="housework")
        # Deliberately reproduce broad V21 grants and API grants/column grants/default leaks.
        cls.psql("target_v19","-c","""
            GRANT SELECT ON TABLE public.members TO anon;
            GRANT SELECT(email) ON TABLE public.members TO authenticated;
            GRANT SELECT ON TABLE public.flyway_schema_history TO PUBLIC;
            GRANT SELECT ON TABLE public.outbox TO service_role;
            ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT ON TABLES TO anon;
        """,user="housework")
        cls.before_harden=cls.psql("target_v19","-At","-c",
            "SELECT has_table_privilege('housework_app','public.flyway_schema_history','SELECT');",user="housework").stdout.strip()
        cls.harden("target_v19")
        cls.psql("target_v19","-c","""
            INSERT INTO tenants(id,family_name,email) VALUES ('55555555-5555-4555-8555-555555555555','fixture-family-b','b@example.invalid');
            INSERT INTO members(id,name,role,password_hash,email,tenant_id)
                VALUES ('66666666-6666-4666-8666-666666666666','fixture-b','MOTHER','fake-hash','member-b@example.invalid','55555555-5555-4555-8555-555555555555');
        """,user="housework")
        if SCHEMA_VERSION==25:
            cls.psql("target_v19","-c",f"""
                INSERT INTO scheduled_notification_deliveries(tenant_id,job,recipient_member_id,subscription_id,channel,delivery_key,state,sent_at)
                SELECT m.tenant_id,'tomorrow',m.id,p.id,'webpush','fixture-day','SENT','2026-01-01T00:00:00Z'
                FROM members m JOIN push_subscriptions p ON p.member_id=m.id WHERE m.id='{MEMBER}'
            """,user="housework")
            cls.psql("target_v19","-v","expected_db=target_v19","-v","approval=APPROVED_STAGING_BACKUP_ROLE",
                     "-f",str(HERE/"bootstrap_backup_role.sql"),user="postgres")
            cls.psql("target_v19","-v","expected_db=target_v19","-v","approval=APPROVED_STAGING_BACKUP_ROLE",
                     "-f",str(HERE/"grant_backup_access_v25.sql"),user="housework")
            with service.open("a") as f:
                f.write(f"[target_backup]\nhost={cls.root}\nport={PORT}\ndbname=target_v19\nuser=housework_backup\n")
            cls.command(dump_arguments("target_backup",cls.archive24,SCHEMA_VERSION))
        else:
            cls.command(dump_arguments("target_v19",cls.archive24,SCHEMA_VERSION))
        cls.toc24=cls.command(["pg_restore","--list",str(cls.archive24)]).stdout
        validate_toc(cls.toc24,SCHEMA_VERSION)
        cls.command(restore_arguments("recovery_v24",cls.archive24))
        cls.harden("recovery_v24")

    @classmethod
    def command(cls,args,check=True,env=None):
        r=subprocess.run(args,cwd=cls.root,env=env or cls.env,capture_output=True,text=True)
        if check and r.returncode:
            raise AssertionError(f"{args[0]} failed: {r.stdout}\n{r.stderr}")
        return r

    @classmethod
    def psql(cls,db,*args,user="fixture_super",check=True):
        return cls.command(["psql","-X","-w","-v","ON_ERROR_STOP=1","-h",str(cls.root),"-p",PORT,
                        "-U",user,"-d",db,*args],check=check)

    @classmethod
    def create_db(cls,db,owner):
        cls.psql("postgres","-c",f"CREATE DATABASE {db} OWNER {owner}")

    @classmethod
    def migrate(cls,db,user,start,end):
        for f in sorted(MIGRATIONS.glob("V*__*.sql"),key=lambda p:int(p.name[1:].split("__")[0])):
            if start<=int(f.name[1:].split("__")[0])<=end:
                # V21's placeholder is skipped because app role already exists; inject only synthetic value.
                if f.name.startswith("V21__"):
                    tmp=cls.root/"fixture-v21.sql"
                    tmp.write_text(f.read_text().replace("${appRolePassword}","fixture-only-password"))
                    cls.psql(db,"-f",str(tmp),user=user)
                else:
                    cls.psql(db,"-f",str(f),user=user)

    @classmethod
    def prepare_target(cls,db):
        cls.create_db(db,"postgres")
        cls.psql(db,"-c","""
            CREATE SCHEMA extensions;
            CREATE EXTENSION "uuid-ossp" WITH SCHEMA extensions;
            CREATE SCHEMA auth;
            CREATE TABLE auth.fixture_marker(value text);
            GRANT USAGE ON SCHEMA auth TO anon;
            GRANT SELECT ON TABLE auth.fixture_marker TO anon;
            INSERT INTO auth.fixture_marker VALUES ('provider-fixture');
        """)
        cls.psql(db,"-v",f"expected_db={db}","-v","approval=APPROVED_EMPTY_STAGING",
                 "-f",str(HERE/"bootstrap_roles.sql"),user="postgres")
        cls.psql(db,"-v",f"expected_db={db}","-v","approval=APPROVED_EMPTY_STAGING",
                 "-f",str(HERE/"prepare_owner_before_restore.sql"),user="housework")

    @classmethod
    def harden(cls,db,check=True):
        return cls.psql(db,"-v",f"expected_db={db}","-v","approval=APPROVED_STAGING_HARDENING",
                        "-v",f"schema_version={SCHEMA_VERSION}","-f",str(HERE/"harden_permissions.sql"),user="housework",check=check)

    @classmethod
    def verify(cls,db,check=True):
        return cls.psql(db,"-v",f"expected_db={db}","-v",f"schema_version={SCHEMA_VERSION}","-f",str(HERE/"verify_permissions.sql"),
                        user="housework",check=check)

    @classmethod
    def fingerprints(cls,db,user,version):
        return {table:cls.psql(db,"-At","-c",
            f"SELECT count(*)||':'||md5(COALESCE(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text)::text,'[]')) FROM public.{table} t;",
            user=user).stdout.strip() for table in tables(version)}

    def test_v19_restore_exact_data_and_scope(self):
        self.assertEqual(self.source19,self.target19)
        self.assertTrue(all(x.startswith("1:") for k,x in self.target19.items() if k!="flyway_schema_history"))
        self.assertNotIn("outside_scope",self.toc19)
        self.assertNotIn("EXTENSION",self.toc19)
        self.assertEqual(self.psql("target_v19","-At","-c","SELECT to_regnamespace('outside_scope') IS NULL").stdout.strip(),"t")

    def test_v24_durable_backup_restore_exact_data_and_verify(self):
        self.assertEqual(self.fingerprints("target_v19","housework",SCHEMA_VERSION),self.fingerprints("recovery_v24","housework",SCHEMA_VERSION))
        self.assertIn("PERMISSION_VERIFICATION_COMPLETE",self.verify("recovery_v24").stdout)

    def test_owner_role_and_history_protection(self):
        self.assertEqual(self.before_harden,"t")
        for action in (
            "SELECT * FROM public.flyway_schema_history",
            "INSERT INTO public.flyway_schema_history VALUES (99,'99',0,true)",
            "UPDATE public.flyway_schema_history SET success=false WHERE false",
            "DELETE FROM public.flyway_schema_history WHERE false",
            "SET ROLE housework",
        ):
            with self.subTest(action=action):
                r=self.psql("target_v19","-c",action,user="housework_app",check=False)
                self.assertNotEqual(r.returncode,0)
                self.assertIn("permission denied",r.stderr)
        self.assertEqual(self.psql("target_v19","-At","-c","SELECT count(*) FROM public.flyway_schema_history",user="housework").stdout.strip(),str(SCHEMA_VERSION))

    def test_api_roles_and_column_leaks_denied_but_provider_untouched(self):
        for role in ("anon","authenticated","service_role"):
            for action in ("SELECT email FROM public.members","SELECT * FROM public.outbox","SELECT * FROM public.flyway_schema_history","SELECT public.uuid_generate_v4()"):
                with self.subTest(role=role,action=action):
                    # API roles NOLOGIN in real Supabase, but simulate their effective permissions via SET ROLE:
                    r=self.psql("target_v19","-c",f"BEGIN; SET LOCAL app.current_tenant_id='55555555-5555-4555-8555-555555555555'; SET LOCAL ROLE {role}; {action}; ROLLBACK",check=False)
                    self.assertNotEqual(r.returncode,0);self.assertIn("permission denied",r.stderr)
        self.assertEqual(self.psql("target_v19","-At","-c","SET ROLE anon; SELECT value FROM auth.fixture_marker").stdout.strip().splitlines()[-1],"provider-fixture")

    def test_rls_context_and_role_isolation(self):
        a=self.psql("target_v19","-At","-c",f"SELECT tenant_id FROM public.members WHERE id='{MEMBER}'",user="housework").stdout.strip()
        b="55555555-5555-4555-8555-555555555555"
        for tenant in (a,b):
            r=self.psql("target_v19","-At","-c",f"BEGIN; SET LOCAL app.current_tenant_id='{tenant}'; SELECT count(*) FROM public.members; ROLLBACK",user="housework_app")
            self.assertIn("1",r.stdout.splitlines())
        denied=self.psql("target_v19","-c",f"""
            BEGIN; SET LOCAL app.current_tenant_id='{a}';
            INSERT INTO public.members(name,role,password_hash,email,tenant_id)
            VALUES ('cross-fixture','BROTHER','fake','cross@example.invalid','{b}'); ROLLBACK
        """,user="housework_app",check=False)
        self.assertNotEqual(denied.returncode,0); self.assertIn("row-level security",denied.stderr)

    def test_wrapper_uuid_v4_and_extension_not_moved(self):
        r=self.psql("target_v19","-At","-c","SELECT substring(public.uuid_generate_v4()::text from 15 for 1)",user="housework_app")
        self.assertEqual(r.stdout.strip(),"4")
        provider_schema=self.psql("target_v19","-At","-c",
            "SELECT n.nspname FROM pg_extension e JOIN pg_namespace n ON n.oid=e.extnamespace WHERE e.extname='uuid-ossp'").stdout.strip()
        self.assertEqual(provider_schema,"extensions")

    def test_hardening_repeatable(self):
        self.assertIn("PERMISSION_HARDENING_COMPLETE",self.harden("target_v19").stdout)
        self.assertIn("PERMISSION_VERIFICATION_COMPLETE",self.verify("target_v19").stdout)

    def test_final_ledger_expected_contract(self):
        if SCHEMA_VERSION==24:
            self.assertEqual(self.psql("target_v19","-At","-c","SELECT to_regclass('public.scheduled_notification_deliveries') IS NULL",user="housework").stdout.strip(),"t")
            return
        self.assertEqual(self.psql("target_v19","-At","-c","SELECT count(*) FROM scheduled_notification_deliveries",user="housework").stdout.strip(),"1")
        tenant_a=self.psql("target_v19","-At","-c",f"SELECT tenant_id FROM public.members WHERE id='{MEMBER}'",user="housework").stdout.strip()
        for tenant,expected in ((tenant_a,"1"),("55555555-5555-4555-8555-555555555555","0")):
            r=self.psql("target_v19","-At","-c",f"BEGIN; SET LOCAL app.current_tenant_id='{tenant}'; SELECT count(*) FROM scheduled_notification_deliveries; ROLLBACK",user="housework_app")
            self.assertIn(expected,r.stdout.splitlines())
        for role in ("anon","authenticated","service_role"):
            r=self.psql("target_v19","-c",f"BEGIN; SET LOCAL app.current_tenant_id='55555555-5555-4555-8555-555555555555'; SET LOCAL ROLE {role}; SELECT * FROM scheduled_notification_deliveries; ROLLBACK",check=False)
            self.assertNotEqual(r.returncode,0)
            self.assertIn("permission denied",r.stderr)

    def test_archive_copy_counts_and_dedicated_backup_role(self):
        with subprocess.Popen(["pg_restore","--data-only","--no-owner","--no-acl","--file=-",str(self.archive24)],
                              env=self.env,stdout=subprocess.PIPE,stderr=subprocess.DEVNULL) as p:
            counts=parse_copy_counts(p.stdout,SCHEMA_VERSION)
            self.assertEqual(p.wait(timeout=60),0)
        self.assertEqual(counts,{t:int(v.split(":")[0]) for t,v in self.fingerprints("target_v19","housework",SCHEMA_VERSION).items()})
        if SCHEMA_VERSION==24:
            return
        cfg=Config("fixture","target_v19","housework_backup","fixture-password","age1"+"a"*58,"fixture-bucket")
        r=self.psql("target_v19","-q","-At","-c",preflight_sql(),user="housework_backup")
        self.assertEqual(checked_preflight(r.stdout,cfg)["history_ok"],True)
        self.assertEqual(self.psql("target_v19","-At","-c","SELECT count(*) FROM members",user="housework_backup").stdout.strip(),"2")
        for query in ("DELETE FROM members WHERE false","UPDATE members SET name='bad' WHERE false",
                      "CREATE TABLE forbidden_fixture(id integer)","SET ROLE housework"):
            denied=self.psql("target_v19","-c",query,user="housework_backup",check=False)
            self.assertNotEqual(denied.returncode,0)
            self.assertIn("permission denied",denied.stderr)

    def test_guard_rejects_unapproved_future_version(self):
        future=SCHEMA_VERSION+1
        self.psql("target_v19","-c",f"INSERT INTO flyway_schema_history VALUES ({future},'{future}',250,true)",user="housework")
        try:
            r=self.verify("target_v19",check=False)
            self.assertNotEqual(r.returncode,0)
            self.assertIn("exact successful Flyway history",r.stderr)
        finally:
            self.psql("target_v19","-c",f"DELETE FROM flyway_schema_history WHERE version='{future}'",user="housework")

    def test_guard_rejects_role_escalation(self):
        self.psql("postgres","-c","GRANT housework TO housework_app")
        try:
            r=self.verify("target_v19",check=False)
            self.assertNotEqual(r.returncode,0);self.assertIn("outbound membership unsafe",r.stderr)
        finally:
            self.psql("postgres","-c","REVOKE housework FROM housework_app")

    def test_unexpected_public_table_fails_without_changing_it(self):
        self.psql("target_v19","-c","CREATE TABLE public.unrelated_fixture(id integer); INSERT INTO public.unrelated_fixture VALUES (1)")
        try:
            r=self.harden("target_v19",check=False)
            self.assertNotEqual(r.returncode,0);self.assertIn("no blanket ACL changes",r.stderr)
            self.assertEqual(self.psql("target_v19","-At","-c","SELECT id FROM public.unrelated_fixture").stdout.strip(),"1")
        finally:
            self.psql("target_v19","-c","DROP TABLE public.unrelated_fixture")

    def test_restore_over_existing_target_fails_and_rolls_back(self):
        before=self.fingerprints("recovery_v24","housework",SCHEMA_VERSION)
        r=self.command(restore_arguments("recovery_v24",self.archive24),check=False)
        self.assertNotEqual(r.returncode,0)
        self.assertEqual(before,self.fingerprints("recovery_v24","housework",SCHEMA_VERSION))


if __name__=="__main__":
    unittest.main(verbosity=2)
