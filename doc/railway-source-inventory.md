# #67 Railway 移行元の読み取り専用棚卸し

対象: Housework の実運用 Railway PostgreSQL（2026-09-19 時点では PG17.7 / Flyway V19）。この記録は現在の本番状態の証明ではない。オーナーが接続先と読み取り経路を確認したあとに実行する。#113 の実行契約、#123 の Supabase Free（東京）復元検証、#126 の切替承認を優先する。

## 目的・禁止事項

同じスナップショット内で容量、スキーマ履歴、各テーブル件数、FK・孤児、権限、既存メール移行可否、Outbox 状態を記録する。件数取得は主 DB への負荷となるため、タイムアウト付きで、低負荷時間帯に 1 回だけ実行する。読み取り結果で安全性を確認できなかった場合に移行を止めるための手順であり、この結果だけで移行可能とは判断しない。

- 接続先未確認、ログイン未接続、SELECT 権限不足なら停止する。勝手に権限追加・ロール作成、認証回避、SSL 検証の無効化は行わない。
- 本手順では **INSERT/UPDATE/DELETE・Flyway migrate/repair・DDL・pg_dump・バックアップ取得・データ転送・通知送信・解約・デプロイ・課金変更を行わない**。
- 5432 の shopping 用 DB、他プロジェクト、既存作業データ、予約済み V25 以降には触れない。共有本番のデータにテスト用レコードを投入しない。
- 生データ、名前、email、UUID、パスワード/ハッシュ、push key、URL、Outbox payload/error は出力しない。SQL は集計と DB カタログだけを使用する。DB 名・ロール名・件数・容量も非公開の運用情報として扱い、公開 Issue やログに原文を貼らない。

## 1. 接続前確認

1. Railway の管理画面で、Housework 本番アプリが実際に使用する PostgreSQL サービスと production environment を照合する。前回のメモや URL だけで対象を決めない。既存利用者がいる DB への接続は承認済み読み取り経路のみ。
2. 信頼できる端末に PostgreSQL 17 の `psql` を用意。承認済みの既存クライアント設定・資格情報ストア（例: `PGSERVICE` のサービス定義と権限 0600 の既存 `PGPASSFILE`）を使用する。パスワードや接続 URL をコマンド引数、シェル履歴、公開チャット、repo に入れない。接続方法が不明ならオーナーへ接続先確認・認証を依頼する。
3. Railway が提供する正規ホスト/証明書の検証方法を確認する。TCP 接続の SSL は verify-full を使い、ホスト名と CA 証明書が検証できない場合は中止して接続方式を相談する。DB 名は管理画面で見た実名を手元で設定する（下記 `EXPECTED_DATABASE`）。DB 名だけでは接続先の正当性は証明できないため、サービス/環境の照合も必須。

## 2. 実行

[backend/db/manual/inventory_v19.sql](../backend/db/manual/inventory_v19.sql) は `psql -X` 用。次の例は、あらかじめ承認済み接続定義 `housework_inventory` が作成されている場合のみ使用する。設定が無ければ作成権限・資格情報をオーナーと確認する。示したサービス名は例であり実際の接続先ではない。

```bash
# repo ルート。認証情報の値は出力しない。
set +x
umask 077
: "${EXPECTED_DATABASE:?管理画面で確認した対象DB名を設定してください}"
: "${PGSERVICE:?承認済みの既存接続サービス名を設定してください}"
report="$(mktemp "$HOME/housework-inventory.XXXXXX")"
if PGOPTIONS='-c default_transaction_read_only=on' \
   psql -X -w -v ON_ERROR_STOP=1 \
   --dbname="service=$PGSERVICE sslmode=verify-full connect_timeout=5" \
   -v "expected_db=$EXPECTED_DATABASE" \
   -f backend/db/manual/inventory_v19.sql >"$report" 2>&1; then
  if grep -qx INVENTORY_COMPLETE "$report"; then
    printf '%s\n' 'SQLの棚卸しが完了 (移行安全性の判定は別途必要)'
  else
    printf '%s\n' '完了マーカーが無いため中止' >&2
  fi
else
  printf '%s\n' 'SQL実行失敗、非公開レポートで原因を確認して停止' >&2
fi
```

- `BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY`、`row_security=off`、15 秒の statement timeout、3 秒の lock timeout、30 秒の idle timeout、限定 search path を使用する。RLS で一部しか見えないときは件数を過少に報告せずエラーにする。参照: [PostgreSQL row_security](https://www.postgresql.org/docs/17/runtime-config-client.html)、[RLS](https://www.postgresql.org/docs/17/ddl-rowsecurity.html)。
- Flyway history が成功した V1〜V19 のみ、対象10テーブルが通常テーブル、RLS/tenant_id がまだ存在せず、余分な public テーブルが無いことを先に確認する。異なる場合は最終マーカーを出さずに停止する。既適用 SQL 編集や repair で帳尻を合わせない。別バージョンの修正版棚卸しは #115/#123 が影響調査してから用意する。
- 終了時は ROLLBACK。終了コード 0 と `INVENTORY_COMPLETE` の両方で SQL による取得完了を判定する。数値に異常があれば取得成功でも移行不可。レポートは保管先/共有範囲/期限をオーナーと決め、公開 Issue にアップロードしない。失敗時も実際の接続先や資格情報をエラーログから転送しない。

## 3. 判断表 (private report)

| 項目 | 確認内容・STOP 条件 |
|---|---|
| database / extensions / flyway | 実 server version、extensions、V1〜19 の version/success/checksum、DB 接続上限/接続数、観測時刻を確認。履歴が異なれば中止して #123 で互換性を再判定。Flyway checksum は #123 の実 validate で確認する。 |
| DB サイズ | database_bytes とテーブル毎 total_bytes を記録。DB 現時点＋90 日成長見積が 350 MB を超える場合は警戒、Supabase 500 MB 枠に収まらないなら中止。物理サイズは Supabase の DB 使用量と同一ではなく、空き領域や管理 schema、復元後の索引も考慮して #123 で実測する。成長率は実測履歴がなければ未確認とする。 |
| 接続数 | current_connections は一時点のみ。Cloud Run の owner/app の合計pool、max instances、migration/job/backup との合計が Supabase 実測接続上限の 70% 以下となる初期設定を #123 で検証。 |
| row_counts / foreign_keys / orphan_counts | 10 テーブルの件数を復元先 V19 と V24 の比較基準にする。V19 にあるべき 8 FK が全て validated、孤児件数 0 を確認。members 0 件で他テーブルにデータがある場合は V22 が失敗するので中止。行数比較のみで内容の整合性を断定しない。 |
| table_metadata / roles / role_memberships / table_acl / schema_acl / default_acl / sequences | 旧 owner、明示 grant、継承/grant option と sequence 定義を比較。#123 の復元時に意図しない PUBLIC/anon/authenticated/service_role 権限と RLS bypass を与えない。V19 の主キーは UUID のため sequence の増分実行は不要。予想外の sequence は別途用途照合（値変更はしない）。V21 の全 public table への grant は Flyway history も含むため、#115 の回帰テストで確認した owner による明示 revoke（housework_app から Flyway history の権限を除く）を #123 の復元先 hardening/deny 検証に含める。適用済み migration を編集せず、本番への適用は別承認。 |
| member_email_counts | dummy_email_count / invalid_email_count > 0 はログイン移行ブロッカー。下記の是正承認を待つ。件数 0 でも実際のユーザーがアドレスを覚えているかは別問題。 |
| outbox / completed_domain_events | PENDING, PUBLISHED, PROCESSED, FAILED, other_status 各数、最古 PENDING age、PUBLISHED 未完了数、completed 行数を記録。V19 で PUBLISHED や未知 status がある場合は想定との差異として #118/#73 と照合。PENDING/FAILED/未完了 PUBLISHED を勝手に消したり完了扱いにしない。#126 で書込停止後あらためて確定値・drain を確認。 |

## 4. email 是正 (実行は別承認)

- V11 で `dummy-<id>@example.com` を付与した既存ユーザーを、移行後は email + password で認証する仕様。V22 は最古メンバーの email を新 tenant の email に使うため、ダミー/不正 email を見逃さない。
- 期待アドレスは本人/オーナーの確認が必要。氏名・実 email・UUID の一覧を公開しない。既存 `backend/db/manual/fix_member_emails.sql` は以前の手動是正用であり、内容/対象/適用順を今の環境に対して検証せずに実行しない。
- #123 の承認済み復元先で、メール変更の対象数・一致条件・ユニーク制約・変更前/後件数・ログイン可否を非公開でレビュー。旧環境の稼働 DB を無断で変更せず、所有者の承認後に移行前の是正箇所と最終 dump 対象を明確化する。実際の会員に通知を送らない。
- ログイン方式変更（名前→email、旧JWT 401）の告知は #126 のオーナー判断に含める。告知の無断送信はしない。

## 5. 検証・引継ぎ

```bash
# PostgreSQL 17 initdb/pg_ctl/psql が PATH にある通常の CI/テスト環境
# 専用一時クラスタ、private Unix socket、TCP listenなし。既存DBを接続しない。
python3 backend/db/manual/test_inventory_v19.py

# ソケットの作成自体が許可されない環境向け、実PG17の単独モードによる補助検証
# PostgreSQLのSQL本体を実行する。psqlのクライアント側挙動の代替ではない。
python3 backend/db/manual/test_inventory_v19_standalone.py
```

[PostgreSQL single-user mode](https://www.postgresql.org/docs/17/app-postgres.html) はテスト専用。一時クラスタを毎回初期化し、実 V1〜V19 の SQL と合成 Flyway 履歴を投入する。実 Flyway 履歴の checksum 検証は #115/#123 に委譲する。正常/空/機密値が出ない/不正DB/欠落テーブル/履歴の失敗/異常バージョン/RLS・tenant 列/未知テーブル/孤児/不十分な接続権限を区別する。通常経路の psql テストを通し、既存バックエンド・フロントエンドの unit suite が全 PASS になるまで #67 の準備完了を宣言しない。環境制限で未実行の場合は明記。

進捗は #67 に、秘密なしで取得可否・ゲート判定・テストコマンド/件数/結果・次の手順のみ記録。DB 生レポートは承認範囲内で受け渡す。#123 にて匿名 V19 fixture→V24、Supabase の回復可能な暗号化 dump・復元、role/RLS、メールログインの証跡が揃うまで本番切替は禁止。#126 で書込停止→最終 dump→専用 migration job を実施し、旧DBへの新規書込や移行後書込の消失を伴うロールバックを無断実施しない。
