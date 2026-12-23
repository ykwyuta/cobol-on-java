# 設計 93: Zeus との互換性の水準を揃える

対象: 要件 FR-020〜FR-084、FR-131〜FR-163 / 比べた版: Zeus `308d2f5`、この処理系 `baf1754` からの変更

## 揃え方

- 片方だけが持つ機能、片方だけが正しい規則を、もう片方に入れる
- 両方とも違っていれば、IBM の公開の手引きに合わせて両方を直す
- 両方とも持たない機能は、水準が同じなので手を付けない

同じ資産の検証は ZCVS / ZHVS / ZPVS を両方の処理系に通して行う。その外の規則 (`DISPLAY` の符号、データ例外、
浮動小数点の丸め) は、同じ原文と同じ期待値を Zeus の `crates/zeus-cobol/tests/host_rules.rs` と、ここの
`DisplayGenerationTest` の両方に置いた。

**どちらも z/OS の実機とは突き合わせていない**。揃えたのは、公開文書から読んだ規則と、2 つの処理系の答えである。

## 残っている違い

| 対象 | Zeus | この処理系 | 根拠・理由 |
| --- | --- | --- | --- |
| `SIZE ERROR` の無い 0 での除算 | 続ける | S0CB | 手引きは結果を定めない |
| `ARITH(EXTEND)` の中間結果があふれたとき | 独自の扱い | 独自の扱い | 答えが違うことがある。実機の値が無く、寄せる先を決めていない |
| 10 進から HFP への変換 | 最も近い値 | 切り捨て | P-018。最後の 1 桁 |
| task をまたぐ TS / TD、非同期 API、期限切れの会話など | 1 プロセスの中 | JDBC で分け合う構成を持つ | 設計 82、83、85 |
| 98 より大きい condition の abend code、`PUSH` の無い `POP HANDLE` | AEIZ、INVREQ | 失敗させる | P-201 |
| `NONUNIQUEKEY` を書かない `DEFINE ALTERNATEINDEX` | 一意とする | 一意としない | P-203。公開文書の既定に合わせた |
| ラベルの無い `HANDLE AID(PF1)` と `ANYKEY` | `PF1` も `ANYKEY` へ移る | `PF1` は移らない | P-201。IBM の命令の頁の例に合わせた |
| `RESUME NO` の LOAD を空でない表へ流したとき | 入れる | 復帰コード 8 | P-205 |
| `DSNUTILB` の LOAD の知らない指定 | 読み飛ばす | 復帰コード 8 で断る | P-205 |
| `RECFM` / `LRECL` / `DCB` など、DD のレコードの記述 | 読む | 断る | P-046。ファイルの属性はプログラムの宣言とサイドカーで決める |
| 端末制御の `SEND FROM` / `RECEIVE INTO` (map を使わない形) | 持つ | 持たない | 設計 79 |

## 2026-12-23 に入れたもの

Zeus だけが持っていた次の機能を足した。

| 機能 | 判断と設計 |
| --- | --- |
| `CEEHDLR` / `CEEHDLU` | P-139 |
| `USE BEFORE REPORTING` / `SUPPRESS PRINTING` | P-078、設計 65 |
| `DESCRIBE`、`PREPARE ... INTO`、`USING DESCRIPTOR` | P-202 |
| 代替索引と経路 (`DEFINE ALTERNATEINDEX` / `DEFINE PATH`) | P-203、設計 80 |
| `GET CONTAINER` の `SET` / `NODATA`、`PUT CONTAINER APPEND`、`HANDLE AID`、BMS の option | P-201 |
| `IGYCRCTL`、`IBMZPLI`、`ASMA90`、`IEWL` のステップ | P-204、設計 90 |
| `DSNTEP2` / `DSNTEP4` / `DSNTIAD` / `DSNTIAUL` / `DSNUTILB` | P-205、設計 90 |

## 解消条件

z/OS probe で上の表の値を採り、どちらかに寄せる。持たないものは、使う資産が見つかった順に足す。
