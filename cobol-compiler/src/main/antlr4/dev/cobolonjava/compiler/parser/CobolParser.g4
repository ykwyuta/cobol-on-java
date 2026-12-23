// COBOL の構文解析器 (方針 ARC-8、決定 D-5)。
//
// これは字句解析器を持たない「構文文法」である。トークンはプリプロセッサ
// (dev.cobolonjava.compiler.source.Tokenizer) が作り、SourceTokenSource が
// ここへ渡す。カラム、継続行、COPY、コンパイラ指示文、そして「島」
// (PICTURE 句の文字列と EXEC ブロック) は、この文法に到達する前に消えている。
//
// 予約語は tokens で宣言した名前だけである。SourceTokenSource は COBOL 語を
// 「ハイフンを下線に置き換えた名前」で引く。COMP-3 は COMP_3 になる。
// 宣言していない語は利用者定義語 (IDENTIFIER) として扱う。
parser grammar CobolParser;

@parser::members {
    /**
     * ここから先に<b>関係条件が続いているか</b>を、トークンを覗いて決める。
     *
     * <p>省略した比較の「AND B」と、普通の条件の「AND B = C」は、B のところまで
     * まったく同じ形である。どちらかは<b>そのあとを見ないと決まらない</b>。文法の
     * 規則だけで書こうとすると ANTLR が全文脈の予測に落ちるので、ここで先を覗く。
     *
     * <p>覗くのは次の AND / OR / 終止符までである。そこまでに関係演算子や
     * {@code IS}、種類を問う語があれば、それは省略した比較ではない。
     *
     * @return 関係条件が続いていれば {@code true}
     */
    private boolean relationAhead() {
        int depth = 0;
        for (int i = 1; i <= 400; i++) {
            int type = _input.LA(i);
            if (type == Token.EOF) {
                return false;
            }
            if (type == LPAREN) {
                depth++;
                continue;
            }
            if (type == RPAREN) {
                if (depth == 0) {
                    return false;
                }
                depth--;
                continue;
            }
            if (depth != 0) {
                continue;
            }
            switch (type) {
                case AND: case OR: case PERIOD: case THEN: case ELSE: case END_IF:
                case WHEN: case UNTIL: case ALSO:
                    return false;
                // 文が始まれば条件は終わっている。ここで止めないと、<b>次の文の</b>比較を
                // 見て「関係条件が続く」と読み違える。
                //   IF A = 1 AND 条件名  SET X TO TRUE  IF B = 0 ...
                // の 2 つ目の IF の「=」がそれである (ZCVS の ZX102A で見つかった)
                case MOVE: case ADD: case SUBTRACT: case MULTIPLY: case DIVIDE: case COMPUTE:
                case IF: case CONTINUE: case GO: case EXIT: case PERFORM: case CALL:
                case CANCEL: case INITIALIZE: case SET: case ACCEPT: case SEARCH: case OPEN:
                case ALLOCATE: case FREE:
                case CLOSE: case READ: case WRITE: case REWRITE: case DELETE: case START:
                case SORT: case MERGE: case RELEASE: case RETURN: case EVALUATE: case STOP:
                case GOBACK: case INSPECT: case STRING: case UNSTRING: case ALTER:
                case DISPLAY: case NEXT: case EXEC_BLOCK: case INITIATE: case GENERATE:
                case TERMINATE: case SUPPRESS: case END_PERFORM: case END_EVALUATE: case END_SEARCH:
                    return false;
                case EQUAL_SIGN: case GREATER_SIGN: case LESS_SIGN:
                case GREATER_EQUAL_SIGN: case LESS_EQUAL_SIGN: case NOT_EQUAL_SIGN:
                case GREATER: case LESS: case EQUAL: case IS:
                case NUMERIC: case ALPHABETIC:
                    return true;
                // 符号条件は名前のあとに来る。先頭に来た ZERO は比べる値である
                case POSITIVE: case NEGATIVE: case ZERO:
                    if (i > 1) {
                        return true;
                    }
                    break;
                default:
                    break;
            }
        }
        return false;
    }

    /**
     * いまの位置で部か節が始まるか。
     *
     * <p>通信節を読み飛ばす終わりを決めるために使う。支えていない節でも、
     * <b>どこまでがその節か</b>は決められる。決めておかないと構文解析器の内部の
     * 文面で断ることになり、原文のどこが悪いのか読めない (制約 C-5、要件 FR-190)。
     */
    private boolean divisionAhead() {
        int type = _input.LA(1);
        if (type == Token.EOF || type == PROCEDURE || type == IDENTIFICATION || type == ID) {
            return true;
        }
        // <b>裸の END は終わりではない</b>。CD の中に END KEY IS ... と書ける
        if (type == END) {
            return _input.LA(2) == PROGRAM;
        }
        return (type == FILE || type == WORKING_STORAGE || type == LOCAL_STORAGE
                || type == LINKAGE || type == REPORT || type == COMMUNICATION)
                && _input.LA(2) == SECTION;
    }

    /** いまの位置が {@code ENTRY '名前'} か。{@code ENTRY} は予約語にしていないので綴りで見る。 */
    private boolean entryAhead() {
        return _input.LA(1) == IDENTIFIER && _input.LA(2) == LITERAL
                && "ENTRY".equalsIgnoreCase(_input.LT(1).getText());
    }
}

tokens {
    // 区切り文字。コンマとセミコロンは飾りなので SourceTokenSource が落とす。
    // 名前だけ残してあるのは、利用者定義語として引かれないようにするためである
    PERIOD, COMMA, SEMICOLON, LPAREN, RPAREN, COLON,

    // 関係演算子の記号形。COBOL 語として書けない綴りなので、
    // SourceTokenSource が綴りから直接この種別へ写す
    EQUAL_SIGN, GREATER_SIGN, LESS_SIGN, GREATER_EQUAL_SIGN, LESS_EQUAL_SIGN, NOT_EQUAL_SIGN,
    PLUS_SIGN, MINUS_SIGN, TIMES_SIGN, DIVIDE_SIGN, POWER_SIGN,

    // 島 (不透明トークン)
    PICTURE_STRING, EXEC_BLOCK,

    // 語と定数
    IDENTIFIER, LITERAL, NUMBER,

    // 見出し部
    IDENTIFICATION, ID, DIVISION, PROGRAM_ID, PROGRAM,
    COMMON, INITIAL, RECURSIVE, IS, END,

    // 環境部
    ENVIRONMENT, CONFIGURATION, SOURCE_COMPUTER, OBJECT_COMPUTER, SPECIAL_NAMES,
    CURRENCY, DECIMAL_POINT,
    ALPHABET, STANDARD_1, STANDARD_2, NATIVE, EBCDIC,
    INPUT_OUTPUT, FILE_CONTROL, SELECT, OPTIONAL, ASSIGN, ORGANIZATION, LINE, SEQUENTIAL,
    ACCESS, MODE, STATUS, RECORDING, LABEL, STANDARD, OMITTED, BLOCK, CONTAINS, RECORDS,
    RELATIVE, RANDOM, DYNAMIC, ALTERNATE, DUPLICATES,
    RESERVE, AREA, AREAS, PASSWORD, PADDING, CODE_SET, OFF,
    REEL, UNIT, REMOVAL, REWIND, LOCK, REVERSED, END_OF_PAGE, EOP,
    I_O_CONTROL, SAME, SORT_MERGE, MULTIPLE, TAPE, POSITION, RERUN, APPLY, EVERY,
    LINAGE, FOOTING, TOP, BOTTOM,

    // 報告書節 (要件 FR-214)
    REPORT, REPORTS, RD, DETAIL, HEADING, CONTROL, CONTROLS, FINAL,
    SUM, SOURCE, COLUMN, LIMIT, LIMITS, GROUP, PLUS, LAST, INDICATE,
    INITIATE, GENERATE, TERMINATE, SUPPRESS, PRINTING, REPORTING, NUMBER_KEYWORD,

    // 手続き部
    PROCEDURE, MOVE, CORRESPONDING, CORR, OF, IN,
    ADD, SUBTRACT, MULTIPLY, DIVIDE, FROM, GIVING, ROUNDED,
    SIZE, ERROR, END_ADD, END_SUBTRACT, END_MULTIPLY, END_DIVIDE, REMAINDER,
    COMPUTE, END_COMPUTE,
    IF, THEN, ELSE, END_IF, NEXT, SENTENCE, CONTINUE, GO, EXIT, CYCLE, PARAGRAPH,
    PERFORM, END_PERFORM, UNTIL, VARYING, WITH, TEST, BEFORE, AFTER,
    UPON, NO, ADVANCING, USING, REFERENCE, CONTENT, LINES, PAGE,
    CALL, END_CALL, CANCEL, EXCEPTION, RETURNING, ALLOCATE, FREE, INITIALIZED,
    INITIALIZE, DEFAULT, SET, ALPHABETIC, ALPHANUMERIC, ALPHANUMERIC_EDITED, NUMERIC,
    NUMERIC_EDITED, NATIONAL_EDITED, ALPHABETIC_LOWER, ALPHABETIC_UPPER, CLASS, SYMBOLIC,
    ACCEPT, DATE, DAY, DAY_OF_WEEK, TIME, YYYYMMDD, YYYYDDD,
    UP, DOWN, SEARCH, END_SEARCH, AT,
    OPEN, CLOSE, READ, WRITE, INPUT, OUTPUT, I_O, EXTEND,
    END_READ, END_WRITE, REWRITE, END_REWRITE, INVALID, FD, RECORD,
    DELETE, END_DELETE, START, END_START, DECLARATIVES, USE,
    SD, SORT, MERGE, RELEASE, RETURN, END_RETURN, ORDER, COLLATING, SEQUENCE,
    EVALUATE, END_EVALUATE, ALSO, ANY, OTHER, TRUE, FALSE,
    STOP, RUN, GOBACK,
    INSPECT, TALLYING, CONVERTING, FIRST, FOR, INITIAL,
    STRING, UNSTRING, DELIMITED, DELIMITER, COUNT, OVERFLOW, INTO,
    END_STRING, END_UNSTRING,
    AND, OR, NOT, GREATER, LESS, EQUAL, THAN, POSITIVE, NEGATIVE,
    FUNCTION, ALTER, PROCEED, DEBUGGING, PROCEDURES, REFERENCES,

    // データ部
    DATA, SECTION, WORKING_STORAGE, LOCAL_STORAGE, LINKAGE, FILE,

    // 通信 (制約 C-5)。支えていないが<b>切れ目は読む</b>。読めなければ
    // 「支えていない」と言えず、構文解析器の内部の文面で断ることになる
    COMMUNICATION, ENABLE, DISABLE, SEND, RECEIVE, PURGE, MESSAGE,

    // データ記述項
    FILLER, REDEFINES, RENAMES, PICTURE, PIC, USAGE,
    OCCURS, TIMES, TO, DEPENDING, ON, ASCENDING, DESCENDING, KEY, INDEXED, BY,
    VALUE, VALUES, ARE, THRU, THROUGH,
    SIGN, LEADING, TRAILING, SEPARATE, CHARACTER,
    JUSTIFIED, JUST, RIGHT, LEFT,
    BLANK, WHEN, SYNCHRONIZED, SYNC,
    GLOBAL, EXTERNAL, GROUP_USAGE, VOLATILE,

    // 用途
    DISPLAY, DISPLAY_1, BINARY, NATIONAL, DBCS, EGCS, INDEX, POINTER, PACKED_DECIMAL, UTF_8, BYTE_LENGTH,
    PROCEDURE_POINTER, FUNCTION_POINTER,
    COMP, COMP_1, COMP_2, COMP_3, COMP_4, COMP_5,
    COMPUTATIONAL, COMPUTATIONAL_1, COMPUTATIONAL_2, COMPUTATIONAL_3,
    COMPUTATIONAL_4, COMPUTATIONAL_5,

    // figurative constant
    ZERO, ZEROS, ZEROES, SPACE, SPACES, HIGH_VALUE, HIGH_VALUES,
    LOW_VALUE, LOW_VALUES, QUOTE, QUOTES, NULL, NULLS, ALL
}

// ---- 翻訳単位 ----

compilationUnit
    : programUnit+ EOF
    ;

programUnit
    : identificationDivision
      environmentDivision?
      dataDivision?
      procedureDivision?
      endProgramStatement*
    ;

// ---- 見出し部 ----

identificationDivision
    : (IDENTIFICATION | ID) DIVISION PERIOD programIdParagraph
    ;

// 名前のあとの終止符が欠けていても、Enterprise COBOL は補って翻訳を続ける
// (Bank-of-Z の IMS の IBLOGIN1 がそう書いている)。欠けたことは意味解析で告げる
programIdParagraph
    : PROGRAM_ID PERIOD programName (IS? programAttribute PROGRAM?)? PERIOD?
    ;

programAttribute
    : COMMON
    | INITIAL
    | RECURSIVE
    ;

programName
    : IDENTIFIER
    | LITERAL
    ;

endProgramStatement
    : END PROGRAM programName PERIOD
    ;

// ---- 環境部 (中身は次の増分) ----

environmentDivision
    : ENVIRONMENT DIVISION PERIOD configurationSection? inputOutputSection?
    ;

// ---- 入出力節 ----

inputOutputSection
    : INPUT_OUTPUT SECTION PERIOD fileControlParagraph? ioControlParagraph?
    ;

// 入出力の制御。領域の共有 (SAME)、1 巻のテープに何本置くか (MULTIPLE FILE)、
// 再開の点 (RERUN) の指定である。<b>どれも翻訳の結果には効かない</b> —
// 記憶と装置の割り付けの話であり、こちらでは実行時の資源管理が引き受ける。
// 読み飛ばすが、読めないとは言わない
// <b>1 つの終止符に指定が何本も入る。</b>CCVS85 は SAME を 2 行並べて最後だけ
// 終止符を打つ。指定ごとに終止符を要求すると、正しいプログラムを断ってしまう
ioControlParagraph
    : I_O_CONTROL PERIOD (ioControlEntry+ PERIOD)*
    ;

ioControlEntry
    : SAME (RECORD | SORT | SORT_MERGE)? AREA? FOR? IDENTIFIER+
    | MULTIPLE FILE TAPE? CONTAINS? multipleFile+
    | RERUN ~(PERIOD | SAME | MULTIPLE | RERUN | APPLY)*
    | APPLY ~(PERIOD | SAME | MULTIPLE | RERUN | APPLY)*
    ;

multipleFile
    : IDENTIFIER (POSITION NUMBER)?
    ;

fileControlParagraph
    : FILE_CONTROL PERIOD selectEntry*
    ;

// ASSIGN に書くのは DD 名であり、ファイルの場所そのものではない。
//
// <b>句の順は決まっていない。</b>ASSIGN も句の 1 つであり、ACCESS や ORGANIZATION の
// あとに書かれることがある。規格が並びを決めているのは SELECT と名前だけである。
// 必ず 1 つ要るという検査は意味解析でやる — 文法で位置まで縛ると、
// 順を入れ替えただけの正しいプログラムを「読めない」と断ってしまう
selectEntry
    : SELECT OPTIONAL? IDENTIFIER selectClause* PERIOD
    ;

selectClause
    : assignClause
    | ORGANIZATION IS? RELATIVE
    | ORGANIZATION IS? organizationName
    | organizationName
    | ACCESS MODE? IS? (SEQUENTIAL | RANDOM | DYNAMIC)
    // FILE は省いてよい。CCVS85 は「STATUS IS X」とだけ書く
    // 2 つ目の項目は VSAM の戻りコード (6 byte) を受ける。Enterprise COBOL の拡張である
    | FILE? STATUS IS? identifier vsamStatus?
    | RECORDING MODE? IS? IDENTIFIER
    // 裸の RELATIVE は編成の指定、名前が続けば相対キーの指定である
    | RELATIVE (KEY? IS? identifier)?
    | ALTERNATE RECORD? KEY? IS? identifier (WITH? DUPLICATES)?
    | RECORD KEY? IS? identifier
    // 入出力の領域をいくつ取るか。実行時の緩衝の話であり、翻訳の結果には効かない
    | RESERVE (NUMBER | NO) ALTERNATE? (AREA | AREAS)?
    | PASSWORD IS? identifier
    // 順編成のブロックの埋め草と、レコードの切れ目。どちらも装置の話である
    | PADDING CHARACTER? IS? (identifier | literal)
    | RECORD DELIMITER IS? (IDENTIFIER | STANDARD_1)
    ;

vsamStatus
    : identifier
    ;

// REPORT は報告書節の予約語だが、割当て名としても受ける。ZCVS の 93 本が
// 「ASSIGN TO REPORT」と書いている。この位置に予約語 REPORT で始まる句は無いので、
// 読み違えは起きない。<b>実機がこの綴りを受けるかは突き合わせていない</b>
assignClause
    : ASSIGN TO? (IDENTIFIER | LITERAL | REPORT)+
    ;

// ORGANIZATION IS は省いてよい
organizationName
    : LINE? SEQUENTIAL
    | INDEXED
    ;

configurationSection
    : CONFIGURATION SECTION PERIOD configurationParagraph*
    ;

configurationParagraph
    : sourceComputerParagraph
    | objectComputerParagraph
    | specialNamesParagraph
    ;

// 翻訳する機械と動かす機械の指定は、翻訳の結果に効かない。段落ごと読み飛ばす
sourceComputerParagraph
    : SOURCE_COMPUTER PERIOD ~PERIOD* PERIOD
    ;

// 動かす機械の指定そのものは翻訳の結果に効かないので読み飛ばす。
// PROGRAM COLLATING SEQUENCE だけは効く (要件 FR-054)
objectComputerParagraph
    : OBJECT_COMPUTER PERIOD objectComputerPart* PERIOD
    ;

objectComputerPart
    : programCollatingSequence
    | ~PERIOD
    ;

programCollatingSequence
    : PROGRAM COLLATING? SEQUENCE IS? IDENTIFIER
    ;

// SPECIAL-NAMES は段落の最後にピリオドが 1 つ来る。句の区切りは要らない
specialNamesParagraph
    : SPECIAL_NAMES PERIOD specialNamesEntry* PERIOD?
    ;

specialNamesEntry
    : CURRENCY SIGN? IS? literal
    | DECIMAL_POINT IS? IDENTIFIER
    | alphabetClause
    | classClause
    | symbolicCharactersClause
    | switchClause
    | IDENTIFIER IS IDENTIFIER
    ;

// 外から立てる切り替え (UPSI)。名前を付け、その入・切に条件名を与える。
// ジョブが立てたところをプログラムが読む。呼び名の指定と形が同じなので、
// <b>切り替えの状態を書いたときだけ</b>こちらへ来るようにしている
switchClause
    : IDENTIFIER (IS IDENTIFIER)? switchStatus+
    ;

switchStatus
    : (ON | OFF) STATUS? IS? IDENTIFIER
    ;

// 書いて決める級。「CLASS 名前 IS 文字の並び」で、級条件が引く
classClause
    : CLASS IDENTIFIER IS? classMember+
    ;

classMember
    : literal ((THROUGH | THRU) literal)?
    ;

// SYMBOLIC CHARACTERS は名前を「照合順序の何番目か」で決める。
// 名前は定数として使える
symbolicCharactersClause
    : SYMBOLIC CHARACTERS? symbolicCharacter+
    ;

symbolicCharacter
    : IDENTIFIER+ (IS | ARE)? NUMBER+ (IN IDENTIFIER)?
    ;

// ALPHABET は照合順序に名前を付ける (要件 FR-054)
alphabetClause
    : ALPHABET IDENTIFIER IS? alphabetSpecification
    ;

alphabetSpecification
    : STANDARD_1
    | STANDARD_2
    | NATIVE
    | EBCDIC
    | alphabetPosition+
    ;

// 1 つの位置に置く文字。ALSO で並べたものは同じ位置になる
alphabetPosition
    : literal ((THROUGH | THRU) literal | (ALSO literal)+)?
    ;

// ---- データ部 ----

dataDivision
    : DATA DIVISION PERIOD dataDivisionSection*
    ;

dataDivisionSection
    : fileSection
    | workingStorageSection
    | localStorageSection
    | linkageSection
    | reportSection
    | communicationSection
    ;

// 通信節は支えていない (制約 C-5)。中身は読まずに<b>節ごと受け取り</b>、
// 意味解析で断る。ここで受け取らないと「extraneous input 'COMMUNICATION'」と
// しか言えず、支えていないのか書き方が悪いのかが読む側に分からない
communicationSection
    : COMMUNICATION SECTION PERIOD communicationWord*
    ;

// 部の始まりは字面だけで見分けられるので、述語を待たずに繰り返しを抜けられる。
// 節の始まりと END PROGRAM は 2 語目まで見ないと決まらないので述語で見る
communicationWord
    : {!divisionAhead()}? ~(PROCEDURE | IDENTIFICATION | ID)
    ;

// FD のレコード記述項は、その FD のレコード領域を表す
fileSection
    : FILE SECTION PERIOD fileDescriptionEntry*
    ;

// SD は整列作業ファイルである。データセットではなく作業場所を表す
fileDescriptionEntry
    : (FD | SD) IDENTIFIER fileDescriptionClause* PERIOD dataDescriptionEntry*
    ;

fileDescriptionClause
    : BLOCK CONTAINS? NUMBER (TO NUMBER)? (RECORDS | CHARACTER | CHARACTERS)?
    | recordVaryingClause
    | RECORD CONTAINS? NUMBER (TO NUMBER)? (CHARACTER | CHARACTERS)?
    | LABEL (RECORD | RECORDS) (IS | ARE)? (STANDARD | OMITTED)
    | RECORDING MODE? IS? IDENTIFIER
    // DATA RECORD(S) は「このファイルにはこの記述がある」と書くだけの覚え書きである。
    // 実際の記述は FD に続く 01 が持っており、読んで捨てるのが決まりである
    | DATA (RECORD | RECORDS) (IS | ARE)? IDENTIFIER+
    | IS? GLOBAL
    | IS? EXTERNAL
    // 装置の文字集合。データセットの文字コードは DD の指定で決まる
    | CODE_SET IS? IDENTIFIER
    | linageClause
    // VALUE OF は「ラベルに何を書くか」の指定である。規格でも廃要素であり、
    // ラベルを持たないこちらでは読んで捨てる
    | VALUE OF valueOfEntry+
    // このファイルへ書き出す報告書 (要件 FR-214)
    | (REPORT | REPORTS) (IS | ARE)? IDENTIFIER+
    ;

valueOfEntry
    : IDENTIFIER IS? (LITERAL | NUMBER | identifier)
    ;

// 1 ページに何行置くか (要件 FR-113)。LINAGE-COUNTER と WRITE ... ADVANCING PAGE が使う
linageClause
    : LINAGE IS? linageCount LINES? linagePart*
    ;

linagePart
    : WITH? FOOTING AT? linageCount
    | LINES? AT? TOP linageCount
    | LINES? AT? BOTTOM linageCount
    ;

linageCount
    : NUMBER
    | identifier
    ;

// 可変長レコードの長さは DEPENDING ON の項目が持つ
// FROM も IN SIZE も ON も省いてよい。CCVS85 は
// 「RECORD VARYING 200 TO 240 DEPENDING REC-LENGTH」と書く
recordVaryingClause
    : RECORD IS? VARYING IN? SIZE? (FROM? NUMBER)? (TO NUMBER)?
      (CHARACTER | CHARACTERS)? (DEPENDING ON? identifier)?
    ;

workingStorageSection
    : WORKING_STORAGE SECTION PERIOD (dataDescriptionEntry | execDeclaration)*
    ;

localStorageSection
    : LOCAL_STORAGE SECTION PERIOD (dataDescriptionEntry | execDeclaration)*
    ;

linkageSection
    : LINKAGE SECTION PERIOD (dataDescriptionEntry | execDeclaration)*
    ;

// データ部の EXEC SQL DECLARE。precompiler はデータ部にも SQL の宣言を置ける (要件 FR-153)。
// 記憶域を持たないので、項目の記述とは別に集め、中身は手続き部の翻訳が読む
execDeclaration
    : EXEC_BLOCK PERIOD?
    ;

// ---- 報告書節 (要件 FR-214) ----

reportSection
    : REPORT SECTION PERIOD reportDescriptionEntry*
    ;

// RD の下に続く 01 は、その報告書の報告集団である
reportDescriptionEntry
    : RD IDENTIFIER reportDescriptionClause* PERIOD reportGroupEntry*
    ;

reportDescriptionClause
    : IS? GLOBAL
    | CODE_SET IS? IDENTIFIER
    | (CONTROL | CONTROLS) (IS | ARE)? FINAL? identifier*
    | PAGE (LIMIT | LIMITS)? (IS | ARE)? NUMBER (LINE | LINES)? pageDetailClause*
    ;

pageDetailClause
    : HEADING IS? NUMBER
    | FIRST DETAIL IS? NUMBER
    | LAST DETAIL IS? NUMBER
    | FOOTING IS? NUMBER
    ;

reportGroupEntry
    : levelNumber dataName? reportGroupClause* PERIOD
    ;

// 句の並びは自由である。規格が「データ名以外はどの順に書いてもよい」と決めている
reportGroupClause
    : lineNumberClause
    | nextGroupClause
    | typeClause
    | columnNumberClause
    | sourceClause
    | sumClause
    | GROUP INDICATE
    | pictureClause
    | usageClause
    | signClause
    | justifiedClause
    | blankWhenZeroClause
    | valueClause
    ;

lineNumberClause
    : LINE NUMBER_KEYWORD? IS? (PLUS? NUMBER (ON? NEXT PAGE)? | NEXT PAGE)
    ;

nextGroupClause
    : NEXT GROUP IS? (PLUS? NUMBER | NEXT PAGE)
    ;

typeClause
    : TYPE IS? reportGroupType
    ;

// 略記 (RH PH CH DE CF PF RF) は IDENTIFIER として読み、意味解析で見分ける。
// 2 文字の語を予約語にすると、資産の項目名とぶつかりうるからである
reportGroupType
    : REPORT HEADING
    | PAGE HEADING
    | CONTROL HEADING (FINAL | identifier)?
    | DETAIL
    | CONTROL FOOTING (FINAL | identifier)?
    | PAGE FOOTING
    | REPORT FOOTING
    | IDENTIFIER (FINAL | identifier)?
    ;

columnNumberClause
    : COLUMN NUMBER_KEYWORD? IS? NUMBER
    ;

sourceClause
    : SOURCE IS? identifier
    ;

sumClause
    : SUM identifier+ (UPON identifier+)? (RESET ON? (FINAL | identifier))?
    ;

dataDescriptionEntry
    : levelNumber dataName? dataClause* PERIOD
    ;

levelNumber
    : NUMBER
    ;

dataName
    : IDENTIFIER
    | FILLER
    ;

dataClause
    : redefinesClause
    | renamesClause
    | pictureClause
    | usageClause
    | signClause
    | occursClause
    | valueClause
    | justifiedClause
    | blankWhenZeroClause
    | synchronizedClause
    | globalClause
    | externalClause
    | VOLATILE
    | BYTE_LENGTH IS? NUMBER
    | dynamicClause
    ;

dynamicClause
    : DYNAMIC lengthKeyword? (LIMIT IS? NUMBER)?
    ;

lengthKeyword
    : {"LENGTH".equalsIgnoreCase(_input.LT(1).getText())}? IDENTIFIER
    ;

redefinesClause
    : REDEFINES dataName
    ;

// 名前は修飾してよい。「RENAMES AL OF A-GLOB THRU BOB OF A-GLOB」と書ける
renamesClause
    : RENAMES qualifiedDataName ((THRU | THROUGH) qualifiedDataName)?
    ;

pictureClause
    : (PICTURE | PIC) IS? PICTURE_STRING
    ;

usageClause
    : (USAGE IS?)? usageName
    // 群の中の基本項目をすべて国字にする (Enterprise COBOL 言語解説書 "GROUP-USAGE clause")
    | GROUP_USAGE IS? NATIONAL
    ;

usageName
    : DISPLAY
    | DISPLAY_1
    | BINARY
    | NATIONAL
    | INDEX
    | POINTER
    | PROCEDURE_POINTER
    | FUNCTION_POINTER
    | PACKED_DECIMAL
    | UTF_8
    | COMP | COMPUTATIONAL
    | COMP_1 | COMPUTATIONAL_1
    | COMP_2 | COMPUTATIONAL_2
    | COMP_3 | COMPUTATIONAL_3
    | COMP_4 | COMPUTATIONAL_4
    | COMP_5 | COMPUTATIONAL_5
    ;

signClause
    : (SIGN IS?)? (LEADING | TRAILING) (SEPARATE CHARACTER?)?
    ;

occursClause
    : OCCURS NUMBER (TO NUMBER)? TIMES?
      (DEPENDING ON? qualifiedDataName)?
      occursKeyClause*
      occursIndexedClause?
    ;

occursKeyClause
    : (ASCENDING | DESCENDING) KEY? IS? qualifiedDataName+
    ;

occursIndexedClause
    : INDEXED BY? IDENTIFIER+
    ;

// 88 レベルの条件名は値を並べたり範囲で書いたりできる。
// 通常のデータ項目の VALUE 句はその 1 個の場合にあたる
// WHEN SET TO FALSE は条件名 (88 レベル) にだけ書ける。「SET 条件名 TO FALSE」で
// 親の項目に入れる値である。ふつうの項目に書かれたら意味解析で断る
valueClause
    : (VALUE | VALUES) (IS | ARE)? valueRange valueRange*
      (WHEN? SET? TO? FALSE IS? literal)?
    ;

valueRange
    : literal ((THRU | THROUGH) literal)?
    ;

justifiedClause
    : (JUSTIFIED | JUST) RIGHT?
    ;

blankWhenZeroClause
    : BLANK WHEN? (ZERO | ZEROS | ZEROES)
    ;

synchronizedClause
    : (SYNCHRONIZED | SYNC) (LEFT | RIGHT)?
    ;

globalClause
    : IS? GLOBAL
    ;

externalClause
    : IS? EXTERNAL
    ;

literal
    : LITERAL
    | NUMBER
    | figurativeConstant
    ;

figurativeConstant
    : ALL? figurativeWord
    | ALL LITERAL
    ;

// ALL を伴わない図形定数。INSPECT の被演算子はこちらしか書けない
figurativeWord
    : ZERO | ZEROS | ZEROES
    | SPACE | SPACES
    | HIGH_VALUE | HIGH_VALUES
    | LOW_VALUE | LOW_VALUES
    | QUOTE | QUOTES
    | NULL | NULLS
    ;

// ---- 一意名 ----

// 同じ名前を複数の場所に置けるため、OF / IN で所属を絞る。
// 添字と部分参照はどちらも括弧で書くので、中身のコロンで見分ける
identifier
    : qualifiedDataName subscripts? referenceModifier?
    ;

qualifiedDataName
    : dataName ((OF | IN) dataName)*
    ;

subscripts
    : LPAREN subscript subscript* RPAREN
    ;

referenceModifier
    : LPAREN refModPosition COLON refModPosition? RPAREN
    ;

// 部分参照の開始位置と長さは<b>算術式</b>である (85 規格 VI-3.3.2.5 の構文規則 4、5)。
// 添字の形 (定数の足し引き、データ名と相対指定) で読めるものは先の選択肢で今までどおり読み、
// それ以外 (「W-I * 2 - 1」など) を式として読む。以前は式を書くと構文誤りだった
refModPosition
    : subscript
    | expression
    ;

// 定数どうしの足し引きを書ける。NC224A は「TEST-1-DATA (10 - 7: 6 + 2 - 5)」と書く。
// 値は翻訳時に決まるので、畳んで 1 つの数にする。掛け算と割り算は<b>まだ読まない</b> —
// 左から畳むだけでは優先順位が合わないからである
subscript
    : NUMBER ((PLUS_SIGN | MINUS_SIGN) NUMBER)*
    | ALL
    | qualifiedDataName relativeOffset?
    ;

// 相対指定 (要件 FR-025)。演算子は前後に空白を置く決まりなので、
// 「I + 1」は演算子と数字に切れる。「I +1」は符号つきの数字 1 つであり、
// これは相対指定ではなく<b>2 つ目の添字</b>である。切れ目がそのまま意味の違いになる
relativeOffset
    : (PLUS_SIGN | MINUS_SIGN) NUMBER
    ;

// ---- 手続き部 ----

// USING に並べた項目が、呼ぶ側から渡される領域に対応する
procedureDivision
    : PROCEDURE DIVISION (USING procedureParameter+)? (RETURNING identifier)? PERIOD
      procedureBody
    ;

procedureParameter
    : (BY? (REFERENCE | VALUE))? identifier
    ;

// 段落名を持たない文が先に来ることがある
// 宣言部分は手続き部の先頭にあり、通常の流れでは通らない
//
// <b>章が始まったら、あとはすべて章の中である。</b>段落と章を混ぜて並べられる形
// (procedureUnit* のような書き方) にすると、章の中の paragraph* を続けるか抜けるかが
// 外側の繰り返しと区別できず、ANTLR が全文脈の予測に落ちる。CCVS85 の大きな
// プログラムでは<b>それが指数時間になって返ってこなくなった</b>。規格でも
// 手続き部の本体は「段落の並び」か「章の並び」のどちらかであり、混ざらない。
procedureBody
    : declarativesPart? sentence* paragraph* procedureSection*
    ;

declarativesPart
    : DECLARATIVES PERIOD declarativeSection+ END DECLARATIVES PERIOD
    ;

declarativeSection
    : sectionHeader useStatement PERIOD sentence* paragraph*
    ;

// USE は文ではなく、その節がいつ動くかの宣言である
useStatement
    : USE GLOBAL? AFTER? STANDARD? (ERROR | EXCEPTION) PROCEDURE ON? useTarget
    | USE FOR? DEBUGGING ON? debugTarget
    | USE GLOBAL? BEFORE REPORTING IDENTIFIER
    ;

// デバッグの節が何を見張るか (要件 FR-193)。対象は並べて書ける
debugTarget
    : debugItem+
    ;

debugItem
    : ALL PROCEDURES
    | ALL REFERENCES? OF? identifier
    | IDENTIFIER
    ;

useTarget
    : INPUT
    | OUTPUT
    | I_O
    | EXTEND
    | IDENTIFIER+
    ;

procedureSection
    : sectionHeader sentence* paragraph*
    ;

sectionHeader
    : paragraphName SECTION NUMBER? PERIOD
    ;

paragraph
    : paragraphName PERIOD sentence*
    ;

// 手続き名は<b>数字だけでもよい</b>。データ名と違うところである。
// 段分けの章は「00 SECTION 00.」のように名前も番号も数字で書かれる
// 手続き名は<b>節の名前で修飾してよい</b>。同じ段落名が別の節にあってもよいからである
paragraphName
    : procedureWord ((OF | IN) procedureWord)?
    ;

procedureWord
    : IDENTIFIER
    | NUMBER
    ;

sentence
    : statement+ PERIOD
    ;

statement
    : execStatement
    | moveStatement
    | ifStatement
    | evaluateStatement
    | stopStatement
    | inspectStatement
    | stringStatement
    | unstringStatement
    | displayStatement
    | performStatement
    | continueStatement
    | goToStatement
    | alterStatement
    | exitStatement
    | callStatement
    | cancelStatement
    | initializeStatement
    | setStatement
    | allocateStatement
    | freeStatement
    | acceptStatement
    | searchStatement
    | openStatement
    | closeStatement
    | readStatement
    | writeStatement
    | rewriteStatement
    | deleteStatement
    | startStatement
    | sortStatement
    | mergeStatement
    | releaseStatement
    | returnStatement
    | addStatement
    | subtractStatement
    | multiplyStatement
    | divideStatement
    | computeStatement
    | initiateStatement
    | generateStatement
    | terminateStatement
    | suppressStatement
    | communicationStatement
    | entryStatement
    ;

// ENTRY は COBOL-85 の予約語ではない。CCVS85 を崩さないよう予約語にせず、
// 「ENTRY という語のすぐあとに文字定数」という並びで見分ける。利用者語の直後に
// 文字定数が来る文はほかに無いので、これで取り違えない。
// 受けるのは IMS が呼ぶ入口 (手続き部の先頭) だけで、ほかの位置は意味解析で断る
entryStatement
    : {entryAhead()}? IDENTIFIER LITERAL (USING procedureParameter+)?
    ;

// 「SET 手続きポインタ TO ENTRY 名前」の ENTRY。予約語にしていないので綴りで見る
entryKeyword
    : {"ENTRY".equalsIgnoreCase(_input.LT(1).getText())}? IDENTIFIER
    ;

// 通信の文は支えていない (制約 C-5)。文ごと受け取って意味解析で断る。
// 中身は読まないので、終止符までを飲む
communicationStatement
    : (ENABLE | DISABLE | SEND | RECEIVE | PURGE) (~PERIOD)*
    ;

// EXECの内部は専用translatorが厳格に解析する。
execStatement
    : EXEC_BLOCK
    ;

// ---- 報告書の文 (要件 FR-214) ----

initiateStatement
    : INITIATE IDENTIFIER+
    ;

// 引数は報告集団の名前でも報告書の名前でもよい
generateStatement
    : GENERATE IDENTIFIER
    ;

terminateStatement
    : TERMINATE IDENTIFIER+
    ;

// USE BEFORE REPORTING の節の中だけに書ける
suppressStatement
    : SUPPRESS PRINTING?
    ;

moveStatement
    : MOVE (CORRESPONDING | CORR)? moveSource TO identifier identifier*
    ;

moveSource
    : functionCall
    | identifier
    | literal
    ;

// ---- 条件 ----

condition
    : orCondition
    ;

orCondition
    : andCondition (OR andCondition)*
    ;

andCondition
    : notCondition (AND notCondition)*
    ;

notCondition
    : NOT? simpleCondition
    ;

// 条件名は「名前だけ」で書かれる。関係条件と級条件と符号条件を先に試す
simpleCondition
    : LPAREN condition RPAREN
    | relationCondition
    | classCondition
    | signCondition
    | conditionNameCondition
    ;

// 級条件。中身が何でできているかを問う。比べる相手は無い
classCondition
    : identifier IS? NOT? className
    ;

className
    : NUMERIC
    | ALPHABETIC_LOWER
    | ALPHABETIC_UPPER
    | ALPHABETIC
    | IDENTIFIER
    ;

// 両辺は算術式である。IF 1 + (TWO * 3) = 7 と書ける。
//
// <b>続けて書く比較は、主語や演算子を省いてよい</b> (省略した比較)。
// 「IF A > 10 AND < 21」は「A > 10 AND A < 21」であり、
// 「IF A = 1 OR 98」は「A = 1 OR A = 98」である。古い資産がよく使う書き方である。
relationCondition
    : expression relationalOperator expression abbreviatedRelation*
    ;

// 省いた形は 2 つある。演算子だけ書き直すか、値だけを並べるかである。
//
// 値だけを並べる形は、そのあとに関係条件が続いていないときだけ取る (relationAhead)。
// 「AND B = C」は普通の条件であり、「AND B」は省略した比較か条件名条件である。
// 名前 1 個のときにどちらかは<b>名前を引かないと決まらない</b>ので、意味解析で分ける
abbreviatedRelation
    : (AND | OR) relationalOperator expression
    // 「AND NOT B」は「AND NOT (主語 = B)」である。比較そのものを否定する
    | (AND | OR) NOT? {!relationAhead()}? expression
    ;

// 符号を問う相手は算術式でよい。「IF 9 ** TWO + (180 - 90) IS NOT POSITIVE」と書ける
signCondition
    : expression IS? NOT? (POSITIVE | NEGATIVE | ZERO)
    ;

conditionNameCondition
    : identifier
    ;

relationalOperator
    : IS? NOT? relationalOperatorBody
    ;

relationalOperatorBody
    : GREATER THAN? OR EQUAL TO?
    | LESS THAN? OR EQUAL TO?
    | GREATER THAN?
    | LESS THAN?
    | EQUAL TO?
    | GREATER_EQUAL_SIGN
    | LESS_EQUAL_SIGN
    | NOT_EQUAL_SIGN
    | GREATER_SIGN
    | LESS_SIGN
    | EQUAL_SIGN
    ;

// ---- 制御構造 ----

// END-IF がなければ、本体は終止符または ELSE まで続く
ifStatement
    : IF condition THEN? ifBranch (ELSE ifBranch)? END_IF?
    ;

ifBranch
    : NEXT SENTENCE
    | statement+
    ;

continueStatement
    : CONTINUE
    ;

// STOP と定数を書く形は規格の廃要素である。書いた文字を操作員へ見せて<b>待つ</b>と
// 決められているが、待つ相手がいない実行では見せて先へ進むほかない
stopStatement
    : STOP RUN
    | STOP literal
    | GOBACK
    ;

// STRING は送出項目をつなげて 1 つの受取項目へ書く。
// 受取項目の残りは埋めない。書いた分だけが変わる
stringStatement
    : STRING stringSource+ INTO identifier (WITH? POINTER identifier)?
      overflowPhrases END_STRING?
    ;

// DELIMITED を書かなければ SIZE である (2002 規格)。85 規格は必ず書かせるが、
// 省いた資産を読めないよりは読めたほうがよく、意味は 1 通りに決まる
stringSource
    : arithmeticOperand+ (DELIMITED BY? (SIZE | arithmeticOperand))?
    ;

// UNSTRING は送出項目を区切って複数の受取項目へ配る
unstringStatement
    : UNSTRING identifier (DELIMITED BY? unstringDelimiter (OR unstringDelimiter)*)?
      INTO unstringTarget+
      (WITH? POINTER identifier)?
      (TALLYING IN? identifier)?
      overflowPhrases END_UNSTRING?
    ;

unstringDelimiter
    : ALL? arithmeticOperand
    ;

unstringTarget
    : identifier (DELIMITER IN? identifier)? (COUNT IN? identifier)?
    ;

// ON OVERFLOW / NOT ON OVERFLOW は片方だけでも両方でも書ける
overflowPhrases
    : onOverflowPhrase? notOnOverflowPhrase?
    ;

onOverflowPhrase
    : ON? OVERFLOW statement+
    ;

notOnOverflowPhrase
    : NOT ON? OVERFLOW statement+
    ;

// INSPECT は 1 度の走査で、書かれた順に句を試す。
// TALLYING と REPLACING は同じ文に並べられる
inspectStatement
    : INSPECT (identifier | functionCall)
      (tallyingPhrase replacingPhrase? | replacingPhrase | convertingPhrase)
    ;

tallyingPhrase
    : TALLYING tallyingCounter+
    ;

tallyingCounter
    : identifier FOR tallyingSpec+
    ;

// ALL / LEADING は<b>そのあとの被演算子すべてに効く</b>。書き直さなくてよい。
// NC216A は「FOR LEADING "S" AFTER WS-Y "S" AFTER "U" ...」と 4 組を並べている
tallyingSpec
    : CHARACTERS inspectRegion*
    | (ALL | LEADING) tallyingOperand+
    ;

tallyingOperand
    : inspectOperand inspectRegion*
    ;

replacingPhrase
    : REPLACING replacingSpec+
    ;

replacingSpec
    : CHARACTERS BY inspectOperand inspectRegion*
    | (ALL | LEADING | FIRST) replacingOperand+
    ;

replacingOperand
    : inspectOperand BY inspectOperand inspectRegion*
    ;

convertingPhrase
    : CONVERTING inspectOperand TO inspectOperand inspectRegion*
    ;

inspectRegion
    : (BEFORE | AFTER) INITIAL? inspectOperand
    ;

inspectOperand
    : identifier
    | inspectLiteral
    ;

// INSPECT の被演算子に「ALL で始まる定数」は書けない (85 規格 6.19.4)。
// ALL は句の種別を表す語である。定数として読めるようにしておくと
// 「LEADING AH BY OH ALL 'F' BY 'Z'」の ALL 'F' を LEADING の 2 つめの
// 被演算子として飲み込んでしまい、最後の句が消える (NC216A INS-TEST-F3-20)
inspectLiteral
    : LITERAL
    | NUMBER
    | figurativeWord
    ;

// EVALUATE は「主語と目的語を突き合わせる」書き方である。
// 突き合わせ方は主語が TRUE / FALSE かどうかで変わる
evaluateStatement
    : EVALUATE evaluateSubject (ALSO evaluateSubject)*
      evaluateBranch+
      (WHEN OTHER branchBody)?
      END_EVALUATE?
    ;

// 同じ本体に複数の WHEN を並べられる
evaluateBranch
    : (WHEN evaluateObject (ALSO evaluateObject)*)+ branchBody
    ;

// 枝の中身。NEXT SENTENCE は「この文の残りを飛ばす」ことであり、文の並びではない
branchBody
    : NEXT SENTENCE
    | statement*
    ;

// 主語は算術式でよい。「EVALUATE A ALSO ( TEMP + 96 ) * 2」と書ける。
// 級条件を主語に置くこともできる。その形では目的語が TRUE / FALSE になる
evaluateSubject
    : TRUE
    | FALSE
    | classCondition
    | expression
    ;

// 範囲は THRU で見分ける。残りは条件を先に試し、当たらなければ値とする
evaluateObject
    : ANY
    | NOT? expression (THRU | THROUGH) expression
    | TRUE
    | FALSE
    | condition
    | NOT? expression
    ;

// DISPLAY は USAGE の DISPLAY と綴りが同じである。文の先頭かどうかで見分ける
displayStatement
    : DISPLAY arithmeticOperand+ (UPON IDENTIFIER)? (WITH? NO ADVANCING)?
    ;

// ---- 入出力文 ----

openStatement
    : OPEN openPhrase+
    ;

openPhrase
    : (INPUT | OUTPUT | I_O | EXTEND) openFile+
    ;

// NO REWIND は巻き戻さないという指示である。巻を持たない媒体では行いようがないので、
// 開けても状態コードは 07 になる。REVERSED (逆から読む) はまだ実装していない
openFile
    : IDENTIFIER (WITH? NO REWIND | REVERSED)?
    ;

closeStatement
    : CLOSE closeFile+
    ;

closeFile
    : IDENTIFIER closeOption?
    ;

// 巻の扱いは磁気テープの話だが、翻訳の結果には効く。REEL / UNIT は<b>閉じない</b> —
// 次の巻へ移るだけである。NO REWIND は閉じるが巻き戻さない。どちらも巻を持たない媒体
// では巻の操作が起きず、状態コード 07 が立つ。LOCK は錠を掛け、閉じたあと
// <b>この実行単位では二度と開けなく</b>する
closeOption
    : (REEL | UNIT) (FOR? REMOVAL | WITH? NO REWIND)?
    | WITH? NO REWIND
    | WITH? LOCK
    ;

// AT END はファイルの終わりに来たときだけ通る
readStatement
    : READ IDENTIFIER NEXT? RECORD? (INTO into=identifier)? (KEY IS? key=identifier)?
      atEndPhrase? notAtEndPhrase? invalidKeyPhrase? notInvalidKeyPhrase? END_READ?
    ;

notAtEndPhrase
    : NOT AT? END statement+
    ;

// INVALID KEY は鍵で引く編成の AT END にあたる
invalidKeyPhrase
    : INVALID KEY? statement+
    ;

notInvalidKeyPhrase
    : NOT INVALID KEY? statement+
    ;

writeStatement
    // FROM には定数も書ける (2002 規格)。レコードへ転記してから書く
    : WRITE IDENTIFIER ((OF | IN) IDENTIFIER)? (FROM (identifier | literal))?
      advancingPhrase?
      atEndOfPagePhrase? notAtEndOfPagePhrase?
      invalidKeyPhrase? notInvalidKeyPhrase? END_WRITE?
    ;

// 用紙の終わりに来たときだけ通る (要件 FR-113)。LINAGE を書いたファイルだけが使える
atEndOfPagePhrase
    : AT? (END_OF_PAGE | EOP) branchBody
    ;

notAtEndOfPagePhrase
    : NOT AT? (END_OF_PAGE | EOP) branchBody
    ;

// 印字するファイルへの行送り。AFTER は送ってから書き、BEFORE は書いてから送る。
// 呼び名を書けば、その装置が決めた送りになる (紙送りの通路)
advancingPhrase
    : (BEFORE | AFTER) ADVANCING? (advancingLines | PAGE)
    ;

advancingLines
    : (identifier | NUMBER | ZERO | ZEROS | ZEROES) (LINE | LINES)?
    ;

// SORT は溜めて並べ替えて配る。入口と出口はファイルか手続きのどちらかである
sortStatement
    : SORT IDENTIFIER sortKeyClause+ sortDuplicates? sortSequence? sortInput sortOutput
    ;

mergeStatement
    : MERGE IDENTIFIER sortKeyClause+ sortDuplicates? sortSequence? sortUsing sortOutput
    ;

// 並べ替えに使う照合順序。COLLATING は省いてよい
sortSequence
    : COLLATING? SEQUENCE IS? IDENTIFIER
    ;

sortKeyClause
    : ON? (ASCENDING | DESCENDING) KEY? identifier+
    ;

sortDuplicates
    : WITH? DUPLICATES (IN ORDER)?
    ;

sortInput
    : sortUsing
    | INPUT PROCEDURE IS? paragraphName ((THRU | THROUGH) paragraphName)?
    ;

sortUsing
    : USING IDENTIFIER+
    ;

sortOutput
    : GIVING IDENTIFIER+
    | OUTPUT PROCEDURE IS? paragraphName ((THRU | THROUGH) paragraphName)?
    ;

// RELEASE は整列作業ファイルへ渡し、RETURN は受け取る
releaseStatement
    : RELEASE IDENTIFIER (FROM identifier)?
    ;

returnStatement
    : RETURN IDENTIFIER RECORD? (INTO identifier)?
      atEndPhrase? notAtEndPhrase? END_RETURN?
    ;

// REWRITE が書き換えるのは、直前に読んだレコードである
rewriteStatement
    : REWRITE IDENTIFIER (FROM identifier)?
      invalidKeyPhrase? notInvalidKeyPhrase? END_REWRITE?
    ;

// DELETE に書くのはファイル名である。消す相手は鍵か、直前に読んだレコードである
deleteStatement
    : DELETE IDENTIFIER RECORD? invalidKeyPhrase? notInvalidKeyPhrase? END_DELETE?
    ;

// START は読まずに位置だけを決める
startStatement
    : START IDENTIFIER (KEY relationalOperator identifier)?
      invalidKeyPhrase? notInvalidKeyPhrase? END_START?
    ;

// SEARCH は表を順に見る。SEARCH ALL は 2 分探索であり、条件の形が限られる
searchStatement
    : SEARCH ALL identifier atEndPhrase? searchWhen+ END_SEARCH?
    | SEARCH identifier (VARYING identifier)? atEndPhrase? searchWhen+ END_SEARCH?
    ;

atEndPhrase
    : AT? END branchBody
    ;

searchWhen
    : WHEN condition branchBody
    ;

// ACCEPT は日付と時刻の特殊レジスタか、端末からの 1 行を受け取る
acceptStatement
    : ACCEPT identifier MESSAGE? COUNT
    | ACCEPT identifier (FROM acceptSource)?
    ;

acceptSource
    : DATE YYYYMMDD?
    | DAY YYYYDDD?
    | DAY_OF_WEEK
    | TIME
    | identifier
    ;

// INITIALIZE は配下の基本項目それぞれへの転記の集まりである
// TO VALUE は VALUE 句の値へ戻す。REPLACING はそれで決まらなかった項目に効き、
// TO DEFAULT は残りを既定 (空白・0) にする (2002 規格、Enterprise COBOL)
initializeStatement
    : INITIALIZE identifier+ (WITH? FILLER)?
      ((ALL | initializeCategory) TO? VALUE)?
      (THEN? REPLACING initializeReplacing+)?
      (THEN? TO? DEFAULT)?
    ;

initializeReplacing
    : initializeCategory DATA? BY (identifier | literal)
    ;

initializeCategory
    : ALPHABETIC
    | ALPHANUMERIC_EDITED
    | ALPHANUMERIC
    | NUMERIC_EDITED
    | NUMERIC
    | NATIONAL_EDITED
    | NATIONAL
    | DBCS
    | EGCS
    ;

// SET は条件名を成り立たせる形と、指標名を動かす形の 2 つがある
setStatement
    : SET identifier+ TO (TRUE | FALSE)
    // 外から立てる切り替えを、プログラムからも動かせる。続けて書ける
    | SET switchSetting+
    // 手続きポインタに入口を置く。名前は定数でも、実行時に決まる項目でもよい
    | SET identifier+ TO entryKeyword callTarget
    | SET identifier+ TO arithmeticOperand
    | SET identifier+ (UP | DOWN) BY arithmeticOperand
    ;

switchSetting
    : identifier+ TO (ON | OFF)
    ;

// 呼び先は文字定数か、実行時に名前が決まるデータ項目である
callStatement
    : CALL callTarget (USING callArgument+)? (RETURNING identifier)?
      callExceptionPhrases END_CALL?
    ;

callTarget
    : literal
    | identifier
    ;

// BY REFERENCE / BY CONTENT は、次の指定が現れるまで後ろの引数すべてに効く
callArgument
    : BY? (REFERENCE | CONTENT | VALUE)
    | identifier
    | literal
    // 引数を渡さない。呼ばれた側では、その連絡節の項目の番地が NULL になる
    | OMITTED
    ;

callExceptionPhrases
    : onExceptionPhrase? notOnExceptionPhrase?
    ;

onExceptionPhrase
    : ON? (EXCEPTION | OVERFLOW) statement+
    ;

notOnExceptionPhrase
    : NOT ON? EXCEPTION statement+
    ;

// CANCEL は次に呼ばれたときの作業場所を初期状態へ戻す
cancelStatement
    : CANCEL callTarget+
    ;

allocateStatement
    : ALLOCATE (expression CHARACTERS | identifier) INITIALIZED? (RETURNING identifier)?
    ;

freeStatement
    : FREE identifier+
    ;

// GO TO は段落の途中から別の段落へ飛ぶ。PERFORM と違い、戻ってこない
// ALTER は GO TO だけを書いた段落の飛び先を、実行時に書き換える (要件 FR-063)
alterStatement
    : ALTER alterChange+
    ;

alterChange
    : paragraphName TO (PROCEED TO)? paragraphName
    ;

// DEPENDING ON があれば、値が何番目かで飛び先が決まる。無ければ 1 つだけ書ける
// 行き先を書かない GO TO は、<b>ALTER で書き換えられるまで実行してはならない</b>
// 場所である。規格の廃要素だが、古い資産には残っている
goToStatement
    : GO TO? paragraphName* (DEPENDING ON? identifier)?
    ;

// EXIT は何もしない。PERFORM ... THRU の範囲の終わりに置く段落のためにある。
// EXIT PROGRAM は別物で、呼ばれた側から戻る
// EXIT PERFORM はその場に書いた PERFORM を抜け、CYCLE を付ければ次の回へ進む。
// EXIT PARAGRAPH / EXIT SECTION は段落・章の終わりへ進む (2002 規格、Enterprise COBOL)
exitStatement
    : EXIT (PROGRAM | PERFORM CYCLE? | PARAGRAPH | SECTION)?
    ;

// 段落を呼ぶ形と、その場に本体を書く形の 2 つがある。
// PERFORM のあとが段落名か、繰り返しの指定かで分かれる
performStatement
    : PERFORM procedureReference performPhrase?
    | PERFORM performPhrase? statement* END_PERFORM
    ;

procedureReference
    : paragraphName ((THRU | THROUGH) paragraphName)?
    ;

performPhrase
    : arithmeticOperand TIMES
    // UNTIL EXIT は終わりの条件を持たない。抜けるのは EXIT PERFORM か GO TO である
    | performTest? UNTIL (EXIT | condition)
    | performTest? varyingPhrase varyingAfterPhrase*
    ;

performTest
    : WITH? TEST (BEFORE | AFTER)
    ;

// VARYING の入れ子。AFTER のたびに内側の繰り返しが 1 段深くなる
varyingPhrase
    : VARYING varyingSpec
    ;

varyingAfterPhrase
    : AFTER varyingSpec
    ;

varyingSpec
    : identifier FROM arithmeticOperand BY arithmeticOperand UNTIL condition
    ;

// ---- 算術文 ----
//
// GIVING の有無で被演算子の役割が変わる。TO / FROM のあとに並ぶものは、
// GIVING があれば被演算子、なければ受取項目である。文法では区別せず、
// 意味解析で振り分ける

// CORRESPONDING の形は受取項目が 1 つだけである。名前の合う組ごとに 1 回ずつ計算する
addStatement
    : ADD (CORRESPONDING | CORR) identifier TO roundedTarget
      sizeErrorPhrases END_ADD?
    | ADD arithmeticOperand+ (TO roundedOperand+)? (GIVING roundedTarget+)?
      sizeErrorPhrases END_ADD?
    ;

subtractStatement
    : SUBTRACT (CORRESPONDING | CORR) identifier FROM roundedTarget
      sizeErrorPhrases END_SUBTRACT?
    | SUBTRACT arithmeticOperand+ FROM roundedOperand+ (GIVING roundedTarget+)?
      sizeErrorPhrases END_SUBTRACT?
    ;

multiplyStatement
    : MULTIPLY arithmeticOperand BY roundedOperand+ (GIVING roundedTarget+)?
      sizeErrorPhrases END_MULTIPLY?
    ;

// REMAINDER の形は商と剰余を 1 つずつ取る。GIVING は省略できない
divideStatement
    : DIVIDE arithmeticOperand (INTO | BY) arithmeticOperand
      GIVING roundedTarget REMAINDER roundedTarget
      sizeErrorPhrases END_DIVIDE?
    | DIVIDE arithmeticOperand (INTO | BY) roundedOperand+ (GIVING roundedTarget+)?
      sizeErrorPhrases END_DIVIDE?
    ;

// COMPUTE だけが式を取る。ほかの算術文は被演算子の並びである
computeStatement
    : COMPUTE roundedTarget+ EQUAL_SIGN expression sizeErrorPhrases END_COMPUTE?
    ;

// ---- 算術式 ----
//
// 優先順位は高いほうから 単項符号、べき乗、乗除、加減 である。ANTLR の左再帰では
// 先に書いた選択肢ほど優先順位が高い。
// COBOL は演算子の前後に空白を要求するため、`A-B` は 1 つの利用者定義語になる。
// 字句の切り出しはプリプロセッサが済ませており、ここでは並びを見るだけである

expression
    : (PLUS_SIGN | MINUS_SIGN) expression              # unaryExpression
    | <assoc=right> expression POWER_SIGN expression   # powerExpression
    | expression (TIMES_SIGN | DIVIDE_SIGN) expression # multiplicativeExpression
    | expression (PLUS_SIGN | MINUS_SIGN) expression   # additiveExpression
    | LPAREN expression RPAREN                         # parenthesizedExpression
    | arithmeticOperand                                # operandExpression
    ;

// ON SIZE ERROR / NOT ON SIZE ERROR は片方だけでも両方でも書ける
sizeErrorPhrases
    : onSizeErrorPhrase? notOnSizeErrorPhrase?
    ;

onSizeErrorPhrase
    : ON? SIZE ERROR statement+
    ;

notOnSizeErrorPhrase
    : NOT ON? SIZE ERROR statement+
    ;

arithmeticOperand
    : functionCall
    | identifier
    | literal
    ;

// 組み込み関数の呼び出し (要件 FR-070)。
//
// 引数の区切りのコンマは飾りであり、SourceTokenSource が落としている。
// 区切っているのは空白のほうである。COBOL では 2 項の演算子は前後に空白を置き、
// 単項の符号は後ろに空白を置かない。したがって字句の切れ目に差が残り、
// 「11, -5」は 2 個、「11 - 5」は 1 個の引数になる。
functionCall
    // TRIM は引数のあとに LEADING / TRAILING を書いて、削る側を選べる
    : FUNCTION functionName
      (LPAREN expression (COMMA? expression)* (LEADING | TRAILING)? RPAREN)?
      referenceModifier?
    ;

// 予約語と綴りが同じ関数名は、ここに並べて拾う
functionName
    : IDENTIFIER
    | RANDOM
    | DATE
    | DAY
    | SUM
    | SIGN
    | BYTE_LENGTH
    ;

// GIVING がなければ受取項目になるため、ROUNDED を書ける
roundedOperand
    : arithmeticOperand ROUNDED?
    ;

roundedTarget
    : identifier ROUNDED?
    ;
