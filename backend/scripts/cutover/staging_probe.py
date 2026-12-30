#!/usr/bin/env python3
"""Read-only/invalid-empty-request staging probes; never a deployment or IAM proof.

Do not run against production. Operator must confirm owner-approved staging
project, preview/hostnames and access scope separately. No auth tokens, redirects,
real recipients or valid mutations are sent. Tests use an injected fake transport.
"""
from __future__ import annotations

import argparse
from dataclasses import dataclass
import re
import ssl
import sys
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import HTTPSHandler, HTTPRedirectHandler, Request, build_opener


@dataclass(frozen=True)
class Response:
    status: int
    content_type: str = ""
    cache_control: str = ""
    body: bytes = b""


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def checked_origin(raw: str, explicit_hosts: set[str]) -> str:
    parsed = urlsplit(raw)
    host = parsed.hostname or ""
    if (parsed.scheme != "https" or host not in explicit_hosts or parsed.username or parsed.password
            or parsed.port not in (None, 443) or parsed.query or parsed.fragment
            or parsed.path not in ("", "/") or not re.fullmatch(r"[a-z0-9.-]+", host)):
        raise ValueError("origin must be an exact allowlisted HTTPS staging host")
    # Defense in depth, not a proof of environment identity. A mislabeled
    # production run.app host is still possible; manual staging verification is mandatory.
    if host == "houseworktodo.app" or host.endswith(".houseworktodo.app") or re.search(r"(^|[.-])prod(?:uction)?([.-]|$)", host):
        raise ValueError("production-looking host refused")
    return f"https://{host}"


def real_request(origin: str, method: str, path: str) -> Response:
    # TLS hostname/CA is verified by Python. No redirect may transfer the
    # request to a different origin; no credentials or user data are sent.
    opener = build_opener(HTTPSHandler(context=ssl.create_default_context()), NoRedirect())
    request = Request(origin + path, method=method, data=b"" if method == "POST" else None,
                      headers={"Cache-Control": "no-cache", "Accept": "*/*"})
    try:
        result = opener.open(request, timeout=10)
    except HTTPError as error:
        result = error
    with result:
        return Response(result.status, result.headers.get("Content-Type", ""),
                        result.headers.get("Cache-Control", ""), result.read(256 * 1024))


def no_store(response: Response) -> bool:
    return "no-store" in response.cache_control.lower()


def no_stale_cache(response: Response) -> bool:
    directives = {directive.strip() for directive in response.cache_control.lower().split(",")}
    return bool({"no-store", "no-cache", "max-age=0"} & directives)


def run_checks(api: str, hosting: str, events: str, request=real_request) -> list[str]:
    """Returns failing labels only. No raw response, headers, credentials or URL emitted."""
    cases = (
        ("api_health", api, "GET", "/health", lambda r: r.status == 200 and r.body.strip() == b"ok"),
        ("direct_api_protected", api, "GET", "/api/member", lambda r: r.status == 401 and no_store(r)),
        ("direct_api_no_pubsub", api, "POST", "/internal/events/pubsub", lambda r: r.status == 404),
        ("direct_api_no_relay", api, "POST", "/internal/jobs/outbox-relay", lambda r: r.status == 404),
        ("hosting_login_deep_link", hosting, "GET", "/login", lambda r: r.status == 200 and "text/html" in r.content_type),
        ("hosting_members_deep_link", hosting, "GET", "/members", lambda r: r.status == 200 and "text/html" in r.content_type),
        ("hosting_api_rewrite_protected", hosting, "GET", "/api/member", lambda r: r.status == 401 and no_store(r)),
        ("hosting_manifest", hosting, "GET", "/manifest.json", lambda r: r.status == 200 and "json" in r.content_type),
        ("hosting_sw_update", hosting, "GET", "/sw.js", lambda r: r.status == 200 and "javascript" in r.content_type and no_stale_cache(r)),
        # External ingress may reject with 404 before IAM; this is a denial
        # probe only, not proof of OIDC audience/cross-SA authorization.
        ("events_external_denied", events, "POST", "/internal/events/pubsub", lambda r: r.status in (401, 403, 404)),
    )
    failed = []
    for name, origin, method, path, predicate in cases:
        try:
            response = request(origin, method, path)
            if not predicate(response):
                failed.append(name)
        except (URLError, OSError, TimeoutError, ValueError):
            failed.append(name)
    return failed


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--approved-staging-host", action="append", required=True,
                        help="repeat for exact manually verified staging hostnames")
    parser.add_argument("--api-origin", required=True)
    parser.add_argument("--hosting-origin", required=True)
    parser.add_argument("--events-origin", required=True)
    parser.add_argument("--execute-approved-readonly-staging", action="store_true",
                        help="manual execution gate; it does not constitute user approval")
    args = parser.parse_args()
    try:
        hosts = set(args.approved_staging_host)
        api, hosting, events = [checked_origin(raw, hosts) for raw in (args.api_origin, args.hosting_origin, args.events_origin)]
        if len({api, hosting, events}) != 3:
            raise ValueError("staging API, hosting and events must be distinct")
    except ValueError:
        print("BLOCKED: invalid or production-looking origin/allowlist", file=sys.stderr)
        return 2
    if not args.execute_approved_readonly_staging:
        print("DRY RUN: origins validated, no network requests. Owner-approved staging scope remains mandatory.")
        return 0
    failed = run_checks(api, hosting, events)
    if failed:
        print("BLOCKED: staging read-only probes failed", file=sys.stderr)
        for name in failed:
            print(f"- {name}", file=sys.stderr)
        return 1
    print("Staging read-only probes PASS; actual IAM, OIDC, event/DB writes, notification and DLQ still require #124/#125 evidence.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
