package dev.cobolonjava.job;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ユーティリティの互換実装 (要件 FR-137)。
 *
 * <p>ユーティリティは翻訳された資産ではないが、ジョブから見れば同じプログラムである。
 * DD 名でデータへ触り、復帰コードを立てる。
 */
@Tag("V1")
class UtilityTest {

    @TempDir
    Path directory;

    private ByteArrayOutputStream sink;

    private JobRunner.Result run(String... cards) {
        sink = new ByteArrayOutputStream();
        dev.cobolonjava.job.jcl.Jcl.Result parsed = dev.cobolonjava.job.jcl.Jcl.read(
                String.join("\n", cards));
        assertTrue(parsed.succeeded(), () -> parsed.diagnostics().toString());
        return JobRunner.at(directory.resolve("work"), UtilityTest.class.getClassLoader(), sink)
                .withBase(directory)
                .run(parsed.job());
    }

    private String output() {
        return sink.toString(StandardCharsets.UTF_8).replace(System.lineSeparator(), "|");
    }

    private static byte[] ebcdic(String text) {
        return CodePages.DEFAULT.encode(text);
    }

    private void write(String name, String content, int length) {
        write(name, ebcdic(content), length);
    }

    private void write(String name, byte[] content, int length) {
        try {
            Files.write(directory.resolve(name), content);
            Files.write(directory.resolve(name + ".meta"),
                    ("recfm=F\nlrecl=" + length + "\ncodepage=IBM-1047\n")
                            .getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private byte[] raw(String name) {
        try {
            return Files.readAllBytes(directory.resolve(name));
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

    private List<String> sidecar(String name) {
        try {
            return Files.readAllLines(directory.resolve(name + ".meta"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ---- IEFBR14 ----

    @Test
    @DisplayName("IEFBR14 は何もせず 0 を返す (FR-137)")
    void iefbr14DoesNothing() {
        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IEFBR14",
                "//DUMMY    DD   DUMMY");

        assertEquals(JobRunner.Status.EXECUTED, result.step("STEP1").status());
        assertEquals(0, result.returnCode());
    }

    // ---- IEBGENER ----

    @Test
    @DisplayName("IEBGENER は SYSUT1 を SYSUT2 へ写す (FR-137)")
    void iebgenerCopiesTheDataSet() {
        write("IN.DAT", "AAAAABBBBB", 5);

        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IEBGENER",
                "//SYSUT1   DD   DSN=IN.DAT,DISP=SHR",
                "//SYSUT2   DD   DSN=OUT.DAT,DISP=(NEW,CATLG)",
                "//SYSPRINT DD   SYSOUT=*");

        assertEquals(0, result.returnCode());
        assertEquals("AAAAABBBBB", read("OUT.DAT"));
        assertEquals(List.of("recfm=F", "lrecl=5", "codepage=IBM-1047"), sidecar("OUT.DAT"));
        assertTrue(output().contains("IEB147I 2 RECORDS COPIED"), output());
    }

    @Test
    @DisplayName("DD が無ければ IEBGENER 自身が失敗する (FR-137)")
    void iebgenerNeedsItsInput() {
        // SYSUT1 に DD を書いていない。割当ての段では何も起きず、
        // 置き場に同じ名前が無いことをユーティリティが見つける
        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IEBGENER",
                "//SYSUT2   DD   DSN=OUT.DAT,DISP=(NEW,CATLG)",
                "//SYSPRINT DD   SYSOUT=*");

        assertEquals(12, result.returnCode());
        assertTrue(output().contains("SYSUT1 NOT FOUND"), output());
    }

    @Test
    @DisplayName("RECORD の FIELD は欄を組み替える (FR-137, 暫定判断 P-047 の解消)")
    void recordFieldsRearrangeTheColumns() {
        write("IN.DAT", "ABCD1234EFGH5678", 8);

        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IEBGENER",
                "//SYSUT1   DD   DSN=IN.DAT,DISP=SHR",
                "//SYSUT2   DD   DSN=OUT.DAT,DISP=(NEW,CATLG)",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  GENERATE MAXFLDS=2",
                "  RECORD   FIELD=(4,5,,1),FIELD=(4,1,,5)",
                "/*");

        assertEquals(0, result.returnCode());
        assertEquals("1234ABCD5678EFGH", read("OUT.DAT"));
        assertEquals(List.of("recfm=F", "lrecl=8", "codepage=IBM-1047"), sidecar("OUT.DAT"));
        assertTrue(output().contains("IEB147I 2 RECORDS COPIED"), output());
    }

    @Test
    @DisplayName("FIELD には定数も書ける (FR-137)")
    void aFieldCanBeALiteral() {
        write("IN.DAT", "ABCD", 4);

        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IEBGENER",
                "//SYSUT1   DD   DSN=IN.DAT,DISP=SHR",
                "//SYSUT2   DD   DSN=OUT.DAT,DISP=(NEW,CATLG)",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  GENERATE MAXFLDS=2,MAXLITS=2",
                "  RECORD   FIELD=(2,'**',,1),FIELD=(4,1,,3)",
                "/*");

        assertEquals(0, result.returnCode());
        assertEquals("**ABCD", read("OUT.DAT"));
    }

    @Test
    @DisplayName("IDENT が指すのは組の最後のレコードである (FR-137, 暫定判断 P-047 の解消)")
    void identMarksTheLastRecordOfTheGroup() {
        write("IN.DAT", "HAAABBBB", 4);

        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IEBGENER",
                "//SYSUT1   DD   DSN=IN.DAT,DISP=SHR",
                "//SYSUT2   DD   DSN=OUT.DAT,DISP=(NEW,CATLG)",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  GENERATE MAXFLDS=2,MAXGPS=1",
                "  RECORD   IDENT=(1,'H',1),FIELD=(4,1,,3)",
                "  RECORD   FIELD=(4,1,,1)",
                "/*");

        // 目印の付いた HAAA 自身も 1 つめの組に入る。次の組へ移るのはそのあとである
        assertEquals(0, result.returnCode());
        assertEquals("  HAAABBBB  ", read("OUT.DAT"));
    }

    @Test
    @DisplayName("ZP はゾーン 10 進数をパック 10 進数へ移す (FR-137)")
    void zpPacksAZonedNumber() {
        write("IN.DAT", "12345", 5);

        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IEBGENER",
                "//SYSUT1   DD   DSN=IN.DAT,DISP=SHR",
                "//SYSUT2   DD   DSN=OUT.DAT,DISP=(NEW,CATLG)",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  GENERATE MAXFLDS=1",
                "  RECORD   FIELD=(5,1,ZP,1)",
                "/*");

        assertEquals(0, result.returnCode());
        // 最後の桁のゾーン (F) がそのまま符号になる。PACK 命令と同じ形である
        assertArrayEquals(new byte[] {0x12, 0x34, 0x5F}, raw("OUT.DAT"));
    }

    @Test
    @DisplayName("PZ はパック 10 進数をゾーン 10 進数へ戻す (FR-137)")
    void pzUnpacksAPackedNumber() {
        write("IN.DAT", new byte[] {0x12, 0x34, 0x5C}, 3);

        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IEBGENER",
                "//SYSUT1   DD   DSN=IN.DAT,DISP=SHR",
                "//SYSUT2   DD   DSN=OUT.DAT,DISP=(NEW,CATLG)",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  GENERATE MAXFLDS=1",
                "  RECORD   FIELD=(3,1,PZ,1)",
                "/*");

        // 3 バイトのパック 10 進数は 5 桁である。最後の桁の上位 4 ビットが符号になる
        assertEquals(0, result.returnCode());
        assertArrayEquals(new byte[] {(byte) 0xF1, (byte) 0xF2, (byte) 0xF3, (byte) 0xF4,
                (byte) 0xC5}, raw("OUT.DAT"));
    }

    @Test
    @DisplayName("読めない 10 進数は移し替えずに止める (FR-137)")
    void aBrokenDecimalStopsTheConversion() {
        write("IN.DAT", "12.45", 5);

        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IEBGENER",
                "//SYSUT1   DD   DSN=IN.DAT,DISP=SHR",
                "//SYSUT2   DD   DSN=OUT.DAT,DISP=(NEW,CATLG)",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  GENERATE MAXFLDS=1",
                "  RECORD   FIELD=(5,1,ZP,1)",
                "/*");

        assertEquals(12, result.returnCode());
        assertTrue(output().contains("IS NOT A DECIMAL VALUE"), output());
    }

    @Test
    @DisplayName("数え上げが足りなければ止める (FR-137, 暫定判断 P-047 の解消)")
    void theCountsMustCoverWhatIsWritten() {
        write("IN.DAT", "ABCD1234", 8);

        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IEBGENER",
                "//SYSUT1   DD   DSN=IN.DAT,DISP=SHR",
                "//SYSUT2   DD   DSN=OUT.DAT,DISP=(NEW,CATLG)",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  GENERATE MAXFLDS=1",
                "  RECORD   FIELD=(4,1,,1),FIELD=(4,5,,5)",
                "/*");

        assertEquals(12, result.returnCode());
        assertTrue(output().contains("MAXFLDS IS TOO SMALL"), output());
    }

    @Test
    @DisplayName("GENERATE だけならそのまま写す (FR-137)")
    void generateAloneStillCopies() {
        write("IN.DAT", "AAAAA", 5);

        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IEBGENER",
                "//SYSUT1   DD   DSN=IN.DAT,DISP=SHR",
                "//SYSUT2   DD   DSN=OUT.DAT,DISP=(NEW,CATLG)",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  GENERATE MAXFLDS=1",
                "/*");

        assertEquals(0, result.returnCode());
        assertEquals("AAAAA", read("OUT.DAT"));
    }

    @Test
    @DisplayName("読めない制御文は報告する (FR-137, 暫定判断 P-047)")
    void unknownControlStatementsAreReported() {
        write("IN.DAT", "AAAAA", 5);

        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IEBGENER",
                "//SYSUT1   DD   DSN=IN.DAT,DISP=SHR",
                "//SYSUT2   DD   DSN=OUT.DAT,DISP=(NEW,CATLG)",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  MEMBER NAME=PART1",
                "/*");

        assertEquals(12, result.returnCode());
        assertTrue(output().contains("NOT SUPPORTED YET: MEMBER"), output());
    }

    // ---- IDCAMS ----

    @Test
    @DisplayName("IDCAMS REPRO は写す (FR-137)")
    void idcamsReproCopies() {
        write("IN.DAT", "AAAAABBBBB", 5);

        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IDCAMS",
                "//INDD     DD   DSN=IN.DAT,DISP=SHR",
                "//OUTDD    DD   DSN=OUT.DAT,DISP=(NEW,CATLG)",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  REPRO INFILE(INDD) OUTFILE(OUTDD)",
                "/*");

        assertEquals(0, result.returnCode());
        assertEquals("AAAAABBBBB", read("OUT.DAT"));
        assertTrue(output().contains("NUMBER OF RECORDS PROCESSED WAS 2"), output());
    }

    @Test
    @DisplayName("IDCAMS REPRO はデータセット名でも指せる (FR-137)")
    void idcamsReproTakesDataSetNames() {
        write("IN.DAT", "AAAAA", 5);

        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IDCAMS",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  REPRO INDATASET(IN.DAT) OUTDATASET(OUT.DAT)",
                "/*");

        assertEquals(0, result.returnCode());
        assertEquals("AAAAA", read("OUT.DAT"));
    }

    @Test
    @DisplayName("IDCAMS DELETE は消す (FR-137)")
    void idcamsDeleteRemovesTheDataSet() {
        write("OLD.DAT", "AAAAA", 5);

        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IDCAMS",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  DELETE OLD.DAT",
                "/*");

        assertEquals(0, result.returnCode());
        assertFalse(Files.exists(directory.resolve("OLD.DAT")));
        assertFalse(Files.exists(directory.resolve("OLD.DAT.meta")));
        assertTrue(output().contains("DELETED"), output());
    }

    @Test
    @DisplayName("ないものを DELETE すれば 8 になる (FR-137)")
    void deletingWhatIsNotThereGivesEight() {
        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IDCAMS",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  DELETE NOSUCH.DAT",
                "/*");

        assertEquals(8, result.returnCode());
        assertTrue(output().contains("NOT FOUND"), output());
    }

    @Test
    @DisplayName("失敗しても後続の制御文は動く (FR-137)")
    void laterStatementsStillRun() {
        write("IN.DAT", "AAAAA", 5);

        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IDCAMS",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  DELETE OUT.DAT",
                "  REPRO INDATASET(IN.DAT) OUTDATASET(OUT.DAT)",
                "/*");

        // 消せなかったので 8。しかし写しは行われている
        assertEquals(8, result.returnCode());
        assertEquals("AAAAA", read("OUT.DAT"));
    }

    @Test
    @DisplayName("IDCAMS DEFINE CLUSTER は空のデータセットを作る (FR-137)")
    void idcamsDefineCreatesAnEmptyDataSet() {
        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IDCAMS",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  DEFINE CLUSTER (NAME(NEW.KSDS) -",
                "                  RECORDSIZE(80 120) -",
                "                  INDEXED KEYS(5 0))",
                "/*");

        assertEquals(0, result.returnCode());
        assertEquals("", read("NEW.KSDS"));
        assertEquals(List.of("recfm=F", "lrecl=120", "codepage=IBM-1047", "cluster=KSDS,5,0"), sidecar("NEW.KSDS"));
    }

    @Test
    @DisplayName("代替索引の経路を通した読みは代替鍵の順で、消すと索引も経路も消える (P-203)")
    void alternateIndexPathsReadInAlternateKeyOrder() {
        write("IN.DAT", "A3xB1yC2zD1w", 3);
        JobRunner.Result built = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IDCAMS",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  DEFINE CLUSTER (NAME(B.KSDS) RECORDSIZE(3 3) INDEXED KEYS(1 0))",
                "  REPRO INDATASET(IN.DAT) OUTDATASET(B.KSDS)",
                "  DEFINE AIX (NAME(B.AIX) RELATE(B.KSDS) KEYS(1 1) UPGRADE)",
                "  DEFINE PATH (NAME(B.PATH) PATHENTRY(B.AIX))",
                "  BLDINDEX INDATASET(B.KSDS) OUTDATASET(B.AIX)",
                "  REPRO INDATASET(B.PATH) OUTDATASET(OUT.DAT)",
                "  LISTCAT",
                "/*",
                "//STEP2    EXEC PGM=IEBGENER",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   DUMMY",
                "//SYSUT1   DD   DSN=B.PATH,DISP=SHR",
                "//SYSUT2   DD   DSN=GEN.DAT,DISP=(NEW,CATLG)");
        assertEquals(0, built.returnCode(), output());
        assertEquals("B1yD1wC2zA3x", read("OUT.DAT"));
        assertEquals("B1yD1wC2zA3x", read("GEN.DAT"));
        assertEquals("A3xB1yC2zD1w", read("B.KSDS"));
        assertTrue(output().contains("AIX ----------- B.AIX"), output());
        assertTrue(output().contains("PATH ---------- B.PATH"), output());

        JobRunner.Result unique = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IDCAMS",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  DEFINE AIX (NAME(B.UNQ) RELATE(B.KSDS) KEYS(1 1) UNIQUEKEY)",
                "  BLDINDEX INDATASET(B.KSDS) OUTDATASET(B.UNQ)",
                "/*",
                "//STEP2    EXEC PGM=IDCAMS",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  DELETE B.KSDS CLUSTER",
                "/*");
        assertEquals(8, unique.step("STEP1").returnCode(), output());
        assertEquals(0, unique.step("STEP2").returnCode(), output());
        for (String gone : List.of("B.KSDS", "B.AIX", "B.PATH", "B.UNQ")) {
            assertFalse(Files.exists(directory.resolve(gone)), gone);
        }
    }

    @Test
    @DisplayName("同じ名前の DEFINE は誤りである (FR-137)")
    void aDuplicateDefineFails() {
        write("NEW.KSDS", "", 80);

        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IDCAMS",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  DEFINE CLUSTER (NAME(NEW.KSDS) RECORDSIZE(80 80))",
                "/*");

        assertEquals(12, result.returnCode());
        assertTrue(output().contains("DUPLICATE DATA SET NAME"), output());
    }

    @Test
    @DisplayName("IDCAMS LISTCAT は一覧を出す (FR-137)")
    void idcamsListcatLists() {
        write("A.DAT", "AAAAA", 5);
        write("B.DAT", "BBBBB", 5);

        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IDCAMS",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  LISTCAT",
                "/*");

        assertEquals(0, result.returnCode());
        assertTrue(output().contains("NONVSAM ------- A.DAT"), output());
        assertTrue(output().contains("NONVSAM ------- B.DAT"), output());
    }

    @Test
    @DisplayName("LISTCAT ENTRIES はないものを 4 で知らせる (FR-137)")
    void listcatReportsMissingEntries() {
        write("A.DAT", "AAAAA", 5);

        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IDCAMS",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  LISTCAT ENTRIES(A.DAT NOSUCH.DAT)",
                "/*");

        assertEquals(4, result.returnCode());
        assertTrue(output().contains("NONVSAM ------- A.DAT"), output());
        assertTrue(output().contains("ENTRY NOSUCH.DAT NOT FOUND"), output());
    }

    @Test
    @DisplayName("知らない制御文は誤りである (FR-137)")
    void unknownCommandsAreReported() {
        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IDCAMS",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  EXPORT SOMETHING",
                "/*");

        assertEquals(12, result.returnCode());
        assertTrue(output().contains("COMMAND NOT SUPPORTED YET: EXPORT"), output());
    }

    @Test
    @DisplayName("消してから作る書き方が通る (FR-137)")
    void theDeleteThenDefinePatternWorks() {
        JobRunner.Result result = run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=IDCAMS",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSIN    DD   *",
                "  DELETE WORK.KSDS",
                "  DEFINE CLUSTER (NAME(WORK.KSDS) RECORDSIZE(50 50))",
                "/*");

        // 1 回目は消すものがないので 8 になるが、作るほうは通る
        assertEquals(8, result.returnCode());
        assertTrue(Files.exists(directory.resolve("WORK.KSDS")));
    }

    // ---- IDCAMS の条件と VSAM ----

    private JobRunner.Result idcams(String... control) {
        String[] cards = new String[4 + control.length];
        cards[0] = "//J        JOB  (ACCT)";
        cards[1] = "//STEP1    EXEC PGM=IDCAMS";
        cards[2] = "//SYSPRINT DD   SYSOUT=*";
        cards[3] = "//SYSIN    DD   *";
        System.arraycopy(control, 0, cards, 4, control.length);
        return run(cards);
    }

    @Test
    @DisplayName("IDCAMS の IF / ELSE / DO / SET は条件コードで動きを変える (FR-137)")
    void idcamsModalCommands() {
        assertEquals(0, idcams(
                "  DELETE NOSUCH.DAT        /* may be absent */",
                "  IF LASTCC = 8 THEN -",
                "    SET MAXCC = 0").returnCode());
        assertEquals(4, idcams(
                "  DELETE NOSUCH.DAT",
                "  IF MAXCC LE 4 THEN DO",
                "    SET MAXCC = 12",
                "  END",
                "  ELSE DO",
                "    IF LASTCC GT 4 THEN SET MAXCC = 2",
                "    ELSE SET MAXCC = 16",
                "    SET LASTCC = 0",
                "  END",
                "  IF LASTCC EQ 0 THEN SET MAXCC = 4").returnCode());
    }

    @Test
    @DisplayName("REPRO は KSDS へ足し込み、鍵の重なりを断る (FR-137)")
    void reproMergesIntoAKeyedCluster() {
        write("ONE.DAT", "C1A1", 2);
        write("TWO.DAT", "B2C2", 2);

        JobRunner.Result result = idcams(
                "  DEF CL (NAME(K.DAT) KEYS(1 0) RECSZ(2 2))",
                "  REPRO IDS(ONE.DAT) ODS(K.DAT)",
                "  REPRO INDATASET(TWO.DAT) OUTDATASET(K.DAT)");
        assertEquals(8, result.returnCode(), output());
        assertEquals("A1B2C1", read("K.DAT"));

        assertEquals(0, idcams(
                "  REPRO INDATASET(TWO.DAT) OUTDATASET(K.DAT) REPLACE").returnCode());
        assertEquals("A1B2C2", read("K.DAT"));
    }

    @Test
    @DisplayName("PRINT と SKIP / COUNT (FR-137)")
    void printShowsTheRecords() {
        write("IN.DAT", "A1B2C3", 2);

        assertEquals(0, idcams(
                "  PRINT INDATASET(IN.DAT) CHARACTER SKIP(1) COUNT(1)",
                "  PRINT INDATASET(IN.DAT) HEX COUNT(1)").returnCode());
        assertTrue(output().contains("RECORD 1: B2"), output());
        assertTrue(output().contains("RECORD 1: C1F1"), output());
    }

    @Test
    @DisplayName("DISP の状態を省けば NEW である (FR-133)")
    void anOmittedStatusIsNew() {
        write("IN.DAT", "A1", 2);

        assertEquals(0, run(
                "//J        JOB  (ACCT)",
                "//STEP1    EXEC PGM=ICEGENER",
                "//SYSUT1   DD   DSN=IN.DAT,DISP=SHR",
                "//SYSUT2   DD   DSN=OUT.DAT,DISP=(,CATLG)",
                "//SYSPRINT DD   SYSOUT=*").returnCode());
        assertEquals("A1", read("OUT.DAT"));
    }
}
