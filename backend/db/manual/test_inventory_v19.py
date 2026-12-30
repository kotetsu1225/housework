"""Run inventory_v19.sql against a disposable PG17 cluster, never an existing DB."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest

HERE = Path(__file__).resolve().parent
PORT = "55467"  # private Unix socket, no TCP listener; never the shared 5432/5433 services


class InventoryV19Test(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # Do not inherit production PG* connection settings, including PGOPTIONS.
        cls.env = {k: v for k, v in os.environ.items() if not k.startswith("PG")}
        temp = tempfile.TemporaryDirectory(prefix="hw67-inventory-")
        cls.addClassCleanup(temp.cleanup)
        cls.root = Path(temp.name)
        cls.data = cls.root / "data"
        subprocess.run(
            ["initdb", "-D", str(cls.data), "-U", "inventory_owner",
             "-A", "trust", "--no-locale", "--encoding=UTF8"],
            env=cls.env, cwd=cls.root, check=True, capture_output=True, text=True,
        )
        try:
            subprocess.run(
                ["pg_ctl", "-D", str(cls.data), "-l", str(cls.root / "pg.log"),
                 "-o", f"-k {cls.root} -p {PORT} -c listen_addresses=''",
                 "-w", "start"],
                env=cls.env, cwd=cls.root, check=True, capture_output=True, text=True,
            )
        except subprocess.CalledProcessError as exc:
            log = cls.root / "pg.log"
            raise RuntimeError(exc.stderr + (log.read_text() if log.exists() else "")) from exc
        cls.addClassCleanup(cls.stop)
        cls.psql("postgres", "-c", "CREATE DATABASE inventory_template")
        migrations = sorted(
            (HERE.parent / "migration").glob("V*__*.sql"),
            key=lambda p: int(p.name[1:].split("__")[0]),
        )
        for migration in migrations:
            if int(migration.name[1:].split("__")[0]) <= 19:
                cls.psql("inventory_template", "-f", str(migration))
        # The SQL under test reads the Flyway history. This is a deliberately synthetic
        # history; actual Flyway checksum/migration compatibility belongs to #115/#123.
        cls.psql("inventory_template", "-c", """
            CREATE TABLE flyway_schema_history (
                installed_rank integer PRIMARY KEY,
                version varchar(50),
                checksum integer,
                success boolean NOT NULL
            );
            INSERT INTO flyway_schema_history
            SELECT i, i::text, i * 10, true FROM generate_series(1, 19) i;
        """)

    @classmethod
    def stop(cls):
        subprocess.run(
            ["pg_ctl", "-D", str(cls.data), "-w", "stop", "-m", "fast"],
            env=cls.env, cwd=cls.root, check=True, capture_output=True, text=True,
        )

    @classmethod
    def psql(cls, db, *args, user="inventory_owner", check=True):
        return subprocess.run(
            ["psql", "-X", "-w", "-h", str(cls.root), "-p", PORT, "-U", user,
             "-d", db, "-v", "ON_ERROR_STOP=1", *args],
            env=cls.env, cwd=cls.root, check=check, capture_output=True, text=True,
        )

    def setUp(self):
        self.db = "test_" + self._testMethodName
        self.psql("postgres", "-c", f"CREATE DATABASE {self.db} TEMPLATE inventory_template")

    def inventory(self, *, expected=None, missing_expected=False, user="inventory_owner"):
        args = [] if missing_expected else ["-v", f"expected_db={expected or self.db}"]
        return self.psql(
            self.db, *args, "-f", str(HERE / "inventory_v19.sql"),
            user=user, check=False,
        )

    def assert_complete(self, result):
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("INVENTORY_COMPLETE", result.stdout)
        self.assertIn("[database]", result.stdout)
        self.assertIn("transaction_read_only", result.stdout)
        self.assertRegex(result.stdout, r",17\.[^,]+,on,")

    def assert_blocked(self, result, message):
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertIn(message, result.stderr)
        self.assertNotIn("INVENTORY_COMPLETE", result.stdout)
        self.assertNotIn("[row_counts]", result.stdout)

    def test_empty(self):
        result = self.inventory()
        self.assert_complete(result)
        self.assertIn("members,0", result.stdout)
        self.assertIn("outbox,0", result.stdout)
        self.assertIn("total_members,dummy_email_count,invalid_email_count\n0,0,0", result.stdout)
        self.assertIn("members_empty_but_other_rows\nf", result.stdout)

    def test_populated_counts_without_private_values(self):
        self.psql(self.db, "-c", """
            INSERT INTO members(id,name,role,password_hash,email) VALUES
            ('11111111-1111-4111-8111-111111111111','fixture-private-name-1','FATHER','fixture-private-hash','fixture@example.invalid'),
            ('22222222-2222-4222-8222-222222222222','fixture-private-name-2','MOTHER','fixture-private-hash','dummy-test@example.com'),
            ('33333333-3333-4333-8333-333333333333','fixture-private-name-3','BROTHER','fixture-private-hash','not-an-email');
            INSERT INTO push_subscriptions(member_id,endpoint,p256dh_key,auth_key) VALUES
            ('11111111-1111-4111-8111-111111111111','fixture-private-endpoint','fixture-private-p256dh','fixture-private-auth');
            INSERT INTO outbox(event_type, aggregate_type, aggregate_id, payload, status, error_message)
            SELECT 'fixture-event', 'fixture-aggregate',
                   '44444444-4444-4444-8444-444444444444'::uuid,
                   '{"secret":"fixture-private-payload"}', s,
                   'fixture-private-error'
            FROM (VALUES ('PENDING'), ('PUBLISHED'), ('PROCESSED'), ('FAILED'), ('fixture-private-unknown-status')) st(s);
        """)
        result = self.inventory()
        self.assert_complete(result)
        self.assertIn("members,3", result.stdout)
        self.assertIn("outbox,5", result.stdout)
        self.assertIn("push_subscriptions,1", result.stdout)
        self.assertIn("total_members,dummy_email_count,invalid_email_count\n3,1,1", result.stdout)
        self.assertRegex(result.stdout, r"\n5,1,1,1,1,1,1,\d+")
        for sensitive in (
            "fixture-private-name", "fixture-private-hash", "fixture@example.invalid",
            "dummy-test@example.com", "not-an-email", "fixture-private-endpoint",
            "fixture-private-p256dh", "fixture-private-auth", "fixture-private-payload",
            "fixture-private-error", "fixture-private-unknown-status",
            "11111111-1111-4111-8111-111111111111",
            "44444444-4444-4444-8444-444444444444",
        ):
            self.assertNotIn(sensitive, result.stdout + result.stderr)
        after = self.psql(self.db, "-At", "-c", "SELECT count(*) FROM public.members")
        self.assertEqual(after.stdout.strip(), "3")

    def test_wrong_database(self):
        self.assert_blocked(self.inventory(expected="unrelated_database"), "unexpected database")

    def test_missing_expected_database(self):
        self.assert_blocked(self.inventory(missing_expected=True), "expected_db must be supplied")

    def test_wrong_flyway_version(self):
        self.psql(self.db, "-c", "INSERT INTO flyway_schema_history VALUES (20,'20',200,true)")
        self.assert_blocked(self.inventory(), "expected exact successful V1-V19 history")

    def test_failed_flyway_migration(self):
        self.psql(self.db, "-c", "UPDATE flyway_schema_history SET success=false WHERE version='19'")
        self.assert_blocked(self.inventory(), "expected exact successful V1-V19 history")

    def test_missing_expected_table(self):
        self.psql(self.db, "-c", "DROP TABLE member_metas")
        self.assert_blocked(self.inventory(), "one or more expected V19 tables are missing")

    def test_unexpected_tenant_column(self):
        self.psql(self.db, "-c", "ALTER TABLE members ADD COLUMN tenant_id uuid")
        self.assert_blocked(self.inventory(), "unexpected tenant_id column at V19")

    def test_unexpected_public_table(self):
        self.psql(self.db, "-c", "CREATE TABLE unrelated_table(id integer)")
        self.assert_blocked(self.inventory(), "unexpected public tables")

    def test_rls_drift(self):
        self.psql(self.db, "-c", "ALTER TABLE members ENABLE ROW LEVEL SECURITY")
        self.assert_blocked(self.inventory(), "unexpected V19 table kind or RLS state")

    def test_detects_orphan_and_memberless_data(self):
        self.psql(self.db, "-c", """
            ALTER TABLE member_metas DROP CONSTRAINT member_metas_member_id_fkey;
            INSERT INTO member_metas(member_id,key,value) VALUES
            ('55555555-5555-4555-8555-555555555555'::uuid, 'fixture-private-key', true);
        """)
        result = self.inventory()
        self.assert_complete(result)
        self.assertIn("member_metas.member_id,1", result.stdout)
        self.assertIn("members_empty_but_other_rows\nt", result.stdout)
        self.assertNotIn("fixture-private-key", result.stdout + result.stderr)

    def test_incomplete_permissions_do_not_look_successful(self):
        self.psql("postgres", "-c", "CREATE ROLE inventory_limited LOGIN")
        self.psql(self.db, "-c", "GRANT SELECT ON public.flyway_schema_history TO inventory_limited")
        result = self.inventory(user="inventory_limited")
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertIn("permission denied", result.stderr)
        self.assertNotIn("INVENTORY_COMPLETE", result.stdout)


if __name__ == "__main__":
    unittest.main(verbosity=2)
