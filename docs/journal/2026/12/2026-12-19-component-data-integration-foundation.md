# Componentデータ連携基盤の設計経緯

Date: 2026-12-19

[Phase 126](../../../phase/phase-126.md)の計画の背景を記録する。契約の候補と未決事項は[設計案](../../../notes/component-data-integration-foundation-proposal.md)を参照する。

## 帳票と分析で異なるデータ時点

Phase 119では、帳票・印刷・分析に渡す構造化データを共通のデータ供給として検討していた。業務帳票では発行した時点の内容を再出力できる必要がある。分析では全件取得と差分取得を連続させ、消費側で履歴や集計を管理する必要がある。この違いから、semantic Viewを共有するDocumentとData Productの二つの投影を設計対象とした。Phase 119はDocumentを使う帳票生成と印刷の接続を担う。投影の導出に必要な意味情報はCMLとSimpleObjectに置き、分析用の物理配置やファイル出力は消費側Componentが担う。

## Component間連携とトランザクション

同じSubsystem内の既定のEventBus受信は同期・同一トランザクションで実行される。分析の取り込みが提供側の処理に入ることを避けるため、永続イベントを元にした公開Operationから消費側がpullする案を選んだ。永続イベントの連番をComponent内に閉じ、Component間の依存は公開契約の版とともに消費側で宣言する方針とした。業務上の反応を伝えるIntegration Eventとイベント受信ポリシーへのComponent境界の追加は、別の設計課題として残した。
