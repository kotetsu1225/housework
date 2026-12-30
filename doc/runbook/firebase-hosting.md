# Firebase Hosting / PWA migration (#125)
Status: source config and local contract only. No project creation, Blaze upgrade, DNS edit,
domain cancellation, Vercel deletion or real deployment is authorized by this PR.

## Architecture and static contract
- Run all Hosting commands from `frontend` so `firebase.json` resolves `dist`.
- Hosting sends both /api and /api/** to **housework-api**, asia-northeast1, before SPA rewrites.
  /internal and missing /assets paths are excluded from SPA fallback. API /api/internal routes
  must still be absent on the public Ktor service (verify 404). The backend owns its 401/409/404
  and OPTIONS responses with Cache-Control: private, no-store; Hosting adds the same policy
  and browser requests enforce no-store. Index/deep links, SW, manifest and icons revalidate;
  only Vite-generated content-hashed dist/assets may be immutable. Build validation refuses
  unexpected asset and reserved directory layouts.
- `node scripts/hosting-build.mjs` runs TypeScript and production Vite build; it checks the real
  production env sources (process, .env, .env.local, .env.production(.local)). VITE_API_URL
  must be unset/empty; setting /api also fails because legacy API_BASE appends /api.
  Legacy `npm run build` remains for rollback to existing Vercel/Railway, not Hosting.
- Browser uses relative API and Authorization Bearer JWT, not a Supabase credential or
  cookie. Hosting may strip most cookies; don't add cookie auth without an ADR.
  Public API ingress stays All; JWT and tenant checks are mandatory on direct run.app too.
- Existing origin, manifest start_url /, SW scope /, icon and notification click to / retained.
  No offline caches of authenticated data are introduced; offline requests fail, reconnect
  restores network calls. Existing WebPush keys **must** remain the same; VAPID_PUBLIC_KEY is
  public GitHub environment variable, matching Secret Manager backend public/private pair.
  Do not rotate or re-subscribe production without owner-approved user communication.

## Owner prerequisites and manual workflow
1. #123/#124 gate: distinct approved staging/production GCP/Firebase projects, independent
   DB, queues, state, credentials and billing measurement. Staging contains only synthetic data,
   no production notification recipients, no production origins. Verify each project's default
   Hosting site and Tokyo Cloud Run service; Cloud Run direct service must pass tests.
2. Firebase Hosting dynamic rewrite requires approved Blaze/billing. Verify budget and project
   ownership, then seek owner approval before enabling anything. Quota/free tier is not hard cap.
3. Configure GitHub environments hosting-staging and hosting-production with required owner
   reviewers (prevent self-review if available), restricted deployment branches
   (staging feature/housework-final or main; production main only). Never use environments
   without these protections. If private-plan limitations prevent approval, stop and seek owner
   decision for separately audited manual CLI with short-lived auth. Configure environment
   vars FIREBASE_PROJECT_ID, STAGING_PROJECT_ID, PRODUCTION_PROJECT_ID (distinct),
   VAPID_PUBLIC_KEY, GCP_WIF_PROVIDER, GCP_HOSTING_DEPLOY_SA, APPROVED_RELEASE_SHA
   (exact commit SHA from reviewed release; unset until authorization). Repository public vars
   STAGING_VAPID_PUBLIC_KEY and PRODUCTION_VAPID_PUBLIC_KEY supply the corresponding public keys
   to the unprivileged build job. The environment value must match the built artifact hash. No service account
   JSON key, FIREBASE_TOKEN, DB credentials or VAPID private key in repo or GitHub.
4. Restrict WIF provider to exact repository ID/owner, environment subject and expected ref;
   distinct minimal deploy principals per project, Firebase Hosting admin and project/resource
   read permissions required by CLI only (inspect denied permissions and review before granting).
   Do not grant Editor/Owner, Cloud Run Admin, IAM admin, or deploy workers. Confirm WIF
   impersonation only for that environment. Unprivileged verify job uploads the exact static bundle/config
   and SHA/key hash (retention 1 day). The id-token privileged job runs no npm install or build scripts,
   verifies the artifact and pinned official standalone CLI SHA-256 before WIF auth; ephemeral ADC
   file is created by Google auth action, not committed or artifacted.
5. Before setting APPROVED_RELEASE_SHA, confirm exact SHA all CI/unit/build/lint, UI audit,
   real E2E, runtime security and #124 evidence green. Owner must approve workflow run and
   environment. Staging workflow creates a 1-day preview channel in the **staging project**;
   no prod preview. Production only main and uses `deploy --only hosting`. No pinTag by
   default: preview uses already-deployed staging API; production rollback requires independent
   revision reversion coordinated with Hosting release under #126. No cross-project service
   rewrite. Record release SHA, Hosting version/channel and backend image digest.

## Verification (local vs real)
Run `npm ci`, `npm run lint`, `npm run test -- --run`, `node --test scripts/hosting-contract.test.mjs`,
`node scripts/hosting-build.mjs`, `npx playwright install chromium`,
`node scripts/hosting-browser.mjs`. The latter serves the exact built bundle on loopback
with a synthetic API and a model of config rules; not Google CDN, actual auth/RLS or CORS.
Run `npx --yes firebase-tools@16.0.1 emulators:exec --project demo-housework --only hosting "node scripts/hosting-emulator-check.mjs"` to exercise the actual static configuration in a disposable demo project (no Cloud Run calls). Existing UI audit and real-app E2E workflow remain mandatory.

After approved staging deployment, navigate preview HTTPS, validate response headers and
rewrite order using curl/browser: /login, /members direct and refresh, unknown SPA route,
 /internal, /internal/relay, /api/internal (404), /api protected with invalid/old JWT (401),
fresh synthetic JWT and duplicate registration (409 as applicable), OPTIONS with approved
staging Origin plus Authorization/Content-Type; disallowed Origin must not gain CORS.
Confirm every API response including errors/preflight no-store; different authorization
tokens never share payload. Static index/deep-links/sw revalidate and actual hashed asset
has immutable header. Verify correct content types, missing hashed assets 404. Use synthetic
test identities only; test login/registration/tenant isolation/old token invalidation,
page reload, offline/reconnect (no stale cached account data), install PWA with scope / and
SW update, test notification click in a synthetic browser to /. Do not run real E2E fixture
against production or repoint its loopback safety gate. Capture redacted evidence.
Cloud Run's public URL and worker IAM 401/403/404 negative tests remain #124 dependencies.

## DNS and rollback (#126 owner gate)
- No domain change here. Record current houseworktodo.app DNS records, provider, TTL,
  certificate, existing Vercel deployment/version and old Railway API. Confirm domain
  renewal status separately from Vercel plan. Keep ownership and renewals intact.
- Owner reviews domain verification records, SSL readiness and DNS plan. Lower TTL
  sufficiently before cutover only with explicit approval; do not replace unrelated mail/DNS.
  Use Firebase custom domain setup for exact assigned records and verify certificate active.
- Legacy bundles may embed absolute Railway API URL; do not stop/decommission old API until
  telemetry and explicit migration/maintenance policy satisfy #126. Same-origin fresh
  index/sw revalidation helps updates but cannot force all clients to refresh; notify users
  of refresh/re-login and any needed manual PWA update. Never duplicate writes against old/new
  DB during cutover. No old JWT or cross-tenant data exposure. Test old PWA sessions in staging.
- Record rollback triggers (auth, 5xx, tenant isolation, notification, cost), rollback DNS
  and prior Hosting release + compatible backend revision. #126 owns DB/write-freeze recovery;
  DNS rollback alone does not reverse writes. Preserve old hosting and data until approved
  rollback window and restoration evidence are complete.

Official docs: [configuration and supported regions](https://firebase.google.com/docs/hosting/full-config),
[cache behavior](https://firebase.google.com/docs/hosting/manage-cache),
[Cloud Run integration](https://firebase.google.com/docs/hosting/cloud-run),
[Firebase CLI ADC](https://firebase.google.com/docs/cli),
[preview deployment](https://firebase.google.com/docs/hosting/test-preview-deploy),
[custom domains](https://firebase.google.com/docs/hosting/custom-domain).
