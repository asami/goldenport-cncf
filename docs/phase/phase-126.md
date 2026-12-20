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

[設計案](../notes/component-data-integration-foundation-proposal.md)を設計入力とする。計画の背景は[設計経緯](../journal/2026/12/2026-12-19-component-data-integration-foundation.md)に記録した。[Phase 119](phase-119.md)のデータ供給を本Phaseへ移した。計画登録のみで、実装・Sessionは開始しない。既存Phaseの優先順位は変更しない。

## 共通リファレンスモデル SalesOrder

Cozy Phase 98、Toolchain Runner Phase 2（第3弾）、[Display v2設計案](../notes/display-model-v2-abstract-ui.md#salesorder)で同じ受注を使う。
受注番号 SO-001 と永続化した受注IDを区別する。明細1は単価1,200円で数量2、明細2は単価500円で数量1とする。
受注の観測済みrevisionを使い、認可した `changeLineQuantity` で明細1の数量を3に変更する。
明細番号は受注内で一意とし、明細の独立したCRUDを設けない。受注ID、明細番号、SKU、単価、明細2は維持する。

1. Entityを業務状態の正とし、Aggregateで数量1〜99を検査して受注全体を一度で確定する。確定した変更イベントから両Viewへの反映を追跡する。
2. `SalesOrderSummaryView` は受注ID・受注番号・明細数・合計、`SalesOrderDetailView` は受注ID・受注番号・合計と、明細番号・SKU・単価・数量・小計を持つ順序付き明細を返す。サーバー側で円単位の演算とオーバーフロー検査を行う。
3. 独立したQueryで明細数2、明細1の小計2,400円→3,600円、明細2の小計500円、合計2,900円→4,100円を確認する。DisplayとFlutterは業務金額を再計算しない。

P126-01で[設計案§9](../notes/component-data-integration-foundation-proposal.md)の論点9〜12をこの例で判断する。現行ABIで表現できる範囲、v2で先行実装する範囲、後続課題を分け、実装担当と対象版を明記する。P126-02では採択範囲の実装と検証結果をCozy P98-03へ渡す。Cozyは生成と型付き接続、CNCFは更新・イベント・投影・認可、Flutter Frameworkは描画と入力、Toolchain Runnerは実ブラウザーでの統合確認を担う。

第3弾はCommandからFlutterでの再参照までを必須とする。Documentは発行済み受注伝票、Data Productは受注明細単位の分析データとして説明する。両者の実装は第3弾の前提に含めず、Phase 126では引き続きP126-03〜06で検証する。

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
| P126-01 | 契約の確定 | 設計案§9の論点を確定し、共通基盤・Document・Data Productをdesign／specに定義する。SalesOrderでDisplayの採択範囲とCozy／simplemodeling-libとの分担を決める |
| P126-02 | 共通のデータ交換 | SimpleObjectスキーマを正準とし、Document、Data Product、Import／Export、OpenAPI、MCPの投影を共通スキーマから導出する。DisplayはP126-01で採択した範囲を対象とし、SalesOrderの一覧・詳細で検証する |
| P126-03 | Document | 集約からの自動導出、`preview`／`issue`／`read`／`reissue`、版の一致検査、発行処理で観測した参照値の埋め込み、発行済み文書データと発行イベントの同一トランザクションでの確定 |
| P126-04 | Data Product | Entity Kind・管理属性・構造・値型からの自動導出、cursor境界のSnapshot、永続イベント由来のChange Feed（tombstone、`resync-required`）。対象Entityの変更イベントの永続化ルールを自動生成し、ComponentごとのEventStoreのcursorを不透明なトークンで渡す。取り込みは`changes`のpullに限り、投影・版・取得条件・認可範囲ごとに再開できる |
| P126-05 | 認可・版・カタログ | `service-grant`と投影ごとの権限、行範囲、取得件数・処理時間の制限、CAR lintでの版の互換性検査、`meta.*`のカタログ。消費側の依存宣言とSAR組み立て時の検査、Component間の依存関係（Context Map）の参照 |
| P126-06 | 受入れと引渡し | Documentは発行→再出力→再発行、Data Productは全件取得→差分取得→削除→再同期、それぞれ権限拒否の例を通し、Phase 119と`textus-olap`へ引き渡す |

## Boundary

集計、キューブ、指標、ダッシュボード、帳票レイアウト、帳票エンジン、プリンター制御はCNCFの対象外とする。分析用ストアとファイル出力は消費側Componentが担う。投影は第2の業務ストアを作らない。発行済み文書データは発行の記録であり、業務状態の正ではない。専用CDC・履歴ストアは新設せず、Change Feedは既存の永続イベントとcursorから導出する。EventStoreはComponentごとに持つ。Integration Eventと、イベント受信ポリシーへのComponent境界の追加は本Phaseの対象外とし、別のPhase候補とする（設計案§7）。

## Relation to other phases

- [Phase 96](phase-96.md)：Displayと同じsemantic View、Cozy Phase 74の意味定義、版の考え方、PresentationContextを再利用する。Phase 96の契約を前提とし、値型・タイムゾーン・構造の共有と契約変更の要否をP126-01で決める（[Display ABI v2候補](../notes/display-model-abi-v2-candidates.md)）。
- [Phase 119](phase-119.md)：帳票生成と印刷は本PhaseのDocumentに依存する。
- [Phase 125](phase-125.md)：投影のDescriptorは言語非依存のComponent契約の一部として扱う。
- 永続イベントとcursor（[event cursor and delivery index](../spec/event-cursor-and-delivery-index.md)）：Change Feedの基盤。ComponentごとのEventStoreドメインとして使う構成と、既存データの移行をP126-01で検討する。

## Completion and resume

進捗と完了はchecklistを正本とする。全項目はOPEN、再開点はP126-01。
