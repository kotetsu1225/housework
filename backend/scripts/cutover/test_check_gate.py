"""Offline synthetic tests only (no credentials, no network, no production)."""
import unittest

from check_gate import APPROVALS, CHECKS, PHASES, validate


def valid_manifest(phase="post_switch"):
    return {
        "phase": phase,
        "release": {
            "sha": "a" * 40, "ci_sha": "a" * 40, "image_digest": "sha256:" + "b" * 64,
            "plan_sha256": "c" * 64, "backend_unit_tests": 100, "backend_all_tests": 198,
            "frontend_unit_tests": 308, "playwright_tests": 58,
            "test_failures": 0, "test_errors": 0, "test_skips": 0, "runtime_high_critical": 0,
        },
        "source": {"flyway_version": 19, "pg_major": 17, "dummy_email_count": 0, "invalid_email_count": 0, "orphan_count": 0},
        "target": {
            "pg_major": 17, "expected_flyway_version": 25, "actual_flyway_version": 25,
            "housework_rls_tables": 12, "null_tenant_rows": 0, "orphan_rows": 0,
            "flyway_history_app_grants": 0, "source_content_match": True, "restored_archive_sha256": "e" * 64,
        },
        "budget": {
            "base_monthly_jpy": 700, "high_case_monthly_jpy": 1000, "projected_db_90d_mb": 350,
            "monthly_egress_gb": 3.5, "planned_peak_connections": 7, "measured_connection_limit": 10,
        },
        "recovery": {
            "rehearsed_restore_minutes": 60, "latest_restorable_backup_age_hours": 24,
            "planned_downtime_minutes": 30, "cutover_rpo_minutes": 0, "old_environment_retention_days": 7,
        },
        "freeze": {
            "active_writers": 0, "pending": 0, "published_uncompleted": 0, "failed_uncompleted": 0,
            "dlq_unresolved": 0, "snapshot_a_sha256": "d" * 64, "snapshot_b_sha256": "d" * 64,
        },
        "dump": {"archive_sha256": "e" * 64, "encrypted_sha256": "f" * 64},
        "checks": {check: {"pass": True, "evidence": "fixture evidence"} for names in CHECKS.values() for check in names},
        "approvals": {approval: "fixture approval" for names in APPROVALS.values() for approval in names},
    }


class GateTest(unittest.TestCase):
    def blocked(self, data, prefix):
        self.assertTrue(any(e.startswith(prefix + ":") for e in validate(data, data["phase"])), prefix)

    def test_each_valid_phase(self):
        for phase in PHASES:
            self.assertEqual([], validate(valid_manifest(phase), phase), phase)

    def test_preflight_does_not_require_any_production_approval(self):
        data = valid_manifest("preflight")
        data["approvals"] = {}
        del data["freeze"]
        del data["dump"]
        self.assertEqual([], validate(data, "preflight"))

    def test_missing_or_wrong_phase_fails(self):
        self.assertTrue(validate({}, "preflight"))
        self.assertTrue(validate(valid_manifest("frozen"), "preflight"))
        self.assertTrue(validate([], "preflight"))

    def test_final_sha_and_ci_sha_must_match(self):
        data = valid_manifest()
        data["release"]["ci_sha"] = "2" * 40
        self.blocked(data, "release.ci_sha")

    def test_missing_tests_failure_and_skips_stop(self):
        for field, value in [("backend_unit_tests", 0), ("test_failures", 1), ("test_errors", 1), ("test_skips", 1)]:
            data = valid_manifest()
            data["release"][field] = value
            self.blocked(data, "release." + field)

    def test_security_high_needs_owner_decision(self):
        data = valid_manifest()
        data["release"]["runtime_high_critical"] = 1
        self.blocked(data, "approvals.owner_security_exception")
        data["approvals"]["owner_security_exception"] = "reviewed fixture exception"
        self.assertEqual([], validate(data, "post_switch"))

    def test_budget_cap_warning_lines_and_connections(self):
        for field, value in [("base_monthly_jpy", 1001), ("high_case_monthly_jpy", 1001),
                             ("projected_db_90d_mb", 351), ("monthly_egress_gb", 3.51),
                             ("planned_peak_connections", 8), ("measured_connection_limit", 0)]:
            data = valid_manifest()
            data["budget"][field] = value
            expected = "planned_peak_connections" if field == "planned_peak_connections" else field
            self.blocked(data, "budget." + expected)

    def test_buffer_exception_and_finite_numeric_values(self):
        data = valid_manifest()
        data["budget"]["base_monthly_jpy"] = 801
        self.blocked(data, "approvals.owner_budget_buffer_exception")
        data["approvals"]["owner_budget_buffer_exception"] = "fixture owner approval"
        self.assertEqual([], validate(data, "post_switch"))
        for bad in [True, -1, float("nan"), float("inf"), "100"]:
            data = valid_manifest()
            data["budget"]["base_monthly_jpy"] = bad
            self.blocked(data, "budget.base_monthly_jpy")

    def test_restore_and_downtime_rpo_and_retention(self):
        for field, value in [("rehearsed_restore_minutes", 61), ("latest_restorable_backup_age_hours", 25),
                             ("planned_downtime_minutes", 31), ("cutover_rpo_minutes", 1),
                             ("old_environment_retention_days", 6)]:
            data = valid_manifest()
            data["recovery"][field] = value
            self.blocked(data, "recovery." + field)

    def test_no_unresolved_events_or_writers(self):
        for field in ("active_writers", "pending", "published_uncompleted", "failed_uncompleted", "dlq_unresolved"):
            data = valid_manifest("frozen")
            data["freeze"][field] = 1
            self.blocked(data, "freeze." + field)

    def test_freeze_and_restore_hash_must_match(self):
        data = valid_manifest()
        data["freeze"]["snapshot_b_sha256"] = "1" * 64
        data["target"]["restored_archive_sha256"] = "2" * 64
        self.blocked(data, "freeze.snapshot_b_sha256")
        self.blocked(data, "target.restored_archive_sha256")

    def test_v25_role_and_content_gate(self):
        for field, value in [("actual_flyway_version", 24), ("housework_rls_tables", 11),
                             ("flyway_history_app_grants", 1), ("null_tenant_rows", 1),
                             ("orphan_rows", 1), ("source_content_match", False)]:
            data = valid_manifest()
            data["target"][field] = value
            self.blocked(data, "target." + field)

    def test_each_production_approval_is_independent(self):
        for names in APPROVALS.values():
            for approval in names:
                data = valid_manifest()
                del data["approvals"][approval]
                self.blocked(data, "approvals." + approval)

    def test_evidence_must_be_present_and_pass_explicitly(self):
        data = valid_manifest("pre_dns")
        check = "target_notifications_no_real_test_recipient"
        data["checks"][check]["pass"] = "true"
        data["checks"][check]["evidence"] = ""
        self.blocked(data, f"checks.{check}.pass")
        self.blocked(data, f"checks.{check}.evidence")

    def test_source_drift_and_dummy_email_stop(self):
        for field, value in [("flyway_version", 20), ("dummy_email_count", 1), ("invalid_email_count", 1)]:
            data = valid_manifest()
            data["source"][field] = value
            self.blocked(data, "source." + field)
        data = valid_manifest()
        data["source"]["pg_major"] = 18
        self.blocked(data, "target.pg_major")


if __name__ == "__main__":
    unittest.main(verbosity=2)
