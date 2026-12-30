import copy
import unittest
from archive_plan import dump_arguments, restore_arguments, tables, validate_toc
from readiness_evidence import assess


def evidence():
    return {
        "data_origin": "measured-supabase-staging",  # synthetic test input, not an actual measurement
        "db_size_bytes": 100_000_000, "db_size_90d_bytes": 200_000_000,
        "backup_egress_measured_at_provider": True, "daily_backup_egress_bytes": 50_000_000,
        "other_monthly_egress_bytes": 1_000_000_000, "staging_monthly_egress_bytes": 500_000_000,
        "services": {
            "api": {"max_instances": 2, "owner_pool_max": 1, "app_pool_max": 1, "min_idle": 0},
            **{k: {"max_instances": 1, "owner_pool_max": 1, "app_pool_max": 1, "min_idle": 0}
               for k in ("scheduler","relay","events")},
        },
        "rollout_multiplier": 2, "migration_backup_admin_connections": 4,
        "available_direct_connections": 51, "available_pooler_client_connections": 200,
        "available_pooler_per_user_db_connections":15,"migration_serialized_outside_rollout":True,
        "pg_compatible": True, "role_rls_pass": True, "data_api_denied": True,
        "tls_verified": True, "pooler_reuse_pass": True,
        "archive_counts_and_checksum_match": True, "restore_verified": True,
        "backup_created_at": "2026-12-30T03:00:00+09:00",
        "restore_completed_at": "2026-12-30T03:10:00+09:00",
        "observed_at": "2026-12-31T03:00:00+09:00",
        "restore_duration_seconds": 300, "archive_sha256": "a"*64, "restored_archive_sha256": "a"*64,
    }


def toc(version):
    names = tables(version)
    return "\n".join(
        ["; synthetic TOC fixture"] + [f"{i}; 1259 {i} TABLE public {name} source_owner" for i,name in enumerate(names,1)] +
        [f"{i}; 0 {i} TABLE DATA public {name} source_owner" for i,name in enumerate(names,100)] +
        ["200; 1259 999 INDEX public idx_members_role source_owner",
         "201; 2606 999 CONSTRAINT public members members_pkey source_owner",
         "202; 0 0 COMMENT public COLUMN members.email source_owner"]
    )


class ArchivePlanTest(unittest.TestCase):
    def test_exact_dump_allowlist_and_ssl(self):
        args = dump_arguments("approved_fixture", "/tmp/archive.dump", 19)
        self.assertEqual([a for a in args if a.startswith("--table=")],
                         [f"--table=public.{name}" for name in tables(19)])
        self.assertIn("--dbname=service=approved_fixture sslmode=verify-full connect_timeout=5",args)
        self.assertIn("--strict-names",args)
        self.assertIn("--no-large-objects",args)

    def test_restore_flags_no_clean_create_or_triggers_disabled(self):
        args = restore_arguments("approved_target", "/tmp/archive.dump")
        self.assertIn("--single-transaction",args)
        self.assertIn("--exit-on-error",args)
        self.assertIn("--no-owner",args)
        self.assertIn("--no-acl",args)
        for dangerous in ("--clean","--create","--disable-triggers","--role"):
            self.assertFalse(any(a.startswith(dangerous) for a in args))

    def test_credentials_and_relative_path_rejected(self):
        for service in ("postgresql://u:p@host/postgres","fixture sslmode=disable","a-b",""):
            with self.subTest(service=service), self.assertRaises(ValueError):
                dump_arguments(service,"/tmp/archive.dump",19)
        with self.assertRaises(ValueError):
            restore_arguments("fixture","relative.dump")

    def test_valid_historical_toc(self):
        for version in (19,24,25):
            with self.subTest(version=version):
                self.assertTrue(validate_toc(toc(version),version))

    def test_v25_explicit_ledger_and_future_version_rejected(self):
        self.assertEqual(set(tables(25))-set(tables(24)),{"scheduled_notification_deliveries"})
        self.assertIn("--table=public.scheduled_notification_deliveries",dump_arguments("fixture","/tmp/file",25))
        with self.assertRaisesRegex(ValueError,"approved allowlist"):
            dump_arguments("fixture","/tmp/file",26)
        with self.assertRaises(ValueError):
            validate_toc(toc(24),25)

    def test_missing_or_duplicate_table(self):
        s = toc(19)
        with self.assertRaises(ValueError):
            validate_toc(s.replace("1; 1259 1 TABLE public members source_owner\n",""),19)
        with self.assertRaises(ValueError):
            validate_toc(s+"\n999; 0 0 TABLE DATA public members source_owner",19)

    def test_unapproved_objects_rejected(self):
        for entry in (
            "300; 0 0 TABLE auth users owner","300; 0 0 TABLE public shopping owner",
            "300; 0 0 EXTENSION - uuid-ossp owner","300; 0 0 FUNCTION public dangerous owner",
            "300; 0 0 ACL public TABLE members owner","300; 0 0 TRIGGER public members notify owner",
            "300; 0 0 SEQUENCE public unexpected owner","300; 0 0 COMMENT auth TABLE users owner",
        ):
            with self.subTest(entry=entry),self.assertRaises(ValueError):
                validate_toc(toc(19)+"\n"+entry,19)


class EvidenceTest(unittest.TestCase):
    def test_adjusted_adr_assumptions_pass_at_pool_and_backup_boundary(self):
        r=assess(evidence())
        self.assertTrue(r["ready"],r["blockers"])
        self.assertEqual(r["projected_egress_bytes"],3_050_000_000)  # 31-day month
        self.assertEqual(r["stable_connections_including_jobs"],14)
        self.assertEqual(r["rollout_connections_including_jobs"],24)

    def test_warning_and_limit_boundaries(self):
        for key,val,msg in (
            ("db_size_90d_bytes",350_000_000,"350MB"),
            ("db_size_90d_bytes",500_000_000,"500MB"),
            ("other_monthly_egress_bytes",1_450_000_000,"3.5GB"),
            ("other_monthly_egress_bytes",2_950_000_000,"5GB"),
        ):
            e=evidence();e[key]=val
            with self.subTest(key=key,value=val):
                r=assess(e);self.assertFalse(r["ready"]);self.assertTrue(any(msg in b for b in r["blockers"]))

    def test_missing_and_bool_numeric_are_rejected(self):
        for key in ("db_size_bytes","daily_backup_egress_bytes","archive_sha256","services"):
            e=evidence();del e[key]
            with self.subTest(key=key), self.assertRaises(ValueError):
                assess(e)
        e=evidence();e["available_direct_connections"]=True
        with self.assertRaises(ValueError): assess(e)

    def test_shared_provider_egress_must_be_measured(self):
        e=evidence();e["backup_egress_measured_at_provider"]=False
        self.assertFalse(assess(e)["ready"])

    def test_synthetic_or_unconfirmed_staging_is_not_ready(self):
        e=evidence();e["data_origin"]="synthetic";e["data_api_denied"]=False
        self.assertFalse(assess(e)["ready"])

    def test_pooler_and_backend_limits_are_both_checked(self):
        for k in ("available_direct_connections","available_pooler_client_connections"):
            e=evidence();e[k]=34
            self.assertFalse(assess(e)["ready"])
        e=evidence();e["services"]["api"]["min_idle"]=1
        self.assertFalse(assess(e)["ready"])

    def test_pooler_per_role_measured_limit_and_migration_serialization(self):
        baseline=assess(evidence())
        self.assertEqual(baseline["rollout_connections_by_runtime_role"],{"owner":10,"app":10})
        e=evidence(); e["services"]["api"]["app_pool_max"]=3
        self.assertTrue(any("app rollout" in x for x in assess(e)["blockers"]))
        e=evidence();e["available_pooler_per_user_db_connections"]=14
        self.assertFalse(assess(e)["ready"])
        e=evidence();e["migration_serialized_outside_rollout"]=False
        self.assertFalse(assess(e)["ready"])

    def test_backup_digest_timestamp_and_rto(self):
        for k,v in (
            ("observed_at","2026-12-31T03:00:01+09:00"),
            ("restore_duration_seconds",3601),
            ("restored_archive_sha256","b"*64),
            ("restore_completed_at","2026-12-30T02:59:59+09:00"),
        ):
            e=evidence();e[k]=v
            with self.subTest(key=k): self.assertFalse(assess(e)["ready"])

    def test_restore_durations_consistent(self):
        e=evidence();e["restore_duration_seconds"]=601
        self.assertFalse(assess(e)["ready"])

    def test_growth_assumption_cannot_shrink_without_review(self):
        e=evidence();e["db_size_90d_bytes"]=1
        self.assertFalse(assess(e)["ready"])

if __name__=="__main__":
    unittest.main(verbosity=2)
