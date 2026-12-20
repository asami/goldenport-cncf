# Display Model ABI v2 候補

Document role: non-normative note（設計入力）。
Status: Proposal / 未採択（2026-12-19）。
関連: [Display Model runtime design](../design/display-model-runtime.md)、
[Logical UI generated ABI](../spec/logical-ui-generated-abi.md)、
[Phase 96](../phase/phase-96.md)、[Phase 126](../phase/phase-126.md)、
[Componentデータ連携基盤の設計案](component-data-integration-foundation-proposal.md)

Phase 96で確定したDisplay（`cncf.logical-ui-generated.v1`／`cncf.display-model.v1`）を、
2026-12-19のレビューに基づいて見直す候補をまとめる。本ノートは既存の契約を変更しない。
採否はPhase 126のP126-01（論点9〜12）で決める。

設計案は[Display Model v2: UI向け抽象モデル](display-model-v2-abstract-ui.md)にまとめた。

[SalesOrderの共通例](display-model-v2-abstract-ui.md#salesorder)で、金額・数量（DV2-02）、日本語Label（DV2-05）、明細（DV2-06）、数量入力（DV2-07）、既定binding（DV2-08）を検討する。入力値を業務Commandに渡す経路と一般の編集を区別し、各候補の採否をP126-01に記録する。

## 1. 維持する判断

- Entityが正、Aggregateが書込み境界、semantic View（型つき`V`）が読取りの源。Displayは第2のストアを持たない。
- 型つき`V`を消去せずに投影する（erasedな汎用ブリッジを作らない）。
- 静的admissionと実行時検証の分離、Component単位の原子的なadmission。
- Actionはinertな表示データで、権限を与えない。
- Entity revision、query snapshot、定義の版、生成元を独立に扱う。

## 2. 候補

| ID | 候補 | 現状 | 理由 |
| --- | --- | --- | --- |
| DV2-01 | semantic contractの汎用化 | `GeneratedLogicalUiAbi.semanticContract`が`nict-editing-studio-app`の特定コミットとシナリオ`resource-list-detail`、assurance `provisional-scenario`を持ち、admissionで完全一致を要求する | 生成側がこの定数をそのまま埋めれば他のComponentでも通るが、全Componentの定義が特定アプリのシナリオを名乗ることになり、driverの更新が全生成物の一斉変更になる。契約はスキーマ名と版だけにし、driver参照は任意の来歴（provenance）へ移し、アプリ固有のシナリオは共通契約から外す |
| DV2-02 | 値型の拡充 | `ValueKind`はText／Number／Boolean／Timestamp／Missingの5種 | 金額（decimal＋通貨）、数量（数値＋単位）、日付（LocalDate）、コード（コード体系＋ラベル）、参照（EntityIdと表示名）、複数値が表せない。アプリがTextへ整形して流すことになり、Phase 126の「ロケール整形した文字列は流さない」に反する。SimpleObjectスキーマの値型から投影する（P126-02） |
| DV2-03 | タイムゾーン | `PresentationContext`はlocale／variant／flowのみ | Timestampの表示とPhase 126の「PresentationContext（ロケール・タイムゾーン）」に必要。`cncf.timezone`族として追加する |
| DV2-04 | 一覧の検索・ページング・並び替え・件数 | `display.query`は`Query.fromRecord(Record.empty)`の全件取得に固定。filter／limit／offset／totalは受け付けない | 実データ量で性能とUXが成り立たない。`Browser[V]`は`query_with_context`と`count_with_context`／`totalCountCapability`を既に持つため、対応するBrowserの能力に応じて、宣言済みの項目に限った検索・並び替え、offsetによるページング、任意の件数の公開を検討する。continuation方式に必要な読取り契約は別途決める |
| DV2-05 | ラベルの多言語化 | title／labelは定義の固定文字列で、モデルにも複製され`Display.createC`で完全一致を検査する | localeを渡してもラベルが変わらない。定義はラベルキー（またはロケール別ラベル）を持ち、実行時にlocaleで解決した文字列をモデルへ載せる |
| DV2-06 | 繰り返し群（明細） | Listは平らなitemFields、Detailは平らなfieldsを持つsectionsのみ | 集約ルート＋構成要素（受注＋受注明細）を詳細画面に出せない。Documentと構造を共有する（Phase 126 §3）ための前提になる |
| DV2-07 | 入力画面との対応 | 編集はDisplayMutationの別系統で、Display定義から入力項目（型・必須・検証）を描けない | CRUD画面の自動生成を目指すなら、Mutation descriptorとDisplay定義の対応をどちらが持つかを決める |
| DV2-08 | 既定bindingの導出 | bindingIdごとにアプリが型つきconverterを明示登録する。フィールド名からの推測は禁止 | Phase 126は「Component開発者がほぼ何もしない」自動導出を目標にする。CMLから既定のbindingを生成し、明示登録は上書きに限る方式を検討する（推測ではなく生成） |
| DV2-09 | Web UIとの一本化 | CNCFのWeb UI（`Http4sHttpServer`とtextus widget）は`ResolvedWebSchema`から直接描画し、Displayを経由しない。Web側は`displayTimezone`を持つがPresentationContextにはない | UI向けの抽象層が2本ある。Displayを唯一の抽象層とし、textusをその描画器にする |
| DV2-10 | grid／card／入力の抽象化 | 一覧は1種類で表示形式のヒントがない。入力の記述はMutation descriptorの`web`ブロック（`controlType`等）でHTML寄り | List／grid／card／プロパティシートの表示と入力を、UI技術に依存しない形で定義する |

## 3. 版の扱い

- Display v1はABI版、semantic contract、definitionRevisionの完全一致だけを許す。
- Phase 126は追加・任意化をminor、削除・型変更・意味変更をmajorとし、CAR lintで判定する。
- UIは提供側と同時にデプロイされる前提なら完全一致のままでよい。別Subsystemのクライアントを想定するなら、Phase 126と同じminor／major規則に揃える。どちらを採るかを決める。

## 4. 実装上の小さな改善（契約は変えない）

- 重複検査が`take(index).contains`の二重ループでO(n²)（`Display._ids`、List項目のentityId重複、`GeneratedLogicalUiAbi._duplicate_ids`）。全件取得と組み合わさると件数に対して二乗で重くなる。Setによる検査に置き換える。
- `Display.createC`は最初の不備で止まる。開発時の診断用に全件の診断を返す手段があるとよい（任意）。

## 5. 進め方の案

1. P126-01で論点9〜12を確定する（Displayの契約を変えるか、どの候補をv2に入れるか）。
2. Display ABI v2（`cncf.logical-ui-generated.v2`／`cncf.display-model.v2`）の候補のうち、P126-01でP126-02の対象に採択したものはP126-02で実装・検証する。後続対応とした候補は担当Phaseを別途決める。v1は並行して維持する。
3. Cozy Phase 74／76の生成側の変更は、Cozyの対応Phaseと分担を決める。
