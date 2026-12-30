# #123 Supabase Free 東京への DB 移行・復元リハーサル

対応: #113 / #119 ADR / #67 [移行元棚卸し](railway-source-inventory.md) / #115 / #123 / #126。**この手順の完成や合成テスト成功はプロジェクト作成、本番データのダンプ、DDL/role変更、課金、切替を承認したことではない。** 初回は匿名データを使用する専用 Free staging。作成・アクセス・復元・実データの扱いは個別のオーナー承認を待つ。

2026-12-30 構成決定: DBのみ Supabase Free Tokyo、他GCP、月額合計1,000円以内。V1–24の既適用migrationファイルは編集しない。**V24 は歴史的リハーサル基準であり、オーナー承認済み #121 の V25 durable notification ledger を含む最終 V19→V25 は別途検証する。** #121の正式V25名 `scheduled_notification_deliveries`（tenant RLS、app CRUD、UUID/composite PK、鍵や通知本文なし）を個別allowlistに追加済。V19/V24/V25以外は停止。実V25 migrationが統合される前は最終V25試験を成功扱いにせず、全テスト＋実 staging で再検証。V25 を V24扱いしたり許可リストをワイルドカードにしない。

## 0. 実環境の前提とオーナー判断

1. #67の read-only 本番棚卸しと #119/115 の統合・テスト結果を確認する。実 PG version/Flyway V19、extension、容量、既存email、権限、outbox が未確認の間は実データを持ち出さない。
2. Supabase Dashboard の Free organization（既存有料 organization に追加しない）で 2 active projects 枠と実 organization egress 使用量を確認。作成承認後のみ東京 AWS `ap-northeast-1` の**新規専用 staging**を作成。既存 project の変更/削除や Pro化、paid IPv4 add-on は無断実施しない。枠不足/バージョン非互換/予算不成立なら停止。
3. 新規 DB の version を確認（source PG17との論理互換、downgrade不可）。管理 extension は既定状態のまま。Project settings の Data API を無効化し、Automatically expose new tables も無効。Realtime publication から Housework table を除外（新規なら入れない）。実 REST / GraphQL の SELECT と write 拒否を staging で確認する。Supabase Auth/Storage/Realtime を Housework 認証や保存に使わず、frontendへ Supabase key を渡さない。
4. Database settings の SSL enforcement を有効化し、Dashboard の公式CAを取得。Connect panel の IPv4 **Session pooler**（通常5432）を使用、ホスト/portは推測しない。Direct が IPv6 で到達できる場合は直接経路も比較。Transaction pooler 6543 は使用しない。SSL hostname/CA 違いは接続拒否になることを実測する。ユーザー名は shared pooler では `housework.<project-ref>` / `housework_app.<project-ref>`、directでは suffix無し。
5. 実 Dashboard identity/organization/project-ref/region と承認済み接続設定の対応を非公開で記録。DB名が `postgres` だけでは project を特定できない。接続 URL/DB password/CA private情報、実レコード・トークンを公開Issue/チャットに貼らない。Secret Managerの owner/app credential は別々、管理 `postgres` を runtime に渡さない。

公式資料（閲覧 2026-12-30）: [無料枠とDB専用コスト](https://supabase.com/kb/faqs/platform/database-only-cost)、[Billing](https://supabase.com/docs/guides/platform/billing-on-supabase)、[リージョン](https://supabase.com/docs/guides/platform/regions)、[接続方式・custom role・TLS](https://supabase.com/docs/guides/database/connecting-to-postgres)、[SSL enforcement](https://supabase.com/docs/guides/platform/ssl-enforcement)、[Data API disable / grants](https://supabase.com/docs/guides/api/securing-your-api)、[管理roleの制限](https://supabase.com/docs/guides/database/postgres/roles)。

## 1. 専用roleと復元前ガード（承認済み空 staging のみ）

[backend/db/manual/supabase/bootstrap_roles.sql](../backend/db/manual/supabase/bootstrap_roles.sql) を対象 staging の管理 `postgres` として実行。実 Supabase の管理者は真の superuser ではないので、失敗時に管理schema/roleを操作して回避しない。専用 owner と app が存在する場合は資格属性・外向きmembershipを検証し、無断で置換/パスワードリセットしない。

```bash
# 信頼できる端末でのみ。接続サービス情報は承認済み資格情報ストア経由。
set +x
umask 077
: "${EXPECTED_DB:?Dashboardで照合したDB名}"
: "${ADMIN_SERVICE:?承認済み既存libpqサービス名}"
psql -X -w --dbname="service=$ADMIN_SERVICE sslmode=verify-full connect_timeout=5" \
  -v "expected_db=$EXPECTED_DB" -v approval=APPROVED_EMPTY_STAGING \
  -f backend/db/manual/supabase/bootstrap_roles.sql
```

- `housework` と `housework_app` とも LOGIN/NOSUPERUSER/NOCREATEROLE/NOCREATEDB/NOINHERIT/NOREPLICATION/NOBYPASSRLS。管理roleの逆方向membership（Supabase adminが作成roleを管理）を無断剥奪しない。runtime roleが他roleを継承/SET ROLEできる外向きmembershipは拒否。
- ownerの専用 `public` USAGE（V21の明示USAGE GRANTに必要な grant option のみ）/CREATE、appはUSAGEのみ。appが PUBLIC/継承によりCREATE可能なら停止。managed schema 権限を一括変更しない。
- 管理者は別の承認済み安全な `psql` セッションの対話型 `\password housework` と `\password housework_app` で別々の強いパスワードを設定（スクリプトに直書きしない）。アプリ用資格情報と管理用を分離。
- 専用ownerとして [prepare_owner_before_restore.sql](../backend/db/manual/supabase/prepare_owner_before_restore.sql) を同じ expected_db/approval で実行。対象publicにテーブル・view・sequence等が既にある場合は中止。V21の blanket GRANT が managed/non-Housework relation に及ぶ可能性を避けるため空project限定。
- **UUID既定値の互換性**: V1/V20 の `uuid_generate_v4()` は Railway側 extension が public に存在すれば、pg_dump に `public.uuid_generate_v4()` として記録される。Supabaseは既定 uuid-ossp が extensions schema のことがある（[公式 uuid-ossp](https://supabase.com/docs/guides/database/extensions/uuid-ossp) / [拡張の配置](https://supabase.com/docs/guides/database/extensions)）。既存管理 extension を移動/削除せず、必要時にだけ専用ownerの `public.uuid_generate_v4() RETURNS uuid` 互換wrapper（SECURITY INVOKER、固定 search_path、pg_catalog.gen_random_uuid() のUUIDv4）を作る。PUBLIC/anon/authenticated/service_role の EXECUTE を除去し app に必要な EXECUTEのみ付与。未知の既存同名関数や別schemaのextensionは上書きせず停止。実 source pre-data archive と destination依存を確認して承認済み staging で検証する。

## 2. scope固定の archive（初回は合成 V19）

[archive_plan.py](../backend/db/manual/supabase/archive_plan.py) はDB操作を一切行わず、既存named libpq service・絶対パス・exact table allowlistから**引数リストJSONを生成**する。JSONをシェル `eval` しない。プラン/TOC検証をレビューした後にだけ承認済みオペレーターがDBコマンドを実行する。

- V19の10業務テーブル＋flyway_schema_history、V24の追加tenants、V25の追加scheduled_notification_deliveries の exact table pattern に `--strict-names --format=custom --no-acl --no-large-objects`。管理schema/extension/role/別DB/table、無関係な sequence、blanket `--schema=public` は持ち込まない。アーカイブのテーブル依存 extension が自動で含まれないため、事前に UUID互換を確認する（[pg_dump table dependency](https://www.postgresql.org/docs/17/app-pgdump.html)）。
- 実本番ダンプ前には別承認、権限・期限・保存先の確認と #67 の exact inventory が必須。初回は合成 source V19 のみ。専用scratchは権限0600の archiveを扱える一時領域、平文を job 外に残さない。ユーザーの既存ローカル/本番の5432サービスにfixtureを作らない。

```bash
# 実行計画の生成例。DBに接続しない。
python3 backend/db/manual/supabase/archive_plan.py dump-plan \
  --version 19 --service approved_fixture_source --file /approved-private-scratch/source-v19.dump
python3 backend/db/manual/supabase/archive_plan.py restore-plan \
  --service approved_empty_staging_owner --file /approved-private-scratch/source-v19.dump
```

- 生成された pg_dump コマンドを実行する際は接続のidentity/SSLを確認し、対象版に互換なPG client major、read-only transaction、snapshot consistency と lock timeout を守る。暗号化前のアーカイブ内容を公開しない。
- 生成したアーカイブの `pg_restore --list` を非公開に保存し、`archive_plan.py validate-toc --version 19 --file <private-list>` を通す。TOCには expected table definitions/dataが全て必要、未知schema/obj/extension/role/ACL/trigger/sequence/function等が一件でもあれば停止。V24/V25はRLS policyとrow-security metadataを含む。
- TOCは不正archiveの完全な安全性証明ではない：[pg_restore/dumpの信頼境界](https://www.postgresql.org/docs/17/app-pgdump.html)。信頼された既存source、オペレーター記録・SHA256・暗号化、非公開のpre-/post-data metadata preview（`pg_restore --schema-only --no-owner --no-acl -f <private-ddl> <archive>`）で意図しないDDL/外部依存が無いことを確認する。
- 認証済み `housework` として承認済み**空** stagingに `pg_restore --no-owner --no-acl --no-tablespaces --single-transaction --exit-on-error`。--clean/--create/--disable-triggers/--role は使わない。1エラーで中止/rollback、既存targetへ上書き復元しない。
- V19復元後、10業務テーブルの件数/関連/sequence/UUID/データ内容、Flyway history version/checksum、owner、Data API拒否を確認。合成 fixture 以外の個人値やハッシュは公開しない。#67のdummy/invalid email が残る場合は是正/ログインのゲート（所有者承認）を先に満たす。通知はfake/停止状態。

## 3. マイグレーション後の明示的な最小権限

#120の専用migration jobを1回だけ起動（owner 接続、APP_PGPASSWORD placeholder、migration失敗はnonzero、API/worker/通知起動なし）。Flyway V20–24（歴史的検証）、最終は承認済みV25追加後に実適用/validate。既適用migration編集や repair で不一致を隠さない。実DB/環境が異なる場合は作業を停止。

歴史的 V24 と最終 V25 fixture では、V21 の全表 GRANT（Flyway historyにもapp DML）、default grants、既存 PUBLIC/anon/authenticated/service_role grantsをそのままにしない。V25では明示 schema_version=25 を指定し、ledger専用表もRLS/権限/復元を検証する。**V24を最終版として扱わない**。

```bash
: "${OWNER_SERVICE:?承認済み専用housework staging service}"
psql -X -w --dbname="service=$OWNER_SERVICE sslmode=verify-full connect_timeout=5" \
  -v "expected_db=$EXPECTED_DB" -v schema_version=25 -v approval=APPROVED_STAGING_HARDENING \
  -f backend/db/manual/supabase/harden_permissions.sql
psql -X -w --dbname="service=$OWNER_SERVICE sslmode=verify-full connect_timeout=5" \
  -v "expected_db=$EXPECTED_DB" -v schema_version=25 -f backend/db/manual/supabase/verify_permissions.sql
```

- [harden_permissions.sql](../backend/db/manual/supabase/harden_permissions.sql) は専用owner・exact V1〜24 または25 successful履歴・対象12または13relation・正しいowner・role flags/外向きmembershipを確認してから、対象表/列とowner default grantsのみに変更をかける。管理schema、管理extension、別role、既存ポリシーの変更はしない。エラー時はtransaction rollback。
- app: V24の10 tenantテーブルとV25のnotification ledgerにSELECT/INSERT/UPDATE/DELETE、tenants SELECT のみ、flyway_schema_history 全拒否。不要なPUBLIC/anon/authenticated/service_role/table column ACL撤去。future appへのblanket default grantを消し、以降の新規表は明示allowlistとgrantが必要。ownerのFlyway権限は維持。
- owner固有default privilegeの global/schema 表/sequence/functionの grants を検査し、globalのPUBLIC function EXECUTEを revokeする（schema revokeのみでは不足）。Housework主キーはUUIDでありsequenceは想定外。uuid wrapperのみ必要なapp EXECUTEを許可、provider-owned functionを無断でrevokeしない。未知のowner function/sequenceはSTOP。
- [verify_permissions.sql](../backend/db/manual/supabase/verify_permissions.sql) は読み取りのみ。実効ACL・列権限・grant option・外向きmembership・RLS V24の11表またはV25の12表の有効/expectedポリシー・Realtime publication不参加・owner default grant・app schema CREATE拒否を検査。異常時に成功を記録せず本番を停止。アプリの isolation API/role escalation と pooler reuseは別実DB試験で必須。
- #115/123実DBでは app login から Flyway履歴 SELECT/INSERT/UPDATE/DELETE、SET ROLE owner、他家族read/write が拒否されること、ownerからFlyway validateが成功することを確認。V24のDB管理表での権限hardeningをV25までに正式手順として確定する。Data API実HTTP 403/404等の拒否と REST/GraphQL settings はSQLだけで証明できない。

## 4. backup / recovery・費用検証

- 定常日次03:00 JST の専用backup jobは最終承認されたschema allowlistでsnapshot-consistent PostgreSQL custom dumpを作る。V25実検証・承認前は実施不可。保管先はADRの東京 private GCS bucket、保持7日 + soft-delete 7日。実環境では専用 read-only backup role を検討・承認し、全tenantのRLS対象を漏れなくdumpできる範囲の権限（BYPASSRLS含む必要性・作成可否）を検証する。runtime app/ownerのbypassを広げない。専用roleが不可能なら停止してオーナー判断を仰ぐ。runnerにowner credentialやsuperuserを代入するfallbackはない。
- 承認済み公開鍵暗号（例 age）で **job内でdumpを暗号化してから** 転送し、復号秘密鍵は別operatorが保管する。平文をjob外に保存しない。private scratchはtrapで消去、権限最小、共有ログに内容なし。archive SHA256・PG/Flyway version・作成時刻・件数等のmanifestも暗号化または承認済みprivate保存。hashは整合性であって送信者署名ではないため、保管先のACL/object generation/信頼されたjobと照合、必要に応じて署名を承認する。GCS uploadは #124で Object Creator と固有日付 object、上書き禁止（generation条件）を実環境で実証。
- [bootstrap_backup_role.sql](../backend/db/manual/supabase/bootstrap_backup_role.sql) は承認済みSupabase空/合成stagingだけで管理者 `postgres` が `-v expected_db=postgres -v approval=APPROVED_STAGING_BACKUP_ROLE` を指定して実行し、専用 `housework_backup` LOGIN/BYPASSRLS/NOSUPERUSER role作成とschema USAGEを検査。providerがBYPASSRLS作成を拒否する時は停止し無断で権限昇格しない。対話型 `\password housework_backup` で個別資格情報を安全に設定する。最終V25 hardening後に専用ownerで [grant_backup_access_v25.sql](../backend/db/manual/supabase/grant_backup_access_v25.sql) を同 approval/context で実行し、13表SELECTのみ。DML、schema CREATE、role membership、grant optionは拒否。
- [infra/backup/runner.py](../infra/backup/runner.py) / [Dockerfile](../infra/backup/Dockerfile) は専用Cloud Run Jobの候補。環境変数 `JDBC_DATABASE_URL`（sslmode=verify-full、CA=/etc/housework-ca/root.crt）、`BACKUP_PGUSER`、`BACKUP_PGPASSWORD`、`BACKUP_ENCRYPTION_PUBLIC_KEY`（age公開鍵のみ）、`BACKUP_BUCKET` とGCS ADCを注入する。DB owner/app secretまたは復号鍵は不要かつ禁止。PG17/preflight実効role/完全V1–25成功履歴/exact表/SELECT onlyが不一致ならdumpしない。pg_dump custom archiveのTOC・全13表のCOPY行数・SHA256検証後、archiveとmanifestをage暗号化し、`backup/YYYY/MM/DD/<timestamp-uuid>.dump.age` と対応する `.manifest.json.age` を [generation-match=0](https://cloud.google.com/storage/docs/request-preconditions) で順にuploadする。平文は一時領域からupload前に消去し、ログに資格情報・PII・object名を出さない。暗号化manifestにはarchive generation・平文/暗号文SHA256・件数・UTC時刻・Flyway版を含む。manifest upload完了時のみ `{"metric":"backup_success","value":1}`、DB sizeは `{"metric":"db_size_bytes","value":<integer>}`、失敗時は安全なstage情報とvalue=0で異常終了。Object Creator/実ADC/暗号化鍵保管/restore独立確認が未検証ならjobを有効にしない。
- 復旧operatorが別の承認済み空 DBに復号/ハッシュ検証/TOC validation後に restoreし、owner ACL・RLS・ログイン・一致件数・復旧時間を証明する。RPO24h、RTO60min（復旧開始からAPI/DB検証完了まで）、切替停止30分以内、最終dump時は書込停止RPO0、旧環境は7日保持目標。ダンプ成功のみで復旧完了としない。
- **主要制約**: Supabase無料枠500MB DB / 5GB月egress（organization合算）、警戒350MB / 3.5GB、2active projects、1週間低活動でpause。DBサイズは現在値と90日推定を実測で見直す。圧縮後archiveファイルサイズは DB→backup job実egressではない。日次backup × 31日、通常処理およびstaging/他project合算のprovider dashboard実測増分を根拠に判断する。日次50MB + 通常1GB + staging0.5GBなら 3.05GB/月（31日）。実測150MB/日ならbackupだけ4.65GB、他用途込みで上限超過。勝手にPITR購入/Pro化/backup頻度削減をしない。オーナー判断を要する。
- [readiness_evidence.py](../backend/db/manual/supabase/readiness_evidence.py) に非公開の測定JSONを入力。観測時刻、checksum、復元検証、実測provider egress、DBサイズ/90日推定、pooler/backend上限を明示する。仮定やmissing値を実測扱いしない。実測Free Nano（2026-12-30, Tokyo PG17.12）：max_connections 60、superuser_reserved 3、reserved 0、観測client6（Housework0）、pooler backend 15/user+DB、client上限200。保守的な観測時点backend余力51（ピーク/other platform reserveは別実測）。ADR修正: API 2instances×(owner1+app1)、3worker 1×(1+1)=10、job/admin4込み14、rollout2倍+4=24（owner10/app10; migrationをrollout外に直列化、backupは専用role）。全体backend/clientおよび各user+DB backendの70%以下を判定。旧app3のrollout18は15上限にも70%にも違反。実 rollout/性能・予算の全体値は #119/#124で確認し数値だけで実運用を保証しない。
- 実 staging の Free 2枠・PG version・容量・RLS role・Data API拒否・TLS/接続reuse・egress・restoreが不成立なら移行を止める。課金・稼働DB変更は再承認。

## 5. 検証手順とEvidenceの状態

```bash
cd backend/db/manual/supabase
python3 -B test_plans.py
# repo rootから独立backup runner単体テスト/実age暗号化試験:
# python3 -B infra/backup/test_runner.py
# python3 -B infra/backup/test_age.py
# docker build -f infra/backup/Dockerfile -t housework-backup-ci .
# PG17 の initdb/pg_ctl/psql/pg_dump/pg_restore がPATHにある通常のテスト環境。
# 専用一時クラスタ／Unix socket／TCP listenなし、合成provider rolesと匿名fixture。
python3 -B test_rehearsal.py
HW_REHEARSAL_SCHEMA_VERSION=25 python3 -B test_rehearsal.py
```

独立 GitHub Actions [supabase-rehearsal-ci.yml](../.github/workflows/supabase-rehearsal-ci.yml) は標準runner、secretなし、PG17 containerのみ。合成復元/権限テストは実Supabase管理role/実TLS/実REST/GraphQL/poolerの代替ではない。実 Flyway V1–24 validate は #115 の統合試験、最終V25は #121 の正式migration統合後に実行し、欠落時は明示エラー。既存unit/frontend/CIの結果、実DB移行・復元証跡は別々に記録する。実本番棚卸し (#67)、最終/実staging認証作成ゲート、最終V25実試験、暗号化/upload/検証復旧の実証を完了するまで #123 をcloseしない。

### 実Supabase Free staging 検証（2026-12-30）

Tokyo Nano / PG17.12、Data API OFF（dashboard拒否表示）、SSL enforcement ON（success確認）、空public 0 relation、uuid-ossp は extensions。管理 postgres CREATEROLE/BYPASSRLS=true、専用housework/housework_app/housework_backupの作成成功、パスワード未設定。SQL Editor 内の一時reverse SET grantと2合成tenantのRLS fixture（BEGIN/ROLLBACK）で、各tenantの他row不可視・越境INSERT拒否・private history ACL・owner role昇格拒否・provider API ACL・UUID wrapper・backup全row読取とDML拒否が成功。再照会でpublic relation0、wrapper不在、一時逆SET grant0。直接libpq/JDBCのTLS接続、pooler reuse、実pg_dump/restore、GCS encryption upload/egressは未実証・未承認の本番操作なし。
