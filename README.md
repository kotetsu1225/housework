# Housework - 家庭タスク管理アプリケーション

家族間での家事分担を効率化するためのタスク管理アプリケーションです。
タスクの定義・スケジューリング・実行管理・ポイント制によるゲーミフィケーションを通じて、家事の見える化と公平な分担を実現します。

## 解決する課題

- タスクの属人化（誰が何を、どの頻度でやっているか共有されない）
- 完了状況の不透明さ（誰がどのタスクを完了したか不明）
- スケジュールの調整不足（家族メンバーの空き状況が見えない）
- タスクの重複・漏れ（定期タスクの自動生成がない）

---

## 技術スタック

### バックエンド

| 技術 | バージョン | 用途 |
|------|-----------|------|
| Kotlin | 1.9.22 | メイン言語（JVM 21） |
| Ktor | 2.3.7 | HTTPサーバーフレームワーク（Netty） |
| jOOQ | 3.18.7 | 型安全なSQLクエリビルダー |
| Guice | 7.0.0 | 依存性注入（DI） |
| Flyway | 9.22.3 | データベースマイグレーション |
| HikariCP | 5.1.0 | コネクションプール |
| PostgreSQL | 42.7.1 | JDBCドライバ |
| jBCrypt | 0.4 | パスワードハッシュ化 |
| Jakarta Mail | 2.0.1 | メール送信 |
| web-push | 5.1.1 | Web Push通知（VAPID） |
| BouncyCastle | 1.77 | 暗号化ライブラリ |
| kotlinx-coroutines | 1.7.3 | 非同期処理・スケジューラ |

### フロントエンド

| 技術 | バージョン | 用途 |
|------|-----------|------|
| React | 18.2 | UIフレームワーク |
| TypeScript | 5.2 | 型安全なJavaScript |
| Vite | 5.0 | ビルドツール・開発サーバー |
| Tailwind CSS | 3.4 | ユーティリティファーストCSS |
| React Router | 6.21 | クライアントサイドルーティング |
| Vitest | 1.1 | テストフレームワーク |
| date-fns | 3.2 | 日付操作ライブラリ |
| Lucide React | 0.303 | アイコンライブラリ |

### インフラ

| 技術 | 用途 |
|------|------|
| Docker Compose | コンテナオーケストレーション |
| PostgreSQL 16 Alpine | データベースコンテナ |
| Qodana | CI/CDコード品質チェック（GitHub Actions） |

---

## アーキテクチャ設計

### バックエンド - レイヤードアーキテクチャ（DDD）

```
domain/        ← ビジネスロジック・ドメインモデル・ドメインイベント
usecase/       ← アプリケーションサービス（ユースケース）
presentation/  ← HTTPエンドポイント・リクエスト/レスポンス変換
infra/         ← 永続化・外部サービス連携・セキュリティ
scheduler/     ← バックグラウンドスケジューラ
```

**依存の方向**: `presentation → usecase → domain ← infra`

### フロントエンド - コンポーネントベースアーキテクチャ

```
pages/         ← ルーティング対象のページコンポーネント
components/    ← 再利用可能なUIコンポーネント
hooks/         ← カスタムフック（データ取得・状態管理）
contexts/      ← React Context（認証状態）
api/           ← APIクライアント層（fetch ラッパー）
types/         ← TypeScript型定義
utils/         ← ユーティリティ関数
```

---

## ドメインモデル

### 集約（Aggregate）

#### 1. Member（家族メンバー）
| フィールド | 型 | 説明 |
|-----------|-----|------|
| id | UUID | 一意識別子 |
| name | MemberName | 名前（家族内で一意） |
| email | MemberEmail | メールアドレス |
| familyRole | FamilyRole | FATHER / MOTHER / BROTHER / SISTER |
| password | PasswordHash | BCryptハッシュ化パスワード（5-72文字） |

#### 2. TaskDefinition（タスク定義テンプレート）
| フィールド | 型 | 説明 |
|-----------|-----|------|
| id | UUID | 一意識別子 |
| name | String | タスク名 |
| description | String? | 説明（任意） |
| scheduledTimeRange | Instant範囲 | 予定時間帯（開始・終了） |
| scope | TaskScope | FAMILY（共有）/ PERSONAL（個人） |
| ownerMemberId | UUID? | PERSONAL時の所有者（FAMILY時はnull） |
| schedule | TaskSchedule | Recurring（繰り返し）/ OneTime（単発） |
| point | Int | 完了時のポイント |
| version | Int | 楽観的ロック用バージョン |
| isDeleted | Boolean | 論理削除フラグ |

**繰り返しパターン**: Daily（毎日） / Weekly（曜日指定） / Monthly（日付指定、1-28日）

#### 3. TaskExecution（タスク実行インスタンス）

状態遷移（State Machine）:

```
NOT_STARTED ──→ IN_PROGRESS ──→ COMPLETED
     │               │
     └───────────────→ CANCELLED
```

| フィールド | 型 | 説明 |
|-----------|-----|------|
| id | UUID | 一意識別子 |
| taskDefinitionId | UUID | 元のタスク定義 |
| assigneeMemberIds | List\<UUID\> | 担当メンバー（複数人対応） |
| scheduledDate | Instant | 予定日 |
| status | ExecutionStatus | 状態（上記参照） |
| taskSnapshot | TaskSnapshot | 開始時のタスク定義スナップショット |
| earnedPoint | Int | 獲得ポイント（totalPoint / 担当人数で按分） |
| startedAt / completedAt | Instant? | 開始・完了時刻 |

### ドメインイベント

エンティティの状態変化時にドメインイベントを発行し、副作用を非同期に処理します。

| イベント | トリガー | ハンドラ |
|---------|---------|---------|
| TaskDefinitionCreated | タスク定義作成時 | 当日分のTaskExecution自動生成 |
| TaskDefinitionDeleted | タスク定義削除時 | outbox経由で、その定義の未完了のTaskExecution（未開始・進行中）をキャンセル |
| TaskExecutionStarted | タスク開始時 | メール通知・Web Push（FAMILYタスク） |
| TaskExecutionCompleted | タスク完了時 | メール通知・Web Push（FAMILYタスク） |
| TaskExecutionCancelled | タスクキャンセル時 | - |

**Outboxパターン**: イベントは `outbox` テーブルに永続化されます（テナントの分離のため、行は`tenant_id`を持ちます。payload自体には含みません）。処理済みイベントは `completed_domain_events` テーブルで冪等性を保証します（重複配信されたイベントは何もしません）。

イベントの配信方式は2通りあり、`pubsub.enabled`（環境変数`PUBSUB_ENABLED`、既定`false`）で切り替えます。
- `false`（既定）: 従来どおりアプリ内のスケジューラが`outbox`のPENDINGを10秒間隔でポーリングして処理します。
- `true`: リレーが`outbox`のPENDINGをGoogle Cloud Pub/Subのtopic `domain-events` にpublishし、アプリ内のstreaming pull subscriber（subscription `housework-backend`）がテナントスコープで処理します。

Pub/Sub関連の環境変数:
| 環境変数 | 説明 |
|---------|------|
| `PUBSUB_ENABLED` | `true`でPub/Subを使う。既定は`false`（アプリ内ポーリング） |
| `PUBSUB_PROJECT_ID` | GCPプロジェクトID。エミュレータ利用時は任意の文字列でよい |
| `PUBSUB_EMULATOR_HOST` | `host:port`形式。設定するとエミュレータに接続する |
| `GOOGLE_APPLICATION_CREDENTIALS` / `GOOGLE_CREDENTIALS_JSON` | 本番（GCP）接続時の認証情報。前者はファイルパス、後者はJSON本文（Railway向け） |

---

## バックグラウンドスケジューラ

Kotlinコルーチンベースのスケジューラが5つ稼働します。

| スケジューラ | 実行タイミング | 処理内容 |
|-------------|--------------|---------|
| DailyTaskGenerationScheduler | 毎日 6:00 | 当日分のタスク実行インスタンスを自動生成 |
| DailyNotCompletedTaskNotificationScheduler | 毎日 19:00 | 未完了の日次タスクをリマインド通知 |
| NotDailyTomorrowTaskNotificationScheduler | 毎日 20:00 | 翌日の非日次タスクをプレビュー通知 |
| NotDailyTaskReminderScheduler | 毎日 9:00 | 近日中の非日次タスクをリマインド |
| OutboxEventProcessorScheduler | 10秒間隔 | Outboxテーブルのイベントを処理 |

---

## 認証・セキュリティ

- **マルチテナント**: 1家族 = 1テナント。サインアップ（`/api/auth/register`）は家族の新規作成を意味し、以降に追加されるメンバーはログインした人と同じ家族に属します
- **ログイン方式**: メールアドレス + パスワード（メンバー名ではありません）
- **JWT認証**: ログイン時にJWTトークンを発行（有効期限: 7日間）。クレームに`tenantId`を含み、これが無い（マルチテナント化以前の）トークンは401になります
- **テナント分離（RLS）**: PostgreSQLのRow Level Securityで、各テーブルの`tenant_id`とトランザクションごとに設定するテナントID（`app.current_tenant_id`）を比較し、他家族のデータにアクセスできないようにしています
- **BCryptパスワードハッシュ**: パスワードはBCryptでハッシュ化して保存
- **CORS設定**: 許可オリジンを環境変数で設定可能
- **非rootユーザー実行**: Dockerコンテナ内でappuserとして実行

---

## API エンドポイント

全認証エンドポイントはJWTトークンが必要です（`Authorization: Bearer <token>`）。

### 認証

```bash
# サインアップ（家族の新規作成。家族と最初のメンバーを1トランザクションで作成しJWTを返す）
curl -X POST http://localhost:8080/api/auth/register \
  -H "Content-Type: application/json" \
  -d '{"familyName":"田中家","name":"田中太郎","email":"taro@example.com","familyRole":"FATHER","password":"password123"}'

# ログイン（メンバー名ではなくemailで行う）
curl -X POST http://localhost:8080/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"taro@example.com","password":"password123"}'

# ログアウトはサーバー側のエンドポイントを持たず、クライアント側でトークンを破棄する
```

### メンバー管理

メンバーの追加はログイン後に行い、追加されたメンバーはログインした人と同じ家族（テナント）に属します。

```bash
# メンバー一覧取得（当日のポイント・完了タスク数を含む。自分の家族のメンバーのみ）
curl http://localhost:8080/api/member

# 特定メンバー取得
curl http://localhost:8080/api/member/{memberId}

# メンバー作成
curl -X POST http://localhost:8080/api/member/create \
  -H "Content-Type: application/json" \
  -d '{"name":"田中太郎","email":"taro@example.com","familyRole":"FATHER","password":"password123"}'

# メンバー更新
curl -X POST http://localhost:8080/api/member/{memberId}/update \
  -H "Content-Type: application/json" \
  -d '{"name":"田中花子","familyRole":"MOTHER"}'
```

### タスク定義管理

```bash
# タスク定義一覧取得（ページネーション対応）
curl "http://localhost:8080/api/task-definitions?limit=20&offset=0"

# 特定タスク定義取得
curl http://localhost:8080/api/task-definitions/{taskDefinitionId}

# タスク定義作成（繰り返しタスク）
curl -X POST http://localhost:8080/api/task-definitions/create \
  -H "Content-Type: application/json" \
  -d '{
    "name":"掃除機がけ",
    "description":"リビングと廊下の掃除機がけ",
    "scheduledTimeRange":{"startTime":"2024-01-01T09:00:00Z","endTime":"2024-01-01T09:30:00Z"},
    "scope":"FAMILY",
    "point":10,
    "schedule":{
      "type":"Recurring",
      "pattern":{"type":"Weekly","dayOfWeek":"MONDAY"},
      "startDate":"2024-01-01",
      "endDate":null
    }
  }'

# タスク定義作成（単発タスク）
curl -X POST http://localhost:8080/api/task-definitions/create \
  -H "Content-Type: application/json" \
  -d '{
    "name":"年末大掃除",
    "description":"リビング・キッチン・浴室の大掃除",
    "scheduledTimeRange":{"startTime":"2024-12-31T09:00:00Z","endTime":"2024-12-31T12:00:00Z"},
    "scope":"FAMILY",
    "point":50,
    "schedule":{
      "type":"OneTime",
      "deadline":"2024-12-31"
    }
  }'

# タスク定義更新
curl -X POST http://localhost:8080/api/task-definitions/{taskDefinitionId}/update \
  -H "Content-Type: application/json" \
  -d '{"name":"掃除機がけ（週2回）","point":15}'

# タスク定義削除（論理削除）
curl -X POST http://localhost:8080/api/task-definitions/{taskDefinitionId}/delete
```

### タスク実行管理

```bash
# タスク実行一覧取得（フィルタ対応: 日付、ステータス、担当者）
curl "http://localhost:8080/api/task-executions?date=2024-01-15&status=NOT_STARTED&assigneeId={memberId}"

# 特定タスク実行取得
curl http://localhost:8080/api/task-executions/{taskExecutionId}

# タスク開始（NOT_STARTED → IN_PROGRESS）
curl -X POST http://localhost:8080/api/task-executions/{taskExecutionId}/start

# タスク完了（IN_PROGRESS → COMPLETED）
curl -X POST http://localhost:8080/api/task-executions/{taskExecutionId}/complete

# タスクキャンセル（→ CANCELLED）
curl -X POST http://localhost:8080/api/task-executions/{taskExecutionId}/cancel

# 担当者変更（複数メンバー対応）
curl -X POST http://localhost:8080/api/task-executions/{taskExecutionId}/assign \
  -H "Content-Type: application/json" \
  -d '{"assigneeMemberIds":["<member-uuid-1>","<member-uuid-2>"]}'
```

### ダッシュボード・クエリ

```bash
# ダッシュボードデータ取得（CQRSクエリ: 当日タスク + メンバーサマリ）
curl "http://localhost:8080/api/dashboard?date=2024-01-15"

# 完了済みタスク履歴
curl "http://localhost:8080/api/completed-tasks?limit=20&offset=0"

# 手動タスク生成（ログイン中の家族について当日分を生成）
curl -X POST http://localhost:8080/api/task-generations/daily

# 手動タスク生成（特定日のタスク実行を生成）
curl -X POST http://localhost:8080/api/task-generations/daily/2024-01-15
```

### Web Push通知

```bash
# Push通知サブスクリプション登録（同じendpointが別の家族で登録済みの場合は409）
curl -X POST http://localhost:8080/api/push-subscriptions \
  -H "Content-Type: application/json" \
  -d '{"endpoint":"https://...","keys":{"p256dh":"...","auth":"..."}}'

# Push通知サブスクリプション取得
curl http://localhost:8080/api/push-subscriptions/my
```

### ヘルスチェック

```bash
curl http://localhost:8080/health
# レスポンス: ok
```

---

## データベース

マルチテナント化により、DB接続は用途に応じて2つのロールを使い分けます。

### 接続情報
| ロール | 用途 | RLS | 環境変数 |
|-----|-----|-----|-----|
| `housework`（オーナー） | Flyway migration、Gradleの`flywayMigrate` / `generateJooq`、RLSを越える必要がある処理（emailログイン、サインアップ、バッチのためのテナント列挙、outboxのリレー / ポーリング） | 受けない（テーブル所有者） | `PGUSER` / `PGPASSWORD`（または`JDBC_DATABASE_URL`、`PGHOST` / `PGPORT` / `PGDATABASE`） |
| `housework_app` | 通常のリクエスト処理・テナント単位のバッチ | 受ける | `APP_PGUSER`（既定`housework_app`）/ `APP_PGPASSWORD` |

| 項目 | 値 |
|-----|-----|
| Host | localhost |
| Port | 5432 |
| Database | housework |
| User（オーナー） | housework |
| Password（オーナー） | housework_password |
| User（アプリ用） | housework_app |
| Password（アプリ用） | housework_app_password |

`housework_app`ロールはV21で作成されます。パスワードはFlywayのplaceholder（`appRolePassword`）で渡すためmigrationには直書きされません。アプリ起動時は`APP_PGPASSWORD`の値、Gradleでは`-PappRolePassword=...`（既定はローカル用の`housework_app_password`）を使います。

**安全策**: `APP_PGPASSWORD`が未設定（ローカル用の既定値のまま）で、接続先がローカル（localhost / 127.0.0.1 / postgres / housework-db / housework-mt-db など）以外の場合、起動を停止します。

接続プールは2本（オーナー用・アプリ用、各`maximumPoolSize = 10`）用意され、起動時にまずFlyway（オーナー接続）を実行した後、両方のプールが作られます。

### テーブル構成（24マイグレーション）

| テーブル名 | 説明 |
|-----------|------|
| tenants | テナント（家族）。family_name, email, status |
| members | 家族メンバー（name, email, password_hash, role, tenant_id） |
| task_definitions | タスク定義テンプレート（schedule, scope, point, tenant_id） |
| task_recurrences | 繰り返しスケジュール設定（tenant_id） |
| task_executions | タスク実行インスタンス（status, scheduled_date, tenant_id） |
| task_execution_participants | タスク担当者（多対多、複数メンバー対応、tenant_id） |
| task_snapshots | タスク実行時のスナップショット（凍結された定義、tenant_id） |
| push_subscriptions | Web Push通知サブスクリプション（tenant_id） |
| member_metas | メンバーメタデータ（キーバリュー、tenant_id） |
| outbox | ドメインイベント永続化（Outboxパターン、tenant_id） |
| completed_domain_events | 処理済みイベント（冪等性保証、tenant_id） |
| flyway_schema_history | マイグレーション履歴 |

上記のうち`tenants`と`flyway_schema_history`を除く10テーブルに`tenant_id`カラムとRow Level Security（RLS）が設定されています。

### マイグレーション履歴

マイグレーションは**アプリケーション起動時に自動実行**されます（Flyway）。

<details>
<summary>マイグレーション一覧（V1〜V24）</summary>

| Version | 内容 |
|---------|------|
| V1 | `members` テーブル作成 |
| V2 | `member_availabilities` テーブル作成（V13で削除） |
| V3 | `task_definitions` テーブル作成 |
| V4 | `task_recurrences` テーブル作成 |
| V5 | `task_executions` テーブル作成 |
| V6 | `task_snapshots` テーブル作成 |
| V7 | `members.role` を PARENT/CHILD → FATHER/MOTHER/SISTER/BROTHER に変更 |
| V8 | `members` に `password_hash` カラム追加 |
| V9 | `task_executions` のCANCELLED制約修正 |
| V10 | `member_availabilities` 物理削除 |
| V11 | `members` に `email` カラム追加 |
| V12 | `estimated_minutes` → `scheduled_start_time` / `scheduled_end_time`（Instant）に変更 |
| V13 | `member_availabilities` テーブル完全削除 |
| V14 | `task_execution_participants` テーブル作成（単一担当→複数担当対応） |
| V15 | `task_definitions` に `point` カラム追加 |
| V16 | `push_subscriptions` テーブル作成 |
| V17 | `member_metas` テーブル作成 |
| V18 | `outbox` テーブル作成（ドメインイベント永続化） |
| V19 | `completed_domain_events` テーブル作成 |
| V20 | `tenants` テーブル作成 |
| V21 | マルチテナント化適用（`housework_app`ロール作成、10テーブルに`tenant_id`とインデックス追加、`members`の名前一意制約を`(tenant_id, name)`に変更、8テーブルにRLS設定、`housework_app`への権限付与） |
| V22 | 既存データのデフォルトテナントへのバックフィル |
| V23 | 10テーブルの`tenant_id`をNOT NULL化、`tenants(id)`への外部キー追加 |
| V24 | `outbox` / `completed_domain_events` にもRLS設定、`tenants`にRLS設定、`housework_app`からの`tenants`書き込み権限剥奪 |

</details>

---

## クイックスタート

### 前提条件
- Docker Desktop がインストールされていること
- Docker Compose がインストールされていること

### 起動手順

```bash
# 1. リポジトリをクローン
git clone <repository-url>
cd housework

# 2. 全サービスを起動（バックグラウンド）
docker-compose up -d

# 3. 起動確認
docker-compose ps
```

### アクセスURL
| サービス | URL |
|---------|-----|
| フロントエンド | http://localhost:3000 |
| バックエンドAPI | http://localhost:8080 |
| ヘルスチェック | http://localhost:8080/health |
| PostgreSQL | localhost:5432 |

---

## Docker コマンド一覧

### 基本操作

```bash
# 全サービス起動（バックグラウンド）
docker-compose up -d

# 全サービス停止
docker-compose down

# 全サービス停止 + ボリューム削除（データ初期化）
docker-compose down -v

# コンテナ状態確認
docker-compose ps

# 全サービスのログ表示（フォロー）
docker-compose logs -f

# 特定サービスのログ表示
docker-compose logs -f backend
docker-compose logs -f postgres
docker-compose logs -f frontend
```

### ビルド操作

```bash
# 全サービスをビルド
docker-compose build

# キャッシュなしでビルド（依存関係更新時）
docker-compose build --no-cache

# ビルドして起動
docker-compose up -d --build
```

### デバッグ・トラブルシューティング

```bash
# バックエンドコンテナにシェル接続
docker exec -it housework-backend /bin/sh

# データベースに直接接続
docker exec -it housework-db psql -U housework -d housework

# テーブル一覧確認
docker exec housework-db psql -U housework -d housework -c "\dt"

# Flywayマイグレーション履歴確認
docker exec housework-db psql -U housework -d housework -c "SELECT version, description, success FROM flyway_schema_history ORDER BY installed_rank;"
```

---

## ローカル開発

### バックエンド

環境: JDK 21（`JAVA_HOME`を設定）、リポジトリのGradle wrapper 8.14。CIは Temurin 21。
`./gradlew unitTest` はDocker / 外部DB / Pub/Subなしで動くテスト、
`./gradlew integrationTest` は `@Tag("integration")` が付いたDB/API/エミュレータ依存のテストです。
`./gradlew test` / `build` は両方を含むため、Testcontainers（`postgres:17-alpine`とPub/Subエミュレータ）の**Docker起動が必要**です。コンパイルはDBに接続しません（jOOQ自動生成なし）。
テスト用DBはTestcontainersが動的ポートで独立起動します。shoppingのDB（5432）や本番に接続しないでください。
APIテストは `MapApplicationConfig()` を指定し、通知送信はfakeを使用します。外部依存がある新規テストクラスには必ず `@Tag("integration")` を付けます。jOOQ生成とFlywayマイグレーション（`generateJooq` / `flywayMigrate`）は**オーナー（`housework`）ロールで**接続します。

```bash
cd backend

# Docker/実DB不要のunitテスト
./gradlew unitTest

# 統合テストのみ（Docker起動済みで実行）
./gradlew integrationTest

# 全テストを含むビルド（Testcontainers以外のDBには接続しない）
./gradlew build

# アプリケーション実行（PostgreSQL要起動）
./gradlew run

# Fat JAR作成
./gradlew shadowJar

# jOOQコード生成（オーナー接続。接続先を明示的に指定する）
./gradlew generateJooq -PdbUrl=jdbc:postgresql://localhost:5432/housework -PdbUser=housework -PdbPassword=housework_password

# Flywayマイグレーション（オーナー接続。housework_appロールの作成に必要なappRolePasswordも渡す）
./gradlew flywayMigrate -PappRolePassword=housework_app_password

# テスト実行（Docker必須。Testcontainersでpostgres:17-alpineとPub/Subエミュレータを起動）
./gradlew test

# クリーンビルド
./gradlew clean build
```

### フロントエンド

環境: Node.js 24 LTS（CIも24）、ロックファイルを `npm ci` で再現します。
```bash
cd frontend

# 依存関係のインストール（package-lock.jsonを維持）
npm ci

# 開発サーバー起動（ポート3000）
npm run dev

# 本番ビルド
npm run build

# 単体テストを1回実行（CIと同じ）
npm test -- --run

# カバレッジ付きテスト
npm run test:coverage

# リント実行
npm run lint

# UI 監査（SP 各画面のタップ領域 44px・コントラスト 4.5:1・禁止クラスを機械チェック）
# 事前に `npm run dev` を起動し、初回のみ `npx playwright install chromium` を実行
npm run ui:audit

# E2E テスト（実バックエンド + PostgreSQL に対して実ブラウザで操作。設計は frontend/e2e/README.md）
# 事前に DB とバックエンド（:8080）を起動。Vite は未起動なら自動で立ち上がる
npm run test:e2e
```

### Pull RequestのCI

[GitHub Actions の CI](https://github.com/kotetsu1225/housework/actions/workflows/ci.yml)
で frontend の unit/lint/build、backend の unit-only、backend の全test/build、Terraformのoffline検証を実行します。
本番資格情報やdeploy/applyは使用しません。backendのXMLレポートはjob成果物に保存し、件数/失敗/skipを確認します。
現ベースラインの静的分類（2026-12-30）: backend 36クラス133件（外部依存なし9クラス46件、統合27クラス87件）。
frontendの実測: 30ファイル308件PASS（PR #128）。backendの実測件数・CI成否はPRのログを参照し、未実行または失敗を成功とみなさないこと。
[Qodana](https://github.com/kotetsu1225/housework/actions/workflows/qodana_code_quality.yml) は既存の別workflowです（#128で既存license tokenが拒否されscan失敗。新CIのtest成功とは区別）。

---

## プロジェクト構成

```
housework/
├── backend/                          # Kotlinバックエンド
│   ├── build.gradle.kts             # Gradleビルド設定
│   ├── Dockerfile                   # マルチステージDockerビルド
│   ├── db/migration/                # Flywayマイグレーション（V1〜V24）
│   ├── docker/postgres/init.sql     # PostgreSQL初期化スクリプト
│   └── src/
│       ├── main/kotlin/com/task/
│       │   ├── Application.kt               # エントリーポイント
│       │   ├── Config.kt                    # Guice DI設定
│       │   ├── domain/                      # ドメイン層
│       │   │   ├── member/                 # Memberエンティティ・値オブジェクト
│       │   │   ├── tenant/                 # Tenant（家族）エンティティ・値オブジェクト
│       │   │   ├── taskDefinition/         # TaskDefinitionエンティティ・スケジュール
│       │   │   ├── taskExecution/          # TaskExecution状態マシン・スナップショット
│       │   │   ├── task/service/           # ドメインサービス（認可等）
│       │   │   ├── event/                  # ドメインイベント定義
│       │   │   └── mail/                   # メールドメインインターフェース
│       │   ├── usecase/                     # アプリケーション層
│       │   │   ├── auth/                   # サインアップ（家族の作成）・ログイン
│       │   │   ├── batch/                  # TenantBatchRunner（テナントごとのバッチ実行）
│       │   │   ├── member/                 # メンバーCRUD
│       │   │   ├── taskDefinition/         # タスク定義CRUD + イベントハンドラ
│       │   │   ├── taskExecution/          # タスク実行状態遷移
│       │   │   ├── task/                   # タスク生成・通知
│       │   │   ├── outbox/                 # Outboxイベント処理
│       │   │   ├── pushSubscription/       # Push通知サブスクリプション
│       │   │   ├── memberMeta/             # メンバーメタデータ
│       │   │   └── query/                  # CQRSクエリサービス
│       │   ├── presentation/                # プレゼンテーション層
│       │   │   ├── Auth.kt                 # 認証エンドポイント（register / login）
│       │   │   ├── AuthenticatedMember.kt  # JWTからmemberId・tenantIdを取得
│       │   │   ├── Members.kt              # メンバーエンドポイント
│       │   │   ├── TaskDefinitions.kt      # タスク定義エンドポイント
│       │   │   ├── TaskExecutions.kt       # タスク実行エンドポイント
│       │   │   ├── Dashboard.kt            # ダッシュボードエンドポイント
│       │   │   ├── CompletedTasks.kt       # 完了タスクエンドポイント
│       │   │   ├── PushSubscriptions.kt    # Push通知エンドポイント
│       │   │   └── TaskGenerations.kt      # 手動タスク生成エンドポイント
│       │   ├── scheduler/                   # バックグラウンドスケジューラ
│       │   │   ├── BaseScheduler.kt        # スケジューラ基底クラス
│       │   │   ├── DailyScheduler.kt       # 日次スケジューラテンプレート
│       │   │   ├── DailyTaskGenerationScheduler.kt
│       │   │   ├── DailyNotCompletedTaskNotificationScheduler.kt
│       │   │   ├── NotDailyTomorrowTaskNotificationScheduler.kt
│       │   │   ├── NotDailyTaskReminderScheduler.kt
│       │   │   └── OutboxEventProcessorScheduler.kt
│       │   └── infra/                       # インフラ層
│       │       ├── database/               # DB接続・トランザクション管理（Database: テナントスコープ / DatabaseWithoutRLS: オーナー接続）
│       │       ├── member/ taskDefinition/ taskExecution/ tenant/   # jOOQリポジトリ実装
│       │       ├── event/                  # ドメインイベントディスパッチャ
│       │       ├── outbox/                 # Outboxリポジトリ
│       │       ├── pubsub/                 # Pub/Sub（subscriber・クライアント生成）
│       │       ├── security/              # JWT・BCrypt
│       │       ├── mail/                   # SMTP・SendGrid・Logging
│       │       ├── webpush/               # Web Push送信
│       │       ├── pushSubscription/      # Push Subscriptionリポジトリ
│       │       ├── memberMeta/            # メンバーメタデータリポジトリ
│       │       ├── query/                 # クエリサービス実装
│       │       └── config/               # 環境変数ローダー
│       ├── main/resources/
│       │   ├── application.conf           # Ktor設定（DB、JWT、Mail、WebPush、CORS）
│       │   └── logback.xml
│       └── test/kotlin/com/task/          # テスト
│   └── src/generated/jooq/               # jOOQ自動生成コード
│
├── frontend/                          # Reactフロントエンド
│   ├── package.json
│   ├── Dockerfile                     # マルチステージDockerビルド
│   ├── nginx.conf                     # nginx設定（SPA + APIプロキシ）
│   └── src/
│       ├── main.tsx                   # エントリーポイント
│       ├── App.tsx                    # ルーティング定義
│       ├── index.css                  # グローバルスタイル（Tailwind + カスタムアニメーション）
│       ├── api/                       # APIクライアント層
│       │   ├── client.ts             # fetch ラッパー（JWT自動付与、401自動ログアウト）
│       │   ├── auth.ts               # 認証API
│       │   ├── members.ts            # メンバーAPI
│       │   ├── taskDefinitions.ts    # タスク定義API
│       │   ├── taskExecutions.ts     # タスク実行API
│       │   ├── dashboard.ts          # ダッシュボードAPI
│       │   ├── completedTasks.ts     # 完了タスクAPI
│       │   └── pushSubscriptions.ts  # Push通知API
│       ├── pages/                     # ページコンポーネント
│       │   ├── Dashboard.tsx         # ホーム画面（当日タスク・進捗）
│       │   ├── Tasks.tsx             # タスク管理（カレンダー + 繰り返しリスト）
│       │   ├── TaskList.tsx          # タスク一覧（フラット表示）
│       │   ├── Members.tsx           # メンバーランキング
│       │   ├── MemberDetail.tsx      # メンバー詳細
│       │   ├── CompletedExecutions.tsx # 完了タスク履歴
│       │   ├── Login.tsx             # ログイン
│       │   ├── Register.tsx          # ユーザー登録
│       │   ├── Landing.tsx           # LPページ（遅延読み込み）
│       │   └── NotFound.tsx          # 404
│       ├── components/                # 再利用コンポーネント
│       │   ├── ui/                   # 汎用UI（Button, Input, Modal, Card, Badge, Avatar等）
│       │   ├── layout/              # レイアウト（Header, BottomNav, PageContainer）
│       │   ├── dashboard/           # ダッシュボード固有コンポーネント
│       │   ├── tasks/               # タスク管理コンポーネント
│       │   ├── landing/             # LPセクションコンポーネント
│       │   ├── auth/                # 認証（ProtectedRoute）
│       │   ├── push/                # 通知許可モーダル
│       │   └── ErrorBoundary.tsx    # エラーバウンダリ
│       ├── hooks/                     # カスタムフック
│       │   ├── useDashboard.ts      # ダッシュボードデータ・タスクアクション
│       │   ├── useMembers.ts        # メンバーCRUD
│       │   ├── useTaskDefinition.ts # タスク定義CRUD
│       │   ├── useTaskExecution.ts  # タスク実行操作
│       │   ├── useCompletedTasks.ts # 完了タスク取得
│       │   ├── usePushSubscription.ts # Push通知サブスクリプション
│       │   └── useScrollAnimation.ts # スクロールアニメーション
│       ├── contexts/                  # React Context
│       │   └── AuthContext.tsx       # JWT認証・セッション管理
│       ├── types/                     # 型定義
│       │   ├── index.ts             # ドメイン型
│       │   └── api.ts               # APIリクエスト/レスポンス型（DTO）
│       ├── constants/                 # 定数
│       ├── utils/                     # ユーティリティ
│       ├── mocks/                     # 開発用モックデータ
│       └── test/                      # テストユーティリティ
│
├── .github/workflows/                 # CI/CD
│   └── qodana_code_quality.yml       # Qodanaコード品質チェック
├── docker-compose.yml                 # Docker Compose設定
├── CLAUDE.md                          # プロジェクト仕様書
└── README.md                          # このファイル
```

---

## 設計パターン

### バックエンド

| パターン | 適用箇所 | 説明 |
|---------|---------|------|
| DDD集約 | Member, TaskDefinition, TaskExecution | ビジネスルールをエンティティに集約 |
| ファクトリメソッド | `Entity.create()` / `Entity.reconstruct()` | 生成時バリデーション / 永続化からの復元を分離 |
| 値オブジェクト | MemberId, MemberName, MemberEmail等 | `@JvmInline value class` で型安全性を確保 |
| リポジトリ | domain層にインターフェース / infra層に実装 | 永続化の詳細を隠蔽 |
| ドメインイベント | AggregateRoot基底クラス | エンティティの状態変化を通知 |
| Outboxパターン | outbox / completed_domain_events | イベントの確実な配信・冪等処理 |
| CQRS | Dashboard, CompletedTasks | 読み取り専用のクエリモデルを分離 |
| 状態マシン | TaskExecution（sealed class） | 不正な状態遷移をコンパイル時に防止 |
| 楽観的ロック | TaskDefinition.version | 同時更新の検出 |
| Strategyパターン | MailSender（SMTP/SendGrid/Logging） | メール送信の実装を切り替え可能 |
| MULTISETクエリ | jOOQ Repository実装 | 親子関係を1クエリで取得しN+1問題を防止 |

### フロントエンド

| パターン | 適用箇所 | 説明 |
|---------|---------|------|
| カスタムフック | useDashboard, useMembers等 | データ取得ロジックをコンポーネントから分離 |
| Context API | AuthContext, ToastProvider | 認証状態・通知をグローバル管理 |
| コード分割 | Landing.tsx（lazy loading） | 初回読み込みサイズの最適化 |
| APIクライアント層 | api/client.ts | JWT自動付与・エラーハンドリングを集約 |
| ProtectedRoute | auth/ProtectedRoute.tsx | 認証ガード |

---

## 通知システム

### メール通知
- **SMTP**: Gmail SMTP対応（TLS/SSL）
- **SendGrid**: HTTP APIフォールバック
- **Logging**: 開発・テスト環境用（コンソール出力のみ）

### Web Push通知
- **VAPID**ベースのWeb Push通知
- Service Workerによるバックグラウンド受信
- ダッシュボードで通知許可モーダルを表示
- 未完了タスクのリマインド・翌日タスクのプレビューを配信

---

## トラブルシューティング

### コンテナが起動しない

```bash
# ログを確認
docker-compose logs backend

# ポート競合確認
lsof -i :8080
lsof -i :5432
lsof -i :3000

# コンテナをクリーンアップして再起動
docker-compose down -v
docker-compose up -d --build
```

### データベース接続エラー

```bash
# PostgreSQLコンテナが起動しているか確認
docker-compose ps postgres

# データベース接続テスト
docker exec housework-db psql -U housework -d housework -c "SELECT 1;"
```

### マイグレーションエラー

```bash
# Flywayスキーマ履歴確認
docker exec housework-db psql -U housework -d housework -c "SELECT version, description, success FROM flyway_schema_history ORDER BY installed_rank;"

# データベースをリセットして再マイグレーション
docker-compose down -v
docker-compose up -d
```

