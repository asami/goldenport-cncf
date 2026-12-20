# Display Model v2: UI向け抽象モデルの設計

Document role: Display Model ABI v2の設計候補（非規範）。
Status: Proposed（2026-12-19）。採択まではv1の契約（[Display Model runtime](../design/display-model-runtime.md)、
[Logical UI generated ABI](../spec/logical-ui-generated-abi.md)）が正。
関連: [Display ABI v2候補](display-model-abi-v2-candidates.md)、[Textus Widget](../spec/textus-widget.md)、
[Aggregate/View境界](../design/aggregate-view-semantic-boundary.md)、[Phase 126](../phase/phase-126.md)、
[Componentデータ連携基盤の設計案](component-data-integration-foundation-proposal.md)

## 1. 目的

DisplayをCNCFのUI向け抽象モデルの唯一の正とする。典型的なUIである次の4つを、UI技術に依存しない形で
表示と入力の両方について定義する。

| 典型 | 本設計での名前 |
| --- | --- |
| List／field（行ごとに項目を並べる一覧） | Collection画面、layout `list` |
| grid（表形式の一覧） | Collection画面、layout `grid` |
| card（カード形式の一覧） | Collection画面、layout `card` |
| プロパティシート（1件の項目一覧） | Record画面（表示・編集・新規） |

CNCF自身のWeb UI（textus widget）、外部のSPA（Editing Studioなど）、Documentのプレビューは、
いずれもDisplayを描画する側（renderer）とする。

## 2. v1の評価と変更の理由

v1は所有境界（Entityが正、Displayは第2のストアを持たない）、型つき`V`の投影、inertなAction、
静的admissionと実行時検証の分離が適切であり、これらは維持する。一方で次の不足がある。

| 不足 | v1の現状 |
| --- | --- |
| grid／cardの区別 | `ListDefinition`は1種類で、表示形式のヒントがない |
| 一覧の検索・並び替え・ページング | `display.query`は空のQueryを渡す。`Browser[V]`にはQueryと件数の取得口があるが、一律にすべての検索条件やページング方式を扱えるわけではない |
| 入力の抽象化 | 入力はDetailのみ。入力の記述はMutation descriptorの`web`ブロック（`controlType`等）で、表示定義と別の場所にある |
| 一覧での入力・明細 | 繰り返し群がなく、明細の表示も編集もできない |
| 値の型 | Text／Number／Boolean／Timestamp／Missingのみ |
| 多言語化 | ラベルは固定文字列で、モデルと定義の完全一致を検査する |
| Web UIとの関係 | Web UIは`ResolvedWebSchema`からtextus widgetを直接描画し、Displayを経由しない |
| 汎用性 | `semanticContract`が特定アプリのコミットとシナリオを定数で持つ |

## 3. 設計原則

1. **UI技術に依存しない**: 定義とモデルは意味だけを持つ。HTMLの要素名、CSS、widget名、ピクセル値を持たない。
   layoutや入力部品の指定は「ヒント」とし、rendererが解釈できなければ既定の形で描画する。
2. **Displayが唯一のUI抽象層**: 一覧・詳細・入力の構造はDisplay定義だけが持つ。Web固有の情報（UX profile、theme、
   HTMLテンプレート）はrendererの設定に置く。
3. **スキーマから導出し、宣言で上書き**: 既定のDisplay定義はCML／SimpleObjectスキーマから導出する。
   CML（Cozy）と`WebDescriptor`相当の宣言は既定値の上書きに限る。アプリの型つきconverterはさらに上書きとして残す。
4. **v1の不変条件を維持**: Entityが正、Aggregateが書込み境界、型つき`V`を消去しない、Actionは権限にならない、
   更新は`WriteIfChanged + ObservedRequired`、Entity revision／query snapshot／定義の版／来歴を独立に扱う。
5. **表示と入力は同じ定義**: 1つの項目定義が、表示モードと入力モードの両方の情報を持つ。
   項目の公開可否はサーバー側で決める。秘匿値は画面モデルやプレビューの出力に含めない。

## 4. 層構成

```text
CML / SimpleObject schema（項目・型・多重度・composition・コード体系）
  │ 導出（宣言で上書き）
  ▼
Display定義（静的、admission済み）  … Screen・Field・Action・QuerySpec・InputSpec
  │ 実行時：Browser[V] → 型つき投影（既定binding または アプリconverter）
  ▼
Displayインスタンス（実行時モデル、ワイヤー cncf.display-model.v2）
  │
  ├─ textus renderer（CNCF Web UI）
  ├─ 外部クライアント（SPA、Editing Studio）
  └─ Documentプレビュー（Phase 126）
```

入力はDisplayインスタンスの入力モードから送られ、既存のDisplayMutation（canonical mutation bridge）と
Business Operationで実行する。Displayは書込みの経路を新設しない。

## 5. 静的モデル（定義）

### 5.1 Screen

```text
Definition
  abi: cncf.logical-ui-generated.v2
  semanticContract: { schema, version }          … driverとシナリオは持たない
  provenance: { producerId, sourceId, revision, driver? }
  screenId, definitionRevision, resourceType, viewBindingId
  screen: CollectionScreen | RecordScreen

CollectionScreen
  title: Label
  layout: LayoutHint                              … list | grid | card（既定 list）
  fields: Vector[FieldDefinition]                 … 列／行内項目／カードのスロット
  query: QuerySpec
  selection: none | single | multiple             … 複数選択はbulk Action用
  rowTarget: Option[ScreenRef]                    … 行から開くRecord画面
  actions, rowActions, selectionActions: Vector[ActionDefinition]
  input: Option[CollectionInputSpec]              … 一覧での入力（6.3）

RecordScreen
  title: Label
  modes: Set[view | edit | create]                … 同じ定義で表示と入力を兼ねる
  sections: Vector[SectionDefinition]
  actions: Vector[ActionDefinition]

SectionDefinition
  id, title: Option[Label]
  layout: LayoutHint                              … properties（既定）| columns(n)
  members: Vector[FieldDefinition | GroupDefinition]

GroupDefinition                                   … 繰り返し群（明細）
  id, title: Option[Label]
  source: composition path（CMLのcomposition）
  layout: list | grid（既定 grid）
  fields: Vector[FieldDefinition]
  input: Option[CollectionInputSpec]
```

v1の`ListDefinition`は`CollectionScreen(layout = list)`、`DetailDefinition`は`RecordScreen(modes = {view})`に
構造を機械的に対応づけられる。v1の固定文言をLabelへ移す際のキー生成と、bindingの対応は変換時に定義する。

### 5.2 Layout hint

| hint | 意味 | 必要なスロット | 描画できない場合 |
| --- | --- | --- | --- |
| `list` | 行ごとに項目を縦または横に並べる | なし | — |
| `grid` | 列見出しを持つ表 | なし（列はfields） | `list` |
| `card` | 1件を1枚のカードで表す | `title`が必須。`subtitle`、`image`、`status`、`summary`は任意 | `list` |
| `properties` | ラベルと値の組（プロパティシート） | なし | — |
| `columns(n)` | プロパティをn列に並べる | なし | `properties` |

カードの各スロットは`PresentationRole`で指定する。gridの列の配置（右寄せ等）は値の型から導出し、
幅は相対的な重み`weight`（任意）だけを持つ。

### 5.3 Field

```text
FieldDefinition
  id
  label: Label
  role: PresentationRole        … content | title | subtitle | description | status | image | summary
  value: ValueSpec              … 値の型（5.4）と bindingId
  visibility: always | view-only | input-only | hidden
  sortable: Boolean             … Collectionのみ
  filter: Option[FilterSpec]    … Collectionのみ（5.6）
  input: Option[InputSpec]      … 入力モードでの扱い（6.1）
  weight: Option[Int]           … grid／columnsでの相対幅
```

`Label`はキーと既定文言の組 `{ key, default }`とする。実行時にPresentationContextのlocaleで解決し、
モデルには解決済みの文言を載せる。v1のような「モデルの文言と定義の文言の完全一致」の検査はやめ、
モデルの文言は定義から生成する（アプリは文言を作らない）。

### 5.4 値の型

| kind | ワイヤー表現 | 導出元（スキーマ） |
| --- | --- | --- |
| `text` | string | string系 |
| `number` | decimal文字列、任意で`scale` | int／long／decimal |
| `boolean` | boolean | boolean |
| `date` | ISO-8601 日付 | date |
| `time` | ISO-8601 時刻 | time |
| `timestamp` | ISO-8601 instant（UTC） | datetime／timestamp |
| `money` | `{ amount: decimal, currency: ISO-4217 }` | Money |
| `quantity` | `{ value: decimal, unit }` | Quantity |
| `code` | `{ system, code, label }` | 列挙・コード体系 |
| `reference` | `{ resourceType, entityId, label }` | 他Entityへの参照 |
| `media` | `{ blobRef, mediaType, alt? }` | Blob／画像 |
| `list(kind)` | 配列 | 多重度 0..* ／ 1..* |
| `missing` | 値なしの明示 | 任意項目の欠落 |

ロケールに依存する整形（桁区切り、日付の書式、通貨記号）は行わない。rendererがPresentationContextの
locale／timezoneで整形する。`code`と`reference`の`label`は、表示用の名前を所有側が解決した値とする。

### 5.5 Action

```text
ActionDefinition
  id, label: Label
  kind: navigate(ScreenRef) | mutation(create | update | delete) | operation(bindingId)
  scope: screen | row | selection | record | group-row
  confirm: Option[Label]        … 確認文言（危険な操作）
```

Actionはv1と同じくinertで、実行時の`availability`（hidden／disabled／enabled）と任意の`reason: Label`を
モデルが持つ。表示されたActionは権限にならず、実行時に通常のOperation認可を通る。

### 5.6 Query spec（Collection）

```text
QuerySpec
  defaultSort: Vector[SortKey]
  pageSize: Int（既定はruntimeの既定値）
  paging: offset | continuation（continuation対応の読取り契約がある場合のみ）
  totalCount: never | optional | always
  search: Option[full-text]     … Browserが対応する場合のみ

FilterSpec（Field単位）
  operators: Vector[eq | ne | lt | le | gt | ge | between | in | contains | prefix | isNull]
  input: InputSpec              … 検索欄の入力部品
```

実行時の要求は宣言済みのFieldと演算子だけを受け付け、`Query`の`where`／`sort`／`limit`／`offset`／
`includeTotal`へ変換して`Browser[V].query_with_context`に渡す。件数は`totalCountCapability`が対応し、
かつ`totalCount`が許すときだけ、同じ検索条件と行範囲を対象に`count_with_context`で取得する。
宣言のない項目や、Browserが扱えない検索・並び替えは拒否する。行範囲はBrowserと認可の側で適用する。
既存の`Browser[V].query_with_context`の戻り値は行のVectorなので、透過的に利用できる設計はoffset方式までとする。
offset方式は安定した並び順を使う。件数を取得しない場合は、認可を適用した結果の追加1件で`hasNext`を決める。
continuation方式には、トークンの発行・再開と検索条件・行範囲への束縛を扱う読取り契約が必要となる。

## 6. 入力モデル

### 6.1 InputSpec（項目の入力）

v1のMutation descriptorの`web`ブロックを、UI技術に依存しない形に置き換える。

```text
InputSpec
  editability: editable | read-only | system   … modeごとに指定可（create時のみ編集可、など）
  required: Boolean                            … 多重度から導出
  default: Option[Value]
  constraints: { min, max, step, minLength, maxLength, pattern, scale }
  choices: Option[ChoiceSource]                … static(code一覧) | reference(resourceType, 検索Operation)
  editor: Option[EditorHint]                   … text | multiline | secret | toggle | select | radio | date | datetime | reference-picker | media-upload
  placeholder, help: Option[Label]
```

`editor`は値の型から導出する（boolean→toggle、code→select、reference→reference-picker、
media→media-upload、長い文字列→multiline、秘匿属性→secret）。HTMLの`input type`への対応はtextus rendererが持つ。
`constraints`はクライアント側の事前検査のヒントであり、正の検証はサーバー側（ドメインの制約、
`validateDomain`、Aggregateの不変条件）が行う。

### 6.2 プロパティシートの入力（Record画面）

| mode | 対応する実行 | 前提 |
| --- | --- | --- |
| `view` | `display.read` | — |
| `edit` | DisplayMutation `update` | 観測したEntity revisionを必須とする（v1と同じ`WriteIfChanged + ObservedRequired`） |
| `create` | DisplayMutation `create` | `default`を初期値にする |

入力値の位置は`FieldLocator(sectionId, fieldId)`に加え、繰り返し群では
`GroupLocator(groupId, rowKey, fieldId)`を使う。`rowKey`は既存行の構成要素ID、または新規行の一時キー。
応答はv1と同じく、拒否／確定かつ投影済み／確定かつ投影待ち／不確定を区別する。

### 6.3 一覧での入力（CollectionInputSpec）

```text
CollectionInputSpec
  rowEdit: none | inline                       … 行単位の編集
  rowCreate: Boolean                           … 行の追加
  rowDelete: Boolean
  commit: per-row | aggregate
```

| 対象 | commit | 意味 |
| --- | --- | --- |
| 独立したEntityの一覧（Collection画面） | `per-row` | 行ごとに独立したDisplayMutation（update／create／delete）。既存行の更新・削除には各行で観測したrevisionを要求し、行ごとに成否を返す |
| 集約の明細（Record画面のGroup） | `aggregate` | 親の集約に対する1回のupdateとして、明細行の追加・変更・削除をまとめて確定する。revisionは親の集約のもの |

複数行をまとめて1つのトランザクションで確定したい場合は、それを集約として設計するか、
Business Operationとして定義する。Displayは複数集約にまたがる一括書込みを提供しない。

### 6.4 入力とAction

保存・削除は`kind = mutation(...)`で入力モードと結びつける。取消はrendererが未送信の入力を破棄する操作とし、DisplayMutationは呼び出さない。
Business Operationは`kind = operation(bindingId)`とし、実行後のDisplayの再読込はクライアントが行う（v1と同じ）。

## 7. 実行時モデル（ワイヤー v2）

```text
CollectionModel
  screenId, title, layout
  items: Vector[Item { resource{entityId, revision}, fields, actions }]
  page: { offset? | continuation?, pageSize, total?, hasNext }
  appliedQuery: { filters, sort }
  actions, selectionActions
  snapshot: Option[QuerySnapshot]

RecordModel
  screenId, title, mode
  resource: Option[{entityId, revision}]       … createではなし
  sections: Vector[{ id, title, members: Field | Group{ rows: Vector[Row{ rowKey, fields, actions }] } }]
  actions

Field
  id, label, role, value, input?: { editability, required, constraints, choices?, editor?, issues? }
```

`issues`はサーバー側の検証結果を項目または行に結びつけて返すためのもの（`{ code, message: Label }`）。
モデルは定義から組み立て、`Display.createC`相当の検証で定義との整合を確認する（項目の順序、
役割、値の型、宣言されたActionのみ）。

## 8. 定義の導出

| CML／スキーマ | Display定義 |
| --- | --- |
| Entity（`summary` view） | CollectionScreen（layout `list`）、fields = summaryの項目 |
| Entity（`detail` view） | RecordScreen（modes = view／edit／create は Mutationの対応状況による） |
| composition | RecordScreenのGroup（明細）。commit = `aggregate` |
| 項目の型・多重度 | ValueSpec、InputSpec.required、list(kind) |
| 列挙・コード体系 | `code`、ChoiceSource.static |
| 参照 | `reference`、ChoiceSource.reference |
| 管理属性（id、revision、作成日時等） | visibility = view-only、editability = system |
| 秘匿属性 | 既定はモデルの出力対象外。入力を許可する場合は input-only、editor = secret とし、既存値は返さない |
| 識別名・名称の属性 | role = title |
| 状態の属性 | role = status |

CML（Cozy Phase 74の意味定義）で、layout、役割、表示順、ラベル、検索・並び替えの可否を上書きできる。
既定のbindingはスキーマの項目パスから生成したコードで行う（実行時のリフレクションや名前の推測はしない）。
アプリが登録する型つきconverter（v1の方式）は、生成した既定bindingを上書きする手段として残す。

## 9. Web UIとの一本化

textus rendererをDisplayの描画器の1つにする。`ResolvedWebSchema`はDisplay定義の導出の入力に回し、
`WebDescriptor`の項目選択・ラベル・help・placeholderはDisplay定義の上書きとして扱う。
UX profile（bootstrap、material、compact、admin）とthemeはrenderer側の設定のまま残す。

| Display | textus widget |
| --- | --- |
| Collection `list` | `textus:line-list`、`textus:field-list` |
| Collection `grid` | `textus:table` |
| Collection `card` | `textus:card-list`、`textus:card-grid`、`textus:record-card` |
| ページング | `textus:pagination`（continuationと任意の件数は既存の規則） |
| Record `view`（properties） | `textus:property-list`、`textus:description-list` |
| Record `edit`／`create` | `textus:action-form`の入力項目 |
| Group（明細）表示 | `textus:table`、`textus:line-list` |
| Group（明細）入力 | `textus:editable-line-list` |
| Action | `textus:action-link`、`textus:action-form`、`textus:confirm-action` |
| role `status` | `textus:status-badge` |
| availability disabled | 操作を無効にし、理由がある場合は `textus:capability-message` |
| availability hidden | 操作と理由を描画対象から外す |
| 空の一覧 | `textus:empty-state` |

移行の手順:

1. Display v2の定義をスキーマから導出する機能を追加する（Web UIは変更しない）。
2. 生成画面（admin、Entityの一覧・詳細）のrendererを、Display v2のモデルを入力に描画するよう切り替える。
   既存の描画結果（DOM、`data-textus-*`）は変えない。
3. 静的ページのtextus widgetが`source`に Display の画面を指定できるようにする。
4. `ResolvedWebSchema`から直接描画する経路を、Displayを経由する経路の内部実装へ置き換える。

## 10. PresentationContext

`cncf.timezone`（IANAのタイムゾーンID）を追加し、`ExecutionContext`のタイムゾーンから投影する。
Web UIが既に持つ`displayTimezone`はこの値の供給元とする。locale、variant、flowはv1のまま。

## 11. 版と互換

- ABIは`cncf.logical-ui-generated.v2`、ワイヤーは`cncf.display-model.v2`とする。
- `semanticContract`はスキーマ名と版だけを持つ。v1で定数だった`DriverReference`は`provenance.driver`（任意）へ移す。
- v1とv2は並行提供を想定する。v1の定義からv2の互換表示へ変換する際は5.1の対応を用いる。v1の`display.query`／`read`は現行契約を維持する。
- v2の定義の版は、Phase 126と同じminor／majorの規則に揃える（項目の追加・任意化はminor、削除・型変更・
  意味変更はmajor）。ただし同一Subsystem内で同時にデプロイされる生成クライアントは、定義の完全一致を
  引き続き要求してよい。

## 12. Phase 126との関係

- Documentは、RecordScreenのsectionsとGroup（明細）の構造、値の型（5.4）、Labelを共有する。
  Documentは版を固定して発行するため、入力モードとActionは持たない。
- Data Productは値の型（5.4）を共有する。layoutとActionは持たない。
- P126-01では、Documentとの共通化に必要な値型や構造の範囲と、Display v2をP126-02の対象に含めるかを決める。Web UIの移行、CMLの画面宣言、顧客向けプロトタイプの実装範囲は、それぞれの担当とPhaseを決めてから進める。

### SalesOrder

[Phase 126](../phase/phase-126.md)・Cozy Phase 98・Toolchain Runner Phase 2の共通例で、次の最小構成を提案する。P126-01で採否を決めるまでv1の契約を維持する。

| semantic View | Display v2の候補 | Flutterでの確認 |
| --- | --- | --- |
| `SalesOrderSummaryView` | `CollectionScreen` に受注番号・明細数・合計を置き、受注IDで詳細へ遷移する | SO-001、2件、2,900円を表示する |
| `SalesOrderDetailView` | `RecordScreen` の `Group` に順序付き明細を置く。受注内の明細番号を `rowKey` に使う | SKU、単価、数量、小計、受注合計を日本語のLabelで表示する。並び順が変わっても同じ明細を選べる |
| 数量変更 | `quantity` の入力と業務Actionを結び、`money` の単価・小計・合計は読み取り専用にする | 明細1の数量だけを2から3へ変更し、サーバーの計算結果を再表示する |

この例では明細行のActionから受注ID、明細番号、新数量、観測した親のrevisionを使い、[業務Operation](../spec/display-model-runtime.md) `changeLineQuantity` を直接呼ぶ。一般の一括編集とは経路を分け、同じ操作でDisplayMutationを重ねて送らない。権限と数量1〜99の判定はサーバー側で行い、Aggregateで一度だけ確定する。

確定した変更イベントの反映後に一覧・詳細を再取得する。明細1は単価1,200円で小計3,600円、明細2は数量1で小計500円のまま、合計は4,100円となる。投影待ちでは再照会だけを行う。数量0・100、古いrevision、権限不足による拒否後も確定済みの値を維持する。

Cozyは生成定義と明示的な型付き変換の境界を記録し、Flutterは受け取った定義と値を描画する。固定の2行をアプリに書いても繰り返し群の検証にはならない。第3弾では実際の保存と再照会を確認し、後述のプロトタイプ用模擬ストアは使わない。

## 13. 抽象UIによる画面設計

目標: 抽象UIで作ったプロトタイプを、顧客との要求仕様検討の場でそのまま使えるようにする。

Display v2の定義を、実行時の契約であると同時に画面設計の成果物とする。設計者は抽象UIで画面を書き、
データやバックエンドがそろう前にプレビューで確認し、同じ定義をそのまま実装に使う。

### 13.1 方針

- 画面設計の正はDisplay定義とする。画面設計書、モック、実装の画面を別々に持たない。
- スキーマからの導出（8章）は設計の出発点（scaffold）とし、設計者が並び・ラベル・layout・Actionを上書きし、画面を追加する。
- 記述はCML（Cozy Phase 74の意味定義）の`screen`宣言に集約し、Cozyが定義を生成する案を採る。CNCFは記述の構文を持たず、
  生成された定義のadmission、プレビュー、検査を担う。13.2の画面設計情報のうち、実行時に必要なもののABIへの追加は別途設計する。5.1はCollectionとRecordの単体画面を対象とする。
- 画面設計の段階では、データモデルに未定義の項目も書ける（設計先行）。そうした項目は「未束縛」として扱い、
  プレビューでは使えるが、本番のadmissionでは拒否する。

### 13.2 画面設計のために追加する要素

| 要素 | 内容 |
| --- | --- |
| Screen composition | 1画面を領域（region）の組合せで構成する。`stack`（縦並び）、`split`（左右・上下）、`tabs`。各領域にCollection／Record／検索欄／要約ヘッダーを置く。マスター・ディテールは`split`で一覧と詳細を連動させたもの |
| 画面の引数 | 画面が受け取る文脈（対象のentityId、親の集約、検索条件の初期値）を宣言する |
| 画面遷移 | ActionとrowTargetの遷移先を画面IDで結び、Component内の画面遷移図を定義から導出する。入口の画面（メニュー）を宣言できる |
| 未束縛の項目 | `binding: unbound`と値の型だけを持つ項目。プレビューと検査の対象で、本番では拒否する |
| サンプルデータ | 画面ごとのプレビュー用データ（一覧の件数、境界値、空の一覧、長い文字列、権限で無効なAction）。CMLのfixtureまたはスキーマからの自動生成（`ResolvedWebSchema`の`Sampling`と同じ考え方） |
| 設計メモ | 画面・項目・Actionへの注記（意図、未決事項）。実行時のモデルには載せない |
| 状態 | `draft`／`review`／`approved`。`draft`の画面は本番のadmissionから除外する |

### 13.3 プレビュー

- CNCFの開発モードで、Display定義とサンプルデータからtextus rendererで画面を描画する（`display.preview`）。
  Browser、DataStore、認可を使わないため、データモデルや実装がなくても確認できる。
- locale、timezone、UX profile、layoutの切替（list／grid／card）、Actionのavailability（enabled／disabled／hidden）、
  入力モード（view／edit／create）と検証エラーの表示を切り替えて確認できる。
- 画面遷移図と画面一覧をHTMLとして出力し、レビューに使う。外部SPA向けにはサンプルのモデルをJSONで出力する。
- プレビューは本番のOperationとして公開しない（開発モードのみ）。

### 13.4 検査（lint）

- 未束縛の項目、存在しない画面への遷移、どこからも到達できない画面、宣言のないActionの参照。
- cardの必須スロット（title）の欠落、入力モードで必須なのに編集不可の項目。
- 検索・並び替えを宣言した項目がBrowserで扱えるか（実装後）。
- ラベルキーの翻訳漏れ（localeごと）。

### 13.5 作業の流れ

```text
1. CMLのEntityから画面のscaffoldを生成する（一覧・詳細・新規・編集）
2. 設計者がCMLのscreen宣言を編集する（並び、layout、領域、遷移、未束縛の項目、サンプル）
3. Cozyが定義を生成し、CNCFの開発モードでプレビューとlintを行う
4. データモデルと実装をそろえ、未束縛の項目をなくす
5. 同じ定義のまま本番のadmissionを通し、実データで動かす
```

### 13.6 顧客との要求仕様検討での利用

プロトタイプは、顧客が触って判断できる水準にする。静的な画面の並びではなく、操作できる模型とする。

| 要素 | 内容 |
| --- | --- |
| 操作できるプロトタイプ | 遷移、検索・並び替え・ページング、入力、保存、削除が動く。保存はプロトタイプ専用のメモリ上の模擬ストア（セッション単位、リセット可能）に反映し、本番のDataStore、Aggregate、認可は使わない |
| 業務の言葉のサンプルデータ | 顧客の業務の用語と現実的な値でサンプルを書く。「通常」「月末締め」「エラーあり」など場面ごとのサンプルの組（シナリオデータ）を切り替えられる |
| 業務ルールの仮置き | 必須、範囲、選択肢、項目間の簡単な条件と、そのエラーメッセージを宣言で仮置きし、入力時に表示する。本実装のドメイン検証ができたら置き換える |
| シナリオの通し | 利用場面を「画面とActionの順序」として宣言し、打合せでその順に画面を進める。同じシナリオを後で受入れテストの元にする |
| 顧客向けの見た目 | UX profileとthemeを指定し、開発用の表示（ID、lintの結果、設計メモ）を隠す「顧客表示」を持つ |
| 共有 | 打合せの外でも顧客が開けるよう、プロトタイプを静的なHTMLとして出力する（CNCFのインストール不要）。共有先とアクセス範囲の管理は利用側の運用とする |
| フィードバックの取り込み | 顧客の指摘を、画面・領域・項目・ActionのIDに結びつけた注記として記録する。注記は状態（未対応／反映済み／見送り）を持ち、一覧で出力できる。反映はCMLの`screen`宣言を直すことで行う |
| 要求との対応 | 画面・項目・Actionに要求ID（任意）を付け、要求から画面、画面から要求を辿れるようにする |
| 確定度の表示 | 画面・項目ごとに`draft`／`review`／`approved`を持ち、未確定の要素をプロトタイプ上で目印付きで示す |
| 打合せ中の修正 | CMLを直すと開発モードのプレビューに自動で反映する（再生成と再読込） |
| 版と差分 | 打合せごとにプロトタイプの版を残し、前回からの変更（追加・削除・変更された画面・項目）を一覧で示す |

プロトタイプで決まった内容は、同じDisplay定義のまま実装に進む。模擬ストアとサンプルデータを
実データのBrowserとDisplayMutationへ接続し、未束縛の項目にbindingを与える。画面ID、項目ID、構成は引き継ぐ。

## 14. 対象外

- ピクセル単位のレイアウト、レスポンシブの規則、アニメーション（rendererの責務）。
- ダッシュボード、グラフ、ピボットなどの集計表示（OLAPは`textus-olap`の責務）。
- 画面遷移のフロー定義（ウィザード等）。v1のPresentationContext.flowの範囲にとどめる。
- 複数集約にまたがる一括書込み（6.3）。
- Push型の更新通知。再読込はクライアントが行う（v1と同じ）。

## 15. 未決事項

1. Cozy Phase 74／76の生成側の変更の分担と、Cozyの対応Phase。
2. `card`のスロット（image、summary）の導出規則（どの属性を画像・要約とみなすか）。
3. 全文検索（`search`）をv2に含めるか。
4. 一覧での入力（`per-row`）の部分失敗の表示規則。
5. Labelのキーの命名規則と、翻訳リソースの置き場所（CML、Component、Subsystem）。
6. v1の廃止時期と、並行提供時にクライアントがv2を選ぶ方法。
7. CMLの`screen`宣言の構文と、Cozyの対応Phase。
8. 画面設計の状態（draft／review／approved）の管理をCMLに持つか、リポジトリの運用（PR）に任せるか。
9. 顧客の指摘（フィードバック注記）の保存場所（CMLの横のファイル、Component、外部の課題管理）。
10. 共有するプロトタイプの置き場所（静的HTMLのみか、ホストした開発モードも許すか）と、顧客データを含むサンプルの扱い。
11. continuation方式の読取り契約と対応するBrowserの範囲。

## 16. 受入れの観点

- スキーマだけのEntityからCollectionの既定layout `list` と、対応するMutationに応じたRecordのmodeが導出される。
  grid／cardは宣言で選択し、cardはtitleスロットを持つ。Web UI移行時は既存画面のDOMと `data-textus-*` を照合する。
- Collectionで、宣言した項目の検索・並び替え・ページングが`Query`に変換され、宣言のない項目は拒否される。
  件数は対応するBrowserでのみ返る。
- RecordとCollectionの既存行で、観測revisionの欠落または不一致により更新・削除が拒否される。
- 明細の追加・変更・削除が親集約の1回のupdateとして確定し、失敗時は何も書かれない。
- `money`、`quantity`、`code`、`reference`、`date`がロケール整形なしでワイヤーに載り、localeとtimezoneに応じて
  rendererで整形される。
- 同じ定義をlocaleを変えて読み、ラベルが切り替わる。
- v1の定義をv2へ変換して、同じ画面が得られる。v1の既存テストは変更なしで通る。
- データモデルに未定義の項目を含む画面が、サンプルデータでプレビューでき、本番のadmissionでは拒否される。
- 画面遷移図と画面一覧がDisplay定義から出力され、到達できない画面がlintで検出される。
- プロトタイプで、シナリオの順に遷移・検索・入力・保存ができ、保存の結果が模擬ストアに反映され、リセットで元に戻る。
- 静的HTMLとして出力したプロトタイプを、CNCFなしで開いて同じ操作ができる。
- 顧客の指摘が画面・項目のIDに結びつき、版の差分と合わせて一覧で出力される。
