# infra/terraform

housework の GCP リソース(Pub/Sub の土台と予算アラート)を管理する Terraform です。手作業の前準備は [doc/gcp-setup.md](../../doc/gcp-setup.md) を参照してください。

## 管理しているもの

| ファイル | 内容 | issue |
|---|---|---|
| `main.tf` | API の有効化(pubsub / iam / cloudresourcemanager / billingbudgets)、プロジェクト単位の予算アラート(50% / 90% / 100%) | #69 |
| `pubsub.tf` | topic、旧 pull 互換 subscription、DLQ、サービスアカウント、リソース単位 IAM。push 設定は #122/#124 | #70 |

state は GCS のバケットに置きます。このバケットだけは Terraform より前に手で作ります(`doc/gcp-setup.md` §4)。

## 初回の準備

1. 認証(ブラウザが開く)
   ```bash
   gcloud auth application-default login
   gcloud auth application-default set-quota-project <PROJECT_ID>
   ```
2. 設定ファイルを作る。どちらもコミットしない(`.gitignore` 済み)。
   ```bash
   cp terraform.tfvars.example terraform.tfvars      # project_id と billing_account を埋める
   cp backend.tfbackend.example backend.tfbackend    # bucket を埋める
   ```
   請求先アカウント ID は `gcloud billing projects describe <PROJECT_ID> --format="value(billingAccountName)"` の `billingAccounts/` より後ろです。
3. 初期化
   ```bash
   terraform init -backend-config=backend.tfbackend
   ```

## オフラインの検証（認証・課金・実データ不要）

Terraform 1.13.5（mock provider の plan 時 override を利用）で次を実行する。provider の初回取得にはネットワークが必要。実 GCP backend に接続せず、すべて synthetic 値と mock provider を用いる。project data source の API 有効化依存を計画時に確定するため、先頭のテストは mock provider で API service の仮状態だけを seed する（実 GCP の適用は行わない）。配信/IAM 契約の検証は plan のみ、保護対象 topic/subscription は test apply しない。

```bash
terraform fmt -check -recursive
terraform init -backend=false -lockfile=readonly
terraform validate
terraform test -filter=tests/pubsub.tftest.hcl
```

## #70 の移行境界

- この段階では既存の `domain-events`、`housework-backend`（pull 互換）、DLQ topic/subscription と、リソース単位 IAM を維持する。既存リソースがあれば state/実体の一致と現在の backlog を確認し、勝手に import・再作成・置換しない。
- #122/#124 で非公開 worker の endpoint、push 専用サービスアカウント、OIDC audience、worker の `roles/run.invoker` を設定する。Pub/Sub サービスエージェントには必要な OIDC トークン生成権限を push 専用 SA に限定して付与し、Cloud Run は ADC を使う。JSON キーの新規発行は不要。
- [既存 subscription の配信方法変更](https://docs.cloud.google.com/pubsub/docs/reference/rest/v1/projects.subscriptions/modifyPushConfig)は in-place 変更で backlog を引き継げる。#122/#124 は既存 subscription のアドレスを保ち、旧 pull 停止・PUBLISHED/backlog/DLQ 確認、認証付き push の準備、差分レビュー、承認済 staging の疎通・ロールバックの検証を経て切り替える。置換・削除が plan に含まれたら停止する。旧 pull 用 subscriber 権限は drain/rollback の確認前に削除しない。subscription の無期限設定はメッセージの無期限保持ではないため、#124 で滞留時間・保持期限を監視し、期限内に回復する。lifecycle は意図しない destroy/replace を拒否する追加の防護であり、構成からリソースを削除した場合の保証ではない。
- この基盤 PR の単独 apply は禁止。実 GCP plan は #69 の state と読み取り権限が確認され、#119 ADR と整合し、#124 の構成・費用・所有者承認が揃った段階で実施する。実 Pub/Sub 配信・DLQ 検証は #122/#124 の staging で行う。

公式資料: [認証付き push](https://docs.cloud.google.com/pubsub/docs/authenticate-push-subscriptions)、[DLQ 権限](https://docs.cloud.google.com/pubsub/docs/dead-letter-topics)。

## 変更の手順（実環境操作は所有者承認後のみ）

```bash
terraform fmt -check
terraform validate
terraform plan -out=plan.tfplan   # 差分を人間が確認する
# terraform apply plan.tfplan  # 所有者の明示承認後のみ
terraform plan                    # 「No changes」になることを確認する
```

## 公開リポジトリなのでコミットしないもの

`terraform.tfvars`、`backend.tfbackend`、`*.tfstate`、`*.tfplan`、`.terraform/`、サービスアカウントキー。`.terraform.lock.hcl` はコミットします(provider の版を固定するため)。

## 注意

- 予算アラートは通知だけで、使用や課金を止めません。
- 予算の通貨は請求先アカウントの通貨と一致させる必要があります(このプロジェクトは JPY)。
- 利用者の ADC で予算を扱うため、provider に `billing_project` と `user_project_override = true` を設定しています。
