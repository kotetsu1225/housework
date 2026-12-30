"""Offline tests: the injected transport never reaches a live host."""
import unittest

from staging_probe import Response, checked_origin, run_checks

API = "https://fixture-api-staging.run.app"
HOSTING = "https://fixture-preview.web.app"
EVENTS = "https://fixture-events-staging.run.app"
HOSTS = {x.removeprefix("https://") for x in (API, HOSTING, EVENTS)}


class ProbeTest(unittest.TestCase):
    def response(self, origin, method, path):
        if (origin, method, path) == (API, "GET", "/health"):
            return Response(200, body=b"ok")
        if path == "/api/member":
            return Response(401, cache_control="no-store")
        if origin == API and path.startswith("/internal/"):
            return Response(404)
        if origin == EVENTS:
            return Response(403)
        if path in ("/login", "/members"):
            return Response(200, "text/html")
        if path == "/manifest.json":
            return Response(200, "application/manifest+json")
        if path == "/sw.js":
            return Response(200, "application/javascript", "max-age=0, must-revalidate")
        raise AssertionError("unexpected probe")

    def test_valid_staging_probe_matrix(self):
        self.assertEqual([], run_checks(API, HOSTING, EVENTS, self.response))

    def test_wrong_api_rewrite_index_or_cache_is_detected(self):
        def broken(origin, method, path):
            if origin == HOSTING and path == "/api/member":
                return Response(200, "text/html")
            if origin == API and path == "/api/member":
                return Response(401, cache_control="public, max-age=3600")
            return self.response(origin, method, path)
        self.assertEqual(["direct_api_protected", "hosting_api_rewrite_protected"],
                         run_checks(API, HOSTING, EVENTS, broken))

    def test_missing_sw_update_or_unauthorized_worker_ack_is_detected(self):
        def broken(origin, method, path):
            if path == "/sw.js":
                return Response(200, "application/javascript", "max-age=3600")
            if origin == EVENTS:
                return Response(204)
            return self.response(origin, method, path)
        self.assertEqual(["hosting_sw_update", "events_external_denied"],
                         run_checks(API, HOSTING, EVENTS, broken))

    def test_network_error_is_failure_and_not_a_success(self):
        def broken(origin, method, path):
            if path == "/health":
                raise TimeoutError("fixture should not be printed")
            return self.response(origin, method, path)
        self.assertEqual(["api_health"], run_checks(API, HOSTING, EVENTS, broken))

    def test_host_allowlist_and_https(self):
        self.assertEqual(API, checked_origin(API + "/", HOSTS))
        for bad in ("http://fixture-api-staging.run.app", "https://elsewhere.invalid",
                    API + "/api", API + "?token=fixture", "https://user:pw@fixture-api-staging.run.app",
                    "https://fixture-api-staging.run.app:8080"):
            with self.assertRaises(ValueError):
                checked_origin(bad, HOSTS)

    def test_production_host_rejected_even_explicitly_listed(self):
        for prod in ("houseworktodo.app", "www.houseworktodo.app", "housework-api-prod.run.app",
                     "production-preview.web.app"):
            with self.assertRaises(ValueError):
                checked_origin("https://" + prod, {prod})


if __name__ == "__main__":
    unittest.main(verbosity=2)
