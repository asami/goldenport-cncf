# Componentデータ連携基盤（Document／Data Product）の設計案

Date: 2026-12-19
状態：Phase 126 の契約設計に向けた検討案。Operation のシグネチャ、導出規則、公開の既定値は P126-01 で確定する。
関連: [Phase 126](../phase/phase-126.md)、[Phase 119](../phase/phase-119.md)、
[Display Model runtime](../design/display-model-runtime.md)、
[Aggregate/View境界](../design/aggregate-view-semantic-boundary.md)、
[データ供給・帳票・印刷の仮仕様](../journal/2026/11/2026-11-02-data-report-print-provisional-contracts.md)、
[Entity Kind](entity-kind-and-working-set-policy.md)、
[SimpleEntity管理属性](../spec/simpleentity-storage-shape-policy.md)、
[設計経緯](../journal/2026/12/2026-12-19-component-data-integration-foundation.md)

## 1. 方針

- Componentを基本単位とし、境界づけられたコンテキスト（BC）≒Componentとして扱う。
- データ交換の枠組みとデータ形式をCNCFで統一する。Component間の連携、帳票・印刷、OLAPへの供給、Import／Exportは、同じスキーマ表現を使う。
- 必要な意味情報は、CML、SimpleObject（simplemodeling-lib）と関連機能に追加する。
- **Component開発者がほぼ何もしなくても、帳票・印刷とOLAPの連携基盤が整うこと**を目標にする。宣言がなければモデルから既定値を導出し、宣言は既定値を上書きするときだけに使う。
- 物理的な格納先（RDB／列指向DB）とファイル形式（CSV等）のexportは消費側Componentの責務とする。実際にDBへ格納するかは運用で選ぶ。

## 2. 全体構成

Entityを唯一の正とし、Aggregateを書込み境界、semantic View（型つきの`V`）を読取りの源とする（[AV-01](../design/aggregate-view-semantic-boundary.md)）。semantic Viewから用途別に3つの投影を作る。

| 投影 | 用途 | 整合性・時点 | 状態 |
| --- | --- | --- | --- |
| Display | UI。対話的な表示と操作 | 現在の状態、Entity revisionとsnapshot | Phase 96で実装済み |
| **Document** | 帳票・印刷・送付・EDI（OLTP） | 版を固定した強い整合。発行時に確定し変更不可 | 本案・Phase 126 |
| **Data Product** | OLAP／BIへの供給 | cursor境界のSnapshotとChange Feed、結果整合 | 本案・Phase 126 |

いずれの投影も第2の業務ストアを作らない（Documentの発行済み文書データは発行の記録であり、業務状態の正ではない）。

| 層 | 内容 | Component開発者の作業 |
| --- | --- | --- |
| 共通 | SimpleObjectスキーマ＋`Record`、CMLからの自動導出、認可、版、カタログ | なし |
| Document | 発行・取得・再出力の契約 | なし（必要に応じてCMLで上書き） |
| Data Product | Descriptor・Snapshot・Change Feedの契約 | なし（必要に応じてCMLで上書き） |
| 消費側Component | 帳票生成・印刷（Phase 119）、`textus-olap`、外部BI | 有効化と運用の設定 |

## 3. 共通基盤

- スキーマはSimpleObjectのスキーマを正準とし、CMLから生成する。Document、Data Product、Import／Export、OpenAPI、MCPは同じスキーマから投影する。Displayと共通化する範囲はP126-01で確定する。
- 値の型を保つ。金額は`decimal`＋通貨コード、数量は数値＋単位、日時はタイムゾーンつきinstant、コードはコード体系つきとする。ロケール整形した文字列は流さない。整形はPresentationContext（ロケール・タイムゾーン）を渡して消費側で行う。
- CNCFは`Record`とスキーマによる交換契約、認可、Job／Blobによる受け渡しを担う。提供側の発行記録と永続イベントは提供側が管理し、分析結果の物理的な格納先と出力形式は消費側が選ぶ。
- 投影ごとの公開は、Displayと同じくComponent単位の明示的なserviceとOperationで行う。消費側Componentは`service-grant:{consumer}:{producer}`と利用するOperationに対応する権限を必要とする。提供側は取得ごとに認可を評価し、主体・組織に応じた行範囲と、取得件数・処理時間の上限を適用する。
- 版：スキーマ、定義、生成元、Entity revision、（Documentの）発行版、（Data Productの）cursorを独立に扱う。互換性を保つ変更はminor、削除・型変更・意味変更・粒度変更はmajorとする案を検討する。CAR lintで検査できる変更と、意味・粒度のように宣言やレビューが必要な変更の扱いをP126-01で定義する。
- 消費側の依存宣言：消費側Componentは、利用する提供側Component・投影（Document種別／Data Product）・majorの版をCAR descriptorに宣言する。SAR組み立て時に、宣言した版を提供側が公開しているかを検査する。提供側のmajor変更で影響を受ける消費側を検出し、旧majorを並行提供する期間を決める根拠とする。提供側のカタログと合わせて、Component間の依存関係（Context Map）を`meta.*`で参照できるようにする。
- EventStoreはComponentごとに持つ。永続イベントの連番とcursorはComponent単位とし、他Componentのイベント量や連番が消費側に見えないようにする。現行の`cncf.event-cursor.v1`はEventStoreドメインに1本のcursorを持つため、Componentを1つのEventStoreドメインとして宣言する構成を検討する。
- 配置に依存しない契約：Document・Data ProductのOperationは、同じSubsystem内からも別Subsystemからも同じ契約で利用する。初期の受入れは同じSAR内で行う。別Subsystemからの利用は後続の受入れ課題とする。
- CML側の意味定義はCozy Phase 74の出力先非依存の定義を再利用する。項目の並び・ラベル・一覧と詳細の構造をDisplayとDocumentで共有できるかは、論点9〜12として検討する。

## 4. Document（OLTP）

### 4.1 単位と導出

- 1文書は集約ルート1件とその構成要素とする（例：受注＋受注明細）。CMLのcompositionから見出しと明細の構造を導出する。
- associationで参照するマスター（顧客名、住所など）は、発行処理で観測した値を文書データに埋め込む。参照先Componentの公開Operation／Viewから取得する。集約の版検査と参照値の取得時点を区別し、参照先ごとの観測時点と、発行が保証する範囲をP126-01で定義する。
- 参照先Componentから値を取得できない場合、`issue`は失敗させ、古い値や欠けた値で発行しない。このため参照先が停止している間は発行できない。`preview`は取得できなかった項目を明示して返してよい。
- 文書の種類（請求書、納品書など）は、同じ集約に対して複数定義できる。既定では集約ルートごとに1種類を導出し、CMLの宣言で追加・上書きする。

### 4.2 Operation

```
document.preview(kind, entityId)                 -> DocumentData（未確定。発行しない）
document.issue(kind, entityId, observedRevision) -> IssuedDocument(documentId, issueVersion, entityRevision, issuedAt, data)
document.read(documentId)                        -> IssuedDocument
document.reissue(documentId, reason)             -> IssuedDocument（新しい発行版。元の発行へ関連付ける）
```

- `issue`は、`observedRevision`がEntityの現在の版と一致するときだけ成功する。食い違えば拒否する。
- `issue`は所有Componentの業務操作であり、UnitOfWork内で発行済み文書データの記録と発行イベントを同じトランザクションで確定する。
- 発行済み文書データは変更しない。保存済みの発行版からの再出力（再印刷）と、最新データからの再発行を区別する。
- `preview`は確定しない。帳票の試し出しや画面確認に使い、印刷・送付の入力にはしない。

### 4.3 消費側との関係

- 帳票生成（Phase 119 P119-03）は`IssuedDocument`を入力とし、`documentId`・`issueVersion`をデータ時点として生成物に記録する。
- 印刷（P119-04）は生成物を入力とし、再印刷は同じ発行版の再出力として扱う。
- 物理レイアウトは帳票エンジンが持つ。Logical UIの定義はテンプレート作成のヒントにとどめる。

### 4.4 CML／SimpleObjectに追加する項目（Document）

| 項目 | 用途 |
| --- | --- |
| `document.kind` | 文書の種類の追加・名前付け |
| `document.publish` | 文書として公開する／しない |
| 参照の埋め込み範囲 | 発行時点で埋め込む参照先の項目 |
| `retention` | 発行済み文書データの保管期間 |
| `sensitivity` | 既定で除外、または秘匿 |

## 5. Data Product（OLAP）

### 5.1 Entity Kindからの既定導出

既定値の候補を示す。公開設定は提供側のカタログとOperationの有効化に関わり、消費側の取得には§3の認可を適用する。

| entityKind | Data Productの種類 | 公開の既定値案 |
| --- | --- | --- |
| `master` | dimension | 公開 |
| `actor` | dimension | 公開（個人情報の項目は既定で除外） |
| `workflow` | 累積スナップショットfact（状態と状態遷移時刻） | 公開 |
| `document`／`asset` | dimension（メタデータのみ、本文・payloadは除外） | 非公開 |
| `system` | なし | 非公開 |
| 永続Domain Event | 取引・出来事fact（append-only） | 公開 |

### 5.2 管理属性と構造からの既定導出

| モデルの要素 | 導出結果 |
| --- | --- |
| `id` | key |
| `tenantId`／`organizationId` | 行範囲の認可、組織dimensionへの参照 |
| `createdAt`／`updatedAt` | `recordedAt` |
| `deletedAt`／`aliveness` | Change Feedのtombstone |
| `ownerId` | 担当者dimensionへの参照 |
| association | dimension-ref（参照先Componentのproduct） |
| composition | 子の粒度のfact（例：受注明細）。親のキーを持つ |
| embedded value object | 項目として平坦化する |
| state machineの状態 | 状態dimension、状態遷移時刻の項目 |
| Money／Quantity等の値型 | measure |
| その他の項目 | attribute |

### 5.3 CML／SimpleObjectに追加する項目（Data Product）

宣言は省略可能で、§5.1／5.2の既定値を上書きする。

| 項目 | 用途 |
| --- | --- |
| `analytics.publish` | 公開する／しない |
| `measure` と加算性（`additive`／`semi-additive`／`non-additive`） | 集計方法の決定（残高は期間で合計しないなど） |
| `unit`／`currency` | 単位・通貨の明示 |
| `occurredAt` の指定 | 業務上の発生時刻の項目 |
| `validFrom`／`validTo` | 有効期間を持つマスター |
| `dimension-ref` の時点（発生時点／現在） | 「発生時点の所属で集計」を可能にする |
| `sensitivity`（`pii`／`confidential`） | 既定で除外、または秘匿 |
| `history`（`current-only`／`append-only`／`versioned`） | 履歴の持ち方 |

### 5.4 Descriptor

`id`（`{component}.{product}`）、`version`、`kind`、`grain`、`key`、`fields`（型・意味役割・単位）、`time`、`history`、`consistency`、`freshness`、`retention`、`access` を持つ。§5.1〜5.3から自動生成し、CAR descriptorに含め、`meta.*` のカタログに出す。

### 5.5 Snapshot

```
dataproduct.snapshot(product, version, fields?, filter?, asOf?, pageSize, pageToken?)
  -> SnapshotPage(records, schemaVersion, boundaryCursor, nextPageToken?, complete)
```

- 最初のページで`boundaryCursor`を確定し、後続ページにも同じ境界を適用する。完了したSnapshotから、同じ対象範囲のChange Feedへ欠落なく接続できることを受入れ条件とする。境界を維持できない取得は拒否する。
- `filter`で権限や行範囲を広げることはできない。
- `asOf`は`history = versioned`のProductだけが受け付ける。それ以外は明示的に拒否する。

### 5.6 Change Feed

```
dataproduct.changes(product, version, fields?, filter?, fromCursor, limit)
  -> ChangePage(changes, nextCursor, upToDate)
Change = (op: upsert|delete, key, record?, changeId, occurredAt?, recordedAt)
```

- cursorは提供側Componentの永続イベント列（ComponentごとのEventStoreの`EventCursorRecordV1`の系列）に基づく。消費側へは不透明なトークンとして渡し、内部の連番を契約にしない。
- Data Productとして公開したEntityの変更イベント（作成・更新・削除・状態遷移）は、宣言がなくても自動で永続化する。`EventPersistencePolicy`は明示ルールのない種類を一時的（transient）に扱うため、Data Productの導出時に対象イベント種類のPersistルールを自動生成する。Documentの発行イベントも同様に永続化する。
- 消費側は`changes` Operationによるpullで取り込む。EventBusの購読では取り込まない。同じSubsystem内のEventBus受信の既定は同期・同一トランザクション（`EventReceptionExecutionPolicy.SameSubsystemDefault`）であり、取り込みが提供側のトランザクションに入ってしまうため。
- 状態ベースの変更レコードで、Integration Eventとは別の型とする。
- 配送は少なくとも1回。再取得でも安定した不透明な`changeId`を使い、消費側は同じ変更を冪等に適用する。
- SnapshotのページトークンとChange Feedのcursorは、投影・版・取得条件・認可範囲に結び付ける。取得のたびに認可を評価し、適用範囲の異なるトークンは拒否する。
- 対象外のイベントを走査した後も、次の取得を再開できる位置を`nextCursor`で返す。
- 保持期間を過ぎたcursorは`resync-required`で拒否し、消費側はSnapshotから取り直す。

### 5.7 `textus-olap`（消費側Component）

- 同じSAR／Subsystem内で宣言し認可されたData Productを`changes`のpullで取り込む。`textus-olap`は提供側Component・Data Product・版・取得条件・認可範囲ごとにチェックポイントを保持し、対象範囲の変更を適用した後に進める。
- 履歴を再構築できるdimensionのChange FeedからSCD2（属性の変更履歴を残す方式）を組み立てる。factの発生時点に対応するdimensionの版を選ぶために必要な時点と履歴をP126-01で確認する。
- RDBまたは列指向DBへの格納は`textus-olap`の責務とし、格納先の選択と実装は`textus-olap`内に閉じる。
- 実際にDBへ格納するかは運用の設定で選ぶ。Component開発者もCNCF本体もこの選択に関与しない。
  - 格納しない：Data ProductのSnapshot／Change Feedをその都度読み、export（CSV等）や小規模な集計に使う。
  - RDBへ格納：既存のSQL DataStore等へスタースキーマとして格納する。
  - 列指向DBへ格納：大量データ向けに列指向DBへ格納する。
- どの構成でも、Data Productの契約と消費側のチェックポイント（cursor）は共通とする。格納の有無で集計の意味が変わらないようにする。
- CSV等の交換データのexportも`textus-olap`が提供する。既存のRecordExportProvider等を内部で使うかは`textus-olap`が決める。
- 集計API：groupBy、count／sum／avg／min／max、時間粒度（日・月・四半期・年）、フィルタを提供する。加算性の宣言に反する集計は拒否する。
- 鮮度（どのcursorまで取り込んだか）を結果に付ける。

## 6. 対象外

- 集計、キューブ、指標、ダッシュボード（`textus-olap`、専門家）
- 帳票レイアウト、帳票エンジン、プリンター制御（Phase 119の接続先）
- 提供側Componentに集計クエリを持たせること
- 専用CDC・履歴ストアの新設（Change Feedは既存の永続イベントとcursorから導出する）

## 7. メッシュ構成との関係

Component（≒BC）同士を公開契約で網状に連携させる構成のうち、本案はデータの投影（Document、Data Product）を担う。次の2つは本案の範囲外とし、別のPhase候補とする。

| 項目 | 内容 | 本案との関係 |
| --- | --- | --- |
| Integration Event | 「受注確定→在庫引当」のような業務上の反応のための公開イベント。内部のDomain Eventとは別の型とし、スキーマと版を持つ | Change Feedは状態の複製であり、業務上の反応には使わない |
| 受信ポリシーのComponent境界 | `EventOriginBoundary`に同一Component／同一Subsystem内の別Component／外部Subsystemの区別を加え、別Componentからの受信は既定を非同期・新しいトランザクションにする | 本案は取り込みをpullに限るため、この変更に依存しない |

公開Operation（型付きComponent API）、`service-grant`、Component単位のDataStoreは既存の仕組みをそのまま使う。

## 8. Phase 119との関係

| Phase 119 | 扱い |
| --- | --- |
| P119-02 データ供給 | Phase 126へ移す。業務帳票の入力はDocument、OLAP／BI向けはData Product |
| P119-03 帳票生成 | `IssuedDocument`を入力とし、発行版をデータ時点として記録する |
| P119-04 印刷 | 変更なし。再印刷は同じ発行版の再出力 |

Phase 119は帳票生成と印刷の接続に絞り、Phase 126のDocumentに依存する。分析用の帳票（集計表など）は`textus-olap`の出力とし、印刷が必要ならP119-04へ生成済み文書として渡す。

## 9. 確定したい論点

[Phase 126](../phase/phase-126.md)の受注 SO-001 を共通例とする。[Display](display-model-v2-abstract-ui.md#salesorder)は現在の一覧・詳細を再照会し、Documentは発行時の受注と明細を保持し、Data Productは明細単位の差分を提供する。受注IDと明細番号を対応付け、同じ数量変更に対して各投影がどの時点の金額を示すかを確認する。

1. Data Productの既定公開範囲（master／actor／workflow／Domain Eventを公開、document／asset／systemを非公開）
2. 値の型から何をmeasureとみなすか（Money／Quantityのみ、または数値全般）
3. 発行済み文書データの保存方式と保管期間（DataStoreの記録、Blob、保管期間の既定）
4. Documentの既定導出（集約ルートごとに1種類でよいか）
5. CML／SimpleObjectへの追加項目をどのリポジトリのどのPhaseで進めるか（Cozy、simplemodeling-libとの分担）
6. `textus-olap`のリポジトリと、最初に対応する運用構成（格納しない／RDB／列指向DB）とexport形式
7. ComponentごとのEventStoreへの移行方法（現在Subsystemで共有しているEventStoreとcursorの分割、既存イベントの扱い）
8. 旧majorの並行提供期間の既定と、消費側の依存宣言がない場合の扱い
9. Displayと共通化する範囲を決める。現行契約で共有できる要素、Display ABI v2で扱う要素、P126-02の対象から外す要素を整理する（[Display ABI v2候補](display-model-abi-v2-candidates.md)、[Display Model v2の設計案](display-model-v2-abstract-ui.md)）
10. Displayの値型とPresentationContext。金額・数量・日付・コード・参照の値型と、タイムゾーンをDisplayに追加するか（DV2-02、DV2-03）
11. DisplayとDocumentの構造の共有。Displayに繰り返し群（明細）がないため、共通の構造モデルをどの層に置くか（DV2-06）
12. Displayの版と導出の方針。完全一致の版規則とアプリによる明示binding登録を、Phase 126のminor／major規則と自動導出に揃えるか（DV2-08、§3）
13. Entity更新と変更イベントを一体で確定できる経路、SnapshotとChange Feedの境界を揃える方法、永続イベントから変更時点の投影を復元するために必要な事実と保持期間。対象外のイベント、行範囲への加入・離脱、期限切れ、再取得後の重複も確認する。
14. Document発行時の集約の版検査、Componentをまたぐ参照値の観測時点、発行データと発行イベントを原子的に保存できる経路。
15. 提供側の件数・処理時間の上限、上限に達した取得の再開方法、認可範囲が変わったときのトークンと再同期の扱い。
