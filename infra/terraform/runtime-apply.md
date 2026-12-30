# #124 Cloud Run Terraform gate and rehearsal

**Do not apply** this draft without owner approval. Never initialize or plan against
production state before reconciling #69/#70 resources, project number, state
bucket, provider lock, and subscription backlog read-only. Staging and production
use distinct projects, state buckets and secret IDs; use synthetic data only in
staging. Do not import or overwrite unknown resources. Obtain the actual approved
plan after #120–123, compare every action and replacement, and store the review
without secret material. Mock plan tests do not establish real IAM access.

### Read-only inventory before any resource update

On the owner's already-authorized computer/CLI, with an explicitly verified
project (no implicit active-project guess), collect only restricted inventory:
`gcloud projects describe "$PROJECT_ID"`, `gcloud billing projects describe
"$PROJECT_ID"`, `gcloud services list --enabled --project "$PROJECT_ID"`,
`gcloud storage buckets describe "gs://$STATE_BUCKET"`, Pub/Sub topics and
subscriptions list in that project, Cloud Run services/jobs list in Tokyo,
Artifact Registry repositories, Cloud Tasks queues and Scheduler jobs,
budget list and current actual/forecast costs from Billing console. Do not
list secret values, retrieve application credentials, or change config.
Compare names and lifecycle to the checked-in base. Verify actual state
bucket versioning, project number, backend configuration and state addresses
with `terraform state list` only; don't print raw state.
Review plan with `terraform plan -out=<private-local-path>` after owner
approval for remote lock/read and authenticated context. Use `terraform show
-json <private-local-path>` locally and summarize address/actions only; stop
on any delete/replace, unknown import or unexpected billing/IAM change. Do not
post plan file, state, account IDs or secrets publicly. Actual console
inventory remains unverified (do not infer historical #69 apply is current).

## Bootstrap sequence

1. Confirm budget and quotas, existing billing currency, free Supabase capacity,
   rollback image retention, and service-specific identities. Obtain approval for
   any real API enable, artifact repository creation, IAM or resource charge.
2. Register each secret body manually and outside Terraform. Only same-project
   secret IDs + immutable numeric version numbers go in an ignored tfvars. JDBC
   URL must contain **no username/password** and must include
   `sslmode=verify-full&sslrootcert=/etc/housework-ca/root.crt`; the CA version
   uses the verified Supabase certificate. Runtime app uses non-owner role and
   migration uses owner; backup uses separately approved read-only dump role.
3. Set `enable_artifact_registry=true` with `enable_runtime=false` in the first narrowly scoped, reviewed bootstrap plan;
   publish audited backend and backup image digests. Repository cleanup is
   dry-run until current and rollback digests protected. Then set `enable_runtime=true`, `enable_http_services=false` in a separate full plan; migration job can run once after owner approval and DB rehearsal. Complete schema validation before enabling HTTP services; no target workaround required.
4. Set `enable_http_services=true` only after migration and schema evidence, **keep** `enable_schedule=false`, `enable_backup_schedule=false`,
   `enable_push=false`, `retire_legacy_subscriber=false`. Verify API /health,
   private workers /health via permitted service route, no unauthorized
   invocation, wrong issuer/audience rejection, no unrelated-secret access,
   no IAM service-account key. Confirm public API JWT and worker path 404
   boundaries. Configure `api_allowed_origins` exact HTTPS Hosting origin(s), no wildcard. Staging preview host can differ; capture the actual approved preview origin and redeploy only API configuration before CORS/OPTIONS tests. Firebase Hosting can route only API; direct API run.app remains
   JWT protected. Cloud Scheduler, Tasks and Pub/Sub in the same project can
   reach internal ingress by the default run.app URL ([Google docs](https://docs.cloud.google.com/run/docs/securing/ingress)).
5. Confirm legacy publisher/pull stopped and backlog/DLQ reconciliation;
   switch existing subscription in-place via approved plan `enable_push=true`.
   Verify Pub/Sub 204 ACK, retry/non-ACK fixture, DLQ and replay. Set
   `retire_legacy_subscriber=true` only after evidence; the moved block retains
   prior state address. Do not delete topic or subscription. Enable schedules
   only after callback and idempotency evidence; inspect retry and 1-min
   fallback; pause immediately upon repeated errors, but retain data and queue.
6. Verify a manual backup and restore before separately enabling `enable_backup_schedule=true`. Repeat plan: zero drift. Restore test encrypted backup from independent
   operator credentials, document object age/restore time. Production separate
   approval, no destructive action or actual deploy in this PR.

## Cost and alert gate

JPY 500 project budget uses 50/80/100% notifications; not a limit. See ADR
for gross Cloud Run spend-cap candidate JPY 500, net project + domain + external
DB <= JPY 1000/month and weekly aggregate. No Cloud SQL, VPC connector, NAT,
LB, min instances, or paid email assumption. The [pinned google provider v8.4.0 budget argument reference](https://github.com/hashicorp/terraform-provider-google/blob/v8.4.0/website/docs/r/billing_budget.html.markdown#argument-reference)
does not expose the Budget API spendCap field. Require separately owner-approved
Console or Cloud Billing Budget API configuration and evidence before production.
Keep Terraform-managed alerts-only budget; create a *separate* Cloud Run-only
budget after confirming no matching cap already exists. The
[API field contract](https://docs.cloud.google.com/billing/docs/how-to/budget-api-spend-cap)
requires one verified production project and service `services/152E-C115-5142`
([Cloud Run eligible service ID](https://docs.cloud.google.com/billing/docs/how-to/budgets-spend-caps)),
month period, no credits, JPY 500 specified amount, current spend thresholds
50/80/100%, enableProjectLevelRecipients=true, spendCap.inputState=CONFIGURED.
A first-party billing account and the correct existing configureSpendCap
permission are required; do not grant new permissions or duplicate cap
without approval. List budgets first, retain scope/amount/status evidence
without billing IDs or tokens; after approved creation, verify the distinct
budget returns spendCap.outputState CONFIGURED. No API call performed here. Spend cap can pause API/worker/jobs and billing estimates
can be delayed; do not automatically reset it. See
[Cloud Run billing](https://docs.cloud.google.com/run/docs/configuring/billing-settings)
and [spend caps](https://docs.cloud.google.com/billing/docs/how-to/budgets-spend-caps).
Verify alert delivery to existing independently approved channel IDs; budget
email to billing contacts separately. Both staging & production usage count.

Standard metrics cover Pub/Sub lag and DLQ, API 5xx and p95 latency. Scheduler
error log and backup Job error log alerts require real failure injection.
**Additional structured metrics are a deployment gate**, not claimed complete:
relay logs must emit numeric `jsonPayload.metric` / `jsonPayload.value`
for `outbox_failed` and `outbox_pending_oldest_seconds`, backup image emits
`db_size_bytes`, relay measures `db_connection_utilization_ratio` against separately verified effective DB backend ceiling; Supavisor client quota is independently checked. All three measured backend, session-pooler client, and per-role backend pool limits are required before runtime plan; Terraform enforces rollout peak = 2 × (API max × (1 + app pool) + 6) + 4 at ≤70% of the smaller measured ceiling. Initial ADR upper bound yields 32. #123 observed PG17.12 max_connections 60, pool clients 200, session per-user/DB pool size 15; effective total observed conservatively 51 (60 minus 3 superuser-reserved and 6 observed non-housework client sessions; reserved_connections=0), so floor(0.7×51)=35 and adjusted projected24 fits this observation. Provider reserve/peak and effective pooler clients must be rechecked under real staging load. #123 staging SSL enforcement now ON; preserve verify-full and CA verification. Per-role limit 15 × 70% = floor10, so API app pool now defaults1 (not3): owner 5 normal/10 overlap, app 5 normal/10 overlap; total peak 24 incl reserve4. Explicit app pool up to3 only if both overall and each role guards pass after new measurements. API concurrency4 on pool1 can serialize work; load/cold start/15s SLA remain stage gates. Do not run migration or backup concurrently with rollout. No
tenant ID, payload, personal info, SQL, or password. Backup age >24h must
be measured by actual successful encrypted object/manifest timestamp; Scheduler
API success does not prove backup. Validate producer and every filter in
staging, verify PromQL absence/zero-count alert on successful manifest and check retention and
egress. Monitor Supabase organization usage (DB >=350MB, egress >=3.5GB),
rollout connection peak and latency, outbox publish p95 15s. The latency distribution uses persisted event creation to committed publication as a conservative proxy (includes pre-commit transaction time). Test real alert delivery and distinguish no observations from successful fast publication.
If >70% connections or 800 JPY aggregate projected, alert owner and investigate;
>=1000 JPY projected stop new spend/deploy and obtain owner decision.

The backup image contract is currently a gate: only immutable reviewed image,
read-only backup DB role (not owner), verified CA, encrypted pg_dump/checksum/
manifest with public encryption key, upload unique object names via objectCreator.
Decryption key remains outside runtime. GCS uniform/PAP, no delete/list IAM,
7-day lifecycle + 7-day soft delete. Never store private key in Terraform.

## Rollback

Pause Scheduler, revert push to pull only with owner-approved old consumer,
drain/reconcile tasks/events and avoid simultaneous active writers. Re-deploy
known previous digest and retain old DB/backup until validated recovery.
A schema rollback is not implied by Terraform revert. Never destroy remote
state, bucket, subscriptions, or secrets to rollback.


Pricing recheck: [Google Observability pricing](https://cloud.google.com/products/observability/pricing)
announces metric alert-policy charges from 2027-09-01 ($0.35 per metric
reference/month plus result-point charges). Rebudget before that date: seven
metric policy references alone cost $2.45 (~431 JPY at ADR FX/tax buffer);
log-match policies currently excluded from this future metric-reference charge.
Keep single-Housework project resource filters and 5-minute backup query,
no per-tenant metric cardinality.
