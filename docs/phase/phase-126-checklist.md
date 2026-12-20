# Phase 126 checklist — Component Data Integration Foundation (Document / Data Product)

status=planned

[Phase 126](phase-126.md)の進捗正本。全項目は未着手。

- [ ] P126-01: [設計案](../notes/component-data-integration-foundation-proposal.md)§9の論点が決まり、共通基盤・Document・Data Productの契約がdesign／specに定義されている。
- [ ] P126-02: Document、Data Product、Import／Export、OpenAPI、MCPの投影を共通のSimpleObjectスキーマから導出し、値の型（金額・単位・日時・コード）を保つ。DisplayもP126-01で採択した範囲で同じ基準を満たす。
- [ ] P126-03: 宣言のないComponentからDocumentが導出される。版が一致しない発行と、参照先から値を取得できない発行を拒否し、発行済み文書データは変更されず、再出力と再発行が区別される。発行データと発行イベントは同一トランザクションで確定する。
- [ ] P126-04: 宣言のないComponentからData Productが導出される。並行更新中の複数ページ取得でもSnapshotとChange Feedを欠落なく接続でき、未対応の`asOf`を拒否する。Change Feedは削除・期限切れ・再同期を扱い、冪等に適用できる。対象Entityの変更イベントが宣言なしで永続化され、消費側はComponentのイベント列を元にした不透明なcursorで、投影・版・取得条件・認可範囲ごとにpullを再開できる。
- [ ] P126-05: 権限外・行範囲外の取得と対象範囲の異なる取得トークンが拒否される。大量取得に件数・時間の制限が適用される。版の非互換変更がCAR lintで検出され、提供する投影と版をカタログで参照できる。消費側の依存宣言と提供側の版の不一致がSAR組み立て時に検出される。
- [ ] P126-06: 統合受入れと独立レビューが完了し、Phase 119と`textus-olap`へ引き渡されている。

計画登録ではチェックを付けない。
