package dev.cobolonjava.job;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.cobolonjava.runtime.codepage.CodePages;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code ICETOOL} (要件 FR-137)。
 *
 * <p>整列そのものは持たず、{@code SORT} を呼び出す。足しているのは「同じ入力を何度も通す」
 * 「重なりを見つける」「数える」という、整列の周りの仕事である。
 */
@Tag("V1")
class IcetoolTest {

    @TempDir
    Path directory;

    private ByteArrayOutputStream sink;

    private JobRunner.Result run(String... cards) {
        sink = new ByteArrayOutputStream();
        dev.cobolonjava.job.jcl.Jcl.Result parsed = dev.cobolonjava.job.jcl.Jcl.read(
                String.join("\n", cards));
        assertTrue(parsed.succeeded(), () -> parsed.diagnostics().toString());
        return JobRunner.at(directory.resolve("work"), IcetoolTest.class.getClassLoader(), sink)
                .withBase(directory)
                .run(parsed.job());
    }

    private String output() {
        return sink.toString(StandardCharsets.UTF_8).replace(System.lineSeparator(), "|");
    }

    private void write(String name, String content, int length) {
        try {
            Files.write(directory.resolve(name), CodePages.DEFAULT.encode(content));
            Files.write(directory.resolve(name + ".meta"),
                    ("recfm=F\nlrecl=" + length + "\ncodepage=IBM-1047\n")
                            .getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 前の実行が作ったものを消す。残っていれば {@code NEW} が誤りになる。 */
    private void discard(String name) {
        try {
            Files.deleteIfExists(directory.resolve(name));
            Files.deleteIfExists(directory.resolve(name + ".meta"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private String read(String name) {
        try {
            return CodePages.DEFAULT.decode(Files.readAllBytes(directory.resolve(name)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 覚え書きのサイドカー。ホストのデータではないので、そのままの文字で読む。 */
    private String meta(String name) {
        try {
            return Files.readString(directory.resolve(name + ".meta"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** {@code TOOLIN} を与える 1 ステップ。 */
    private JobRunner.Result tool(String[] dds, String... toolin) {
        String[] cards = new String[3 + dds.length + toolin.length];
        cards[0] = "//J        JOB  (ACCT)";
        cards[1] = "//STEP1    EXEC PGM=ICETOOL";
        System.arraycopy(dds, 0, cards, 2, dds.length);
        cards[2 + dds.length] = "//TOOLIN   DD   *";
        System.arraycopy(toolin, 0, cards, 3 + dds.length, toolin.length);
        return run(cards);
    }

    // ---- 写し ----

    @Test
    @DisplayName("COPY は FROM を TO へ写す (FR-137)")
    void copyMovesTheDataSet() {
        write("IN.DAT", "AAAAABBBBB", 5);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  COPY FROM(IN) TO(OUT)");

        assertEquals(0, result.returnCode());
        assertEquals("AAAAABBBBB", read("OUT.DAT"));
    }

    @Test
    @DisplayName("TO は複数書ける (FR-137)")
    void copyCanNameSeveralOutputs() {
        write("IN.DAT", "AAAAA", 5);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//ONE      DD   DSN=ONE.DAT,DISP=(NEW,CATLG)",
            "//TWO      DD   DSN=TWO.DAT,DISP=(NEW,CATLG)"},
                "  COPY FROM(IN) TO(ONE,TWO)");

        assertEquals(0, result.returnCode());
        assertEquals("AAAAA", read("ONE.DAT"));
        assertEquals("AAAAA", read("TWO.DAT"));
    }

    // ---- 整列は SORT へ委ねる ----

    @Test
    @DisplayName("SORT は USING の制御文で SORT を呼ぶ (FR-137)")
    void sortDelegatesToTheSortUtility() {
        write("IN.DAT", "CCCAAABBB", 3);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)",
            "//CTL1CNTL DD   *",
            "  SORT FIELDS=(1,3,CH,A)",
            "/*"},
                "  SORT FROM(IN) TO(OUT) USING(CTL1)");

        assertEquals(0, result.returnCode());
        assertEquals("AAABBBCCC", read("OUT.DAT"));
    }

    @Test
    @DisplayName("COPY も USING の制御文を通せる (FR-137)")
    void copyCanUseControlStatements() {
        write("IN.DAT", "A1B2A3", 2);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)",
            "//CTL1CNTL DD   *",
            "  SORT FIELDS=COPY",
            "  INCLUDE COND=(1,1,CH,EQ,C'A')",
            "/*"},
                "  COPY FROM(IN) TO(OUT) USING(CTL1)");

        assertEquals(0, result.returnCode());
        assertEquals("A1A3", read("OUT.DAT"));
    }

    @Test
    @DisplayName("USING を書かない SORT は誤りである (FR-137)")
    void sortNeedsUsing() {
        write("IN.DAT", "AAA", 3);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  SORT FROM(IN) TO(OUT)");

        assertEquals(12, result.returnCode());
        assertTrue(output().contains("SORT NEEDS USING"), output());
    }

    // ---- 数える ----

    @Test
    @DisplayName("COUNT は件数を出す (FR-137)")
    void countReportsTheNumberOfRecords() {
        write("IN.DAT", "AAABBBCCC", 3);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR"},
                "  COUNT FROM(IN)");

        assertEquals(0, result.returnCode());
        assertTrue(output().contains("RECORD COUNT: 3"), output());
    }

    @Test
    @DisplayName("COUNT の条件は、当てはまるときに復帰コードを立てる (FR-137)")
    void countSetsTheCodeWhenTheCriterionIsMet() {
        write("IN.DAT", "AAA", 3);
        String[] in = {"//IN       DD   DSN=IN.DAT,DISP=SHR"};

        // DFSORT の手引き: EMPTY は「0 件なら 12」。以前は逆に立てていた
        assertEquals(0, tool(in, "  COUNT FROM(IN) EMPTY").returnCode());
        assertEquals(12, tool(in, "  COUNT FROM(IN) NOTEMPTY").returnCode());
        assertEquals(4, tool(in, "  COUNT FROM(IN) NOTEMPTY RC4").returnCode());
        assertEquals(8, tool(in, "  COUNT FROM(IN) NOTEQUAL(5) RC8").returnCode());
        assertEquals(12, tool(in, "  COUNT FROM(IN) ADD(2) EQUAL(3)").returnCode());
        assertEquals(12, tool(in, "  COUNT FROM(IN) SUB(1) EMPTY").returnCode());
    }

    @Test
    @DisplayName("HIGHER は件数が多すぎるときを言う (FR-137)")
    void higherComparesTheCount() {
        write("IN.DAT", "AAABBB", 3);

        assertEquals(12, tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR"},
                "  COUNT FROM(IN) HIGHER(1)").returnCode());
        assertEquals(0, tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR"},
                "  COUNT FROM(IN) HIGHER(5)").returnCode());
    }

    // ---- 選ぶ ----

    @Test
    @DisplayName("SELECT NODUPS は 1 件しかないものを取る (FR-137)")
    void selectNodupsTakesTheSingletons() {
        write("IN.DAT", "A1A2B1C1C2", 2);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  SELECT FROM(IN) TO(OUT) ON(1,1,CH) NODUPS");

        assertEquals(0, result.returnCode());
        assertEquals("B1", read("OUT.DAT"));
    }

    @Test
    @DisplayName("SELECT ALLDUPS は重なっているものすべてを取る (FR-137)")
    void selectAlldupsTakesTheDuplicates() {
        write("IN.DAT", "A1A2B1C1C2", 2);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  SELECT FROM(IN) TO(OUT) ON(1,1,CH) ALLDUPS");

        assertEquals(0, result.returnCode());
        assertEquals("A1A2C1C2", read("OUT.DAT"));
    }

    @Test
    @DisplayName("SELECT FIRST は各組の先頭を取る (FR-137)")
    void selectFirstTakesTheHeadOfEachGroup() {
        write("IN.DAT", "A1A2B1C1C2", 2);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  SELECT FROM(IN) TO(OUT) ON(1,1,CH) FIRST");

        assertEquals(0, result.returnCode());
        assertEquals("A1B1C1", read("OUT.DAT"));
    }

    @Test
    @DisplayName("SELECT HIGHER は組の大きさで選ぶ (FR-137)")
    void selectHigherComparesTheGroupSize() {
        write("IN.DAT", "A1A2A3B1", 2);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  SELECT FROM(IN) TO(OUT) ON(1,1,CH) HIGHER(2)");

        assertEquals(0, result.returnCode());
        assertEquals("A1A2A3", read("OUT.DAT"));
    }

    @Test
    @DisplayName("選び方を書かない SELECT は誤りである (FR-137)")
    void selectNeedsAWayToChoose() {
        write("IN.DAT", "A1", 2);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  SELECT FROM(IN) TO(OUT) ON(1,1,CH)");

        assertEquals(12, result.returnCode());
        assertTrue(output().contains("NEEDS A WAY TO CHOOSE"), output());
    }

    // ---- 見せる ----

    @Test
    @DisplayName("DISPLAY は場所の値を並べる (FR-137)")
    void displayListsTheFields() {
        write("IN.DAT", "SMITH   00300JONES   00100", 13);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//LIST     DD   DSN=LIST.TXT,DISP=(NEW,CATLG)"},
                "  DISPLAY FROM(IN) LIST(LIST) TITLE('SALES') -",
                "    ON(1,8,CH) ON(9,5,ZD)");

        assertEquals(0, result.returnCode());
        String listing = read("LIST.TXT");
        assertTrue(listing.contains("SALES"), listing);
        assertTrue(listing.contains("SMITH     300"), listing);
        assertTrue(listing.contains("JONES     100"), listing);
    }

    @Test
    @DisplayName("OCCUR は値ごとの件数を並べる (FR-137)")
    void occurCountsEachValue() {
        write("IN.DAT", "A1B2A3A4", 2);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//LIST     DD   DSN=LIST.TXT,DISP=(NEW,CATLG)"},
                "  OCCUR FROM(IN) LIST(LIST) ON(1,1,CH) ON(VALCNT)");

        assertEquals(0, result.returnCode());
        String listing = read("LIST.TXT");
        assertTrue(listing.contains("A" + " ".repeat(16) + "3"), listing);
        assertTrue(listing.contains("B" + " ".repeat(16) + "1"), listing);
    }

    // ---- MODE ----

    @Test
    @DisplayName("既定では失敗した操作のところで打ち切る (FR-137)")
    void theSequenceStopsOnAFailure() {
        write("IN.DAT", "AAA", 3);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  COUNT FROM(IN) NOTEMPTY",
                "  COPY FROM(IN) TO(OUT)");

        assertEquals(12, result.returnCode());
        assertTrue(output().contains("SEQUENCE STOPPED"), output());
        // 打ち切ったので写しは動いていない。割当てで作った空のままである
        assertEquals("", read("OUT.DAT"));
    }

    @Test
    @DisplayName("MODE CONTINUE なら最後まで通す (FR-137)")
    void continueRunsTheRest() {
        write("IN.DAT", "AAA", 3);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  MODE CONTINUE",
                "  COUNT FROM(IN) NOTEMPTY",
                "  COPY FROM(IN) TO(OUT)");

        assertEquals(12, result.returnCode());
        assertFalse(output().contains("SEQUENCE STOPPED"), output());
        assertEquals("AAA", read("OUT.DAT"));
    }

    // ---- 併合 ----

    @Test
    @DisplayName("MERGE は整列済みの入力をまとめる (FR-137, 暫定判断 P-047 の解消)")
    void mergeJoinsSortedInputs() {
        write("ONE.DAT", "AAACCC", 3);
        write("TWO.DAT", "BBBDDD", 3);

        JobRunner.Result result = tool(new String[] {
            "//IN1      DD   DSN=ONE.DAT,DISP=SHR",
            "//IN2      DD   DSN=TWO.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)",
            "//CTL1CNTL DD   *",
            "  MERGE FIELDS=(1,3,CH,A)",
            "/*"},
                "  MERGE FROM(IN1,IN2) TO(OUT) USING(CTL1)");

        assertEquals(0, result.returnCode());
        assertEquals("AAABBBCCCDDD", read("OUT.DAT"));
    }

    @Test
    @DisplayName("USING を書かない MERGE は誤りである (FR-137)")
    void mergeNeedsUsing() {
        write("ONE.DAT", "AAA", 3);

        JobRunner.Result result = tool(new String[] {
            "//IN1      DD   DSN=ONE.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  MERGE FROM(IN1) TO(OUT)");

        assertEquals(12, result.returnCode());
        assertTrue(output().contains("MERGE NEEDS FROM, TO AND USING"), output());
    }

    // ---- 数を答える ----

    @Test
    @DisplayName("STATS は最小・最大・平均・合計を出す (FR-137, 暫定判断 P-047 の解消)")
    void statsReportsTheSpread() {
        write("IN.DAT", "010020030", 3);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR"},
                "  STATS FROM(IN) ON(1,3,ZD)");

        assertEquals(0, result.returnCode());
        assertTrue(output().contains("MINIMUM: 10, MAXIMUM: 30"), output());
        assertTrue(output().contains("AVERAGE: 20, TOTAL: 60"), output());
    }

    @Test
    @DisplayName("STATS の平均は切り捨てる (FR-137)")
    void statsTruncatesTheAverage() {
        write("IN.DAT", "010020031", 3);

        tool(new String[] {"//IN       DD   DSN=IN.DAT,DISP=SHR"},
                "  STATS FROM(IN) ON(1,3,ZD)");

        assertTrue(output().contains("AVERAGE: 20, TOTAL: 61"), output());
    }

    @Test
    @DisplayName("STATS はデータセットを作らない (FR-137)")
    void statsWritesNothing() {
        write("IN.DAT", "010", 3);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR"},
                "  STATS FROM(IN) ON(1,3,ZD)");

        assertEquals(0, result.returnCode());
        assertFalse(Files.exists(directory.resolve("OUT.DAT")));
    }

    @Test
    @DisplayName("RANGE は範囲に入る値を数える (FR-137, 暫定判断 P-047 の解消)")
    void rangeCountsTheValuesInside() {
        write("IN.DAT", "010020030", 3);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR"},
                "  RANGE FROM(IN) ON(1,3,ZD) HIGHER(15)");

        assertEquals(0, result.returnCode());
        assertTrue(output().contains("NUMBER OF VALUES IN RANGE: 2"), output());
    }

    @Test
    @DisplayName("RANGE は数が合わなくても復帰コードを立てない (FR-137)")
    void rangeNeverFails() {
        write("IN.DAT", "010020030", 3);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR"},
                "  RANGE FROM(IN) ON(1,3,ZD) HIGHER(99)");

        assertEquals(0, result.returnCode());
        assertTrue(output().contains("NUMBER OF VALUES IN RANGE: 0"), output());
    }

    @Test
    @DisplayName("範囲を書かない RANGE は誤りである (FR-137)")
    void rangeNeedsABound() {
        write("IN.DAT", "010", 3);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR"},
                "  RANGE FROM(IN) ON(1,3,ZD)");

        assertEquals(12, result.returnCode());
        assertTrue(output().contains("RANGE NEEDS HIGHER"), output());
    }

    @Test
    @DisplayName("UNIQUE は違う値の数を出す (FR-137, 暫定判断 P-047 の解消)")
    void uniqueCountsDistinctValues() {
        write("IN.DAT", "AABBAA", 2);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR"},
                "  UNIQUE FROM(IN) ON(1,2,CH)");

        assertEquals(0, result.returnCode());
        assertTrue(output().contains("NUMBER OF UNIQUE VALUES: 2"), output());
    }

    @Test
    @DisplayName("VERIFY は読める 10 進数を通す (FR-137, 暫定判断 P-047 の解消)")
    void verifyPassesSoundDecimals() {
        write("IN.DAT", "123456", 3);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR"},
                "  VERIFY FROM(IN) ON(1,3,ZD)");

        assertEquals(0, result.returnCode());
        assertTrue(output().contains("INVALID DECIMAL VALUES: 0"), output());
    }

    @Test
    @DisplayName("VERIFY は読めない 10 進数を報せる (FR-137, FR-141)")
    void verifyReportsBrokenDecimals() {
        write("IN.DAT", "123.12", 3);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR"},
                "  VERIFY FROM(IN) ON(1,3,ZD)");

        assertEquals(12, result.returnCode());
        assertTrue(output().contains("RECORD 2 HAS AN INVALID DECIMAL VALUE"), output());
        assertTrue(output().contains("INVALID DECIMAL VALUES: 1"), output());
    }

    @Test
    @DisplayName("VERIFY が見るのは ZD と PD だけで、NOSIGN なら符号を見ない (FR-137)")
    void verifyTakesOnlyDecimals() {
        // "12" の最後の 2 は X'F2' である。パックとして読めば数字が F になり、符号も 2 になる
        write("IN.DAT", "12", 2);
        String[] in = {"//IN       DD   DSN=IN.DAT,DISP=SHR"};

        assertEquals(12, tool(in, "  VERIFY FROM(IN) ON(1,2,FS)").returnCode());
        assertEquals(12, tool(in, "  VERIFY FROM(IN) ON(1,2,PD) NOSIGN").returnCode());
        assertEquals(0, tool(in, "  VERIFY FROM(IN) ON(1,2,ZD)").returnCode());
        // "a" は X'81' である。数字は 1、符号は 8 で、NOSIGN なら通る
        write("IN.DAT", "1a", 2);
        assertEquals(12, tool(in, "  VERIFY FROM(IN) ON(1,2,ZD)").returnCode());
        assertEquals(0, tool(in, "  VERIFY FROM(IN) ON(1,2,ZD) NOSIGN").returnCode());
    }

    @Test
    @DisplayName("SPLICE は既定で最後の 1 本だけを重ねる (FR-137)")
    void spliceForms() {
        String in = "AB..A 1 A  2A 3 U...";
        assertEquals("AB3 ", spliced(in, ""));
        assertEquals("AB1 AB 2AB3 ", spliced(in, " WITHALL"));
        assertEquals("AB32", spliced(in, " WITHANY"));
        assertEquals("AB12", spliced(in, " WITHEACH"));
        assertEquals("AB..AB3 U...", spliced(in, " KEEPNODUPS KEEPBASE"));
    }

    private String spliced(String records, String how) {
        write("IN.DAT", records, 4);
        discard("OUT.DAT");
        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  SPLICE FROM(IN) TO(OUT) ON(1,1,CH) WITH(3,1) WITH(4,1) -",
                "   " + how);
        assertEquals(0, result.returnCode(), output());
        return read("OUT.DAT");
    }

    @Test
    @DisplayName("SELECT は FIRST(n) / FIRSTDUP / LASTDUP と DISCARD を持つ (FR-137)")
    void selectFormsAndDiscard() {
        assertEquals("A1B1B2C1/B3", selected("FIRST(2)"));
        assertEquals("B1/A1B2B3C1", selected("FIRSTDUP"));
        assertEquals("B3/A1B1B2C1", selected("LASTDUP"));
        assertEquals("A1C1/B1B2B3", selected("LOWER(2)"));
    }

    private String selected(String how) {
        write("IN.DAT", "B1A1B2C1B3", 2);
        discard("OUT.DAT");
        discard("REST.DAT");
        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)",
            "//REST     DD   DSN=REST.DAT,DISP=(NEW,CATLG)"},
                "  SELECT FROM(IN) TO(OUT) DISCARD(REST) ON(1,1,CH) " + how);
        assertEquals(0, result.returnCode(), output());
        return read("OUT.DAT") + "/" + read("REST.DAT");
    }

    @Test
    @DisplayName("COPY の USING は SORT 文が無くても動く (FR-137)")
    void copyPassesOptionCopy() {
        write("IN.DAT", "B2A1B3", 2);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)",
            "//CTL1CNTL DD   *",
            "  INCLUDE COND=(1,1,CH,EQ,C'B')",
            "/*"},
                "  COPY FROM(IN) TO(OUT) USING(CTL1)");

        assertEquals(0, result.returnCode(), output());
        assertEquals("B2B3", read("OUT.DAT"));
    }

    @Test
    @DisplayName("知らない語は読み飛ばさずに断る (FR-137)")
    void unknownOperandsAreRefused() {
        write("IN.DAT", "A1", 2);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  SELECT FROM(IN) TO(OUT) ON(1,1,CH) FIRST USING(CTL1)");

        assertEquals(12, result.returnCode());
        assertTrue(output().contains("OPERAND IS NOT SUPPORTED YET: USING"), output());
    }

    @Test
    @DisplayName("VERIFY は文字の場所を断る (FR-137)")
    void verifyNeedsADecimalFormat() {
        write("IN.DAT", "ABC", 3);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR"},
                "  VERIFY FROM(IN) ON(1,3,CH)");

        assertEquals(12, result.returnCode());
        assertTrue(output().contains("VERIFY NEEDS A DECIMAL FORMAT"), output());
    }

    // ---- 形を変える ----

    @Test
    @DisplayName("SPLICE は鍵が同じレコードをつなぐ (FR-137, 暫定判断 P-047 の解消)")
    void spliceJoinsRecordsWithTheSameKey() {
        write("IN.DAT", "K1AAAA    K1    BBBB", 10);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  SPLICE FROM(IN) TO(OUT) ON(1,2,CH) WITH(7,4)");

        assertEquals(0, result.returnCode());
        assertEquals("K1AAAABBBB", read("OUT.DAT"));
    }

    @Test
    @DisplayName("既定では組にならなかったものを落とす (FR-137)")
    void spliceDropsTheUnpaired() {
        write("IN.DAT", "K1AAAA    K1    BBBBK2CCCC    ", 10);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  SPLICE FROM(IN) TO(OUT) ON(1,2,CH) WITH(7,4)");

        assertEquals(0, result.returnCode());
        assertEquals("K1AAAABBBB", read("OUT.DAT"));
    }

    @Test
    @DisplayName("KEEPNODUPS なら 1 本しかないものも出す (FR-137)")
    void keepnodupsKeepsTheUnpaired() {
        write("IN.DAT", "K1AAAA    K1    BBBBK2CCCC    ", 10);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  SPLICE FROM(IN) TO(OUT) ON(1,2,CH) WITH(7,4) KEEPNODUPS");

        assertEquals(0, result.returnCode());
        assertEquals("K1AAAABBBBK2CCCC    ", read("OUT.DAT"));
    }

    @Test
    @DisplayName("WITH を書かない SPLICE は誤りである (FR-137)")
    void spliceNeedsWith() {
        write("IN.DAT", "K1AAAA    ", 10);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  SPLICE FROM(IN) TO(OUT) ON(1,2,CH)");

        assertEquals(12, result.returnCode());
        assertTrue(output().contains("SPLICE NEEDS FROM, TO, ON AND WITH"), output());
    }

    @Test
    @DisplayName("SUBSET は先頭から数えて選ぶ (FR-137, 暫定判断 P-047 の解消)")
    void subsetKeepsTheFirstRecords() {
        write("IN.DAT", "ABCDE", 1);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  SUBSET FROM(IN) TO(OUT) KEEP FIRST(2)");

        assertEquals(0, result.returnCode());
        assertEquals("AB", read("OUT.DAT"));
    }

    @Test
    @DisplayName("REMOVE は名指したものを落とす (FR-137)")
    void subsetRemovesTheLastRecord() {
        write("IN.DAT", "ABCDE", 1);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  SUBSET FROM(IN) TO(OUT) REMOVE LAST");

        assertEquals(0, result.returnCode());
        assertEquals("ABCD", read("OUT.DAT"));
    }

    @Test
    @DisplayName("DISCARD は選ばれなかったほうを受け取る (FR-137)")
    void subsetDiscardKeepsTheRest() {
        write("IN.DAT", "ABCDE", 1);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)",
            "//SAVE     DD   DSN=SAVE.DAT,DISP=(NEW,CATLG)"},
                "  SUBSET FROM(IN) TO(OUT) DISCARD(SAVE) KEEP FIRST");

        assertEquals(0, result.returnCode());
        assertEquals("A", read("OUT.DAT"));
        assertEquals("BCDE", read("SAVE.DAT"));
    }

    @Test
    @DisplayName("RRN は番号か範囲でレコードを名指す (FR-137)")
    void subsetRrnNamesTheRecords() {
        write("IN.DAT", "ABCDE", 1);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  SUBSET FROM(IN) TO(OUT) RRN(2) RRN(4,*)");

        assertEquals(0, result.returnCode());
        assertEquals("BDE", read("OUT.DAT"));
    }

    @Test
    @DisplayName("選び方を書かない SUBSET は全部を選ぶ (FR-137)")
    void subsetWithoutACriterionTakesAll() {
        write("IN.DAT", "ABCDE", 1);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  SUBSET FROM(IN) TO(OUT) KEEP");

        assertEquals(0, result.returnCode());
        assertEquals("ABCDE", read("OUT.DAT"));
    }

    @Test
    @DisplayName("RESIZE は何本かを 1 本にする (FR-137, 暫定判断 P-047 の解消)")
    void resizeMakesLongerRecords() {
        write("IN.DAT", "AAABBBCCC", 3);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  RESIZE FROM(IN) TO(OUT) TOLEN(9)");

        assertEquals(0, result.returnCode());
        assertEquals("AAABBBCCC", read("OUT.DAT"));
        assertTrue(meta("OUT.DAT").contains("lrecl=9"), meta("OUT.DAT"));
    }

    @Test
    @DisplayName("RESIZE は 1 本を何本かにする (FR-137)")
    void resizeMakesShorterRecords() {
        write("IN.DAT", "ABCDEF", 6);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  RESIZE FROM(IN) TO(OUT) TOLEN(3)");

        assertEquals(0, result.returnCode());
        assertEquals("ABCDEF", read("OUT.DAT"));
        assertTrue(output().contains("RECORDS RESIZED: 2"), output());
    }

    @Test
    @DisplayName("レコードは出力をまたがず、余りは埋まる (FR-137, 暫定判断 P-047)")
    void resizePadsTheLastRecord() {
        write("IN.DAT", "AAABBB", 3);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  RESIZE FROM(IN) TO(OUT) TOLEN(4)");

        assertEquals(0, result.returnCode());
        assertEquals("AAA BBB ", read("OUT.DAT"));
    }

    @Test
    @DisplayName("TOLEN を書かない RESIZE は誤りである (FR-137)")
    void resizeNeedsTolen() {
        write("IN.DAT", "AAA", 3);

        JobRunner.Result result = tool(new String[] {
            "//IN       DD   DSN=IN.DAT,DISP=SHR",
            "//OUT      DD   DSN=OUT.DAT,DISP=(NEW,CATLG)"},
                "  RESIZE FROM(IN) TO(OUT)");

        assertEquals(12, result.returnCode());
        assertTrue(output().contains("RESIZE NEEDS FROM, TO AND TOLEN"), output());
    }

    @Test
    @DisplayName("知らない操作は報告する (FR-137, 暫定判断 P-047)")
    void unknownOperatorsAreReported() {
        JobRunner.Result result = tool(new String[0], "  INVERT FROM(IN) TO(OUT)");

        assertEquals(12, result.returnCode());
        assertTrue(output().contains("NOT SUPPORTED YET: INVERT"), output());
    }
}
