# Housework 本番切替・受入・復旧 Runbook（#126）

**準備版。実行承認ではない。** #113 / [採択ADR #119](../adr/gcp-migration.md) を正とする。
旧 Railway/Vercel → Cloud Run/Firebase Hosting/GCP + Supabase Free 東京。
月運用費合計上限 ¥1,000（目標 ¥800、予備 ¥200）、通知欠落防止優先。
最終release は V25（通知台帳）まで。既適用V1–V24 / 予約V26以降の変更やShopping操作禁止。
2026-09-19のRailway V19/PG17.7は過去の観測。現行本番DB、クラウド、DNS、課金、staging受入の実確認が必要。
ローカルCIや合成PGテストだけでは本番準備済みではない。

## 0. 個別承認と安全な証跡

作業者と所有者の判断を分ける。承認は対象・環境・時刻・操作・期待結果・戻し方を確認し、
予算/構成への同意と区別する。秘密、個人情報、生データ、接続文字列、dumpや鍵は公開Issue/PR/CI/チャットに載せない。

| 段階 | 個別に確認する承認 | 未確認なら |
| --- | --- | --- |
| 事前確認 | #67対象read-only経路、#123/#124 staging作成/plan/apply/費用 | 実環境に触れない |
| フリーズ | 停止時間、告知文と送信、全旧API・scheduler/relay/pull停止 | 旧環境を止めない |
| source取得 | **最終dump取得・暗号化保管・実データ転送先・鍵/期限** | dump作成/転送禁止 |
| target作業 | **対象Supabase本番への復元・専用migration Job・権限hardening・合成試験と通知先** | 復元/migrate/apply/通知禁止 |
| 公開 | mainの固定SHA merge、**DNS/Hosting切替**、実利用者の新DB書込再開を別々に確認 | 公開/書込再開禁止 |
| 障害 | 戻す時点、保存済み新規書込の扱い、緊急停止・DNS rollback | 安全な停止を優先、データ廃棄禁止 |
| 廃止 | #127旧サービス個別停止/解約/削除・ドメイン更新 | 旧データ・契約・domain維持 |

対象相違、予期せぬ費用・権限・データへの副作用、期限切れ承認は中止。
dump/デプロイ/DNSを連鎖実行する無人スクリプトは提供しない。

## 1. Evidence manifest（オフライン）

backend/scripts/cutover/evidence-template.json を非公開dirへ複製。初期値は未検証（null/false）。
ファイルはrepo外・権限0600、保管先/閲覧範囲は所有者承認済みとする。
実測値とCI/実環境の証跡・承認参照だけ記入。証跡が古い/未実行/skipならpassにしない。
SHA・設定・plan変更時は再確認。

```bash
# ローカルのJSONファイルのみ読み取る。プロバイダ/DBへの接続なし。
python3 backend/scripts/cutover/check_gate.py --phase preflight "$PRIVATE_EVIDENCE"
python3 backend/scripts/cutover/check_gate.py --phase frozen "$PRIVATE_EVIDENCE"
python3 backend/scripts/cutover/check_gate.py --phase pre_dns "$PRIVATE_EVIDENCE"
python3 backend/scripts/cutover/check_gate.py --phase post_switch "$PRIVATE_EVIDENCE"
```

指定phaseとmanifestのphaseを一致させる。先行段階も累積検査。BLOCKEDなら進めない。
CONSISTENT EVIDENCE MANIFEST は**記入整合性のみ**の合格であり、証跡の真偽・承認者本人・対象一致は
作業者が参照先を開いてレビューする。フラグやJSONを書き換えて承認/実環境結果を代替しない。

## 2. Preflight（本番無操作）

- [ ] feature/housework-final 最新の **不変SHA**・container digest・review済みTerraform plan hashを固定。
  #113依存全件。backend unit/実PG/emulator/integration/build、FE unit/lint/build、Playwright・UI audit、
  Docker smoke、Terraform fmt/validate/mock planが同一release SHAで全成功（failure/error/skip 0）。
  個別PRのgreenを合成して完了扱いにしない。#136 runtime high/criticalを現在のlockfileで再確認、
  残る場合はadvisoryごとの所有者判断。
- [ ] #124 実GCP stagingでAPI/worker、migrate Job、OIDC（誤audience・cross-role・未認証拒否）、
  Tasks/Scheduler/PubSub・DLQ/監視通知を実証。planに予期せぬdestroy/replace/権限拡大なし。
  #122 コードCIは実IAMの証明ではない。
- [ ] #125 staging Hosting/HTTPS、same-origin /api、deep link/404/401、PWA更新/通知クリック、
  直接run.appのアプリJWT保護、内部経路非公開、キャッシュ制御を実証。
- [ ] #123 V19→**V25** の匿名fixtureと別承認済実dump復元リハーサル。
  実PG version/extension互換（downgrade禁止）、Flyway validate、owner/app別接続/TLS verify-full、
  pool reuse/rollbackのRLS漏れなし、全12 Housework RLSテーブル（V24時点11 + V25台帳）、Data API/
  Realtime/不要role/default grants拒否、appからFlyway履歴実効アクセス拒否、owner側validate。
  日次暗号化backupから実復元≤60分、最新復元可能backup≤24h、切替RPO0。
- [ ] #67 [承認済read-only棚卸しSQL](../railway-source-inventory.md) で実本番version/checksum、
  10表全件数/内容/関連、孤児件数、email/dummy、Outbox状態と容量を確認。
  V19以外、dummy/不正email・孤児有・接続未確認・実dump復元未検証は停止。
  本人確認済email是正/告知は別承認（旧password維持、旧tenant無しJWT401、email loginへ）。
- [ ] #119/#123/#124費用: ドメイン年額月割/税・全サービス（無料枠は請求先共有）・保管/ログ/転送・
  日次dumpの**圧縮前**DB通信を含め、基準¥800以内と高負荷ケース¥1,000以内。
  800超～1000は予備不足を所有者判断、1000超は停止。90日予測DB≤350MB・月転送≤3.5GB警戒ライン、
  合計pool/instance/job/backup接続≤実測上限70%。500MB/5GB無料枠超過を拒否。
  予算通知/Cloud Run spend cap（gross/list price）を実証しても請求総額の厳密capではない。
  上限超過予測/無料枠枯渇/DB pause/有料SMTP化の必要時は停止・所有者判断。
- [ ] 予定停止≤30分、実測dump/転送/restore/migrate/受入が収まる。満たさなければ新しい停止時間を提示。
  7日以上旧環境維持、検証済backup・担当・復旧時刻/手段を確保。

### 2.1 現行経路・staging合同スモーク

旧Railway直接API URL、Vercel route、他連携、旧scheduler/poll/relay/subscriberの方式、DB client/jobs、
DNS管理者/現在A/AAAA/CNAME/TXT/TTL/証明書、VAPID/SMTP providerを非公開で一覧化。
houseworktodo.app のドメイン所有/更新はVercel planと別。main merge時に旧prodへ自動deployされない
トリガー/接続先/禁止手段を確認する。メンテナンス表示だけでは直接旧APIやbackground書込を防げない。

承認済stagingの実URL確定後、補助プローブ（GET・破壊しない空POST、credentials無し、no redirect/TLS検証）。
引数のallowlistやフラグは**承認の代替ではない**。実projectがstagingであることを人が照合する。

```bash
python3 backend/scripts/cutover/staging_probe.py \
  --approved-staging-host "$STAGING_API_HOST" \
  --approved-staging-host "$STAGING_HOSTING_HOST" \
  --approved-staging-host "$STAGING_EVENTS_HOST" \
  --api-origin "https://$STAGING_API_HOST" \
  --hosting-origin "https://$STAGING_HOSTING_HOST" \
  --events-origin "https://$STAGING_EVENTS_HOST"
# 上はDRY RUN（通信なし）。所有者のstaging read-only承認を確認してから
# --execute-approved-readonly-staging を追加して実行。
```

期待: direct health200/ok、protected API401/no-store、内部POST404、Hosting deep links200/html、
same-origin protected API401/no-store、manifest/sw更新、events未認証拒否（404はingress拒否の可能性）。
**正しいOIDC push、DB書込み、通知、backup、課金をこれだけで証明しない。**
#124/#125の合成A/Bでタスク作成/完了/削除・Outbox同eventId→204/状態不変、#121即時/fallback・
日次6/19/20 JST・5分reminder・V25 ledger重複/失敗回復、DLQ/retry/監視着信、TLS/PWA/ログインを合同検証。
メール/通知はfakeまたは承認済合成宛先のみ。本物ユーザーへ試験送信禁止。

```bash
# スクリプトそのものの完全オフライン試験（合成manifest/fake HTTP）
python3 backend/scripts/cutover/test_check_gate.py
python3 backend/scripts/cutover/test_staging_probe.py
```

## 3. Freeze・最終source dump（production操作、個別承認後のみ）

1. preflight pass・停止/告知承認、緊急連絡、復旧担当、対象を再確認。
   秘密なし旧DNS値、旧rev/image/環境の証跡と復旧手順をprivate保管。
2. **全旧書込入口**をfence（直接API、旧bundle、外部client、scheduler/relay/subscriber、外部DB writer）。
   旧コードに独立maintenance flagがあると仮定しない。stagingで証明した停止/遮断手段でwriter/処理中txを確認。
   legacy API+jobsが一プロセスなら停止でconsumerも止まるので**先に安全なdrain手段を確立**。
   fence/drain同時成立しなければ方法を再承認する（単純停止で未配送イベントを失わない）。
3. [Outbox runbook](outbox-cutover.md) と #67 SQLでPENDING/未完了PUBLISHED/未完了FAILED/DLQ/inflightを照合。
   既処理PUBLISHED行は保持（業務eventId≠row PK）。source V19にtenant_id列がないことに注意。
   未完了PUBLISHEDを置き去りにconsumer/subscriptionを止めない。gate script の初期値は pending/unresolved/
   DLQ/active writer全0。PENDINGを保持移行する場合は元eventId/source行/回収・重複/復旧試験を先に設計し
   所有者に判断を求める（無断でgateを緩めない）。
4. frozen sourceを承認済read-onlyで2回取得し、10旧表全列のcanonical content fingerprints（ID/関連/状態・
   順序/時刻正規化）を比較。報告時刻/接続数/物理容量を含む生reportのhashではない。
   #123で実証した負荷上限付き照合手段を使い、生データ/数値はprivate証跡のみ。未知writer/不一致なら中止。
5. **最終dump/暗号化/転送の別承認**。次は #123で実測済の方式・対象source/PG client/CA/SSL・表が一致する
   operator用例であり自動実行しない。承認済PGSERVICE/PGPASSFILE(0600)、repo外private保管dir・umask077。
   password/URLをコマンド引数・ログに出さない。V19の10表+Flyway履歴のみ（他project/managed schema/role除外）。
   table限定dumpのextension依存（uuid-ossp等）は#123でtarget bootstrap済みのこと。

```bash
# ownerの明示承認 + source identity/freeze/TLS/client確認後にのみ実行
(
set +x
set -euo pipefail
umask 077
: "${APPROVED_SOURCE_PGSERVICE:?承認済source service}"
: "${PRIVATE_FINAL_DUMP:?承認済非公開保管先の新規ファイル名}"
test ! -e "$PRIVATE_FINAL_DUMP"
test ! -e "$PRIVATE_FINAL_DUMP.list"
test ! -e "$PRIVATE_FINAL_DUMP.sha256"
PGOPTIONS='-c default_transaction_read_only=on' pg_dump \
  --dbname="service=$APPROVED_SOURCE_PGSERVICE sslmode=verify-full connect_timeout=5" \
  --format=custom --no-owner --no-acl --strict-names --file="$PRIVATE_FINAL_DUMP" \
  --table=public.members --table=public.task_definitions --table=public.task_recurrences \
  --table=public.task_executions --table=public.task_snapshots --table=public.task_execution_participants \
  --table=public.push_subscriptions --table=public.member_metas --table=public.outbox \
  --table=public.completed_domain_events --table=public.flyway_schema_history
pg_restore --list "$PRIVATE_FINAL_DUMP" > "$PRIVATE_FINAL_DUMP.list"
sha256sum "$PRIVATE_FINAL_DUMP" > "$PRIVATE_FINAL_DUMP.sha256"
# #123で実証・所有者承認済み暗号方式を使う例: age 公開鍵暗号（復号秘密鍵は別管理）
# age -r "$OWNER_APPROVED_AGE_RECIPIENT" -o "$PRIVATE_FINAL_DUMP.age" "$PRIVATE_FINAL_DUMP"
# sha256sum "$PRIVATE_FINAL_DUMP.age" > "$PRIVATE_FINAL_DUMP.age.sha256"
)
```

archive一覧/exit code/内容照合/暗号化・復号・復元 proof、暗号化前後SHA、保管先/鍵/期限をprivate記録。
平文を承認外に持ち出さず、暗号化済ファイルだけ承認先へ転送。復元/暗号/転送不成立は停止。
平文の保管/削除は所有者の承認ルールに従う。frozen gateと実source fence再確認。

## 4. Restore・V25 migration・private target（別承認後）

source/targetのproject・service・DB・role・TLSを独立照合。Supabase管理schema/他objectを壊さない。
空target＝Housework管理対象が未復元・衝突無し（managed schemaは保持）。既存データへ上書き禁止。
#123のbootstrap owner/app role/extension設定も対象承認後のみ。
復号SHAは承認済最終source archiveと一致。restore前にarchive目録/衝突/owner・対象確認。
次は空target専用owner接続の承認済み手順例。--clean/--create/drop/repair/既適用checksum変更禁止。

```bash
(
set +x
set -euo pipefail
umask 077
: "${APPROVED_TARGET_PGSERVICE:?承認済target owner service}"
: "${VERIFIED_DECRYPTED_ARCHIVE:?元SHAに一致したarchive}"
pg_restore --exit-on-error --single-transaction --no-owner --no-privileges \
  --dbname="service=$APPROVED_TARGET_PGSERVICE sslmode=verify-full connect_timeout=5" \
  "$VERIFIED_DECRYPTED_ARCHIVE"
)
```

- restore後V19で全旧10表内容/ID/FK/ポイント/通知/Outbox/完了記録・Flyway historyを照合。
  不一致/restore失敗は起動禁止。承認済専用migration Job（#124実リソース名、固定release digest、
  target secret versionを確認）を単発実行、V20〜25/validate、既存行保持/default tenant/email login、
  **V25台帳含む12表RLS**・最小権限/一意性。appのflyway_schema_history全実効grant/PUBLIC/継承、
  Data API/Realtime/不要role/default grantsを否定、owner validate/TLSを実証。startup migrate禁止。
- targetはproduction traffic未接続。旧write fence維持。合成tenant A/Bと承認済み既存login確認、
  タスク作成/完了/削除、ポイント、Outbox/PubSub、#121 ledger、日次通知、PWAをprivate検証。
  旧JWT401、通知はfake/承認済合成宛先のみ。合成書込IDを別管理、無断削除禁止。
  新旧consumer/relayが同時に実DBへ書かない。
- subscription push化/worker/queue/scheduler有効化は #124/#73 planと旧drain確認後のみ。
  本物利用者の書込/定常通知承認まで新scheduler pause/未稼働。
  PUBLISHED未完了/FAILED/DLQ、権限/接続/容量/復元/予算不成立は中止。
- pre_dns gate、固定SHA/digest・source still frozen・restore/受入、現在TTL/SSL、rollback revisionを提示、
  所有者の公開承認がなければ公開しない。

## 5. Main/release公開、DNS/HostingとPWA（個別承認後）

1. main固定SHA mergeは所有者承認後（旧prodへの自動deploy排除確認）。DNS/Hosting切替は別承認。
   既存domain削除禁止、A/AAAA/CNAME/TXT/TTL・providerのbefore値を保存。
   Firebase custom domainの所有/証明書/DNS検証手順は#125で事前承認・リハーサル。
2. 承認されたDNS/Hosting設定のみ切替。伝播/TTL・TLS hostname/HTTPS、root/deep links、same-origin /api、
   内部route非公開、旧直URL write不可。旧SW/index/cache更新/manifest/scope/通知クリック、
   VAPID鍵保持・旧JWT401・email再ログイン案内。旧bundleが旧DBへ書き込めないことを証明。
3. **本利用者write再開承認**までtargetにもmaintenance/write fence維持。
   安全なfenceが現行実装で不成立なら公開を先行せず方法を所有者と決める。
   DNS変更がwrite再開と不可分ならその意味も明示し承認。承認後targetのみwriter/job/queue稼働。
   旧sourceはfrozen保持。承認済合成リクエストの新書込がtargetだけに存在することを確認。
   source増分無し、旧直接route/TTL/旧cacheからwrite不可、新規書込開始時刻を記録。
4. 公開後30分のhealth/5xx/latency、DB接続/容量/転送、PENDING oldest age/未完了PUBLISHED/FAILED/DLQ、
   Tasks retry/1分fallback・通知重複/欠落・費用監視。#119通常Outbox p95≤15秒は目標で保証ではない。
   次回6/19/20 JST日次job・5分reminder、V25台帳の成功/失敗/再送、最初の定常backup→別DB実復元、
   全UI/PWA/login/通知受入、課金/容量実測。DLQや未処理増加/健康異常/予算超過見込みは停止判断。
5. post_switch gateと実証跡owner最終受入まで#126完了宣言しない。#34/#15/#73を証跡で更新し、
   旧停止/解約/削除は#127別承認・回復期間終了まで禁止。

## 6. Abort / rollback（新規書込保全）

| 失敗時点 | 対応 |
| --- | --- |
| freeze前 | 操作せず停止。preflight不足を所有者へ提示。 |
| freeze後・dump前 | source内容を変更しない。writer/Outbox状況と起動可否確認後に、別承認で旧環境再開。 |
| restore/migrate不成立・公開前 | target非公開/停止、archive/hash/失敗証跡をprivate保全。旧DB変更せず、承認後旧環境に復帰。無断clean/repair/削除禁止。 |
| DNS切替後に**実利用者の新規書込無しを証明済み** | 新旧writer停止、両snapshot/queue・合成試験データを保全。所有者rollback承認後に旧DNS/Hosting・旧rev・旧DB整合を戻し旧writerだけ再開/スモーク。DNS伝播中の両write禁止。 |
| 新規書込あり、または有無不明 | 両環境write停止、target新規書込・source/target両snapshot/dump・outbox/完了記録/V25台帳・未配送queueを暗号保全。**旧DB上書き/旧dump復元/単純code・DNS rollback/新データ廃棄は禁止。** forward-fixか差分・イベント統合をowner判断。RPOを無断で損なわない。 |
| Pub/Sub単独障害 | 旧pull/新pushを無差別同時起動禁止。元subscription/eventId/source行/完了記録・未処理PUBLISHED/DLQを保全。flag=falseの旧PENDINGだけ処理へ戻すと欠落。#73に沿い承認済み原因修正/個別再送。 |

障害時の確定/未確認、所有者判断の対象（停止時間、費用、データ差分/損失リスク）を即時報告。
RPO/RTO実測、回復後もwriter一つに固定。旧環境は合意済回復期間（初期7日以上）保護。
別復元可能性、他サービス依存、domain更新確認後に#127の個別承認へ。

## 7. 完了証跡（非公開運用記録）

JST/UTC時刻、担当、個別承認参照、SHA/digest/CI/plan hash、source/target version、Flyway validate、
件数/content fingerprints・RLS/grant/2家族・旧JWT、暗号dump SHA/保管/restore、DNS before/after、
PWA/SMTP/VAPID/通知、queue/DLQ/V25台帳・監視/費用・rollback判断、旧write停止/新write再開時刻を記録。
公開Issue/PRは成否と非機密証跡参照だけ。実承認・実staging/本番結果を推測で埋めない。
