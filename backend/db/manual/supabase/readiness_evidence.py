"""Pure, fail-closed review of #123 capacity/egress/pool/backup evidence.

Do not use a synthetic PASS or a compressed archive size as actual Supabase
evidence. Values are private aggregate metrics from a trusted staging operator.
"""
from datetime import datetime, timezone
import argparse
import json
from pathlib import Path
import re

DB_WARN_BYTES = 350_000_000
DB_LIMIT_BYTES = 500_000_000
EGRESS_WARN_BYTES = 3_500_000_000
EGRESS_LIMIT_BYTES = 5_000_000_000
MAX_BACKUP_AGE_SECONDS = 86400
MAX_RESTORE_SECONDS = 3600
SERVICE_NAMES = {"api", "scheduler", "relay", "events"}
HEX_SHA256 = re.compile(r"^[0-9a-f]{64}$")


def integer(value, name, *, min_value=0):
    if type(value) is not int or value < min_value:
        raise ValueError(f"missing or invalid numeric evidence: {name}")
    return value


def flag(d, key):
    if type(d.get(key)) is not bool:
        raise ValueError(f"missing boolean evidence: {key}")
    return d[key]


def timestamp(value, name):
    if not isinstance(value, str):
        raise ValueError(f"missing timestamp: {name}")
    try:
        t = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        raise ValueError(f"invalid timestamp: {name}") from None
    if t.tzinfo is None:
        raise ValueError(f"timestamp requires timezone: {name}")
    return t.astimezone(timezone.utc)


def digest(value, name):
    if not isinstance(value, str) or not HEX_SHA256.fullmatch(value):
        raise ValueError(f"missing or invalid SHA256: {name}")
    return value


def assess(e):
    """Return {ready, blockers, projected_egress, stable/rollout connections}.

    Thresholds are inclusive warning gates from ADR; >= warning means stop for
    owner review (never automatically upgrade). >= official cap is separately
    distinguished. Pool limits already exclude provider-reserved connections.
    """
    if not isinstance(e, dict):
        raise ValueError("evidence must be an object")
    n = lambda k, minimum=0: integer(e.get(k), k, min_value=minimum)
    problems = []
    if e.get("data_origin") != "measured-supabase-staging":
        problems.append("actual Supabase staging measurements missing")
    size = n("db_size_bytes", 1)
    predicted = n("db_size_90d_bytes", 1)
    if predicted < size:
        problems.append("90-day DB estimate below current size; reconcile growth assumption")
    if max(size, predicted) >= DB_LIMIT_BYTES:
        problems.append("DB reaches 500MB plan limit")
    elif max(size, predicted) >= DB_WARN_BYTES:
        problems.append("DB reaches 350MB warning; owner review required")
    # Actual DB->job egress BEFORE client-side compression, not file bytes.
    if not flag(e, "backup_egress_measured_at_provider"):
        problems.append("backup egress not measured at provider")
    projected = n("daily_backup_egress_bytes", 1) * 31 + n("other_monthly_egress_bytes") + n("staging_monthly_egress_bytes")
    if projected >= EGRESS_LIMIT_BYTES:
        problems.append("organization egress reaches 5GB/month plan limit")
    elif projected >= EGRESS_WARN_BYTES:
        problems.append("organization egress reaches 3.5GB warning; owner review required")

    services = e.get("services")
    if not isinstance(services, dict) or set(services) != SERVICE_NAMES:
        raise ValueError("four exact Cloud Run service pool budgets required")
    stable_by_role = {"owner":0,"app":0}
    for name, svc in services.items():
        if not isinstance(svc, dict):
            raise ValueError(f"invalid pool service: {name}")
        instances=integer(svc.get("max_instances"), name + ".max_instances", min_value=1)
        for role in stable_by_role:
            stable_by_role[role] += instances * integer(svc.get(role+"_pool_max"), name+"."+role+"_pool_max", min_value=1)
        if integer(svc.get("min_idle"), name + ".min_idle") != 0:
            problems.append(f"{name} minIdle must be zero")
    multiplier = n("rollout_multiplier", 2)
    extra = n("migration_backup_admin_connections", 4)
    stable=sum(stable_by_role.values())
    stable_with_jobs = stable + extra
    rollout = stable * multiplier + extra
    per_role=n("available_pooler_per_user_db_connections", 1)
    if not flag(e,"migration_serialized_outside_rollout"):
        problems.append("owner migration must be serialized outside rollout")
    for role, count in stable_by_role.items():
        if count * multiplier * 10 > per_role * 7:
            problems.append(f"{role} rollout pool budget exceeds 70% of per-user/database pooler backend limit")
    for limit_key in ("available_direct_connections", "available_pooler_client_connections"):
        limit = n(limit_key, 1)
        # Exact integer comparison avoids float rounding at the 70% boundary.
        if rollout * 10 > limit * 7:
            problems.append(f"rollout pool budget exceeds 70% of {limit_key}")

    for key in ("pg_compatible", "role_rls_pass", "data_api_denied", "tls_verified",
                "pooler_reuse_pass", "archive_counts_and_checksum_match", "restore_verified"):
        if not flag(e, key):
            problems.append(f"verification failed: {key}")
    created = timestamp(e.get("backup_created_at"), "backup_created_at")
    observed = timestamp(e.get("observed_at"), "observed_at")
    completed = timestamp(e.get("restore_completed_at"), "restore_completed_at")
    if completed < created or observed < completed:
        problems.append("backup/restore/evidence timestamp order invalid")
    age = (observed - created).total_seconds()
    if age < 0 or age > MAX_BACKUP_AGE_SECONDS:
        problems.append("backup older than 24h RPO objective")
    duration = n("restore_duration_seconds", 1)
    if duration > MAX_RESTORE_SECONDS:
        problems.append("restore exceeds 60min RTO objective")
    if duration > (completed - created).total_seconds():
        problems.append("restore duration inconsistent with observed timestamps")
    if digest(e.get("archive_sha256"), "archive_sha256") != digest(e.get("restored_archive_sha256"), "restored_archive_sha256"):
        problems.append("archive SHA256 mismatch")
    return {"ready": not problems, "blockers": problems, "projected_egress_bytes": projected,
            "stable_connections_including_jobs": stable_with_jobs, "rollout_connections_including_jobs": rollout, "rollout_connections_by_runtime_role": {role: count*multiplier for role,count in stable_by_role.items()}}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("file", type=Path, help="private measured evidence JSON")
    a = p.parse_args()
    try:
        r = assess(json.loads(a.file.read_text()))
    except (OSError, ValueError) as exc:
        p.exit(1, f"BLOCKED: {exc}\n")
    print(json.dumps(r))
    p.exit(0 if r["ready"] else 1)


if __name__ == "__main__":
    main()
