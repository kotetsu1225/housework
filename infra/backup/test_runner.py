"""No cloud access. Fake subprocess/store and encrypted-output/order assertions."""
from contextlib import redirect_stdout
from datetime import datetime,timezone
from pathlib import Path
from unittest.mock import patch, Mock
import io
import json
import os
import sys
import unittest
sys.path.insert(0,str(Path(__file__).resolve().parents[2]/"backend/db/manual/supabase"))
import runner
from archive_plan import tables


def env():
    return {"JDBC_DATABASE_URL":"jdbc:postgresql://aws-0-ap-northeast-1.pooler.supabase.com:5432/postgres?sslmode=verify-full&sslrootcert=/etc/housework-ca/root.crt",
            "BACKUP_PGUSER":"housework_backup.fixtureproject","BACKUP_PGPASSWORD":"fixture-secret-not-real",
            "BACKUP_ENCRYPTION_PUBLIC_KEY":"age1"+("a"*58),"BACKUP_BUCKET":"fixture-private-bucket"}


def preflight():
    return {"server_version_num":170012,"database":"postgres","db_size_bytes":10_000_000,
            "read_only":True,"history_ok":True,"scope_ok":True,"role_ok":True,"acl_ok":True}


def toc():
    return "\n".join([f"{i}; 1259 {i} TABLE public {t} housework" for i,t in enumerate(tables(25),1)]
                     +[f"{i}; 0 {i} TABLE DATA public {t} housework" for i,t in enumerate(tables(25),100)])


def copy_lines():
    result=[]
    for table in tables(25):
        result.extend([f"COPY public.{table} (value) FROM stdin;\n".encode(),b"fixture-row\n",b"COPY not SQL inside a row\n",b"\\.\n"])
    return result


class FakeRuntime:
    def preflight(self): return preflight()
    def dump(self,path):
        self.directory=path.parent
        path.write_bytes(b"plaintext-synthetic-archive")
    def toc(self,path): return toc()
    def counts(self,path): return {t:1 for t in tables(25)}
    def encrypt(self,plain,cipher):
        # Fake encryption marker for pipeline behavior only; actual age test is separate.
        cipher.write_bytes(b"FAKE-CIPHERTEXT:"+plain.read_bytes())


class FakeStore:
    def __init__(self,fail_at=None): self.objects=[];self.fail_at=fail_at
    def upload_immutable(self,path,name):
        if self.fail_at==len(self.objects)+1:
            raise RuntimeError("fixture-sensitive-error-not-to-log")
        if not path.name.endswith(".age") or not path.read_bytes().startswith(b"FAKE-CIPHERTEXT:"):
            raise AssertionError("attempted plaintext upload")
        if (path.parent/"archive.dump").exists():
            raise AssertionError("plaintext archive still present")
        if (path.parent/"manifest.json").exists():
            raise AssertionError("plaintext manifest still present")
        self.objects.append((name,path.read_bytes()))
        return str(len(self.objects)+100)


def run(runtime,store,messages):
    now=datetime(2026,12,30,3,tzinfo=timezone.utc)
    return runner.run_backup(runner.Config.from_env(env()),runtime,store,clock=lambda:now,
                             new_id=lambda:"1"*32,emit=messages.append)


class ConfigTest(unittest.TestCase):
    def test_valid_pooler_and_direct(self):
        c=runner.Config.from_env(env());self.assertEqual(c.user,"housework_backup.fixtureproject")
        self.assertNotIn("fixture-secret",repr(c))
        d=env();d["JDBC_DATABASE_URL"]="jdbc:postgresql://db.fixtureproject.supabase.co:5432/postgres?sslmode=verify-full&sslrootcert=/etc/housework-ca/root.crt"
        d["BACKUP_PGUSER"]="housework_backup"
        self.assertEqual(runner.Config.from_env(d).user,"housework_backup")

    def test_bad_url_role_and_secret_key(self):
        for key,value in (
            ("JDBC_DATABASE_URL",env()["JDBC_DATABASE_URL"].replace("verify-full","require")),
            ("JDBC_DATABASE_URL",env()["JDBC_DATABASE_URL"].replace(":5432",":6543")),
            ("JDBC_DATABASE_URL",env()["JDBC_DATABASE_URL"].replace("aws-0-ap-northeast-1.pooler.supabase.com","example.invalid")),
            ("JDBC_DATABASE_URL",env()["JDBC_DATABASE_URL"].replace("://","://user:secret@")),
            ("BACKUP_PGUSER","housework.fixtureproject"),("BACKUP_ENCRYPTION_PUBLIC_KEY","AGE-SECRET-KEY-FIXTURE"),
            ("BACKUP_BUCKET","gs://some-bucket"),("BACKUP_PGPASSWORD",""),
        ):
            with self.subTest(key=key):
                d=env();d[key]=value
                with self.assertRaisesRegex(runner.BackupError,"invalid_config"): runner.Config.from_env(d)

    def test_client_env_contains_only_dedicated_database_credentials(self):
        with patch.dict(os.environ,{"PGPASSWORD":"unrelated","APP_PGPASSWORD":"owner-secret","BACKUP_PGPASSWORD":"wrong"},clear=False):
            e=runner.Config.from_env(env()).client_env()
            self.assertEqual(e["PGPASSWORD"],env()["BACKUP_PGPASSWORD"])
            self.assertNotIn("APP_PGPASSWORD",e)
            self.assertEqual(e["PGSSLMODE"],"verify-full")
            self.assertIn("read_only=on",e["PGOPTIONS"])


class ReadOnlyTest(unittest.TestCase):
    def test_preflight_actual_gates(self):
        c=runner.Config.from_env(env())
        self.assertEqual(runner.checked_preflight(json.dumps(preflight()),c),preflight())
        for key,value in (("read_only",False),("scope_ok",False),("history_ok",False),("role_ok",False),
                          ("acl_ok",False),("server_version_num",180000),("db_size_bytes",True),("database","other")):
            p=preflight();p[key]=value
            with self.subTest(key=key),self.assertRaises(runner.BackupError):
                runner.checked_preflight(json.dumps(p),c)

    def test_copy_counts_not_data_output(self):
        self.assertEqual(runner.parse_copy_counts(copy_lines()),{t:2 for t in tables(25)})
        with self.assertRaises(runner.BackupError):runner.parse_copy_counts(copy_lines()[:-1])
        with self.assertRaises(runner.BackupError):runner.parse_copy_counts(copy_lines()+[b"COPY public.secret (value) FROM stdin;\n"])


class PipelineTest(unittest.TestCase):
    def test_archive_then_manifest_and_metric_last(self):
        rt=FakeRuntime();store=FakeStore();messages=[]
        run(rt,store,messages)
        self.assertEqual(messages,[{"metric":"db_size_bytes","value":10_000_000},{"metric":"backup_success","value":1}])
        self.assertRegex(store.objects[0][0],r"^backup/2026/12/30/.*\.dump\.age$")
        self.assertTrue(store.objects[1][0].endswith(".manifest.json.age"))
        manifest=json.loads(store.objects[1][1].removeprefix(b"FAKE-CIPHERTEXT:"))
        self.assertEqual(manifest["archive_object"],store.objects[0][0])
        self.assertEqual(manifest["archive_generation"],"101")
        self.assertEqual(manifest["archive_counts"],{t:1 for t in tables(25)})
        self.assertNotIn("fixture-secret",json.dumps(manifest))
        self.assertFalse(rt.directory.exists())

    def test_no_success_metric_on_failed_archive_or_manifest_upload(self):
        for fail in (1,2):
            msgs=[];rt=FakeRuntime();store=FakeStore(fail_at=fail)
            with self.subTest(fail=fail),self.assertRaises(RuntimeError):
                run(rt,store,msgs)
            self.assertNotIn({"metric":"backup_success","value":1},msgs)
            self.assertEqual(len(store.objects),fail-1)
            self.assertFalse(rt.directory.exists())

    def test_scope_or_count_failure_never_uploads(self):
        for method,bad in (("toc",lambda _:toc()+"\n300; 0 0 TABLE auth users owner"),("counts",lambda _:{"members":1})):
            msgs=[];rt=FakeRuntime();store=FakeStore()
            setattr(rt,method,bad)
            with self.subTest(method=method),self.assertRaises(runner.BackupError):run(rt,store,msgs)
            self.assertEqual(store.objects,[])
            self.assertFalse(rt.directory.exists())

    def test_encryption_failure_never_uploads(self):
        msgs=[];rt=FakeRuntime();store=FakeStore()
        rt.encrypt=Mock(side_effect=runner.BackupError("encrypt"))
        with self.assertRaises(runner.BackupError):run(rt,store,msgs)
        self.assertEqual(store.objects,[])
        self.assertFalse(rt.directory.exists())

    def test_config_failure_has_only_safe_failure_metric(self):
        with patch.dict(os.environ,{},clear=True),redirect_stdout(io.StringIO()) as capture:
            self.assertEqual(runner.main(),1)
        output=json.loads(capture.getvalue())
        self.assertEqual(output,{"metric":"backup_success","value":0,"severity":"ERROR","stage":"invalid_config"})


class GcsStoreTest(unittest.TestCase):
    def test_immutable_upload_precondition(self):
        client=Mock();blob=client.bucket.return_value.blob.return_value;blob.generation=123
        store=runner.GcsStore("fixture-private-bucket",client)
        self.assertEqual(store.upload_immutable(Path("/synthetic/file.age"),"fixture.age"),"123")
        blob.upload_from_filename.assert_called_once_with("/synthetic/file.age",content_type="application/octet-stream",
            if_generation_match=0,checksum="auto",retry=None,timeout=60)

if __name__=="__main__":unittest.main(verbosity=2)
