# マルチテナント化 進捗

[multi-tenant-handoff.md](multi-tenant-handoff.md) §6.4 に従い、**issue の着手時と完了時に必ず更新する**。コンテキストが切れた別のエージェントが、このファイルだけを見て再開できる粒度で書く。

最終更新: 2026-12-30（#113 再監査・#82/#114 実行中）

## 現在の状態

- フェーズ: **#113 release 計画の Wave 0**。過去の MT コード統合と本番受入は別。#82/#114 baseline → #115/#118/#116 等の検証/実装へ進む。
- 統合ブランチ: `feature/topic-multitenant`
- #69 は 2026-10-10 apply 実施済み（doc/gcp-setup.md §0、直後 plan 差分なし）。現在 state は未検証、再作成しない。#119 の採択構成は GCP + Supabase Free 東京、月額1,000円以内。実環境操作/課金変更/本番切替は別承認。
- 作業体制(オーナー指示 2026-09-24): 親エージェントが具体的な指示を書き、安価なモデル(Sonnet)に実装させ、親が厳密にレビューする。数行で済む定型作業は親が直接書く

## ビルドと DB の決まり(全 issue 共通。必ず守る)

- **ビルドは `cd backend && ./gradlew build`。** #36(2026-09-26 マージ)でコンパイル時の jOOQ 自動生成を止めたので、コンパイル/コード生成のための DB は不要。build が含む全テストは Testcontainers の PostgreSQL 17 / Pub/Sub emulator と Docker が必要。`./gradlew unitTest` は外部依存なし。#36 より前のブランチでは `-x generateJooq -x flywayMigrate` を付けること。
- **ポート 5432 の `housework-db` には触らない。** shopping の V22〜V25 が適用済みで、shopping の作業データがある。
- **マルチテナント作業の DB は `housework-mt-db`**(`postgres:17-alpine`、ホストのポート 5433、ユーザー `housework`、パスワード `housework_password`、ボリューム `housework_mt_data`)。issue ごとに DB を分ける(例 `createdb -U housework mt36_gen`)。Gradle の Flyway / jOOQ は #36 以降 `-PdbUrl=jdbc:postgresql://localhost:5433/<DB名>` で接続先を指定する。
- コンテナが無ければ次で作り直せる:
  `docker run -d --name housework-mt-db -e POSTGRES_USER=housework -e POSTGRES_PASSWORD=housework_password -e POSTGRES_DB=housework -e TZ=Asia/Tokyo -p 5433:5432 -v housework_mt_data:/var/lib/postgresql/data -v <統合ブランチの worktree>/backend/docker/postgres/init.sql:/docker-entrypoint-initdb.d/init.sql:ro --restart unless-stopped postgres:17-alpine`

## 作業ディレクトリ(git worktree)

| パス | ブランチ | 用途 |
|---|---|---|
| `~/Desktop/housework` | `mt/catchup-report`(マージ済み) | オーナーの作業ツリー。触らない |
| `~/Desktop/housework-wt/integration` | `feature/topic-multitenant` | 進捗ファイルの更新、統合後のビルド |
| `~/Desktop/housework-wt/mt-<番号>` | `mt/<番号>-<名前>` | issue ごとに 1 つ。下の「完了」にあるものはマージ済みなので削除してよい |
| `~/Desktop/housework-wt/mt-69` | `mt/69-gcp-foundation` | #69(push 済み、PR 未作成)。**削除しない** |

## 着手中

| issue | 担当 | ブランチ(worktree は `~/Desktop/housework-wt/mt-<番号>`) | 状況・次の一手 |
|---|---|---|---|
| #82 / #114 | 実装・レビュー | `hw/82-lint-and-node-modules` / `hw/114-ci-baseline` | #82 PR #128 で frontend 308/308・lint/build PASS を再現。#114 で backend unit/全test とCIを実行・記録する。本番未実施。 |
| #70 G1 | 実装・レビュー | `mt/70-pubsub-terraform` を再利用 | #119 push契約対応。基盤PRの統合・planまで先行、staging applyは承認後 #124 で合同検証。 |

## 過去のコード統合済み（本番稼働の証明ではない）

| issue | PR | マージ日 | 備考 |
|---|---|---|---|
| §5 キャッチアップ | #74 | 2026-09-24 | オーナーの LGTM(会話上)を H1 承認とした。5.1 の推奨も承認 |
| #35 F0 | #78 | 2026-09-26 | `TenantId` を `@JvmInline value class` で追加 |
| #37 F2 | #81 | 2026-09-26 | V21 のパスワードを placeholder に、2 本目のプール、**起動時に Flyway と両プールを初期化**、本番で APP_PGPASSWORD 未設定なら起動を止める安全策。ロールの無い PG17 で起動して検証 |
| #39 F4 | #80 | 2026-09-26 | Tenant 集約・FamilyName・TenantRepository(Impl)。単体テスト 6 件(リポジトリ初のテスト) |
| #62 FE1 | #83 | 2026-09-26 | ログインを email に。npm test 287 件 |
| #64 FE3 | #84 | 2026-09-26 | メンバー追加の 409 をメール重複として表示。npm test 293 件 |
| #38 F3 | #85 | 2026-09-26 | V24。tenants / outbox / completed_domain_events に RLS。psql で 10 項目確認 |
| #40 F5 | #87 | 2026-09-26 | `Database.withTransaction(tenantId)` / `DatabaseWithoutRLS`。データソースはコンストラクタ注入。テスト 5 件(同じ接続を続けて使っても前のテナントが残らないことを `pg_backend_pid` で確認) |
| #41 F6 | #86 | 2026-09-26 | Testcontainers 2.0.5 + postgres:17-alpine。**使い回した接続では fail-closed のエラーが「uuid に変換できない」になる**(新しい接続では「設定が無い」)。テストは両方を受け入れる |
| #45 D1 | #88 | 2026-09-26 | Member に tenantId。register(#44)と member/create(#51)は暫定で `tenantId = TODO(...)` |
| #46 D2 | #89 | 2026-09-26 | TaskDefinition に tenantId。task-definitions/create(#53)は暫定で `tenantId = TODO(...)` |
| #63 FE2 | #90 | 2026-09-26 | 家族名、JWT tenantId、旧トークン破棄、409。保存済みユーザーの復元はトークンと同じメンバーのときだけ |
| #42 A1 | #92 | 2026-09-27 | JWT の tenantId クレーム、validate で 401、AuthenticatedMember。principal 6 箇所を置き換え |
| #47 D3 | #93 | 2026-09-27 | TaskExecution の 4 状態と 3 テーブルに tenantId。create は TaskDefinition から引き継ぐ |
| #49 D5 | #91 | 2026-09-26 | OutboxRecord / completed_domain_events に tenantId(エンベロープ方式) |
| #43 A2 | #95 | 2026-09-27 | email ログイン(DatabaseWithoutRLS)、失敗メッセージを 1 つに統一、tenant が ACTIVE でなければ 401 |
| #44 A3 | #96 | 2026-09-27 | RegisterFamilyUseCase(1 トランザクション)、EmailAlreadyUsedException → 409(一意制約違反で判定) |
| #56 B0 | #94 | 2026-09-27 | TenantBatchRunner |
| #71 G2 | #97 | 2026-09-27 | Pub/Sub クライアント基盤。エミュレータ `google-cloud-cli:586.0.0-emulators` |
| #51 U1 | #99 | 2026-09-27 | Member 系。一意制約違反の判定を `infra/database/UniqueViolation.kt` に共通化 |
| #53 U3 | #100 | 2026-09-27 | TaskDefinition 系。ハンドラは変更不要 |
| #54 U4 | #101 | 2026-09-27 | TaskExecution 系。通知が他テナントに飛ばないことをフェイクで確認 |
| #55 U5 | #98 | 2026-09-27 | Dashboard / CompletedTasks |
| #57 B1 | #102 | 2026-09-27 | 日次生成をテナント単位に |
| #72 G3 | #103 | 2026-09-27 | outbox リレー。**pubsub 無効時はアプリ内処理を残す**(#72 にコメント)。属性名は `OutboxMessageAttributes` |
| #36 F1 | #79 | 2026-09-26 | V22 backfill 新規、V23 に rename、jOOQ 再生成。**素の `./gradlew build` はもう DB に触れない**(コンパイル時の自動生成を停止)。生成は `./gradlew generateJooq -PdbUrl=jdbc:postgresql://localhost:5433/<DB名>` |
| #50 D6 | #104 | 2026-09-27 | same-tenant の require。`InProgress.complete / cancel` は TaskDefinition を受け取る形に変更。担当者 ID の重複は `distinct()` してから数える |
| #48 D4 + #52 U2 | #107 | 2026-10-10 | push_subscriptions / member_metas に tenant_id、Push / Meta の 4 UseCase を tenant スコープに。**案 C: 別の家族で登録済みの endpoint は 409**(一意制約違反をトランザクションの外で変換)。通知許可モーダルは失敗時に閉じずに理由を表示 |
| #58 B2 + #59 B3 + #60 B4 | #108 | 2026-10-10 | 通知バッチ 3 つをテナント単位に。送信と期限切れ無効化を `TenantPushNotificationDelivery` に共通化(送信はトランザクションの外) |
| #65 Z1 | #109 | 2026-10-10 | 互換パスを削除し、`Database` はアプリ用プールだけを持つ。`DatabaseWithoutRLSUsageTest` が許可リスト外の利用・理由コメントの欠落・tenant 無しメソッドの復活を検知 |
| #66 Z2 | #111 | 2026-10-10 | API テストの土台 `apiTest { }` と API 経由の隔離テスト 19 件、`NonRlsTablesTenantTest`。RLS を外すと 20 件中 16 件が落ちることを確認 |
| #68 Z4 | #106 #110 #111 | 2026-10-10 | README / CLAUDE.md / ER 図 / ドメインモデル / シーケンス図 / ディレクトリ構成、ADR #19 追記。`要件定義.md` はオーナー依頼でローカル更新 |
| #61 B5 | #105 | 2026-09-27 | streaming pull subscriber。処理本体を `HandleTaskDefinitionDeletedUseCase` / `OutboxEventProcessor` に切り出し、pubsub 無効時のアプリ内ポーリングと共有。属性欠落・未知の eventType・例外は nack。pubsub 無効時、未知の eventType は PROCESSED にせず retry に回す(挙動の変更)。**outbox 系の互換パス呼び出しはこれで無くなった** |

## ブロック中・未解決の疑問

| 内容 | 誰の判断が必要か | 状態 |
|---|---|---|
| #69 の適用後 state の照合・予算の検証 | #119/#124 | 過去 apply は確認済み。実環境 state/現在費用を再確認、無承認で apply しない。 |
| Qodana ライセンス | オーナー | PR #128 の Qodana Scan は Cloud が既存 token を拒否し scan 未実行（run 52684476039）。新規 CI の test 結果とは別。ライセンス/旧workflow の扱いを確認。 |
| ~~#48 endpoint の他テナント衝突の扱い~~ | オーナー | **2026-10-10 に案 C(409 で断る)で決定・実装済み**(PR #107) |

## 互換パス(`database.withTransaction { }` / `withSession { }`)

2026-10-10 に #65(PR #109)で削除済み。再発は `DatabaseWithoutRLSUsageTest` が検知する。

## handoff の補正(キャッチアップで判明。詳細は `doc/multi-tenant-catchup.md` 5.4)

- **2026-09-19 時点の本番 PostgreSQL は 17.7**(2026-12-30 現在の状態は未確認、#67 でread-only棚卸し)。#41 の Testcontainers と #67 のリハーサルは `postgres:17` を使う。
- **ローカル DB(`housework-db`)には shopping の V22〜V25 が適用済み**で、統合ブランチの V20〜V22 と衝突する。マルチテナント作業は専用コンテナで行う(上の「ビルドと DB の決まり」)。
- **Flyway は起動時ではなく、最初に `DatabaseConfig.dataSource` に触れたときに走る**(lazy 初期化)。#37 で 2 本目のプールを作るときは、先にオーナー側の migration を済ませること。
- 本番 DB の接続ユーザーは superuser(V21 の CREATE ROLE は通る)、`max_connections` は 100。
- **GCP はトライアルのクレジットが無い通常の請求先アカウント(JPY)。** 90 日の期限は無い。#34 の決定事項を更新済み。
- #36 本文の「shopping-api/shopping-api-bc.md への追記」は、handoff §4 のガードレール(shopping に触らない)が優先するため行わない。issue コメントで申し送る。

## 既存の問題(マルチテナント化の範囲外。起票済み)

- **#82**: 旧ESLint設定欠落・追跡node_modules 18,291件を PR #128 で修正。frontendはclean npm ci / unit / lint / build を必須とする（GitHub CI確認とmerge状況はPRに従う）。
- 起動には VAPID の鍵が必要(空だと `WebPushSenderImpl` が落ちる)。jar を直接起動して確認するときは使い捨ての鍵を渡す。

## 暫定の書き方(D 系で UseCase の Input に tenantId を足したとき)

ルートから tenantId を渡す手段が無い間は、ルートのコードを残したまま `tenantId = TODO("#NN: …")` とだけ書く(到達すると NotImplementedError で 500)。U 系・A 系の issue では、その 1 行を `call.authenticatedMember().tenantId` などに差し替える。

## 順序の決定(親エージェント)

| 日付 | 決定 | 理由 |
|---|---|---|
| 2026-09-24 | **#44 → #51** の順にマージする | #51 が先だと、register が tenantId 無しで `CreateMemberUseCase` を呼べなくなる。409 の共通例外も #44 で作る |

## 契約の変更履歴(#34 を変更したら記録)

| 日付 | 変更 | 承認 |
|---|---|---|
| 2026-09-26 | 決定事項「GCP の管理」: $300 トライアル → 通常の請求先アカウント + Always Free + プロジェクト単位の予算アラート | オーナーの確認に基づく事実の更新(型・API・番号・環境変数の変更ではない) |

## テストを書くときの注意(全 issue 共通)

- **Ktor の `testApplication` には必ず `environment { config = MapApplicationConfig() }` を付ける。** 付けないと `src/main/resources/application.conf` を読み、本物の `Application.module` を起動して、既定の DB(ポート 5432、shopping のデータ入り)に接続し Flyway とスケジューラまで動かそうとする(#42 のレビューで発覚。DB は変わっていないことを確認済み)。
- DB のテストは `PostgresTestDatabase`(Testcontainers の postgres:17)を使う。fail-closed のエラーは、新しい接続では「設定が無い」、使い回した接続では「uuid に変換できない」になる。両方を受け入れる。
- 例外のテストは型だけでなく、メッセージで原因(RLS 違反など)まで確かめる。
- Pub/Sub エミュレータのテストは、**テストクラスごとに専用の topic / subscription 名**を使う(同じ名前だと他のテストのメッセージが混ざる)。非同期の結果は固定の sleep ではなく、条件が成り立つまで待つ(例: `OutboxEventProcessor` を継承して結果を記録し、件数がそろうまで待つ。#61 の `DomainEventSubscriberEndToEndTest`)。
- 大事な判定(冪等性など)のテストは、一時的に本体を壊して**テストが落ちることを確かめてから**元に戻す。
- **DB を使うテストは Docker Desktop が起動している必要がある。** 止まっていると Testcontainers が「Could not find a valid Docker environment」で全滅する(2026-10-10、2 週間ぶりの再開時に発生。`open -a Docker` で起動)。
- API 経由のテストは `support/ApiTestApplication.kt` の `apiTest { }` を使う(本物のルート・StatusPages・JWT・DI をテスト DB で動かす。WebPush / Mail はフェイク)。

## 運用上の教訓

- 2026-09-23: 16 並列の読解ワークフローが利用上限に達し、22 体すべてが成果物を返さずに終わった(約 102 万トークン消費)。以後は、エージェントに作業ごとのファイル保存をさせ、読むファイルを明示的に限定し、並列数を抑える。
- 2026-09-27: **worktree で `git stash` を使わない。** stash は全 worktree で共有されるので、shopping の退避(`stash@{0}`、pop / drop 禁止)の番号がずれる。#72 の取り込みで衝突し、自分の退避が残った(メッセージで特定して自分の分だけ削除し、shopping の退避は無事)。統合ブランチの取り込みは、先にコミットしてから `git merge` する。
- 2026-09-27: Mac がスリープするとビルドやエージェントが止まったように見える(ビルドが 15 分かかったのはこのため)。プロセスが生きているか確かめてから判断する。scratchpad(/private/tmp)の書き出したファイルは消えることがある。消えたら作り直す。
- 2026-09-25: #36 を 1 体の Sonnet にまとめて任せたところ、通信が 10 分止まって進捗ゼロで終わった。以後は、Sonnet にはファイル編集だけを任せ、時間のかかる Gradle・DB 操作は親が実行する。

## 次にやること(優先順)

1. #82 → #114 で現行テストを green にし、テスト数・CI を記録。
2. #115/#118/#116 など #113 の依存順に進める。#119 ADR、#70 基盤PRと #67 のread-only棚卸しは並行可。
3. #123 の Supabase 互換/restore gate、#124 IaC/iAM、#125 Hosting、#126 承認済み本番切替、#127 承認済み旧環境廃止。
