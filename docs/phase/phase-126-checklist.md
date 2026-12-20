# Phase 126 checklist — Component Data Integration Foundation (Document / Data Product)

status=planned

[Phase 126](phase-126.md)の進捗正本。全項目は未着手。

- [ ] P126-01: 仮仕様の論点（Data Productの既定公開範囲、measureの判定、発行済み文書データの保存方式と保管期間、Documentの既定導出、CML／SimpleObjectの分担、`textus-olap`のリポジトリと初期運用構成、ComponentごとのEventStoreへの移行、旧majorの並行提供期間、Displayの契約変更の要否とP126-02での対象範囲）が確定し、契約がdesign／specに定義されている。
- [ ] P126-02: Document、Data Product、Import／Export、OpenAPI、MCPが同じSimpleObjectスキーマ投影を使い、値の型（金額・単位・日時・コード）を保つ。DisplayもP126-01で採択した範囲で同じ基準を満たす。
- [ ] P126-03: 宣言のないComponentからDocumentが導出される。版が一致しない発行と、参照先から値を取得できない発行を拒否し、発行済み文書データは変更されず、再出力と再発行が区別される。
- [ ] P126-04: 宣言のないComponentからData Productが導出される。Snapshotがcursor境界の整合を保ち、未対応の`asOf`を拒否する。Change Feedが削除と再同期を扱い、冪等に適用できる。宣言なしで対象Entityの変更イベントが永続化され、cursorはComponent単位で、取り込みはpullで行われる。
- [ ] P126-05: 権限外・行範囲外の取得が拒否され、版の非互換変更がCAR lintで検出され、カタログに出る。消費側の依存宣言と提供側の版の不一致がSAR組み立て時に検出される。
- [ ] P126-06: 統合受入れと独立レビューが完了し、Phase 119と`textus-olap`へ引き渡されている。

計画登録ではチェックを付けない。
