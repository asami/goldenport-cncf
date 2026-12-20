# Phase 126 — Component Data Integration Foundation (Document / Data Product)

status=planned
planned_at=2026-12-19
execution_started=false
owner=CNCF
checklist=[Phase 126 checklist](phase-126-checklist.md)

## Goal

Componentを基本単位（BC≒Component）として、各Componentが業務データを消費側Componentへ公開する連携基盤を整備する。semantic Viewから、UI向けのDisplay（[Phase 96](phase-96.md)）と並ぶ2つの投影を作る。

- **Document**（OLTP）：帳票・印刷・送付向け。版を固定し、発行時に内容を確定する。
- **Data Product**（OLAP）：OLAP／BI向け。cursor境界のSnapshotとChange Feedを提供する。

Component開発者がほぼ何もしなくても、CMLとSimpleObjectのモデルから両方の投影が導出されることを目標とする。

[仮仕様journal](../journal/2026/12/2026-12-19-component-data-integration-foundation.md)を設計入力とする。[Phase 119](phase-119.md)のデータ供給を本Phaseへ移した。計画登録のみで、実装・Sessionは開始しない。既存Phaseの優先順位は変更しない。

## Scope and ownership

| 主体 | 責務 |
| --- | --- |
| CNCF | 共通のデータ交換契約（SimpleObjectスキーマ＋`Record`）、Document・Data ProductのOperation、自動導出、認可、版の検査、カタログ |
| Cozy／simplemodeling-lib | CML・SimpleObjectへの追加項目と生成。Phase 96と同じ手順で受け渡す |
| 帳票生成・印刷（[Phase 119](phase-119.md)） | 発行済みDocumentを入力とする帳票生成と印刷の接続 |
| 消費側Component（`textus-olap`等） | 取り込み、RDB／列指向DBへの格納（運用で選択）、スタースキーマ・履歴（SCD2）、集計、CSV等のexport |
| 業務・分析の専門家 | 帳票様式、業務固有の指標、ダッシュボード |

## Delivery groups

| Step | Work | Observable outcome |
| --- | --- | --- |
| P126-01 | 契約の確定 | 仮仕様§9の論点を確定し、共通基盤・Document・Data Productをdesign／specに定義する。Cozy／simplemodeling-libとの分担を決める |
| P126-02 | 共通のデータ交換 | SimpleObjectスキーマを正準とし、Document、Data Product、Import／Export、OpenAPI、MCPが同じスキーマ投影を使う。DisplayはP126-01で採択した範囲を対象とする |
| P126-03 | Document | 集約からの自動導出、`preview`／`issue`／`read`／`reissue`、版の一致検査、発行時点の参照値の埋め込み、発行済み文書データと発行イベントの同一トランザクションでの確定 |
| P126-04 | Data Product | Entity Kind・管理属性・構造・値型からの自動導出、cursor境界のSnapshot、永続イベント由来のChange Feed（tombstone、`resync-required`）。対象Entityの変更イベントの永続化ルールを自動生成し、ComponentごとのEventStoreのcursorを不透明なトークンで渡す。取り込みは`changes`のpullに限る |
| P126-05 | 認可・版・カタログ | `service-grant`と投影ごとの権限、行範囲、版の自動判定とCAR lint、`meta.*`のカタログ。消費側の依存宣言とSAR組み立て時の検査、Component間の依存関係（Context Map）の参照 |
| P126-06 | 受入れと引渡し | Documentは発行→再出力→再発行、Data Productは全件取得→差分取得→削除→再同期、それぞれ権限拒否の例を通し、Phase 119と`textus-olap`へ引き渡す |

## Boundary

集計、キューブ、指標、ダッシュボード、帳票レイアウト、帳票エンジン、プリンター制御はCNCFの対象外とする。CNCF本体は物理的な格納先とファイル形式を持たない。投影は第2の業務ストアを作らない。発行済み文書データは発行の記録であり、業務状態の正ではない。専用CDC・履歴ストアは新設せず、Change Feedは既存の永続イベントとcursorから導出する。EventStoreはComponentごとに持つ。Integration Eventと、イベント受信ポリシーへのComponent境界の追加は本Phaseの対象外とし、別のPhase候補とする（仮仕様§7）。

## Relation to other phases

- [Phase 96](phase-96.md)：Displayと同じsemantic View、Cozy Phase 74の意味定義、版の考え方、PresentationContextを再利用する。Displayの契約を変えるか（P126-02との関係、値型、タイムゾーン、構造の共有）はP126-01で決める（[Display ABI v2候補](../notes/display-model-abi-v2-candidates.md)）。
- [Phase 119](phase-119.md)：帳票生成と印刷は本PhaseのDocumentに依存する。
- [Phase 125](phase-125.md)：投影のDescriptorは言語非依存のComponent契約の一部として扱う。
- 永続イベントとcursor（[event cursor and delivery index](../spec/event-cursor-and-delivery-index.md)）：Change Feedの基盤。ComponentごとのEventStoreドメインとして利用する。

## Completion and resume

進捗と完了はchecklistを正本とする。全項目はOPEN、再開点はP126-01。
