"""One-shot V25 Housework backup: consistent scoped dump, local encryption, immutable upload.

No production data in stdout/stderr. GCS ADC; no private decryption key or owner role.
"""
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlsplit, parse_qs
import hashlib
import json
import logging
import os
import re
import subprocess
import tempfile
import uuid
from archive_plan import tables, validate_toc

VERSION=25
CA="/etc/housework-ca/root.crt"
EXPECTED=tables(VERSION)
SAFE_HOST=re.compile(r"^(?:db\.[a-z0-9]+\.supabase\.co|[a-z0-9-]+\.pooler\.supabase\.com)$")
SAFE_BUCKET=re.compile(r"^[a-z0-9][a-z0-9._-]{1,61}[a-z0-9]$")
SAFE_RECIPIENT=re.compile(r"^age1[0-9a-z]{20,100}$")
COPY_HEADER=re.compile(rb"^COPY public\.([a-z_]+) \(.+\) FROM stdin;\r?\n$")


class BackupError(Exception):
    """Only stable, non-sensitive stage codes are returned to caller."""


def base_env():
    return {k:v for k,v in os.environ.items() if k in ("PATH","HOME","LANG","LC_ALL","SSL_CERT_FILE","SSL_CERT_DIR")}


@dataclass(frozen=True,repr=False)
class Config:
    host: str
    database: str
    user: str
    password: str
    recipient: str
    bucket: str

    @classmethod
    def from_env(cls,env):
        try:
            url=env["JDBC_DATABASE_URL"]
            if not url.startswith("jdbc:postgresql://"):
                raise ValueError
            u=urlsplit(url.removeprefix("jdbc:"))
            params=parse_qs(u.query,strict_parsing=True)
            if (u.scheme!="postgresql" or u.username or u.password or u.fragment or
                not SAFE_HOST.fullmatch(u.hostname or "") or u.port!=5432 or u.path!="/postgres" or
                params!={"sslmode":["verify-full"],"sslrootcert":[CA]}):
                raise ValueError
            role=env["BACKUP_PGUSER"]
            if u.hostname.endswith(".pooler.supabase.com"):
                if not re.fullmatch(r"housework_backup\.[a-z0-9]+",role):
                    raise ValueError
            elif role!="housework_backup":
                raise ValueError
            password=env["BACKUP_PGPASSWORD"]
            recipient=env["BACKUP_ENCRYPTION_PUBLIC_KEY"]
            bucket=env["BACKUP_BUCKET"]
            if not password or not SAFE_RECIPIENT.fullmatch(recipient) or not SAFE_BUCKET.fullmatch(bucket):
                raise ValueError
            return cls(u.hostname,"postgres",role,password,recipient,bucket)
        except (KeyError, TypeError, ValueError):
            raise BackupError("invalid_config") from None

    def client_env(self):
        # Scoped credentials only to psql/pg_dump subprocess. Never include in CLI args/logs.
        env=base_env()
        env.update(PGHOST=self.host,PGPORT="5432",PGDATABASE=self.database,PGUSER=self.user,
                   PGPASSWORD=self.password,PGSSLMODE="verify-full",PGSSLROOTCERT=CA,
                   PGCONNECT_TIMEOUT="5",PGOPTIONS="-c default_transaction_read_only=on",
                   PGAPPNAME="housework-backup")
        return env


def preflight_sql():
    names=",".join("'"+x+"'" for x in EXPECTED)
    return f"""
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL search_path=pg_catalog;
SET LOCAL statement_timeout='15s';
WITH expected(name) AS (SELECT unnest(ARRAY[{names}]::text[])),
relations AS (SELECT c.oid,c.relname,c.relowner FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
              WHERE n.nspname='public' AND c.relkind='r' AND c.relname IN (SELECT name FROM expected)),
rights(name) AS (VALUES ('INSERT'),('UPDATE'),('DELETE'),('TRUNCATE'),('REFERENCES'),('TRIGGER'),('MAINTAIN'))
SELECT json_build_object(
    'server_version_num',current_setting('server_version_num')::int,
    'database',current_database(),'db_size_bytes',pg_database_size(current_database()),
    'read_only',current_setting('transaction_read_only')='on',
    'history_ok',(SELECT coalesce(count(*)=25 AND count(*) FILTER(WHERE success)=25 AND
        array_agg(version::text ORDER BY installed_rank)=ARRAY(SELECT generate_series(1,25)::text),false)
        FROM public.flyway_schema_history),
    'scope_ok',(SELECT count(*)={len(EXPECTED)} AND bool_and(relowner=(SELECT oid FROM pg_roles WHERE rolname='housework')) FROM relations)
        AND NOT EXISTS (SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
            WHERE n.nspname='public' AND c.relkind IN ('r','p','v','m','f','S')
            AND c.relname NOT IN (SELECT name FROM expected)),
    'role_ok',coalesce((SELECT rolname='housework_backup' AND rolcanlogin AND NOT rolsuper AND NOT rolcreaterole
        AND NOT rolcreatedb AND NOT rolreplication AND NOT rolinherit AND rolbypassrls
        AND NOT EXISTS(SELECT 1 FROM pg_auth_members m WHERE m.member=r.oid)
        FROM pg_roles r WHERE rolname=current_user),false),
    'acl_ok',NOT has_schema_privilege(current_user,'public','CREATE')
        AND (SELECT coalesce(bool_and(has_table_privilege(current_user,oid,'SELECT')
            AND NOT has_table_privilege(current_user,oid,'SELECT WITH GRANT OPTION')),false) FROM relations)
        AND NOT EXISTS(SELECT 1 FROM relations CROSS JOIN rights WHERE has_table_privilege(current_user,oid,rights.name))
        AND NOT EXISTS(SELECT 1 FROM relations WHERE has_any_column_privilege(current_user,oid,'INSERT')
            OR has_any_column_privilege(current_user,oid,'UPDATE') OR has_any_column_privilege(current_user,oid,'REFERENCES'))
);
ROLLBACK;
"""


def checked_preflight(raw,config):
    try:
        p=json.loads(raw)
        if not isinstance(p,dict) or type(p["server_version_num"]) is not int or not 170000<=p["server_version_num"]<180000:
            raise ValueError
        if p["database"]!=config.database or type(p["db_size_bytes"]) is not int or p["db_size_bytes"]<=0:
            raise ValueError
        if not all(p.get(x) is True for x in ("read_only","history_ok","scope_ok","role_ok","acl_ok")):
            raise ValueError
        return p
    except (KeyError, TypeError, ValueError):
        raise BackupError("preflight_gate") from None


def parse_copy_counts(lines,version=VERSION):
    """Count COPY rows from trusted locally produced archive, never emit row content."""
    expected=set(tables(version));counts={};current=None
    for line in lines:
        if current is not None:
            if line in (b"\\.\n",b"\\.\r\n",b"\\."):
                current=None
            else:
                counts[current]+=1
            continue
        if line.startswith(b"COPY "):
            m=COPY_HEADER.fullmatch(line)
            if not m:
                raise BackupError("archive_copy_format")
            name=m.group(1).decode("ascii")
            if name not in expected or name in counts:
                raise BackupError("archive_copy_scope")
            counts[name]=0;current=name
    if current is not None or set(counts)!=expected:
        raise BackupError("archive_copy_incomplete")
    return counts


def digest(path):
    h=hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda:f.read(1024*1024),b""):
            h.update(block)
    return h.hexdigest()


class Runtime:
    def __init__(self,config):
        self.config=config

    @staticmethod
    def command(args,code,*,env=None,timeout=120,stdout=subprocess.DEVNULL):
        try:
            r=subprocess.run(args,env=env if env is not None else base_env(),stdout=stdout,stderr=subprocess.DEVNULL,
                             check=True,timeout=timeout)
            return r.stdout
        except (OSError,subprocess.SubprocessError):
            raise BackupError(code) from None

    def preflight(self):
        raw=self.command(["psql","-X","-q","-w","-At","-v","ON_ERROR_STOP=1","-c",preflight_sql()],
                         "preflight",env=self.config.client_env(),timeout=30,stdout=subprocess.PIPE)
        return checked_preflight(raw,self.config)

    def dump(self,archive):
        args=["pg_dump","--format=custom","--strict-names","--no-acl","--no-large-objects",
              "--no-password","--lock-wait-timeout=3s",f"--file={archive}"]
        args += [f"--table=public.{name}" for name in EXPECTED]
        self.command(args,"dump",env=self.config.client_env(),timeout=240)

    def toc(self,archive):
        return self.command(["pg_restore","--list",str(archive)],"archive_list",stdout=subprocess.PIPE).decode()

    def counts(self,archive):
        try:
            with subprocess.Popen(["pg_restore","--data-only","--no-owner","--no-acl","--file=-",str(archive)],
                                  stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,env=base_env()) as p:
                try:
                    counts=parse_copy_counts(p.stdout)
                except BaseException:
                    p.kill();raise
                if p.wait(timeout=120)!=0:
                    raise BackupError("archive_count")
                return counts
        except (OSError,subprocess.SubprocessError):
            raise BackupError("archive_count") from None

    def encrypt(self,plain,cipher):
        self.command(["age","--recipient",self.config.recipient,"--output",str(cipher),str(plain)],"encrypt",timeout=120)
        if not cipher.is_file() or cipher.stat().st_size<=0:
            raise BackupError("encrypt")


class GcsStore:
    def __init__(self,bucket_name,client=None):
        if client is None:
            from google.cloud import storage
            client=storage.Client()  # ADC; no user token, no key file in repo.
        self.bucket=client.bucket(bucket_name)

    def upload_immutable(self,path,object_name):
        # Object Creator IAM; no list/read/delete. 0 means fail if a live generation exists.
        blob=self.bucket.blob(object_name)
        blob.upload_from_filename(str(path),content_type="application/octet-stream",
                                  if_generation_match=0,checksum="auto",retry=None,timeout=60)
        if blob.generation is None or not re.fullmatch(r"[1-9][0-9]*",str(blob.generation)):
            raise BackupError("upload_generation_missing")
        return str(blob.generation)


def run_backup(config,runtime,store,*,clock=lambda:datetime.now(timezone.utc),new_id=lambda:uuid.uuid4().hex,emit=lambda x:print(json.dumps(x),flush=True)):
    created=clock()
    if created.tzinfo is None:
        raise BackupError("clock")
    created=created.astimezone(timezone.utc)
    backup_id=created.strftime("%Y%m%dT%H%M%SZ")+"-"+new_id()
    if not re.fullmatch(r"[0-9]{8}T[0-9]{6}Z-[a-f0-9]{32}",backup_id):
        raise BackupError("backup_id")
    prefix=created.strftime("backup/%Y/%m/%d/")+backup_id
    pre=runtime.preflight()
    emit({"metric":"db_size_bytes","value":pre["db_size_bytes"]})
    if pre["db_size_bytes"]>=500_000_000:
        raise BackupError("db_size_cap")
    with tempfile.TemporaryDirectory(prefix="hw-backup-") as d:
        directory=Path(d)
        plain=directory/"archive.dump";cipher=directory/"archive.dump.age"
        manifest=directory/"manifest.json";manifest_cipher=directory/"manifest.json.age"
        runtime.dump(plain)
        try:
            validate_toc(runtime.toc(plain),VERSION)
        except (ValueError,IndexError):
            raise BackupError("archive_scope") from None
        counts=runtime.counts(plain)
        if set(counts)!=set(EXPECTED) or any(type(v) is not int or v<0 for v in counts.values()):
            raise BackupError("archive_count")
        plain_hash=digest(plain);plain_bytes=plain.stat().st_size
        runtime.encrypt(plain,cipher)
        cipher_hash=digest(cipher);cipher_bytes=cipher.stat().st_size
        plain.unlink()  # no plaintext survives into the transfer phase
        archive_name=prefix+".dump.age"
        generation=store.upload_immutable(cipher,archive_name)
        # Manifest refers to the exact generation + digests, and is encrypted as well.
        manifest.write_text(json.dumps({
            "backup_id":backup_id,"created_at":created.isoformat(),"archive_uploaded_at":clock().isoformat(),
            "server_version_num":pre["server_version_num"],"flyway_schema_version":VERSION,
            "db_size_bytes":pre["db_size_bytes"],"archive_counts":counts,
            "archive_sha256":plain_hash,"archive_bytes":plain_bytes,
            "ciphertext_sha256":cipher_hash,"ciphertext_bytes":cipher_bytes,
            "archive_object":archive_name,"archive_generation":generation,
        },sort_keys=True),encoding="utf-8")
        runtime.encrypt(manifest,manifest_cipher)
        manifest.unlink()
        store.upload_immutable(manifest_cipher,prefix+".manifest.json.age")
        # The encrypted manifest is the last immutable object. No success before it exists.
    emit({"metric":"backup_success","value":1})


def main():
    os.umask(0o077)
    # Keep library logs from leaking request URLs or identifiers. Emit only numeric metrics/stage.
    logging.disable(logging.CRITICAL)
    try:
        config=Config.from_env(os.environ)
        if not Path(CA).is_file():
            raise BackupError("missing_ca")
        run_backup(config,Runtime(config),GcsStore(config.bucket))
    except BackupError as e:
        print(json.dumps({"severity":"ERROR","metric":"backup_success","value":0,"stage":str(e)}),flush=True)
        return 1
    except Exception:
        # Provider/client exceptions may contain request metadata; do not print them.
        print(json.dumps({"severity":"ERROR","metric":"backup_success","value":0,"stage":"backup_operation_failed"}),flush=True)
        return 1
    return 0


if __name__=="__main__":
    raise SystemExit(main())
