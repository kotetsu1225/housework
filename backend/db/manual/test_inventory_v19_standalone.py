"""Offline PostgreSQL engine tests (no sockets permitted). Use test_inventory_v19.py for psql E2E.

Only psql's display directives and expected_db interpolation are translated. All actual SQL
queries, transaction and guard logic are loaded from inventory_v19.sql unchanged. The cluster
is initialized in a new temp directory; no existing DB, server or credentials are touched.
"""
from pathlib import Path
import os
import re
import subprocess
import tempfile
import unittest

HERE = Path(__file__).resolve().parent


class StandaloneInventoryTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.env = {k: v for k, v in os.environ.items() if not k.startswith("PG")}
        temp = tempfile.TemporaryDirectory(prefix="hw67-standalone-")
        cls.addClassCleanup(temp.cleanup)
        cls.root = Path(temp.name)
        cls.data = cls.root / "data"
        subprocess.run(
            ["initdb", "-D", str(cls.data), "-U", "inventory_owner",
             "-A", "trust", "--no-locale", "--encoding=UTF8"],
            env=cls.env, cwd=cls.root, check=True, capture_output=True, text=True,
        )
        version = subprocess.run(["postgres", "--version"], env=cls.env, check=True,
                                 capture_output=True, text=True).stdout
        if not re.search(r"PostgreSQL\) 17\.", version):
            raise RuntimeError(f"PostgreSQL 17 required for this source test: {version}")
        cls.sql("postgres", "CREATE DATABASE inventory_template;")
        for migration in sorted((HERE.parent / "migration").glob("V*__*.sql"),
                                key=lambda p: int(p.name[1:].split("__")[0])):
            if int(migration.name[1:].split("__")[0]) <= 19:
                cls.sql("inventory_template", migration.read_text())
        # Synthetic history only; migration checksum/real Flyway tested by #115/#123.
        cls.sql("inventory_template", """
            CREATE TABLE flyway_schema_history (
                installed_rank integer PRIMARY KEY, version varchar(50),
                checksum integer, success boolean NOT NULL
            );
            INSERT INTO flyway_schema_history
            SELECT i, i::text, i * 10, true FROM generate_series(1, 19) i;
        """)

    @classmethod
    def sql(cls, db, sql, *, check=True):
        # postgres --single -j reads until semicolon followed by two newlines. Remove blank
        # lines so this single input batch terminates once at EOF, including DO blocks.
        batch = "\n".join(line for line in sql.splitlines() if line.strip()) + "\n\n"
        result = subprocess.run(
            ["postgres", "--single", "-j", "-D", str(cls.data), db],
            env=cls.env, cwd=cls.root, input=batch, capture_output=True, text=True,
        )
        if check and (result.returncode != 0 or re.search(r"\b(?:ERROR|FATAL|PANIC):", result.stderr)):
            raise AssertionError(result.stdout + result.stderr)
        return result

    def setUp(self):
        self.db = "test_" + self._testMethodName
        self.sql("postgres", f"CREATE DATABASE {self.db} TEMPLATE inventory_template;")

    def inventory(self, expected=None):
        # Narrow translation: only psql's formatting, optional parameter and section markers.
        # Any newly introduced executable psql directive fails instead of being silently skipped.
        sql = []
        for line in (HERE / "inventory_v19.sql").read_text().splitlines():
            if line.startswith("\\echo "):
                marker = line.removeprefix("\\echo ").replace("'", "''")
                sql.append(f"SELECT '{marker}' AS section;")
            elif line.startswith(("\\pset ", "\\set ON_ERROR_STOP ", "\\set VERBOSITY ")) or line in (
                r"\if :{?expected_db}", r"\else", r"\set expected_db ''", r"\endif"
            ):
                continue
            elif line.startswith("\\"):
                raise AssertionError(f"unhandled psql metacommand: {line}")
            else:
                sql.append(line)
        # All values are synthetic database names; preserve psql literal escaping semantics.
        target = self.db if expected is None else expected
        safe_target = "'" + target.replace("'", "''") + "'"
        return self.sql(self.db, "\n".join(sql).replace(":'expected_db'", safe_target), check=False)

    def complete(self, result):
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotRegex(result.stderr, r"\b(?:ERROR|FATAL|PANIC):")
        self.assertIn('section = "INVENTORY_COMPLETE"', result.stdout)
        self.assertIn('transaction_read_only = "on"', result.stdout)

    def blocked(self, result, message):
        self.assertRegex(result.stderr, r"\bERROR:")
        self.assertIn(message, result.stderr)
        self.assertNotIn('section = "INVENTORY_COMPLETE"', result.stdout)
        self.assertNotIn('section = "[row_counts]"', result.stdout)

    def field(self, result, key, value):
        self.assertIn(f'{key} = "{value}"', result.stdout)

    def test_empty(self):
        result = self.inventory()
        self.complete(result)
        self.field(result, "total_members", "0")
        self.field(result, "dummy_email_count", "0")
        self.field(result, "invalid_email_count", "0")
        self.field(result, "members_empty_but_other_rows", "f")

    def test_populated_and_private_values_hidden(self):
        self.sql(self.db, """
            INSERT INTO members(id,name,role,password_hash,email) VALUES
            ('11111111-1111-4111-8111-111111111111','fixture-private-name-1','FATHER','fixture-private-hash','fixture@example.invalid'),
            ('22222222-2222-4222-8222-222222222222','fixture-private-name-2','MOTHER','fixture-private-hash','dummy-test@example.com'),
            ('33333333-3333-4333-8333-333333333333','fixture-private-name-3','BROTHER','fixture-private-hash','not-an-email');
            INSERT INTO push_subscriptions(member_id,endpoint,p256dh_key,auth_key) VALUES
            ('11111111-1111-4111-8111-111111111111','fixture-private-endpoint','fixture-private-p256dh','fixture-private-auth');
            INSERT INTO outbox(event_type, aggregate_type, aggregate_id, payload, status, error_message)
            SELECT 'fixture-event','fixture-aggregate','44444444-4444-4444-8444-444444444444'::uuid,
                   '{"secret":"fixture-private-payload"}', s, 'fixture-private-error'
            FROM (VALUES ('PENDING'), ('PUBLISHED'), ('PROCESSED'), ('FAILED'), ('fixture-private-unknown-status')) st(s);
        """)
        result = self.inventory()
        self.complete(result)
        for key, value in {
            "total_members": 3, "dummy_email_count": 1, "invalid_email_count": 1,
            "total": 5, "pending": 1, "published": 1, "processed": 1, "failed": 1,
            "other_status": 1, "published_without_completion": 1,
        }.items():
            self.field(result, key, str(value))
        for private in ("fixture-private", "fixture@example.invalid", "dummy-test@example.com",
                        "not-an-email", "11111111-1111-4111-8111-111111111111",
                        "44444444-4444-4444-8444-444444444444"):
            self.assertNotIn(private, result.stdout + result.stderr)
        unchanged = self.sql(self.db, "SELECT count(*) AS member_count FROM public.members;")
        self.field(unchanged, "member_count", "3")

    def test_wrong_database(self):
        self.blocked(self.inventory(expected="unrelated_db"), "unexpected database")

    def test_missing_expected_database(self):
        self.blocked(self.inventory(expected=""), "expected_db must be supplied")

    def test_v20_history(self):
        self.sql(self.db, "INSERT INTO flyway_schema_history VALUES (20,'20',200,true);")
        self.blocked(self.inventory(), "expected exact successful V1-V19 history")

    def test_failed_history(self):
        self.sql(self.db, "UPDATE flyway_schema_history SET success=false WHERE version='19';")
        self.blocked(self.inventory(), "expected exact successful V1-V19 history")

    def test_missing_table(self):
        self.sql(self.db, "DROP TABLE member_metas;")
        self.blocked(self.inventory(), "one or more expected V19 tables are missing")

    def test_tenant_column(self):
        self.sql(self.db, "ALTER TABLE members ADD COLUMN tenant_id uuid;")
        self.blocked(self.inventory(), "unexpected tenant_id column at V19")

    def test_unknown_table(self):
        self.sql(self.db, "CREATE TABLE unrelated_table(id integer);")
        self.blocked(self.inventory(), "unexpected public tables")

    def test_rls_drift(self):
        self.sql(self.db, "ALTER TABLE members ENABLE ROW LEVEL SECURITY;")
        self.blocked(self.inventory(), "unexpected V19 table kind or RLS state")

    def test_orphan_and_memberless_data(self):
        self.sql(self.db, """
            ALTER TABLE member_metas DROP CONSTRAINT member_metas_member_id_fkey;
            INSERT INTO member_metas(member_id,key,value) VALUES
            ('55555555-5555-4555-8555-555555555555'::uuid,'fixture-private-key',true);
        """)
        result = self.inventory()
        self.complete(result)
        self.field(result, "members_empty_but_other_rows", "t")
        self.field(result, "orphan_count", "1")
        self.assertNotIn("fixture-private-key", result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
