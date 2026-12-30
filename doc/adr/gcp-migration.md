# ADR: Housework の GCP 移行（DB のみ Supabase Free）

- 日付: 2026-12-30（JST）
- 対応: [#119](https://github.com/kotetsu1225/housework/issues/119)、親 [#113](https://github.com/kotetsu1225/housework/issues/113)
- 方針の状態: オーナー選択済み。実装時の初期パラメータを本 ADR で固定する。費用・性能・移行手順の実測、staging apply、本番切替の承認は別ゲートであり、**本 ADR のマージはそれらの許可ではない**。
- 対象実装確認時点: MT ブランチ 68d04ebaafeb885dc20927031cd70ddf29562830。#19/#34 のマルチテナント契約は変更しない。V20〜V24 に加え、2026-12-30 オーナー追加承認済みの通知台帳 V25 (#121) を最終リリースでアプリと一緒に移す。shopping/#75 は対象外、shopping の未適用 migration は V26 以降予約（既存WIP/stashに触れない）。

## 1. 背景・要求・判断

現状の旧 Railway/Vercel、本番 V19/PG17.7 は 2026-09-19 の観測のみであり、現在の実環境を証明しない。MT ブランチには Flyway V20〜24、owner/app の2ロール、RLS、JWT tenantId、4種の scheduler、10秒 outbox relay、Pub/Sub streaming pull が実装済み。UI 改修は別ブランチにあり、#116/#117 で MT 契約と統合する。現在の Application.kt は起動時に Flyway、両 Hikari pool、scheduler、条件付き pull subscriber を起動するため、Cloud Run のリクエスト課金と scale-to-zero では常駐処理の正しさを保証できない。

2026-12-30 オーナーの選択: **DB のみ Supabase Free の東京リージョン、他は GCP。月額合計1,000円以内。通知欠落を避けることを優先し、障害時の例外的重複は許容する。** 通常重複は防止。Outbox の正常時目標は commit→PUBLISHED p95 15秒以内、1分間隔の取りこぼし回収。通常値・障害時回復は測定であり、遅延上限の保証ではない。

| 選択肢 | 利点 | デメリット／判断 |
| --- | --- | --- |
| A: Cloud Run request-based + Cloud SQL PG17 + Firebase Hosting + Scheduler + Pub/Sub push | GCP 内に統一 | Cloud SQL 常時稼働・storage/backup が固定費。公式掲載の小構成例 $0.0105/h ×730h = $7.67/月（税/ストレージ/東京 SKU 差別）、仮定160円/USDでも約1,227円。棄却。 |
| B: Cloud Run instance-based min1 + Cloud SQL | 常駐 scheduler/pull を維持しやすい | Cloud Run CPU 1vcpu・RAM 1GiB を月730h占有すると無料枠控除前 $52.56（基準 $0.000018/vCPU-s, $0.000002/GiB-s）、さらに DB 固定費。棄却。 |
| C: Cloud Run request-based/min0 + Supabase Free Tokyo + Firebase Hosting | SQL/JDBC/RLS を維持しつつ固定 DB 費用なし、低負荷で scale-to-zero | DB 外部転送、Free 容量/停止、独自バックアップ、TLS/role 検証が必須。**A の GCP 実行構成 + C の DB を採用。** |
| 代案（不採用） | Neon Free / Cloud SQL Developer Edition / GCE free micro | 1分ポーリングと Neon CU-hour/scale-to-zero の不整合。Developer Edition は AI Studio 作成・Terraform 不対応・通常 backup/recovery 非対応。米国3地域の free GCE は東京外・自己管理。Cloud SQL/Neon/常駐 VM の作成は行わない。 |

参照（2026-12-30閲覧）: [Cloud Run billing](https://docs.cloud.google.com/run/docs/configuring/billing-settings)、[Cloud Run pricing](https://cloud.google.com/run/pricing)、[Cloud SQL pricing](https://cloud.google.com/sql/pricing)、[Cloud SQL roles](https://docs.cloud.google.com/sql/docs/postgres/users)、[Cloud SQL Developer Edition](https://docs.cloud.google.com/sql/docs/postgres/ai-assisted-coding-and-cloud-sql)、[Supabase pricing](https://supabase.com/pricing)、[Neon plans](https://neon.com/docs/introduction/plans)、[Google Free Tier](https://docs.cloud.google.com/free/docs/free-cloud-features)。

## 2. サービス配置・データフロー

GCP は既存 #69 基盤を利用し、東京 `asia-northeast1`。既存 Terraform state、請求先、利用量・リソースを read-only 照合してから plan。Supabase は AWS 東京 `ap-northeast-1` ([regions](https://supabase.com/docs/guides/platform/regions)) を明示選択。free と paid organization を混同しない。独立した staging/prod project + DB + secrets + topic/queue + state を使う（同一請求先なら無料枠は共有）。staging は合成 fixture のみ。実データを復元する検証は別承認、通知を無効化して行う。Free project 2枠に収まらなければ作業停止。既存リソースを消して空き枠を作らない。

```mermaid
flowchart LR
  U[Browser / PWA] --> F[Firebase Hosting]
  U -. direct API URL; same JWT .-> A[Cloud Run API public]
  F -->|/api/** only| A
  F -->|SPA / static| UI[dist, manifest, sw.js]
  A -->|owner/app JDBC TLS| D[(Supabase Free Tokyo)]
  A -->|commit済 eventIdのみ| T[Cloud Tasks relay queue]
  T -->|OIDC| R[Cloud Run relay private]
  S[Cloud Scheduler JST] -->|OIDC 1分 fallback| R
  S -->|OIDC 日次/5分| W[Cloud Run scheduler private]
  R -->|claim / PUBLISHED| D
  R -->|ADC publish| P[Pub/Sub domain-events]
  P -->|OIDC push| E[Cloud Run events private]
  E -->|tenant transaction / completed| D
  P --> DLQ[dead-letter topic + inspect subscription]
  W -->|TenantBatchRunner| D
  A -->|既存同期イベント| M[SMTP / Web Push]
  W -->|通知| M
  J[Single migration job] -->|Flyway migrate/validate| D
  S -->|OAuth jobs.run 03:00| B[Backup job]
  B -->|consistent dump| D
  B -->|encrypted dump + manifest| G[(Private GCS backup)]
  AR[Artifact Registry fixed digest] --> A
  AR --> W
  AR --> R
  AR --> E
  AR --> J
  SM[Secret Manager] -. least privilege .-> A
  SM -. least privilege .-> W
  SM -. least privilege .-> R
  SM -. least privilege .-> E
  SM -. job-only .-> J
  SM -. read-only credentials .-> B
```

### 2.1 Cloud Run / API / frontend

同じ Ktor image digest（JDK21/Gradle wrapper 8.14、非 root、#120）を明示モードで起動。環境変数 `APP_RUNTIME_MODE=legacy|api|worker|migrate`。未設定はローカル legacy のみ許容し、Cloud Run/本番は設定必須、未知値は fail fast。migrate は HTTP/通知/scheduler を起動せず Flyway を単独実行、failure nonzero。API/worker は schema validate のみ、startup migrate 禁止。既存テナント契約、JWT、URL/レスポンスを維持。

内部 worker は IAM が **service 全体を保護し path 単位ではない**ため、同一 image を3サービスに展開し `APP_WORKER_ROLE=scheduler|relay|events` を必須設定にする。各 role は自身の route と `/health` のみ登録、他 role は 404。未知/未設定 role で起動失敗。これにより Tasks invoker に日次処理を呼ぶ権限、Pub/Sub invoker に relay を呼ぶ権限を与えない。公開 API に /internal を登録しない。内部サービスは ingress internal（同一 project の Scheduler/Tasks/PubSub と既定 run.app URL で staging 疎通検証）、IAM invoker 必須。Scheduler/Tasks/PubSub の OIDC audience はそれぞれの Cloud Run service の既定 URI（ルート、path/query なし）、HTTP target は固定 path 付き URI。Audience/issuer検証は Cloud Run IAM に委ね、アプリ独自のJWTとは分離する。不成立なら要因を確認して非公開/IAMを維持する構成をレビューし、公開化で回避しない。

| サービス | APP_RUNTIME_MODE / APP_WORKER_ROLE | request / job timeout | CPU / RAM | concurrency | min/max |
| --- | --- | --- | --- | --- | --- |
| housework-api | api / 無し | 55s | 1vCPU / 1GiB | 4 | 0/2 |
| housework-scheduler | worker / scheduler | 180s（attempt deadline 180s、処理期限165s） | 1vCPU / 1GiB | 1 | 0/1 |
| housework-relay | worker / relay | 55s（処理期限45s） | 1vCPU / 1GiB | 1 | 0/1 |
| housework-events | worker / events | 55s（処理期限50s、PubSub ack 60s） | 1vCPU / 1GiB | 1 | 0/1 |
| housework-migrate Job | migrate / 無し | 600s | 1vCPU / 1GiB | 1 task, parallelism 1 | 常時なし、max retries 0 |
| housework-backup Job | pg_dump 専用 executor（アプリを起動しない） | 600s | 1vCPU / 1GiB | 1 task, parallelism 1 | 常時なし、max retries 1 |

services は request-based、CPU boost 初期無効。DB/性能測定で値を変える場合は費用と接続数を再計算しレビュー。起動/停止/コールドスタートも課金対象。Cloud Run の max instances はデプロイ中の複数 revision 等で一時超過し得るため、DB 接続上限の余裕と実測も必要。Cloud Run Jobs は実行期間課金（最低1分）なのでサービスと別計算。SIGTERM で新規受付を閉じ、DB pool/Publisher 等を安全に停止。実行中の request/transaction が中断しても ACK せず再試行。legacy 互換は旧環境廃止まで維持。

Firebase Hosting は React/Vite SPA の `dist`。Cloud Run rewrite は Tokyo 対応を公式資料で確認済。**API は rewrite に対応するため ingress All、公開呼出可が必要**であり、直接 `run.app` URL への到達を完全に遮断できない。JWT/tenant isolation・認証済利用者主体のrate limit/入力サイズ・最大インスタンス・費用監視を全 API URL に共通適用。ユーザー登録/ログインは現行認証契約を保ち、濫用対策は #124/#125 で検証。高額な LB/Cloud Armor/NAT 等を追加しない。JWT 無しの protected API は401、tenant不一致は既存仕様で拒否。Origin header を認証と見なさない。

`firebase.json` は /api/** → housework-api (region=asia-northeast1) を SPA fallback より先に定義。内部経路へ rewrite しない。VITE_API_URL 本番無設定、相対 /api に統一。API 応答 `Cache-Control: no-store`、認証付き応答のCDNキャッシュを防止。SW/index は更新チェック、hash asset のみ長期cache。Hosting の60秒 timeout 内に API は終える。previewはstaging serviceに限定、prodでの `pinTag` や revision 固定/rollback は #125/#126 で検証。Firebase の Blaze（既存請求先が必要）への変更は owner 明示承認、無料枠は支払い上限でない。既存ドメイン/HTTPS/Service Worker scope・VAPID keyを維持し、PWA更新/通知遷移/resubscribe が必要なら告知と承認を先に行う。旧DNS/ドメインを勝手に変更しない。

参照: [Cloud Run Hosting rewrite・Ingress・60秒](https://firebase.google.com/docs/hosting/cloud-run)、[Hosting config](https://firebase.google.com/docs/hosting/full-config)、[Cloud Run ingress](https://docs.cloud.google.com/run/docs/securing/ingress)、[Cloud Run container contract](https://docs.cloud.google.com/run/docs/container-contract)、[Cloud Run max instances](https://docs.cloud.google.com/run/docs/configuring/max-instances)。

### 2.2 Cloud Scheduler / Cloud Tasks / Pub/Sub

固定 URI は以下。Schedule は Asia/Tokyo、論理時刻は UTC に変換し clock を注入してテスト。日付や tenant はクライアントの任意入力で決めない。staging で scheduler paused の期間・遅延/再試行を検証するまで prod job を有効化しない。

| job | cron (JST) | service / path |
| --- | --- | --- |
| daily-generation | 0 6 * * * | scheduler /internal/jobs/daily-generation |
| daily-incomplete | 0 19 * * *（従来の NOTIFICATION_SCHEDULE_TIME が設定済なら確認して維持） | scheduler /internal/jobs/daily-incomplete |
| tomorrow | 0 20 * * * | scheduler /internal/jobs/tomorrow |
| reminder | */5 * * * * | scheduler /internal/jobs/reminder |
| outbox-relay | * * * * * | relay /internal/jobs/outbox-relay |
| backup | 0 3 * * * | backup Job run API (OAuth) |

scheduler は既存 TenantBatchRunner を使用し ACTIVE tenant を列挙、それぞれ tenant-local transaction に入る。許可 Job/妥当な schedule time/実行結果を区別。四つの業務jobは Cloud Scheduler の認証済み要求に対し論理 schedule time（retryで同一）を採用し、retry時に現在時刻から別日付を算出しない。5分 reminder は既存の55〜65分先の窓を保つ。Outbox fallback は時刻に紐づく業務job とは異なり、呼ばれた現在の PENDING を処理。重複・遅延を見越し generation の一意性、reminder の重なる窓、通知 run key/受信者/channel/送信履歴で通常重複抑制。2026-12-30オーナー追加承認により、#121 は V25 の通知台帳（通常重複抑制・再送/欠落防止の run key / recipient / channel 記録）のみ実装可。台帳のtenant RLS・権限・一意性/回復/正常時の重複抑制を unit + 実DBで検証。V26以降は未適用 shopping 用予約、既存WIP/stash/migrationを変更しない。通知は外部送信と DB COMMIT/ACK が原子的でないため、外部送信成功後記録前停止等では再送できる設計にし、欠落回避を優先する（exactly-once を約束しない）。対象tenantの失敗は他tenantの処理を止めないが、失敗分を記録し再処理できるまで成功扱いにしない。

Cloud Tasks queue `housework-outbox-relay`（東京、prod/staging project別）に、TaskDefinitionDeleted の登録を既存 transaction で commit 後、短い deadline（初期1秒、SDK自動retry無し）で eventId を enqueue。payload は既存 UUID eventId のみ、tenantIdは外から受け取らない。現行 OutboxRecord.id（行PK）と DomainEventSerializer の payload.eventId（業務イベントUUID）は別々に生成される。commit後の enqueue は既に保存した payload の eventId を再利用し、fast path は owner 許可リスト内で payload->>'eventId' を完全一致検索・行claim（#118）する。findById(eventId) は誤り。ゼロ/複数件なら誤処理せず非成功・監視、実行計画と増加量を測定。必要な index/migration は番号を先に承認する。queue task name はイベント ID から安定で分散したハッシュを組み込む（ALREADY_EXISTS は成功相当、task名のみを正しさの根拠にしない）。OIDC で relay の固定 URI に POST。未 commit のイベントは enqueue しない。enqueue failure/timeout は API の既に確定した成功を覆さず、PENDING を残して fallback が救済。レスポンス後の fire-and-forget は不可。既存の同期イベント(TaskExecution 等、#14 範囲)を Pub/Sub/Cloud Tasks へ移さない。

- 初期値: queue max_dispatches_per_second=2、max_concurrent_dispatches=1、max_attempts=5、min_backoff=10s、max_backoff=60s、max_doublings=3、max_retry_duration=600s、dispatch_deadline=55s。失敗後も outbox PENDING/FAILED と監視で回収可能にする。relay は #118 の claim/冪等契約で worker/fallback の競合時も安全。
- scheduler 業務jobの初期 retry_count=3、min_backoff=15s、max_backoff=60s、max_retry_duration=300s。fallback retry_count=1、min_backoff=10s、max_backoff=30s、attempt_deadline=55s、次の毎分実行でも回収可。backup trigger は別 SA、Cloud Run Job execution 自体の成功を監視（起動 API 2xx/operation accepted を backup 成功としない）。
- relay の処理上限: fast path eventId 指定時はその1件のみ。fallback batch size 初期4（publish timeout 10s/件 ×4 + DB余白、deadline 45s、次の行を開始できる時間を検査）で、安全な処理済み checkpoint を残す。バックログ時は監視と再調整。PUBLISHED/既処理 eventId は no-op 2xx、未処理競合/timeout/retry可能 failure は5xx。未公開 PENDING だけを救済し、PUBLISHED は consumer 側で保証。既存の completed_domain_events による冪等判定は #118 の DB claim/同一 transaction に従う。新規 eventId に置換しない。
- Pub/Sub topic `domain-events`、subscription `housework-backend`、DLQ `domain-events-dead-letter` + 点検用 sub。旧pullを保留し backlog 確認後に同一 subscription の push_config へ変更する案を優先。もし切替中に別 subscription が必要なら、重複を認識し旧配送を drain・再送検証してから削除の承認を得る。イベント名/属性 (eventId,eventType,tenantId,schemaVersion,occurredAt,aggregateType,aggregateId) は #34 を維持。OIDC push → `/internal/events/pubsub`、ack deadline 60s、retry backoff 10〜600s、dead-letter max delivery attempts 5（近似）、subscription retention 初期7日/expiration無し、topic storage retention や retain_acked は不要（stagingで確認）。order/Exactly-once 無効。data(base64)/属性を厳格検証、DB commit成功または既処理時のみ HTTP 204 No Content で ACK（endpointの採択契約。手続き未完了を204にしない）、失敗/未知schemaはnon2xx→DLQ。DLQ は鍵付き人間 runbook で原因解決後元の eventId のまま再送。障害中の DLQ/mail/event PII を公開ログに出さない。
- 正常時の p95 15秒は commit→PUBLISHED の指標。さらに PUBLISHED→completed も観測。fast path・fallback失敗を区別し、PENDING 漏れ/FAILED、DLQ、不明なPUBLISHEDを放置しない。PENDING oldest 2分警戒/5分重大、oldest unacked >2分警戒/5分重大、DLQ>0 または FAILED>0 は通知。再試行/Scheduler job失敗/通知失敗/backup age >24h も確認。5分windowや日次の長い outage を有限 retry だけで取り戻せない場合は、監視から運用 replay を起動し、run key が同じ日/窓の処理を指定する。30日後の期限切れを自動的成功扱いしない。

参照: [Scheduler cron](https://docs.cloud.google.com/scheduler/docs/configuring/cron-job-schedules)、[Scheduler HTTP auth](https://docs.cloud.google.com/scheduler/docs/http-target-auth)、[Tasks create HTTP task](https://docs.cloud.google.com/tasks/docs/creating-http-target-tasks)、[Tasks queue settings](https://docs.cloud.google.com/tasks/docs/configuring-queues)、[Pub/Sub push](https://docs.cloud.google.com/pubsub/docs/push)、[Push auth](https://docs.cloud.google.com/pubsub/docs/authenticate-push-subscriptions)、[DLQ](https://docs.cloud.google.com/pubsub/docs/dead-letter-topics)、[Scheduled Cloud Run Jobs](https://docs.cloud.google.com/run/docs/execute/jobs-on-schedule)。

## 3. IAM・資格情報・権限境界

GCP サービス間は ADC とサービスID/OIDC、GitHub Actions の deploy は対象repo/refに制限した WIF/短命認証（リリースに別 gating）。SA JSON 鍵は新設しない。秘密は Secret Manager を対象 secret の version access で付与し、Secret Manager の値を Terraform variable、state、PR、CIログ、Docker image に入れない。staging/prod で secret と SA を分離、numeric version（例：1）で固定し latest は使わない・ローテーション rollback 時も旧有効versionは短期間のみ維持。owner/app DB passwordは別。DB URL は password を含まない設定、CA は Supabase の公式CAを検証して保管。アプリのJWT issuer/audience/期限を維持し旧tenant無し JWT は拒否、既存 VAPID keys を承認経路で移す（勝手な再生成禁止）。

| SA/principal | 付与先（最小権限） | 禁止 |
| --- | --- | --- |
| api execution SA | DB app/owner・JWT・API内の既存WebPush/メールに必要な secret、relay queue に tasks.enqueuer、tasks OIDC SA に iam.serviceAccountUser | topic admin, worker invoker, 他 secret, job execute |
| scheduler execution SA | DB app/owner、既存通知用 secret | queue/admin, 任意 job execute |
| relay execution SA | DB owner（必要なプール構成、#120/#123）、domain-events topic publisher | other topic, subscription admin/subscriber, mail secret |
| events execution SA | DB app（schema validate に owner が必要な限り owner secretも限定、#120で検証） | queue, publisher, scheduler, mail secret |
| scheduler invoke SA | housework-scheduler と relay の run.invoker のみ、backup は別 SA | service account token作成を任意の実行SAに付けない |
| tasks invoke SA | housework-relay の run.invoker のみ | 日次 job / PubSub handler |
| pubsub push SA | housework-events の run.invoker のみ | daily/relay/backup |
| Pub/Sub service agent | push SA の ID token 発行権限（公式手順に従い既存権限確認）、dead-letter publisher + 元sub subscriber（DLQ forwarding用） | project Editor、ユーザー権限を代用 |
| backup invoke SA | housework-backup Job の jobs.run（run.invoker、REST OAuth） | migrate Job、その他 |
| backup execution SA | DB dump role credential、対象 private bucketの固有日付 object 作成のみ（Object Creator）。復元の読み取り権限は別 operator | DB write, bucket admin, delete, private decrypt key |
| migrate execution SA | migrate owner/app password placeholder、DB/CAのみ | HTTPサービス/通知/production dumpの読み出し |
| deploy/release operator | 対象サービス/Job/registryに限定、必要な serviceAccountUser・revision切替。GitHub WIF subject/ref、staging/prod承認 | SA key作成、billing admin恒久付与 |

既存 #34 の owner ロールはログイン、signup、ACTIVE tenant 列挙、outbox relay/旧 polling の許可リストのみ。通常 tenant アクセスは app `Database.withTransaction(TenantId)`。実装の `DatabaseWithoutRLSUsageTest` を維持して bypass を増やさない。公開APIにはowner credentialが必要な経路があるためサービスから完全除去は現時点で不可、許可リストとrole制限で分離する。イベント受信では eventId/aggregateId 等の属性とpayloadの対応を検証する。tenantId は #49 のエンベロープ方式により payload に含まれず、outbox の tenant_id 由来の Pub/Sub 属性のみで伝える（payload tenantId を要求しない）。認証済み送信元の属性から scoped transaction を開始し、直接ユーザー入力の tenantId を信頼しない。

予算管理者・Terraform実行者の権限とアプリ実行者の権限は別。プロバイダ service agent は必要 role のみ。Terraform では `google_*_iam_member` 等の resource-level 差分を確認、既存 IAMを全置換しない。認証なし、誤った audience、異なる SA による cross-worker call、不要secret read、DLQへの誤権限を staging で否定テスト。認証可でも APP_WORKER_ROLE の route 境界の検証を残す。

参照: [Cloud Run service identity](https://docs.cloud.google.com/run/docs/securing/service-identity)、[service-to-service auth](https://docs.cloud.google.com/run/docs/authenticating/service-to-service)、[Secret Manager access control](https://docs.cloud.google.com/secret-manager/docs/access-control)、[GitHub Actions WIF](https://docs.cloud.google.com/iam/docs/workload-identity-federation-with-deployment-pipelines)。

## 4. DB 互換・接続・backup

現状 PostgreSQL PG17.7/V19 は過去の観測。#67 read-only 棚卸しで現実のversion、Flyway schema_history/checksum、extension、所有者/GRANT/関連/行数、サイズ、outbox状態、dummy email 件数、DB流量を確認。個人データやsecretを公開 Issue に載せない。#123 で Supabase Free 東京の提供 PG version が PG17 と互換か、extension/logical dump と Flyway 9.22.3 の互換を確認し、downgrade しない。管理ロール postgres は実 superuser ではない。V21 CREATE ROLE の CREATEROLE/既存role/所有権、placeholder、V24 RLS と tenants の write revoke を実証。V21 の public schema 全table grant/default grant は Supabase 管理/既存object に過剰に及ばないか検査し、管理schemaは壊さない。既適用 migration の書換、Flyway repair で不一致隠し、RLSの無効化は不可。#115 で特定した V21 blanket grant による flyway_schema_history への app 権限は漏えい・改ざんリスク。新規 provision 後の承認済み bootstrap/権限スクリプトで `REVOKE ALL PRIVILEGES ON TABLE public.flyway_schema_history FROM housework_app` を明示実行し、継承/PUBLIC由来の権限も検査・除去（Flywayを実行するowner権限は残す）。既適用V21を改変しない。migration後/restore後/DB startup validate時に appロールの履歴 SELECT/INSERT/UPDATE/DELETE が全て拒否されることを実DBで証明、棄却されなければ起動/切替を止める。

- 専用 `housework` owner login と `housework_app` non-owner login（NOBYPASSRLS, NOSUPERUSER, owner membershipなし、`SET ROLE housework` 拒否）。owner は必要な migration/所有 table・許可リストに限定し、managed admin credential を API/worker に渡さない。V21 の role 作成に必要なら管理者が先に app role を作り secret を設定しmigrationは既存分岐で進める。管理者による所有権/role初期化と通常 runtime を分ける。role bootstrap が成立しない場合は停止。
- Free の direct endpoint は IPv6。標準 JDBC/Hikari を維持し、Cloud Run から IPv4 shared **session** pooler 5432 を優先（host は dashboard の Connect、推測しない）。`PGUSER=housework.<project-ref>`、`APP_PGUSER=housework_app.<project-ref>`、`JDBC_DATABASE_URL=jdbc:postgresql://<pooler-host>:5432/postgres?sslmode=verify-full&sslrootcert=<CA-file>` の形式。direct経路を使う場合は custom role 名のsuffix無し、ホスト名/ポート/SSL確認。passwordは環境変数から渡す。Supabase 側 SSL Enforcement を有効化、CA certificate の一致と hostname verify-full を実証（違うCA/ホストは接続拒否）。transaction pooler 6543 は prepared statements/session の差異があるため採らない。安易に paid IPv4 add-on/NATを使わない。
- 既存 `SET LOCAL app.current_tenant_id` を同一 transaction で適用。schema validateとHikari再利用/commit/rollback/exception後の context leak 防止を A/B/未設定で実DB検証。owner の許可リストは維持。他テナントのread/write、owner/app設定取り違え、role escalationを拒否。歴史的V24時点のRLS対象11テーブル（8+ tenants/outbox/completed）を確認。最終V25の通知台帳もtenant RLS・権限/一意性を#121/#123で検証し容量/成長を費用見積へ加える。
- Hikari 初期値（#123の測定で決定し #120と揃える）: api owner max1, app max3、scheduler owner max1/app max1、relay owner max1/app max1、events owner max1/app max1。全て minimumIdle=0、idleTimeout=60000ms、maxLifetime=600000ms、connectionTimeout=5000ms、validationTimeout=2000ms、keepaliveTime=0、startup fail-fast。既存 default10+10を本番で使わない。各 serviceの max instance ×pool を計算すると 2×4+3×2=14、migration1 + backup1 + admin/monitor 2 =18。revision rollout重複等は pool予算を追加（旧＋新 serviceで 28+4=32 の一時上限を仮定）。実測した Supabase direct/backend connection limit と shared pooler client limit の両方（platform留保分を引いた値）の70%以下であることを gate にする。必要なら max/poolを下げ、スキップ・無限retry・RLS弱体化なしで性能確認する。
- Supabase Auth/Storage/Realtime/Data APIを使わない。Data API disable、Realtime publicationに Housework tableが無い、anon/authenticated/service_role/PUBLICに Housework table/sequence/function の不要grant/default privilegeがないことを、復元前後・V20〜V25後に検査。migrationを実行するrole毎の default privilege とglobalのfunction EXECUTEを確認。直接REST/GraphQLによるread/writeは無効、frontendに project keyを渡さない。管理APIや管理schemaの権限を壊さない。
- **#123 2026-12-30 実測による下方調整（初期設計の上限値とは区別）**: Supabase Nano Tokyo PG17.12、`max_connections=60`、session pooler client cap 200、pool size 15/DB-user。70% per-role上限10、API app pool3では app overlap18 となり不適合。API app pool既定値1に変更（API max2・concurrency4は維持、pool1の待ち時間/性能をstaging実測）。owner/app 各5 steady・各10 overlap、総pool overlap20 + admin等余裕4 =24。PG backend有効総数の観測時保守値51（60−superuser予約3−観測されたprovider client6、reserved_connections=0）→70% floor35に対しpeak24で収まる。provider負荷/予約変動、client cap200の有効値はstaging再計測し、両総数を別途70% gate、移行/backup Jobとコミットrollout同時実行しない。IaCは per-role・総backend・総clientの3上限を必須にし、過剰ならplan失敗。明示的app pool最大3は初期設計の上限としてのみ残し、新測定の全gate通過が必要。#123 staging SSL enforcement ON確認済、client TLS verify-full/CA契約と実接続の証跡を維持する。
- Free 500MB DB、Nano shared CPU/500MB RAM、5GB/月 egress（**organization合計**）、2 active free projects、1週間低利用時pauseあり。freeのbackup download/PITRを前提にしない。警戒ラインは現在+90日推定 350MB/500MB、控除前実測月間流量3.5GB/5GB（staging含む）、disk 2GBのWAL/temp等も監視。Free project 2枠/既存利用量/実version/提供可否は未確認。容量超過、低活動pause、read-only化、I/O/接続/性能不足ならオーナー判断。無断Pro化不可。

参照: [Supabase connect](https://supabase.com/docs/guides/database/connecting-to-postgres)、[roles](https://supabase.com/docs/guides/database/postgres/roles)、[pooling limits](https://supabase.com/docs/guides/database/connecting-to-postgres/pooling-and-limits)、[SSL enforcement](https://supabase.com/docs/guides/platform/ssl-enforcement)、[Data API](https://supabase.com/docs/guides/api/securing-your-api)、[billing and quotas](https://supabase.com/docs/guides/platform/billing-on-supabase)、[DB/disk size](https://supabase.com/docs/guides/platform/database-size)、[Free backups](https://supabase.com/kb/faqs/platform/free-plan-backups)。

### 4.1 移行と定常 backup

#123 は匿名 V19 fixture → restore → Flyway V20〜25（V25通知台帳含む最終release）→ validate/件数/関連/sequence/role/RLS/API を実行する。#115フィクスチャのV24までの検証はMT歴史的基準として維持。承認後に実dumpで検証（配布先・保持期間・アクセスを限定）。`pg_dump --format=custom` で Housework 管理object（flyway_schema_historyを含む）だけ抽出し、Supabase 管理schema/extensions/管理role を持ち込まない。既存元role・grant を調査した上で `pg_restore --no-owner --no-acl` を採用する場合は owner/GRANT の再付与スクリプトを明示しテスト（V24 tenants write revokeも保持）。空 DB に role を bootstrap する順序/SET ROLE を確認し、restoreでエラーが1件でもあれば停止。適切な PG client major の使用、`pg_restore --list`、restore exit code・件数比較、Flyway checksum を記録する。旧環境の個人値はログやIssueに出さない。

定常バックアップは毎日03:00 JSTの専用 Job で snapshot-consistent dump（並列 dumpは使わない）を作り、承認済み暗号鍵で **転送前に暗号化**して東京 private GCS bucket（uniform bucket-level access, public access prevention）へ日付/version付きobjectで書く。例えば公開鍵暗号方式を使い、復号秘密鍵はオーナー管理の別安全保管先、backup SAに渡さない。job は接続/PG client、対象schema/restore権限の契約を検証してからダンプし、DB書込不可の専用dump role（RLS含む必要な read access のみ; 全テナント dump に必要な管理経路は #123 で事前承認・実証）を使用する。owner 等を使わざるを得ない場合も専用 Jobのみ・transaction read-only・資格情報を保護し、backup runtimeからアプリの bypass を拡張しない。dump/checksum/manifest（PG version, Flyway version, SHA256, created_at, countsを個人情報無しで）に対し署名や暗号化・権限境界を明確にし、ログにdump内容・passwordなし。平文をjob外保存しない。GCS 保持7日＋soft-delete保持7日（料金に含める）、state bucketとは別、上書き禁止、復元検証済の最新dumpを確保した上で期限管理。restore operator は別権限で検証用DBに復元し、切替前/毎月に実測。backupが成功しても復元実証が無ければRTOは未確認。

**Supabase egress はとくに要測定:** pg_dump の GCS 側圧縮後ファイルサイズは、DB→job の通信量を表さない（クライアント側で圧縮される）。日次バックアップ、read response/接続TLS、Outbox fallback、staging/リハーサル/restoreの検証などの実測差分を含める。初期見込の例: DB→job 50MB ×30日=1.5GB、通常利用1GB、stagingと復元0.5GBで3.0GB/月、圧縮後20MB×14日=280MB。仮に DB→job 150MB×30日=4.5GBなら他用途込みで5GB超過。DB容量が350MB未満でも egress制約で日次dumpが無理な場合、RPO24hを黙って緩めず別方式/予算をオーナーに判断してもらう。

初期目標: 定常 RPO 24h/RTO60分、切替時は書込停止し RPO0、停止30分以内、旧環境を7日維持。#123 実測が超える場合は #126 で再承認。Free の継続稼働・復旧時間を保証しない。間隔や費用超過・バックアップ失敗・復元不能を見つけたら本番切替しない。

## 5. メール/Web Push・既存契約

既存 `MAIL_PROVIDER`（logging/smtp/sendgrid の分岐）と SMTP/VAPID、既存同期イベントを保つ。ユーザーへの real mail の送信条件/宛先を変えない。現行本番の契約/providerは未確認。#67/#124 で秘密の値を出さず provider・料金・必要ポート・送信元設定を確認し、SMTP の TLS 587 (STARTTLS 必須) または465 と既存 provider で増分0円の構成を優先。Cloud Run から実疎通は staging で承認済みテスト受信先のみ。既存 Gmail SMTP が使えるならアプリの SMTP 設定の範囲で継続（資格情報は承認経路、送信制限/規約確認）。Cloud では TCP25に依存しない。

SendGrid の恒久無料プランは終了し、新規も60日trial後は Essentials $19.95/月から（運用予算外）。SendGridを有料化しない。既存 SMTP が利用不能なら公式料金・送信上限・送信ドメイン認証・配送実績のある無料 SMTP 互換候補を比較し、アカウント作成/配送先の変更をオーナーに相談。通知を無断で logging へ切替えたり、mail を廃止して push のみとすることは不可。stagingでは fake mail/push（実ユーザーデータに送信しない）、本番では承認済合成 tenant で対象受信者・内容・時刻・重複/欠落ポリシーを受入。VAPID private はサーバのみ、既存 key を維持。SMTP失敗/一時失敗は監視し、機密情報・宛先等をログに書かない。

参照: [SendGrid pricing](https://www.twilio.com/en-us/products/email-api/pricing)、[Free Plan retirement](https://www.twilio.com/en-us/changelog/sendgrid-free-plan)、[GCP outbound SMTP](https://docs.cloud.google.com/compute/docs/tutorials/sending-mail)。

## 6. 概算費用（2026-12-30、JPY での意思決定）

**重要:** 実請求額、現在の利用量、domain更新料/SMTP契約は運用アカウント未確認。この表は30日・東京・1USD=160円、税等の余白1.10、計算換算176円/USDの**仮定**であり、為替レートの実測ではない。GCP実請求はJPY SKU/税・請求先の他project使用量で再計算する。運用目標800円以下（200円予備）、合計1,000円超過見込で停止し相談。移行時の staging/二重稼働・旧契約・restore等の一時費用も別立てで積算し、超過承認無しに実行しない。

### 6.1 基準負荷とピーク試算

日々家族で利用する少量の仮定: 毎分fallback 43,200回、5分reminder 8,640回、業務日次90回、API 6,000回/月、event 300件/月（relay + consumer 600回、retry除く）。Cloud Run request billing の実秒合計（同時処理による重複時間軽減を加味しない保守計算）:
- 43,200 ×0.8s + 8,640 ×1s + 90 ×10s + 6,000 ×0.5s + 600 ×1s + 起動/停止10,000s = **57,700 vCPU-s / 57,700 GiB-s**, 58,530 req（1CPU/1GiB）。バックアップ Job 30 ×60s=1,800秒別計算（migration stagingは別途）。
- 31日ピーク仮定: fallback 44,640×2s、reminder 8,928×2s、日次93×20s、API 18,000×1s、event 900件→1,800×2s、起動停止20,000s=**150,596 vCPU-s / GiB-s**, 73,461 req。backup 31×120s=3,720秒。**純請求無料枠内でもgross cap を超える可能性あり、下記停止条件。**
- 15秒 polling にすると 172,800回/月（1分の4倍）、仮に2秒処理で345,600 vCPU-s（CPU無料枠180,000超過）に加えてDB転送/接続/ログが増える。10秒なら259,200回。Cloud Schedulerは分単位なので固定15秒は不採用。

### 6.2 定常費用のモデル（無料枠が残っている場合と全枯渇比較）

各行は provider公式資料を基準にした概算。東京は Cloud Run Tier 1 ([料金ページ Regional price tiers](https://cloud.google.com/run/pricing))。GCS は東京がfree対象外のため $0.04/GiB月程度の保守見積（実SKUを取得）、internet egress は Tokyo からのfreeを当てにせず 1GiBに $0.12 を仮定（送信先別価格は別確認）。無料枠はアカウント全体共有のものがある。

| 項目 | 基準仮定・根拠 | 無料枠利用時 (JPY) | 無料枠枯渇時 (JPY, 保守) |
| --- | --- | ---: | ---: |
| Cloud Run services | 基準57,700s × ($0.000024 + $0.0000025) +58,530req×$0.40/M = $1.5525、free 180k vCPU-s/360k GiB-s/2M req | 0 | 274 |
| Cloud Run Jobs | backup 1,800s × ($0.000018+$0.000002) = $0.036、無料控除を数えない | 7 | 7 |
| Supabase Free | 東京Nano/500MB・5GB egress内。課金や有料追加無し | 0 | 0（超過時運用不可、課金前に停止） |
| Cloud Scheduler |6 jobs ×$0.10/月、3 free（account共有） | 53 | 106 |
| Cloud Tasks |300件×(enqueue1+dispatch1)、retry/32KiB単位も算入、上限仮定5,000 ops、1M無料、$0.40/M超過 | 0 | 1 |
| Pub/Sub |publish+delivery+retry+DLQ併用 <0.1GiB、10GiB無料、$40/TiB、regional retention/転送込み測定 | 0 | 1 |
| Artifact Registry |東京2GiB平均×$0.10/GiB月、0.5GiB無料 | 27 | 36 |
| Firebase Hosting |静的+API転送 ≤120MB/day、storage ≤1GB。10GB storage/360MB/day 各 free、超過 $0.026/GB と $0.15/GB | 0 | 同じproject無料枠を維持。日別超過は再計算 |
| Secret Manager |12 active version、単一location/automatic replication、24,000 access/月、6 version/10k access無料、$0.06/version月・アクセス$0.06/10kで保守計算 | 79 | 153 |
| Cloud Storage state + backup |0.5GiB（GCS保守$0.04/GiB月、soft delete込み）+ operations $0.05、同地域通信 | 13 | 13 |
| Logging/Monitoring |ログ ≤1GiB/月（50GiB/project無料、30日retention）、標準metric無料、custom metricは150MiB/account以内。超過・有料機能使用なし | 0 | 0（標準metric、logging枠はproject単位。custom超過時再計算） |
| internet/network |GCP→DB/外部通知/ユーザ送信等 1GiB/月 ×$0.12（送信先分類を確認）。Supabase→GCPはSupabase egress。無料適用を見込まない | 22 | 22 |
| CI |GitHub public repo standard hosted CI/ビルドで Cloud Build 有料利用なし。GHA retention、imageは上記AR | 0 | 0（追加有料runner不使用） |
| 既存ドメイン/DNS | **更新額 未確認**仮定 $15/年÷12=$1.25/月。Firebase SSL/custom domain/Hosting無料、別Cloud DNSは追加しない | 220 | 220 |
| SMTP/Web Push |既存追加0円providerを検証。送信制限超過、有料 providerが必要なら stop | 0（未確認） | 0（未確認） |
| 合計 |切上げ・運用見積、旧/検証環境は別途 | **約421** | **約833** |

単価出典: [Scheduler](https://cloud.google.com/scheduler/pricing)、[Tasks](https://cloud.google.com/tasks/pricing)、[Pub/Sub](https://cloud.google.com/pubsub/pricing)、[Artifact Registry](https://cloud.google.com/artifact-registry/pricing)、[Firebase Pricing](https://firebase.google.com/pricing)、[Secret Manager](https://cloud.google.com/secret-manager/pricing)（公式表に率の差異あり、上の計算は高い方を採用）、[Storage](https://cloud.google.com/storage/pricing)、[Observability](https://cloud.google.com/products/observability/pricing)、[Networking](https://cloud.google.com/vpc/network-pricing)、[GitHub Actions billing](https://docs.github.com/en/billing/concepts/product-billing/github-actions)。

この枠内試算のみで月1000円保証とはしない。31日ピークでは GCP base CPU/RAMがfreeに収まる計算でも、gross Cloud Runは約721円（基準サービス+jobsで約280円）。shared free枠の不足、バックアップ実トラフィック、JVM cold start、ログ/外部転送、staging同時費用で悪化、Firebaseの無料 bandwidth は日別判定（30日合計だけで判断不可）、トラフィックや請求の内訳を見て再算定する。2027-09-01開始予定の Alert policies 課金も公式掲載（metric参照 $0.35/月等）、その前に必須監視構成/費用を見直す。

### 6.3 安全策、監視／停止条件

- #69既存1000円 budget はアラートであり上限ではない。prod/stagingと他project free消費を読み取り確認。月次 GCP alert-only 予算の初期目安を **500円**（50%/80%/100%、domain等外部費用差引後の予算に調整）、全体の目標800円/絶対条件1000円。prod/staging別集計合算、billingのactual/forecastとgrossを週次・急増時は日次確認。月1,000円を超える見込みなら owner に即報・作業停止し、原因を除く。納金/課金停止で環境やデータを勝手に削除しない。
- Cloud Run spend-cap budget は prod project の Cloud Run service に限定し、初期候補 **gross 500円/月**（stagingは検証時間/別予算を事前承認）。[公式](https://docs.cloud.google.com/billing/docs/how-to/budgets-spend-caps) は list price の **gross estimated cost、無料枠/割引/credits を引かない**。正常月の gross forecast は cap の80%以下目標（例280円、目標400円以下）。ピーク例721円はcapで止まるため、stagingの実測をもとに処理時間・利用量・無料枠を見直し、500円cap実施と停止リスクを owner に提示して承認。cap発動でAPI/worker/jobsも停止し得る、storage/scheduler等固定費は止まらず、課金遅延・利用中requestによる請求超過もあり得る。capを自動解除しない。backup停止・event backlogは別監視し復旧をowner判断。cap API/Terraform対応は #124で検証、非対応なら承認済手動 console/API で実施/証跡、なりすましや他project設定変更禁止。
- max instances・queue dispatch/retry・job期限・Hikari max・日別 Hosting download 250MB警戒/360MB上限・Supabase 350MB/3.5GB・registry2GiB・GCS0.5GiB・log1GiB を初期運用指標にする。free履歴・異常send/dead letter・DB pool saturation・API5xx/latency・cold start p95・outbox PENDING/PUBLISHED age・backup age/restore試験の警告を実着信確認。ログは構造化・個人情報なし、特に毎分fallback空結果 debug/SQL payloadは出力抑制（異常・監査ログは残す）。Artifact Registryの cleanup policy dry-run、現行＆rollback用digest保持；retention短縮やresource削除には承認。
- Supabase Free で quota/バックアップ/RPO/RTO/実負荷が成立しない、メールproviderが有料化必要、月800円を超える予測、または gross 500円capで安定稼働不能なら判断を求めて設計/運用見直し。実装作業は続けられる範囲まで、課金設定や本番を無断で変更しない。

## 7. 移行順序・復旧と環境切替

```mermaid
flowchart TD
  A[#82/#114 baseline] --> P[#115 isolation / #118 idempotence]
  O[#119 ADR / owner design approval] --> I[#70 base PR review and integrate]
  O --> M[#120 runtime / #121 #122 adapters]
  P --> M
  P --> U[#116 #117 UI and E2E]
  I --> M
  O --> D[#67 read-only / #123 dump restore and DB validation]
  P --> D
  M --> V[#124 Terraform plan / staging approvals]
  D --> V
  U --> H[#125 hosting staging / PWA]
  V --> H
  H --> R{#126 all gates green and owner approves}
  R -->|No| Stop[No production change]
  R -->|Yes: approved maintenance| W[Stop old writes and jobs; drain events]
  W --> X[Final dump restore to new DB; migrate validate]
  X --> Y{Counts, RLS, event drain, old login, tests pass?}
  Y -->|No| O1[Keep new environment private; restore old routing and writes]
  Y -->|Yes| C[Owner approves main merge, DNS and new writes]
  C --> E{Post-cutover smoke, job, latency, costs OK?}
  E -->|Yes| H7[7 day old environment retention and backup verification]
  H7 --> Z[#127 separate owner approval old service removal]
  E -->|No; no new writes| O1
  E -->|No; new writes| Q[Freeze writes; preserve both DBs; reconcile under owner direction]
```

#70 基盤PR統合後に #122 実装、#70 の実push受入は #124と合同。#67本番棚卸しは承認済read-only接続のみ。#123/#124は owner の承認後のみ stagingのFree resource作成・apply、#125 staging Hosting/preview 権限と本番DNSから隔離。#126 で実施前の release SHA/digest/CI、gcloudプロジェクト、Terraform plan、最終費用、停止/復旧目標、ユーザー周知文（旧JWT失効・email login、dummy email対策）、バックアップRTO/RPOをレビューする。main merge、prod apply、書込停止、データ移行、DNS切替を明示承認。既存利用者への通知テストはしない。

1. 旧 Railway/Vercelの現行デプロイ/設定/DNS・DB版を秘密無しで記録し、旧環境の write maintenance と job/relay/pull停止の手段確定。Outbox PENDING/PUBLISHED/FAILED/DLQの件数・eventIdの照合（機密値を公開しない）。旧環境がPub/Sub未稼働なら既存in-process pollingの状態確認。旧consumer/relayを無断停止してPUBLISHEDを放置しない。切替中は旧新同時に実DBへ書かない。
2. 停止了承後旧書込を止め、既処理job/queue/consumer を drain・状態確認し final consistent dump を取得、暗号化して保持。Supabaseへrestoreし migrate jobを単独実行。V20〜25/validate、counts/関連/sequence/role権限/2家族隔離、email login、通知fake/合成イベント。NGは新DB公開しない。旧DBは書込停止までの状態を保持。
3. Pub/Sub push consumer稼働→worker→API→Hostingを準備、合成TaskDefinitionDeletedをPENDINGからPUBLISHED→completedまで検証、DLQ/失敗アラート着信。PUBLISHED残存・unresolved FAILED・DLQ があれば本番切替停止。旧pullの削除やsubscription新設に伴うイベント喪失を避ける。旧JWT拒否/旧データ login、API、UI/HTTPS/PWA/通知scopeを stg で確認。旧サービスでの新規書込を止めたまま本番 DNS 変更と release切替の個別承認待ち。
4. owner承認の main merge・prod URL切替後、新環境だけ書込みを許可。次の6/19/20時・5分リマインダー・毎分 fallback・DLQ・費用・backupを確認する。旧サービスやdomainの解約/停止/削除は別Issue #127、7日後・復元検証・他サービス依存確認の別承認。
5. ロールバックは移行先の新規書込を先に確認する。新規書込無しなら旧routing・旧revision・旧DBに戻し、旧jobとevent backlogを整合させる。新環境で既に書込がある場合は双方をwrite停止し、両DBの取得済snapshotと差分・未配送eventを保存、owner判断のデータ整合が済むまで旧dumpを戻したりデータ消去しない。本番DBへ向けた単純code rollbackのみでは不可。Pub/Sub false に戻すだけではPUBLISHEDは再処理されない。停止時間/RTO、SHA256/件数、digest/DNS revision、新規書込有無、解除時刻を runbook に記録する。

## 8. 既存指示の齟齬／適用境界

| 元の文書・Issue | 旧契約・不整合 | 本 ADR が固定する方針・実装担当 |
| --- | --- | --- |
| #15 | AWS CloudFront/S3案、GCP全面移行 | DB以外GCP、Firebase Hosting、AWSはSupabase managed DBのみ。#125 |
| #34、CLAUDE.md、doc/multi-tenant-handoff.md | 本番startup migrate/streaming pull/10s loop/Railway JSON key | #19のRLS/ID契約は維持。#120でruntime分離、#121単発、#122push/ADC。旧local/legacy互換のみ。新本番の起動時migrate禁止。 |
| #69/doc/gcp-setup.md | 90日無料trialの記述 | #69 §0 では通常JPY請求/既存state、無料trial前提を廃止。state/budget再作成禁止、#124で照合。 |
| #70/#73 | pull subscription/JSON鍵 and publish順序 | 基盤PRで既存topic/DLQ契約再利用。#70/#122/#124でpush OIDC・DLQ・旧drain、#126で本番承認。 |
| #67 | V19確認時点が古い、dump即時復元可能との説明 | 新規 read-only 棚卸し、backup権限・サイズ・実復元・RTO/RPO を#123/#126で証明。 |
| #75/#76/#77 | profile拡張 GCSのJSON鍵前提 / migration予約 | 本計画の完了後のみ。GCS/ADC方針を維持、Supabase Auth/Storage へ移さない。通知台帳V25はオーナー承認により#121限定。V26以降の番号を侵さない。 |

過去のハンドオフのうち上記の実行方式・期間は事実として残すが、本番手順は本 ADR と #113、後続Issue の最新版に従う。具体的な実装/運用変更時に各担当が該当文書を更新する。起票済 #113/#119/#120/#121/#122/#123/#124/#125/#126 および #15/#34/#67/#69/#70/#73/#75 は採択構成に修正済。本 ADR だけを追加する #119 ではアプリ・DB・IaCに変更しない。

## 9. テスト・レビュー・完了ゲート

#113 の共通契約（[仕様ベース unit test 参考](https://qiita.com/takutoy/items/c684f761c655d832e5d2)）に従う。観測可能な入力/出力/境界、失敗と再試行、正常を先に設計し、mockの内部呼び順のみで正しさを主張しない。no-skip、assert弱体化禁止。変更領域の既存/新規unit全合格必須、DB/RLS/IAM/E2Eは実環境でも検証し単体で代替しない。

| 検証 | 受入（実環境の証跡が必要なものは owner 承認後） |
| --- | --- |
| #114 CI | JDK21 / Gradle 8.14 / Testcontainers PG17 / PubSub emulator、frontend npm ci, npm test -- --run, npm run build, npm run lint。unit/ITの失敗/環境制約をgreen扱いしない。 |
| #115/#118/#123 DB | V19 fixtureのV20〜24（#115歴史的基準）と最終V25（#121/#123通知台帳含む）、restore/権限/tenant A/B、未設定 context 拒否、再利用漏れ無し、role escalation拒否、appのflyway_schema_history SELECT/INSERT/UPDATE/DELETE 拒否、REST/GraphQL拒否、outbox競合/二重配送/publish成功後commit失敗、取得済eventId no-op、PG versionと実接続上限/容量/egress・backup復元時間。 |
| #120/#121/#122 runtime | 知らないmode/role/必須設定欠落拒否、api/internal 404、worker/customer API 404、role間routeなし、startup migrateなし、同じimageでmigrate exit0/失敗非0。clockで日跨ぎ・55/65分境界、冪等 run key、partial failure、commit失敗→enqueue無し、commit成功→enqueue失敗/PENDING維持、並行fallback、queue retry/ACK、PubSub envelope/正常または既処理204/異常non2xx と実DB検証。 |
| #124 Terraform / IAM / cost | fmt -check / validate / plan をレビュー、秘密値無し、承認済staging apply後drift無し。未認証、誤 audience/cross-SA、過剰権限、numeric secret version/別project secret拒否、DLQ、backupの失敗/復旧、負荷でcold start・pool・quota・cost/net/grossを実測。 |
| #116/#117/#125 UI | frontend unit/build/lint/ui:audit/Playwright 全PASS、メールログイン・register・旧JWT rejection・2family isolation・deep link・same-origin・PWA/SSL/更新・通知click。 |
| #126 release / #127 | 本番受入・失敗時対応・書込最終dumpからのrestore、翌日定時job、監視と予算、旧環境維持後の別承認まで。 |

計画段階で未確認: 実 GCP/Supabaseアカウント・Free枠空き/実料金、DB bytes/connection/versions、MAIL_PROVIDER、domain更新/DNS/旧課金、cold start/Throughput、backup時間。#119 の完了は設計と試算・オーナー選択記録および基準テスト証跡のレビューまでであり、上記実環境ゲート完了とは区別する。

### 9.1 #119 検証記録

ADRのみ（コード/IaC・本番変更無し）。対象 MT 68d04ebaafeb885dc20927031cd70ddf29562830 の独立clone、Node v24.24.0/npm 11.21.3、JDK21:

- `cd frontend && npm ci && npm test -- --run && npm run build`: 実行成功、30 test files / 308 tests PASS、Vite production build 成功。既存警告あり。
- `cd backend && ./gradlew test --no-daemon`: wrapper Gradle 8.14 の取得が `java.net.SocketException: Network is unreachable` で停止（test 実行前、合格件数は未確認）。Docker CLI 未導入のため Testcontainers 実行不可。この環境制約はコード不具合と断定しないが、#113の全unit green条件は未達。#114 baseline CI の MT 13307b10 で backend 133/133、unit46/46、frontend 308/308 合格を確認済み。ADR branch の最新headでも同suiteを確認して最終レビューする。
- lint は #82 の受入で独立検証、既存 MT は設定欠落問題があるため本ADRで変更しない。
- staging/prod apply、DB/通知接続、DNS、課金、復元、実負荷の操作なし。実装・実行ゲートは未承認。

