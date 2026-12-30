# マルチテナント移行の検証ゲート（#115）

#19 / #34 の契約を変更せず、#113 のリリース前に実 DB と単体テストで確認する。
ここで使うデータは全て合成データ。本番 DB の読取・バックアップ・移行は別ゲート
（#67 / #123 / #126）であり、このテストのみで実行可とは判断しない。

## 実行方法

専用 checkout、JDK 21、Docker が必要。PG17 は Testcontainers が毎回起動し、
`LegacyMigrationIntegrityTest` は既存の共有テスト DB を使わない（localhost:5432 に接続しない）。
次のコマンドを依存する #114 の CI と同じ条件で実行する。

```sh
cd backend
./gradlew unitTest
./gradlew integrationTest
./gradlew test
./gradlew build
```

新規 migration ケースをピンポイントで再現する場合:
```sh
./gradlew test --tests 'com.task.infra.database.LegacyMigrationIntegrityTest'
```

テスト失敗・未実行・Docker 不在は成功扱いにしない。全テスト結果と件数を PR に記載する。

## テストの責務・対応表

| 契約 | 検証箇所 |
| --- | --- |
| V19→V24 の実データ移行 | 新規 `LegacyMigrationIntegrityTest`: Flyway target 19 → 全10業務テーブルの合成 fixture → target 24 → validate。原行の全項目（ID, FK, ポイント, 凍結 snapshot, push メタ情報, outbox payload/state, 時刻, パスワード hash 等）を行単位で比較。default tenant は同時刻の最小 ID で確定し、両メンバーが既存 email/password で実 LoginUseCase によりログインすることを確認 |
| 空環境 / 不整合な旧環境 | 同クラス: 空 DB に default tenant を作成しない。members なしで outbox が残る場合は V22 が停止、V21 と既存 outbox は保持されること |
| ロール / 8+3 RLS / FK | 同クラス: 非 superuser、BYPASSRLS 無し、owner 非所属の app ロール。全11テーブルの owner/ポリシー/権限と10テーブルの tenant_id NOT NULL/FK を検査。2家族を全テーブルに投入、1本の JDBC 接続を使い、新規 tenant 未設定、A、commit 後未設定、B、rollback 後未設定、他テナント書込拒否を検証 |
| 接続点と RLS 許可リスト | 既存 `DatabaseTenantScopeTest`, `NonRlsTablesTenantTest`, `TenantIsolationSampleTest`, `DatabaseWithoutRLSUsageTest` |
| JWT の tenantId・401 | 既存 `AuthenticatedMemberTest` に期限切れ、別鍵署名、subject の欠落/不正を追加。旧JWTの拒否は `MemberApiIsolationTest` でも実 API 検証 |
| ドメインの値制約・集約間 same-tenant | 新規 `TenantIdTest` と `TenantTest` の1文字境界、既存 `SameTenantInvariantTest`, `MemberTest` など |
| email グローバル一意 / エラー分類 / family の原子性 | 既存 `MemberApiIsolationTest`, `RegisterFamilyUseCaseTest`, `LoginUseCaseTest`。新規 `EmailUniqueViolationTest` は PostgreSQL 23505 + 対象 constraint 名のみを重複 email と分類し他エラーを誤変換しないこと |
| 他家族データを含まない API / 通知 / バッチ | 既存 isolation, usecase, infra の統合テスト（Member / TaskDefinition / TaskExecution / Dashboard / CompletedTasks / Generation / PushSubscription / NotificationBatches / Outbox）。新規 `TenantBatchRunnerUnitTest` は列挙ゼロ、1家族失敗時も前後の成功保持、列挙失敗を正常終了にしないこと。並行 Outbox 冪等性は #118 |
| 本番 read-only 棚卸し | #67 の `backend/db/manual/inventory_v19.sql`（統合後）、実データ以外の V19 fixture は #115。本番の email / ID / payload を公開ログに出さない |

## Flyway メタデータの権限に関するリリース阻止条件

V21 の `GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO housework_app`
は、Flyway が作った `public.flyway_schema_history` にも適用される。
これはアプリのテナント業務テーブルではない。移行履歴の読取・改変を
app ロールに許可する必要はない。

適用済み migration V1〜V24 は変更しない（V25以降も予約済み）。
新規テストは、固定した V1〜V24 の権限状況を合成 DB で再現し、owner の
明示的な REVOKE が権限を除去し Flyway validate に影響しないことを確認する。
本番への適用は #123/#126 で owner を確認・承認した migration 専用実行に限る。
Supabase のプロジェクト既定権限や他ロールからの継承も実環境で追加確認する。

検証用 DB / 承認済み対象で owner 権限から次の SQL を実行する。
RLS を回避して解決したり、migration checksum を書き換えたりしない。
```sql
REVOKE SELECT, INSERT, UPDATE, DELETE
    ON public.flyway_schema_history FROM housework_app;

-- 4件すべて allowed=false が必須。PUBLIC/グループ継承等も含めた実効権限。
SELECT privilege,
       has_table_privilege('housework_app',
                           'public.flyway_schema_history', privilege) AS allowed
FROM (VALUES ('SELECT'), ('INSERT'), ('UPDATE'), ('DELETE')) p(privilege);
```
Flyway の owner 側 validate が成功し、その後も app の業務テーブルの最小権限・
全11テーブルの RLS が有効であることを #123 で実証する。
許可された権限以外を発見した場合は切替を止めて確認する。
