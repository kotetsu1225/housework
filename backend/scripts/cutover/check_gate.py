#!/usr/bin/env python3
"""Offline, fail-closed consistency check for an operator's private evidence manifest.

This reads one JSON document only. It does not call a provider, acquire credentials,
verify the authenticity of evidence/approvals, or authorize a cutover.
"""
from __future__ import annotations

import argparse
import json
import math
import re
import sys
from pathlib import Path

PHASES = ("preflight", "frozen", "pre_dns", "post_switch")
CHECKS = {
    "preflight": (
        "release_ci_all_jobs_same_sha", "e2e_real_app_and_ui_audit",
        "security_advisories_rechecked", "terraform_reviewed_plan_no_unexpected_destroy",
        "railway_readonly_inventory_approved", "existing_email_login_remediation",
        "supabase_tokyo_free_rehearsal_v25", "supabase_role_tls_rls_data_api_negative",
        "encrypted_backup_restore_rehearsal", "staging_cloud_run_iam_push_dlq",
        "staging_tasks_fallback_scheduler_v25", "staging_dns_tls_pwa_vapid",
        "monitor_and_budget_alerts_tested", "old_direct_write_paths_fence_rehearsed",
        "rollback_preserves_new_writes_rehearsed", "private_evidence_and_credentials_reviewed",
    ),
    "frozen": (
        "maintenance_and_all_old_writers_fenced", "inflight_transactions_drained",
        "outbox_queue_dlq_reconciled_readonly", "source_inventory_stable",
        "final_dump_archive_checked_encrypted", "old_revision_dns_snapshot_saved",
    ),
    "pre_dns": (
        "target_restore_exact_archive_and_source_counts", "target_migration_validate_v25",
        "target_effective_grants_rls_12_tables", "target_existing_login_old_jwt_denied",
        "target_synthetic_api_e2e_worker_outbox", "target_notifications_no_real_test_recipient",
        "old_source_still_fenced", "dns_tls_pwa_maintenance_and_rollback_ready",
    ),
    "post_switch": (
        "production_dns_tls_api_pwa_verified", "new_writes_only_target_proven",
        "next_daily_jobs_and_reminder_observed", "push_dlq_outbox_latency_and_errors_reviewed",
        "first_new_backup_restore_verified", "billing_and_capacity_reviewed",
        "old_services_retained_and_no_new_old_writes",
    ),
}
APPROVALS = {
    "preflight": (),
    "frozen": ("owner_maintenance_and_old_write_stop", "owner_final_dump_encrypt_store_transfer"),
    "pre_dns": ("owner_target_restore_migration", "owner_private_target_smoke"),
    "post_switch": ("owner_main_release_merge", "owner_dns_hosting_switch", "owner_resume_public_writes"),
}
SHA = re.compile(r"^[0-9a-f]{40}$")
DIGEST = re.compile(r"^sha256:[0-9a-f]{64}$")
HASH = re.compile(r"^[0-9a-f]{64}$")


def validate(manifest: dict, phase: str) -> list[str]:
    """Return sanitized missing/inconsistent gate names (never echo evidence values)."""
    errors: list[str] = []

    def at(path: str):
        value = manifest
        for key in path.split("."):
            if not isinstance(value, dict) or key not in value:
                return None
            value = value[key]
        return value

    def require(path: str, predicate, hint: str):
        value = at(path)
        try:
            valid = predicate(value)
        except (TypeError, ValueError, OverflowError):
            valid = False
        if not valid:
            errors.append(f"{path}: {hint}")
        return value

    def number(value):
        try:
            return type(value) in (int, float) and math.isfinite(value) and value >= 0
        except OverflowError:
            return False

    def integer(value):
        return type(value) is int and value >= 0

    def eqint(value, expected):
        return integer(value) and value == expected

    def ref(value):
        # A reference format is not proof; reviewer must open the private
        # artifact and confirm current SHA, actor, time and scope.
        return isinstance(value, str) and 1 <= len(value.strip()) <= 300

    if phase not in PHASES:
        return ["phase: unknown"]
    if not isinstance(manifest, dict):
        return ["manifest: JSON object required"]

    require("phase", lambda x: x == phase, "must match explicitly requested phase")
    release = require("release.sha", lambda x: isinstance(x, str) and SHA.fullmatch(x), "fixed 40-char SHA")
    require("release.ci_sha", lambda x: isinstance(x, str) and SHA.fullmatch(x) and x == release,
            "CI evidence must match release SHA")
    require("release.image_digest", lambda x: isinstance(x, str) and DIGEST.fullmatch(x), "immutable image digest")
    require("release.plan_sha256", lambda x: isinstance(x, str) and HASH.fullmatch(x), "reviewed plan hash")
    for field in ("backend_unit_tests", "backend_all_tests", "frontend_unit_tests", "playwright_tests"):
        require(f"release.{field}", lambda x: integer(x) and x > 0, "nonzero executed test count")
    for field in ("test_failures", "test_errors", "test_skips"):
        require(f"release.{field}", lambda x: eqint(x, 0), "must be zero; no skipped tests")
    unit, total = at("release.backend_unit_tests"), at("release.backend_all_tests")
    if integer(unit) and integer(total) and total < unit:
        errors.append("release.backend_all_tests: must include unit tests")
    high = require("release.runtime_high_critical", integer, "current dependency scan count")
    if integer(high) and high > 0:
        require("approvals.owner_security_exception", ref, "advisory-by-advisory explicit owner decision")

    require("source.flyway_version", lambda x: eqint(x, 19), "expected V19 source; drift stops cutover")
    for field in ("dummy_email_count", "invalid_email_count", "orphan_count"):
        require(f"source.{field}", lambda x: eqint(x, 0), "zero after reviewed remediation")
    src_major = require("source.pg_major", lambda x: integer(x) and x >= 17, "PG17 compatible source")
    require("target.pg_major", lambda x: integer(x) and integer(src_major) and x >= src_major,
            "no PostgreSQL downgrade")
    require("target.expected_flyway_version", lambda x: eqint(x, 25), "V25 notification ledger required")

    base_cost = require("budget.base_monthly_jpy", lambda x: number(x) and x <= 1000,
                        "hard monthly maximum 1,000 JPY")
    high_cost = require("budget.high_case_monthly_jpy", lambda x: number(x) and x <= 1000,
                        "high-case total must also fit 1,000 JPY")
    if number(base_cost) and number(high_cost) and high_cost < base_cost:
        errors.append("budget.high_case_monthly_jpy: must be at least base case")
    if number(base_cost) and 800 < base_cost <= 1000:
        require("approvals.owner_budget_buffer_exception", ref, "base over 800 JPY requires owner risk decision")
    require("budget.projected_db_90d_mb", lambda x: number(x) and x <= 350, "350 MB warning gate")
    require("budget.monthly_egress_gb", lambda x: number(x) and x <= 3.5,
            "3.5 GB warning gate; include uncompressed DB dump traffic")
    pool = require("budget.planned_peak_connections", lambda x: integer(x) and x > 0,
                   "combined API/worker/job/backup connection plan")
    limit = require("budget.measured_connection_limit", lambda x: integer(x) and x > 0,
                    "measured usable Supabase limit")
    if integer(pool) and integer(limit) and pool * 10 > limit * 7:
        errors.append("budget.planned_peak_connections: exceeds 70% of measured limit")
    require("recovery.rehearsed_restore_minutes", lambda x: number(x) and x <= 60, "RTO target <=60 min")
    require("recovery.latest_restorable_backup_age_hours", lambda x: number(x) and x <= 24,
            "RPO target <=24h")
    require("recovery.planned_downtime_minutes", lambda x: number(x) and x <= 30,
            "initial downtime target <=30 min; seek revised owner-approved plan if not met")
    require("recovery.cutover_rpo_minutes", lambda x: eqint(x, 0), "frozen-source cutover must preserve every write")
    require("recovery.old_environment_retention_days", lambda x: integer(x) and x >= 7,
            "retain old environment/dump >=7 days, subject to later #127 approval")

    for name in PHASES[: PHASES.index(phase) + 1]:
        for check in CHECKS[name]:
            require(f"checks.{check}.pass", lambda x: x is True, "explicit verified pass required")
            require(f"checks.{check}.evidence", ref, "private evidence reference required")
        for approval in APPROVALS[name]:
            require(f"approvals.{approval}", ref, "individual owner approval reference required")

    if phase in ("frozen", "pre_dns", "post_switch"):
        for count in ("active_writers", "pending", "published_uncompleted", "failed_uncompleted", "dlq_unresolved"):
            require(f"freeze.{count}", lambda x: eqint(x, 0), "must be zero; otherwise STOP and reconcile")
        a = require("freeze.snapshot_a_sha256", lambda x: isinstance(x, str) and HASH.fullmatch(x),
                    "frozen inventory checksum")
        require("freeze.snapshot_b_sha256", lambda x: isinstance(x, str) and HASH.fullmatch(x) and x == a,
                "second stable frozen-source content fingerprint")
        for field in ("archive_sha256", "encrypted_sha256"):
            require(f"dump.{field}", lambda x: isinstance(x, str) and HASH.fullmatch(x),
                    "archive/ciphertext verified hash")
    if phase in ("pre_dns", "post_switch"):
        require("target.actual_flyway_version", lambda x: eqint(x, 25), "actual migrated V25")
        require("target.housework_rls_tables", lambda x: eqint(x, 12), "11 existing + V25 ledger")
        require("target.null_tenant_rows", lambda x: eqint(x, 0), "no unassigned tenant rows")
        require("target.orphan_rows", lambda x: eqint(x, 0), "no orphan rows")
        require("target.flyway_history_app_grants", lambda x: eqint(x, 0), "no effective app access")
        require("target.source_content_match", lambda x: x is True, "compare all V19 content on approved restore")
        archive = at("dump.archive_sha256")
        require("target.restored_archive_sha256", lambda x: isinstance(x, str) and HASH.fullmatch(x) and x == archive,
                "must be approved final source archive")
    return errors


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--phase", choices=PHASES, required=True)
    parser.add_argument("manifest", type=Path, help="private local evidence JSON; never commit it")
    args = parser.parse_args()
    try:
        with args.manifest.open(encoding="utf-8") as source:
            manifest = json.load(source)
    except (OSError, ValueError):
        print("BLOCKED: evidence manifest unavailable or invalid JSON", file=sys.stderr)
        return 2
    errors = validate(manifest, args.phase)
    if errors:
        print(f"BLOCKED: {args.phase}, {len(errors)} missing/inconsistent checks", file=sys.stderr)
        for error in errors:
            print(f"- {error}", file=sys.stderr)
        return 1
    print(f"CONSISTENT EVIDENCE MANIFEST: {args.phase} (manual approval/evidence review still required)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
