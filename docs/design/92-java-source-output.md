# 設計 92 Java ソース出力

## 利用方法

CLI の `cobolc`、`plic`、`hlasm`、`cobolj` に `--emit-java` を追加する。
この指定時は `-d` を Java ソースの出力ルートとし、パッケージに対応する
パスへ UTF-8 の `.java` を書く。各言語の COPY、INCLUDE、コンパイラオプション、
HLASM のリスティング、JCL の PROCLIB 指定は同じ処理を通る。

Maven の `cobol:compile` と `cobol:jcl` では `-Dcobol.emitJava=true` で同じ
出力を選べる。出力ルートの既定値は `target/generated-sources/legacy`。
`cobol.javaOutputDirectory` で変更できる。このモードは移行用ソースの書き出しであり、
生成した Java のコンパイルと成果物への組み込みは利用側で設定する。
オプションを省略した場合は従来どおりプログラムのクラスを生成し、JCL は
CLI から直接実行するか、Maven で検査してリソースとして格納する。

## 生成方式

- COBOL はすべて、クラスのバイト列を [Vineflower](https://github.com/Vineflower/vineflower) で
  Java に戻し、原文の情報を書き戻す。手続きから Java を直接組み立てる経路は持たない。
- PL/I は前処理と検査を通した原文をテキストブロックに置き、`PliRuntime` の実行・署名・
  手続きマニフェストの呼出しを直接生成する。
- HLASM は組み立てた機械語と入口変位、再配置、外部参照を `ObjectModule` として直接生成する。
  機械語は行分けした Base64、再配置と外部参照は型付きの表で表す。
- COBOL・PL/I・HLASM の出力はパッケージ、クラス名、`CobolProgram` の呼出し規約を引き継ぐ。
  COBOL と PL/I の配備カタログには同じプログラム情報を載せる。PL/I の Java 出力では、
  生成した Java の内容からカタログのリビジョンを求める。再コンパイル時は対象言語の
  ランタイムをクラスパスに置き、配備カタログをクラス出力先へコピーする。
- JCL は現行の `JobDescription` で目録手続きと INCLUDE を展開する。
  展開した `Job`、`Step`、DD、条件を組み立てる Java を直接生成する。
  `.job` も同じ内部モデルから出力できる。クラスは `cobol.generated.job` に
  置き、`job()` でモデルを返す。生成クラスの `main` は `JobRunner` を使い、
  `-d`、`-w`、`-b` で実行時のパスを受け取る。
- 元のコンパイルやジョブ記述の検査で失敗した入力は生成対象から外す。
  逆コンパイルが失敗した場合はエラーとして返す。

## COBOL の情報を Java に載せる

### 経路を 1 つにした理由

以前は、対応する文だけのプログラムを手続きから直接 Java にし、残りを逆コンパイルしていた。
対象外の文が 1 つあるとプログラム全体が別の形になり、文を増やすたびに意味を 2 か所で
書く必要があった。クラスの生成は全部の文を扱うので、そこへ情報を載せれば、
どのプログラムも同じ形で読め、動きはクラスの出力と同じ生成器が決める。

### 仕組み

`ProgramGenerator` は Java 用の中間クラスに、ふつうのクラスには要らない名前と印を入れる。
ふつうのクラスの出力は変わらない。

1. `Preprocessor.recording` が、翻訳で読んだコピー句の原文を控える。
2. `CobolListing` が、原文の行を段落・文・データ項目に分ける。注釈の行は次のものに付く。
3. `CobolJavaNames` が名前を決め、文の先頭に印 (`Source__Mark.at(n)` の呼出し) を置く。
   原文の行は `SourceNotes` に入れ、クラスとは別に渡す。
4. `JavaAnnotator` が、逆コンパイルした Java の印を原文の注釈に置き換え、定数を並べ直す。

印のクラスは存在しない。置き換え残しがあれば例外にするので、印のまま出力されることはない。
注釈の中の `\u` は Java の文字指定として読まれるので、`\` を重ねる。

### 残るもの

| COBOL | Java |
| --- | --- |
| 見出し部・環境部 | クラスの前の注釈 |
| データ部の項目、88、`FD`、注釈 | `OFFSET_`・`LENGTH_` 定数と原文の注釈を、書かれた順に置く |
| 文、注釈、コピー句の中の文 | 対応する Java の直前の注釈 |
| `ELSE`、`WHEN`、`ON SIZE ERROR` など | その枝の最初の文の注釈 |
| 段落・節 | メソッド名、見出しの注釈、`PARAGRAPH_` 定数 |
| `PICTURE` と `USAGE` | `PIC_S9_7_V99_COMP_3`、編集は `EDIT_ZZZ_ZZ9_99` |
| 定数 | `TEXT_HIGH_TAX`、`NUMBER_12_50`、`MINUS_123` |
| 作業変数 | `result`、`operand`、`sizeError`、`stringResult`、`ioStatus` など |
| 次の段落へ流れる | `return FALL_THROUGH;` |
| `EXIT PARAGRAPH`・`EXIT SECTION` | `return AFTER_段落名;` |

```java
// IF WS-GROSS > 1000 AND KIND-NORMAL
if (Ops.compareNumeric(Ops.readNumeric(PIC_S9_7_V99_COMP_3, storage, OFFSET_WS_GROSS), NUMBER_1000) > 0
    && ( ... )) {
    // MOVE WS-GROSS TO WS-OUT
    Ops.moveNumericEdited( ... );
} else {
    // ELSE
    //    DISPLAY 'SMALL'
    Ops.display(TEXT_SMALL, context, true, false);
}
```

文字の定数は `CodePages.DEFAULT.encode("HIGH TAX")` と書く。符号化して同じバイト列に戻る
ときだけそうし、戻らないものは `ProgramSupport.bytes` のままにする。

### 形を保つために中間クラスだけで変えること

- 複合条件の `IF` は、条件を 1 つの真偽値にしてから分岐する。短絡のまま飛ばすと、
  逆コンパイラが条件を否定して `ELSE` を先に出すことがある。
- 節の `PERFORM` は、前後の hook を `performSection` にまとめて呼ぶ。文ごとに広げると
  COBOL の 1 行が Java の 12 行になる。
- `GO TO` だけの段落は、`ALTER` の無いプログラムなら行き先の名前を返す。`ALTER` があれば
  `altered$[PARAGRAPH_...]` を引く。
- `TEST AFTER` の `VARYING` は、続けるかどうかを `repeat` に置いて `do ... while` に戻す。
- 手続きのメソッドを先に、署名や記憶域の表を後に出す。

### 限界

- ループの形は逆コンパイラが決める。途中で抜けるループでは、ループの後の文が
  ループの中の、`return` で終わる枝に入ることがある。
- 1 行に複数の文を書くと、注釈はその行の最初の文に 1 度だけ付く。
- 段落の行き来は `dispatch` と `performRange` のままである。Java のループや戻り値へ
  組み替えることはしない。
- 原文が注釈としてそのまま入る。`AUTHOR` や注釈に書かれた名前も Java に残る。

PL/I は展開済みの原文、HLASM は機械語を Java に埋め込む方式のままである。どちらもクラスの
バイト列から戻しておらず、この章の仕組みは使わない。

## 検証

COBOL は、Java に戻して `javac --release 21` で作り直したクラスを、元のクラスと同じ検査に掛ける。
`cobol-verify` に `-Dverify.emitJava=true` を渡すと、`zcvs` と `ccvs85-run` の COBOL が
すべてこの往復を通る。`-Dverify.javaDirectory=...` を足すと作った Java を残す。

2026-12-23 の結果: ZCVS 189 / 189 本 (判定 1718 件)。CCVS85 390 本は、本数も検査の合否も
クラスの出力と同じだった。

PL/I、HLASM、JCL は CLI から Java を生成して再コンパイルし、従来の経路と標準出力、終了コード、
呼出し結果を比較する。PL/I の INCLUDE、HLASM のリスティング、JCL の PROC 展開、
インラインデータと実行条件を確認する。Maven では混在する資産の出力と既定モードを確認する。
