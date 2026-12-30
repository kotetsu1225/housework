# Outbox 移行・復旧確認 (Issue #118 / #73 / #126)

## 不変条件

- `outbox.id`（行ID）と JSON payload の `eventId`（業務イベントID）は別物。Pub/Sub属性と `completed_domain_events.event_id` は必ず後者を維持する。
- `tenantId` は payload に書かず、永続化された outbox 行と属性のエンベロープで運ぶ (#49)。同じ tenant transaction の通常 SELECT で集約種別・ID・eventType・JSONB payload の一致を検証し、行のstatusに関係なく受信を認める（PENDINGでpublish成功直後やFAILEDで遅延配信があり得る）。別tenantや元の行が存在しない場合は処理もACKもしない。元の outbox 行の無断削除は禁止。検証時に FOR UPDATE は使わない（リレーが行ロック中でもconsumerが読める）。
- `completed_domain_events.event_id` のグローバルPKで同一transaction内に予約し、業務更新もそこで行う。予約の先行transactionがrollbackした場合は後続が予約できる。commit済みの同tenant・同typeだけ重複として成功にする。他tenant/typeとの衝突・処理失敗はNACK/再送へ。
- リレーは FOR UPDATE SKIP LOCKED で複数リクエスト間の同一行同時publishを排除する。publish確認 → PUBLISHED の順序。publish成功後のDB更新/commit失敗はROLLBACKしPENDINGを再送する。その際はpublish失敗回数を増やしてFAILEDにしない。
- 旧アプリ内consumerはPENDINGのみ取得し、複数プロセスの同時実行はサポートしない。新リレーと同時に運用しない。PUBLISHEDは旧flagに戻しても処理されない。

## 状態確認（既存認可されたオーナー接続で読み取り専用）

実データ本文/資格情報はログやIssueに出さない。以下は件数のみ。

```sql
SELECT status, count(*) FROM outbox GROUP BY status ORDER BY status;
SELECT count(*) AS published_not_completed
FROM outbox o
WHERE o.status = 'PUBLISHED'
AND NOT EXISTS (
    SELECT 1 FROM completed_domain_events c
    WHERE c.event_id::text = o.payload->>'eventId'
      AND c.tenant_id = o.tenant_id
      AND c.event_type = o.event_type
);
SELECT count(*) AS failed_not_completed
FROM outbox o
WHERE o.status = 'FAILED'
AND NOT EXISTS (
    SELECT 1 FROM completed_domain_events c
    WHERE c.event_id::text = o.payload->>'eventId'
      AND c.tenant_id = o.tenant_id
      AND c.event_type = o.event_type
);
```

PENDING: 未publishまたはpublish成功後DB rollbackの可能性。元の行・eventIdのまま正常リレーを実行。
PUBLISHED: Pub/Subへの送信確認済みであって業務完了ではない。上記未完了件数、subscription backlog、最古未ACK時間、ハンドラ処理、DLQを比較し、consumerがACKするまで維持。
FAILED: publish試行上限/未知イベント等。原因を個別調査して修正。既処理を再生成しない。
PROCESSED: 旧アプリ内処理でcommit済み。既存完了記録を保持。

DLQ: 元のイベントの所属tenant、event type、eventId、payload、元outbox行の一致、完了記録を確認。異常の原因を直してから承認された対象だけ元のeventId含むエンベロープで再配信。DLQ確認・再配信・更新操作は所有者承認後。旧イベントの無差別再生成、tenant変更、ACKによる廃棄は禁止。

## 切替 (#126の承認済み運用でのみ実施)

1. 旧APIの新規書き込みと旧スケジューラを止め、処理中 transaction の完了を確認。
2. 現在consumerとsubscriptionを維持し、PENDING/PUBLISHED/FAILED/DLQを原因ごとに解消する。PUBLISHED未完了またはDLQ未解消のままconsumer停止・subscription削除・DB切替をしない。
3. 承認された復元可能なdumpを取得し、outboxと完了記録を含む移行後の件数を突合。
4. 旧polling停止確認後、新リレー・consumerを起動し、合成テナントのTaskDefinitionDeletedでPUBLISHEDとcompleted行、単回業務更新、他tenant非影響、再送と失敗回復を確認。
5. 異常時は書き込みを止め、未処理eventを失わない状態で切替を中止。新consumer稼働中に旧アプリ内モードに戻さない。新環境の書き込みがある場合は盲目的なDB復元は禁止。

#121のCloud Tasks即時起動とScheduler fallbackは同一リレーのSKIP LOCKED契約を共有する。
#122のpushはOIDC等の認証と全属性検証を追加するが、業務処理・元行照合・予約は本ハンドラに集約。
本番・課金・権限・サービス停止は #113/#126 の明示承認ゲートに従う。
