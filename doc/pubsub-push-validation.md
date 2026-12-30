# Pub/Sub push受信と切替の検証契約（#122）

ADR #119、#34 の既存イベント契約、#118 の永続化済みsource照合と原子的claimを維持する。
本番・課金・IAM変更、実GCP staging applyは #124/#126 の個別承認前に行わない。

## アダプタの境界

- Cloud Run private events worker（`APP_RUNTIME_MODE=worker`, `APP_WORKER_ROLE=events`）の
  `POST /internal/events/pubsub` のみ。公開API、scheduler/relay workerに登録しない。
  Cloud Run IAMが専用push SAのOIDC、audience、対象serviceへのinvokerを検査する。
  アプリのuser JWT、bodyのemail、subscription文字列を認証根拠にしない。
- Google標準の [wrapped push](https://cloud.google.com/pubsub/docs/push) JSONを受け付ける。
  `message.data` は標準base64/UTF-8の既存JSON payload、
  `message.attributes` は文字列map。 `messageId` / `message_id` はtransport ID（両方あれば一致必須）。
  業務eventId、outbox行PK、Pub/Sub messageIdを混同しない。
- 既存7属性 `eventId,eventType,tenantId,schemaVersion,occurredAt,aggregateType,aggregateId` を必須とする。
  schemaVersion=1、TaskDefinitionDeleted/TaskDefinitionのみ。厳密なUUIDとISO-8601 Instant。
  payloadのeventId、taskDefinitionId、occurredAtと属性が一致すること。
  tenantIdは属性にのみ存在し、payloadへの追加は禁止。残りのdomain payloadも既存serializerで復元検証。
- `OutboxEventProcessor.process` は #118 の、tenant transaction内のsource outbox照合・claim・状態更新を共有。
  受信属性だけでPK予約しない。commit成功、または同じtenant/eventに対するAlreadyProcessedだけ204（bodyなし）。
  未知または不正なenvelope/属性/JSONは400、上限超過は413、処理例外・DB不整合は500。
  **204以外をACKしない。** legacy streaming pull も同一validator/processorを使い、同じ判定でack/nack。
- raw payload、属性値、token、例外に含まれうるSQL/資格情報をログに出さず、拒否理由カテゴリと例外型を記録。
  10 MB Pub/Sub payload上限を意識し、wrapped bodyは16 MiB、decoded dataは10 MiBまでに制限。

## 検証

```sh
cd backend
./gradlew unitTest
./gradlew test
./gradlew build
```

`PubSubPushHandlerTest`: Ktor HTTP、valid/duplicateの204、missing/invalid wrapper・7属性・base64・UTF-8・
schema/UUID/occurredAt・metadata/payload不整合・処理例外時の非ACK、retry、サイズ境界。
`DomainEventSubscriberTest`: pull側で同じ検証とACK、業務eventIdの維持。
`PubSubPushIsolationTest`: PG17実DB、偽tenant・偽sourceの先行claim拒否、A家族のみcancel、再配送で状態不変、
DB commit前失敗→受信500→claim/状態rollback→再送204。
既存 `DomainEventSubscriberEndToEndTest`: 実PG + Pub/Sub emulator のpublisher→legacy pull→処理、publish成功/DB rollback後の再送。

アプリ内試験はCloud Run IAM・実GCP push・DLQを証明しない。以下は #124 の承認済みstagingで合同検証する。

## 実GCP staging受入・本番切替前の必須確認

1. 対象project、既存 topic/subscription、DLQ、OIDC実行SAと専用events worker URIをread-onlyで確認。
   新規subscriptionの無断作成・既存削除は禁止。可能なら同じsubscriptionのpush設定への変更を採用。
   Terraform planにdestroy/replaceが無いこと、ack deadline=60s, retry 10–600s, DLQ最大試行5（近似）
   をレビュー。現行pull backlog、PENDING/PUBLISHED/FAILEDとDLQを合成データで検証し、
   未処理legacy messageの7属性が不足していないか確認（不足があれば移行を止めて原因/再送を調査）。
2. 承認されたstagingで、認証無し/誤audience/cross-worker SA→401/403、
   正しいevents invokerでもscheduler/relay/通常APIは404、公開APIの内部pathは404。
   署名なしuser JWTやbody/headersの自称SAは受信を正当化しない。
3. staging synthetic tenant A/B とsource outboxを使い、実publish→OIDC push→204→完了記録/状態を確認。
   同じbusiness eventIdで再配送し状態不変、異なるtenant属性や未知schemaは非ACK。
   不正messageの再試行とDLQ転送/監視着信を実証（実際の試行閾値は近似であることを記録）。
   管理者runbookから原因/元outbox/sourceを確認して元eventIdのまま合成DLQの個別再送を確認。
4. 本番切替時も旧pullをいきなり停止して PUBLISHED を残さない。#126 が書込停止・旧relay/pull drain・
   DB backup/restoreの承認を取った後に、同一subscriptionを安全にpush化する。
   移行中に二重購読が必要なら冪等性と旧backlog drainを確認し、旧subscription廃止は別承認。
   DLQ/FAILED/未処理PUBLISHEDが解消していなければ進めない。flag=falseの旧in-process pollingに戻すだけでは
   PUBLISHEDは処理されない。戻し方は #73 / #126、実データの無断削除/再作成は禁止。
