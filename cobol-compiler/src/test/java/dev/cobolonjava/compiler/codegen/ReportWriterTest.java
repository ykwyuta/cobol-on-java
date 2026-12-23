package dev.cobolonjava.compiler.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.cobolonjava.compiler.CobolCompiler;
import dev.cobolonjava.runtime.codepage.CodePages;
import dev.cobolonjava.runtime.file.DataSetCatalog;
import dev.cobolonjava.runtime.program.CobolProgram;
import dev.cobolonjava.runtime.program.ProgramContext;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 報告書作成機能 (要件 FR-214)。
 *
 * <p>数え札の動きは<b>NIST CCVS85 の RW101A から RW104A が決めている</b>。
 * {@code INITIATE} のあと {@code LINE-COUNTER} は 0、{@code PAGE-COUNTER} は 1 になり、
 * {@code GENERATE} のあと {@code LINE-COUNTER} は<b>その行を置いた行番号</b>に等しい。
 *
 * <p>紙の上の姿も見る。数え札だけ合っていて紙が違う、ということが起こりうるからである。
 * 改頁は 1 バイトの改頁文字だけの行で表す (暫定判断 P-063)。
 */
@Tag("V1")
class ReportWriterTest {

    private static final String FILE = "MAIN.cbl";

    @TempDir
    Path directory;

    private static final class GeneratedLoader extends ClassLoader {

        private GeneratedLoader() {
            super(ReportWriterTest.class.getClassLoader());
        }

        Class<?> define(String name, byte[] classFile) {
            return defineClass(name, classFile, 0, classFile.length);
        }
    }

    private static String program(List<String> report, String... procedure) {
        StringBuilder sb = new StringBuilder();
        for (String line : List.of(
                "IDENTIFICATION DIVISION.",
                "PROGRAM-ID. REPORTER.",
                "ENVIRONMENT DIVISION.",
                "INPUT-OUTPUT SECTION.",
                "FILE-CONTROL.",
                "    SELECT RPT-FILE ASSIGN TO RPTDD.",
                "DATA DIVISION.",
                "FILE SECTION.",
                "FD  RPT-FILE",
                "    REPORT IS SALES-REPORT.",
                "WORKING-STORAGE SECTION.",
                "01  WS-N     PIC 9(4).",
                "01  WS-TEXT  PIC X(6) VALUE 'ITEM-A'.",
                "REPORT SECTION.")) {
            FixedFormatSource.append(sb, line);
        }
        for (String line : report) {
            FixedFormatSource.append(sb, line);
        }
        for (String line : List.of(
                "PROCEDURE DIVISION.",
                "MAIN-START.",
                "    OPEN OUTPUT RPT-FILE.")) {
            FixedFormatSource.append(sb, line);
        }
        for (String line : procedure) {
            FixedFormatSource.append(sb, line);
        }
        for (String line : List.of(
                "    CLOSE RPT-FILE",
                "    STOP RUN.")) {
            FixedFormatSource.append(sb, line);
        }
        return sb.toString();
    }

    private String run(String source) {
        CobolCompiler.Result result = CobolCompiler.standard().compile(FILE, source);
        assertTrue(result.succeeded(), () -> "unexpected diagnostics: " + result.diagnostics());
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        try {
            Class<?> type = new GeneratedLoader().define(result.className(), result.classFile());
            CobolProgram program = (CobolProgram) type.getDeclaredConstructor().newInstance();
            program.runFresh(ProgramContext.capturing(sink)
                    .withCatalog(new DataSetCatalog(directory)));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("cannot load the generated program", e);
        }
        return sink.toString(StandardCharsets.UTF_8).replace(System.lineSeparator(), "|");
    }

    /** この試験の報告書の行の幅。{@code COLUMN 1} に {@code PIC X(6)} を置いている。 */
    private static final int WIDTH = 6;

    /**
     * 書き出した紙。行の切れ目を {@code |}、改頁を {@code ^} で表す。
     *
     * <p>データセットは決まった長さのレコードの並びで、行の区切り文字を持たない。
     * 報告書のファイルは印刷ファイルなので、レコードは幅より 1 バイト長く、頭が ASA の
     * 制御文字である (空白は 1 行、0 は 2 行、- は 3 行送ってから印字、1 は改頁)。
     * 送った分の空行と改頁を行に戻して読む。中身はホストの符号系で読む。
     */
    private String paper() {
        try {
            byte[] bytes = Files.readAllBytes(directory.resolve("RPTDD"));
            StringBuilder out = new StringBuilder();
            for (int at = 0; at < bytes.length; at += WIDTH + 1) {
                byte[] record = new byte[Math.min(WIDTH + 1, bytes.length - at)];
                System.arraycopy(bytes, at, record, 0, record.length);
                String line = CodePages.DEFAULT.decode(record);
                out.append(switch (line.charAt(0)) {
                    case '1' -> "^|";
                    case '0' -> "|";
                    case '-' -> "||";
                    default -> "";
                });
                out.append(line.substring(1).stripTrailing()).append('|');
            }
            return out.toString();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static final List<String> ONE_DETAIL = List.of(
            "RD  SALES-REPORT",
            "    PAGE LIMIT IS 4 LINES.",
            "01  SALES-LINE",
            "    TYPE IS DETAIL.",
            "    03  LINE NUMBER IS PLUS 1",
            "        COLUMN NUMBER IS 1",
            "        PIC X(6)",
            "        SOURCE IS WS-TEXT.");

    @Test
    @DisplayName("INITIATE のあと LINE-COUNTER は 0、PAGE-COUNTER は 1 (FR-214)")
    void initiateResetsTheCounters() {
        // RW101A INIT-TEST-01 / 02 がこの 2 つだけを確かめている
        assertEquals("0000|0001|", run(program(ONE_DETAIL,
                "    INITIATE SALES-REPORT",
                "    MOVE LINE-COUNTER TO WS-N DISPLAY WS-N",
                "    MOVE PAGE-COUNTER TO WS-N DISPLAY WS-N",
                "    TERMINATE SALES-REPORT.")));
    }

    @Test
    @DisplayName("GENERATE のあと LINE-COUNTER はその行を置いた行番号 (FR-214)")
    void lineCounterFollowsThePresentedLine() {
        // RW101A GENER-DETAIL-LINE が「LINE-COUNTER = 置いた行番号」を数え上げている
        assertEquals("0001|0002|0003|", run(program(ONE_DETAIL,
                "    INITIATE SALES-REPORT",
                "    GENERATE SALES-LINE",
                "    MOVE LINE-COUNTER TO WS-N DISPLAY WS-N",
                "    GENERATE SALES-LINE",
                "    MOVE LINE-COUNTER TO WS-N DISPLAY WS-N",
                "    GENERATE SALES-LINE",
                "    MOVE LINE-COUNTER TO WS-N DISPLAY WS-N",
                "    TERMINATE SALES-REPORT.")));
    }

    @Test
    @DisplayName("紙の上には 1 行に 1 本ずつ並ぶ (FR-214)")
    void theLinesArePresentedOnPaper() {
        run(program(ONE_DETAIL,
                "    INITIATE SALES-REPORT",
                "    GENERATE SALES-LINE",
                "    GENERATE SALES-LINE",
                "    TERMINATE SALES-REPORT."));
        assertEquals("ITEM-A|ITEM-A|", paper());
    }

    @Test
    @DisplayName("LAST DETAIL を越えると頁を改め、PAGE-COUNTER が 1 増える (FR-214)")
    void passingTheLastDetailTurnsThePage() {
        // 紙は 4 行。5 本目は次の頁の 1 行目に来る
        assertEquals("0004|0001|0001|0002|", run(program(ONE_DETAIL,
                "    INITIATE SALES-REPORT",
                "    GENERATE SALES-LINE",
                "    GENERATE SALES-LINE",
                "    GENERATE SALES-LINE",
                "    GENERATE SALES-LINE",
                "    MOVE LINE-COUNTER TO WS-N DISPLAY WS-N",
                "    MOVE PAGE-COUNTER TO WS-N DISPLAY WS-N",
                "    GENERATE SALES-LINE",
                "    MOVE LINE-COUNTER TO WS-N DISPLAY WS-N",
                "    MOVE PAGE-COUNTER TO WS-N DISPLAY WS-N",
                "    TERMINATE SALES-REPORT.")));
        // 改頁のあとに空行は出ない。改頁の行のすぐ次が 5 本目である
        assertEquals("ITEM-A|ITEM-A|ITEM-A|ITEM-A|^|ITEM-A|", paper());
    }

    private static final List<String> HEADED = List.of(
            "RD  SALES-REPORT",
            "    PAGE LIMIT 6 LINES",
            "    HEADING 1",
            "    FIRST DETAIL 3",
            "    LAST DETAIL 5.",
            "01  SALES-HEAD",
            "    LINE NUMBER IS 1",
            "    TYPE IS PAGE HEADING.",
            "    03  COLUMN 1 PIC X(6) VALUE 'HEADER'.",
            "01  SALES-LINE",
            "    LINE NUMBER IS PLUS 1",
            "    TYPE IS DETAIL.",
            "    03  COLUMN 1 PIC X(6) SOURCE IS WS-TEXT.");

    @Test
    @DisplayName("最初の GENERATE が頁の見出しを先に置く (FR-214)")
    void theFirstGenerateAlsoPresentsThePageHeading() {
        // 見出しは 1 行目、本文は FIRST DETAIL の 3 行目から始まる
        assertEquals("0001|0003|", run(program(HEADED,
                "    INITIATE SALES-REPORT",
                "    MOVE LINE-COUNTER TO WS-N",
                "    GENERATE SALES-LINE",
                "    MOVE 1 TO WS-N DISPLAY WS-N",
                "    MOVE LINE-COUNTER TO WS-N DISPLAY WS-N",
                "    TERMINATE SALES-REPORT.")));
        assertEquals("HEADER||ITEM-A|", paper());
    }

    @Test
    @DisplayName("頁を改めるたびに見出しを置き直す (FR-214)")
    void thePageHeadingIsPresentedOnEveryPage() {
        run(program(HEADED,
                "    INITIATE SALES-REPORT",
                "    GENERATE SALES-LINE",
                "    GENERATE SALES-LINE",
                "    GENERATE SALES-LINE",
                "    GENERATE SALES-LINE",
                "    TERMINATE SALES-REPORT."));
        // 3・4・5 行目まで置いて頁を改め、次の頁は見出しと 3 行目
        assertEquals("HEADER||ITEM-A|ITEM-A|ITEM-A|^|HEADER||ITEM-A|", paper());
    }

    @Test
    @DisplayName("制御の切れ目で小計を置き、合計を上の切れ目へ繰り上げる (FR-214)")
    void controlBreaksPresentSubtotals() {
        List<String> report = List.of(
                "RD  SALES-REPORT",
                "    CONTROLS ARE FINAL WS-TEXT.",
                "01  SALES-LINE TYPE DETAIL LINE PLUS 1.",
                "    03  COLUMN 1 PIC X(1) SOURCE WS-TEXT GROUP INDICATE.",
                "    03  COLUMN 2 PIC Z(4)9 SOURCE WS-N.",
                "01  TYPE CONTROL HEADING WS-TEXT LINE PLUS 1.",
                "    03  COLUMN 1 PIC X(6) SOURCE WS-TEXT.",
                "01  TYPE CONTROL FOOTING WS-TEXT LINE PLUS 1.",
                "    03  COLUMN 1 PIC X(1) SOURCE WS-TEXT.",
                "    03  SUB-T COLUMN 2 PIC Z(4)9 SUM WS-N.",
                "01  TYPE CF FINAL LINE PLUS 1.",
                "    03  COLUMN 1 PIC X(1) VALUE '*'.",
                "    03  COLUMN 2 PIC Z(4)9 SUM SUB-T.");
        run(program(report,
                "    INITIATE SALES-REPORT",
                "    MOVE 'A' TO WS-TEXT MOVE 1 TO WS-N GENERATE SALES-LINE",
                "    MOVE 2 TO WS-N GENERATE SALES-LINE",
                "    MOVE 'B' TO WS-TEXT MOVE 5 TO WS-N GENERATE SALES-LINE",
                "    TERMINATE SALES-REPORT."));
        // 脚注の制御項目は、切れ目の前の値である。GROUP INDICATE は切れ目のあとの 1 回だけ出る
        assertEquals("A|A    1|     2|A    3|B|B    5|B    5|*    8|", paper());
    }

    @Test
    @DisplayName("GENERATE 報告書名は本文を置かずに、切れ目と合計だけを進める (FR-214)")
    void summaryReportingOmitsDetails() {
        List<String> report = List.of(
                "RD  SALES-REPORT CONTROL IS WS-TEXT.",
                "01  SALES-LINE TYPE DETAIL LINE PLUS 1.",
                "    03  COLUMN 1 PIC X(6) SOURCE WS-TEXT.",
                "01  TYPE CONTROL FOOTING WS-TEXT LINE PLUS 1.",
                "    03  COLUMN 1 PIC X(1) SOURCE WS-TEXT.",
                "    03  COLUMN 2 PIC Z(4)9 SUM WS-N.");
        run(program(report,
                "    INITIATE SALES-REPORT",
                "    MOVE 'A' TO WS-TEXT MOVE 1 TO WS-N GENERATE SALES-REPORT",
                "    MOVE 2 TO WS-N GENERATE SALES-REPORT",
                "    MOVE 'B' TO WS-TEXT GENERATE SALES-REPORT",
                "    TERMINATE SALES-REPORT."));
        assertEquals("A    3|B    2|", paper());
    }

    @Test
    @DisplayName("1 つの段落に GENERATE を何度書いても、メソッドの大きさの上限を越えない")
    void manyGeneratesShareOneRoutine() {
        String[] procedure = new String[62];
        java.util.Arrays.fill(procedure, "    GENERATE SALES-LINE");
        procedure[0] = "    INITIATE SALES-REPORT";
        procedure[61] = "    TERMINATE SALES-REPORT.";
        run(program(HEADED, procedure));
        assertTrue(paper().startsWith("HEADER||ITEM-A|"));
    }

    @Test
    @DisplayName("CONTROL 句に無い項目の制御の脚注は断る (FR-214)")
    void anUnknownControlIsRefused() {
        CobolCompiler.Result result = CobolCompiler.standard().compile(FILE, program(List.of(
                "RD  SALES-REPORT CONTROL IS WS-TEXT.",
                "01  TYPE CONTROL FOOTING WS-N LINE PLUS 1.",
                "    03  COLUMN 1 PIC X(6) SOURCE IS WS-TEXT."),
                "    INITIATE SALES-REPORT",
                "    TERMINATE SALES-REPORT."));
        assertFalse(result.succeeded());
        assertTrue(result.diagnostics().toString().contains("CONTROL"), result.diagnostics().toString());
    }

    private static final List<String> SUBTOTALS = List.of(
            "RD  SALES-REPORT CONTROL IS WS-TEXT.",
            "01  SALES-LINE TYPE DETAIL LINE PLUS 1.",
            "    03  COLUMN 1 PIC X(1) SOURCE WS-TEXT.",
            "    03  COLUMN 2 PIC Z(4)9 SOURCE WS-N.",
            "01  SUB-LINE TYPE CONTROL FOOTING WS-TEXT LINE PLUS 1.",
            "    03  COLUMN 1 PIC X(1) VALUE '*'.",
            "    03  SUB-T COLUMN 2 PIC Z(4)9 SUM WS-N.");

    private static String withDeclarative(String source, String... section) {
        StringBuilder declarative = new StringBuilder();
        FixedFormatSource.append(declarative, "PROCEDURE DIVISION.");
        FixedFormatSource.append(declarative, "DECLARATIVES.");
        for (String line : section) {
            FixedFormatSource.append(declarative, line);
        }
        FixedFormatSource.append(declarative, "END DECLARATIVES.");
        FixedFormatSource.append(declarative, "MAIN-PART SECTION.");
        StringBuilder division = new StringBuilder();
        FixedFormatSource.append(division, "PROCEDURE DIVISION.");
        return source.replace(division, declarative);
    }

    @Test
    @DisplayName("USE BEFORE REPORTINGの節は集団を置く直前に動き、SUPPRESS PRINTINGはその1回だけ行も行番号も進めない")
    void useBeforeReportingCanSuppressAGroup() {
        String printed = run(withDeclarative(program(SUBTOTALS,
                "    INITIATE SALES-REPORT",
                "    MOVE 'A' TO WS-TEXT MOVE 1 TO WS-N GENERATE SALES-LINE",
                "    MOVE 'B' TO WS-TEXT MOVE 5 TO WS-N GENERATE SALES-LINE",
                "    MOVE 'C' TO WS-TEXT MOVE 7 TO WS-N GENERATE SALES-LINE",
                "    TERMINATE SALES-REPORT."),
                "SUB-SEC SECTION.",
                "    USE BEFORE REPORTING SUB-LINE.",
                "SUB-PARA.",
                "    DISPLAY WS-TEXT LINE-COUNTER.",
                "    IF WS-TEXT = 'B' SUPPRESS PRINTING."));
        // 制御の脚注の節からは、切れ目の前の制御項目が見える
        assertEquals("A    1|*    1|B    5|C    7|*    7|", paper());
        String[] lines = printed.split("\\|");
        assertEquals(3, lines.length, printed);
        assertTrue(lines[0].startsWith("A") && lines[1].startsWith("B") && lines[2].startsWith("C"), printed);
        assertTrue(lines[2].endsWith("4"), printed);
    }

    @Test
    @DisplayName("SUPPRESSはUSE BEFORE REPORTINGの節の外では断り、節の中のGENERATEと未定義の集団も断る")
    void useBeforeReportingIsChecked() {
        assertRefused(program(SUBTOTALS, "    SUPPRESS PRINTING."), "SUPPRESS PRINTING can appear only");
        assertRefused(withDeclarative(program(SUBTOTALS, "    CONTINUE."),
                "SUB-SEC SECTION.", "    USE BEFORE REPORTING NO-LINE.", "SUB-PARA.", "    CONTINUE."),
                "undefined report group");
        assertRefused(withDeclarative(program(SUBTOTALS, "    CONTINUE."),
                "SUB-SEC SECTION.", "    USE BEFORE REPORTING SUB-LINE.", "SUB-PARA.",
                "    GENERATE SALES-LINE."), "GENERATE cannot appear");
    }

    private static void assertRefused(String source, String message) {
        CobolCompiler.Result result = CobolCompiler.standard().compile(FILE, source);
        assertFalse(result.succeeded());
        assertTrue(result.diagnostics().toString().contains(message), () -> result.diagnostics().toString());
    }
}
