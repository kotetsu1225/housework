"""Scoped PostgreSQL archive argument/TOC validation. Does not execute DB commands.

V19/V24 and explicitly approved V25 notification-ledger allowlists. Actual V25
migration and real provider tests remain deployment gates.
"""
from pathlib import Path
import json
import re
import argparse

V19 = (
    "members", "task_definitions", "task_recurrences", "task_executions",
    "task_snapshots", "task_execution_participants", "push_subscriptions",
    "member_metas", "outbox", "completed_domain_events", "flyway_schema_history",
)
TABLES = {19: V19, 24: V19 + ("tenants",), 25: V19 + ("tenants", "scheduled_notification_deliveries")}
ENTRY = re.compile(r"^\s*\d+;\s+\d+\s+\d+\s+(.*)$")
IDENT = re.compile(r"^[A-Za-z0-9_]+$")


def tables(version):
    if type(version) is not int or version not in TABLES:
        raise ValueError("unsupported version; explicit approved allowlist required")
    return TABLES[version]


def connection(service):
    if not isinstance(service, str) or not IDENT.fullmatch(service):
        raise ValueError("use an existing named libpq service (no URI, host or secrets in arguments)")
    return f"service={service} sslmode=verify-full connect_timeout=5"


def archive_name(path):
    path = Path(path)
    if not path.is_absolute() or path.name in ("", ".", ".."):
        raise ValueError("archive path must be an explicit absolute path in an approved private scratch directory")
    return str(path)


def dump_arguments(service, path, version):
    args = [
        "pg_dump", f"--dbname={connection(service)}", "--format=custom", "--strict-names",
        "--no-acl", "--no-large-objects", "--no-password",
        "--lock-wait-timeout=3s", f"--file={archive_name(path)}",
    ]
    return args + [f"--table=public.{table}" for table in tables(version)]


def restore_arguments(service, path):
    # No --clean/--create/--disable-triggers, no schema owner reassignment or global roles.
    # Must be executed by the verified dedicated owner in an EMPTY approved staging DB.
    return [
        "pg_restore", f"--dbname={connection(service)}", "--no-owner", "--no-acl",
        "--no-tablespaces", "--single-transaction", "--exit-on-error", "--no-password",
        archive_name(path),
    ]


def validate_toc(contents, version):
    """Validate the *listed* objects of a locally produced trusted archive.

    A TOC is not a security proof for an untrusted archive. See runbook for metadata
    preview, source trust, checksum, target owner/empty project check and restore.
    """
    expected = set(tables(version))
    definitions = set()
    data = set()
    for line in contents.splitlines():
        if not line.strip() or line.lstrip().startswith(";"):
            continue
        matched = ENTRY.fullmatch(line)
        if not matched:
            raise ValueError("malformed archive TOC entry")
        tag = matched.group(1).split()
        if len(tag) < 3:
            raise ValueError("incomplete archive TOC entry")
        # Entries in known schemas only. Never transport extensions, schema/role/DATABASE
        # objects, permissions, triggers, functions, subscriptions, sequences or blobs.
        if tag[:2] == ["TABLE", "DATA"]:
            if len(tag) < 4:
                raise ValueError("incomplete archive table data")
            schema, name = tag[2:4]
            if schema != "public" or name not in expected or name in data:
                raise ValueError("unexpected or repeated archive table data")
            data.add(name)
        elif tag[0] == "TABLE":
            schema, name = tag[1:3]
            if schema != "public" or name not in expected or name in definitions:
                raise ValueError("unexpected or repeated archive table definition")
            definitions.add(name)
        elif tag[:2] in (["FK", "CONSTRAINT"], ["CHECK", "CONSTRAINT"], ["ROW", "SECURITY"]):
            if len(tag) < 4 or tag[2] != "public" or tag[3] not in expected:
                raise ValueError("unexpected archive table dependency")
        elif tag[0] in ("CONSTRAINT", "DEFAULT", "POLICY"):
            if tag[1] != "public" or tag[2] not in expected:
                raise ValueError("unexpected archive table dependency")
        elif tag[0] == "INDEX":
            if tag[1] != "public" or not tag[2].startswith("idx_") or not IDENT.fullmatch(tag[2]):
                raise ValueError("unexpected archive index")
        elif tag[0] == "COMMENT":
            if len(tag) < 4 or tag[1] != "public" or tag[2] not in ("TABLE", "COLUMN", "CONSTRAINT", "INDEX", "POLICY"):
                raise ValueError("unexpected archive comment")
            name = tag[3].split(".")[0]
            if tag[2] in ("TABLE", "COLUMN") and name not in expected:
                raise ValueError("unexpected archive comment table")
            if tag[2] == "INDEX" and not name.startswith("idx_"):
                raise ValueError("unexpected archive comment index")
            # Constraint/policy names alone do not give ownership; review --section=pre-data /
            # post-data preview and verify expected schema/catalog after restore.
        else:
            raise ValueError("unapproved archive TOC object type")
    if definitions != expected or data != expected:
        raise ValueError("archive lacks exact expected table definitions/data")
    return True


def main():
    p = argparse.ArgumentParser(description=__doc__)
    sub = p.add_subparsers(dest="command", required=True)
    for cmd in ("dump-plan", "restore-plan"):
        s = sub.add_parser(cmd)
        s.add_argument("--service", required=True)
        s.add_argument("--file", required=True)
        if cmd == "dump-plan":
            s.add_argument("--version", type=int, required=True)
    check = sub.add_parser("validate-toc")
    check.add_argument("--version", type=int, required=True)
    check.add_argument("--file", type=Path, required=True)
    a = p.parse_args()
    try:
        if a.command == "dump-plan":
            print(json.dumps(dump_arguments(a.service, a.file, a.version)))
        elif a.command == "restore-plan":
            print(json.dumps(restore_arguments(a.service, a.file)))
        else:
            validate_toc(a.file.read_text(), a.version)
            print("TOC_SCOPE_OK")
    except (OSError, ValueError, IndexError) as exc:
        p.exit(1, f"BLOCKED: {exc}\n")


if __name__ == "__main__":
    main()
