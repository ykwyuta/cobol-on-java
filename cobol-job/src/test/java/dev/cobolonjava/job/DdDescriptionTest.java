package dev.cobolonjava.job;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.cobolonjava.job.jcl.Jcl;
import dev.cobolonjava.runtime.codepage.CodePages;
import dev.cobolonjava.runtime.file.RecordFormat;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** DD の RECFM / LRECL / DCB (設計 90、暫定判断 P-206)。 */
@Tag("V1")
class DdDescriptionTest {

    private static final String JOB = "//J        JOB  (ACCT)";
    private static final String COPY = "//S        EXEC PGM=IEBGENER";
    private static final String PRINT = "//SYSPRINT DD   SYSOUT=*";

    @TempDir
    Path directory;

    private final ByteArrayOutputStream sink = new ByteArrayOutputStream();

    private JobRunner.Result run(String... cards) {
        Jcl.Result parsed = Jcl.read(String.join("\n", cards));
        assertTrue(parsed.succeeded(), () -> parsed.diagnostics().toString());
        return JobRunner.at(directory.resolve("work"), DdDescriptionTest.class.getClassLoader(), sink)
                .withBase(directory).run(parsed.job());
    }

    private DcbAttributes dcb(String... cards) {
        Jcl.Result parsed = Jcl.read(String.join("\n", cards));
        assertTrue(parsed.succeeded(), () -> parsed.diagnostics().toString());
        List<Step> steps = parsed.job().steps();
        List<DdAssignment> dd = steps.get(steps.size() - 1).dd();
        return dd.get(dd.size() - 1).dcb();
    }

    private static String refused(String operands) {
        Jcl.Result parsed = Jcl.read(String.join("\n", JOB, "//S EXEC PGM=P", "//X DD DSN=A," + operands));
        assertFalse(parsed.succeeded());
        return parsed.diagnostics().toString();
    }

    private void write(String name, String content, String format, int length) throws IOException {
        Files.write(directory.resolve(name), CodePages.DEFAULT.encode(content));
        Files.writeString(directory.resolve(name + ".meta"),
                "recfm=" + format + "\nlrecl=" + length + "\ncodepage=IBM-1047\n");
    }

    private String read(String name) throws IOException {
        return CodePages.DEFAULT.decode(Files.readAllBytes(directory.resolve(name)));
    }

    private List<String> sidecar(String name) throws IOException {
        return Files.readAllLines(directory.resolve(name + ".meta"));
    }

    private String output() {
        return sink.toString(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("直に書いた形と DCB= の形を読み、直に書いたほうを先にする")
    void readsBothForms() {
        assertEquals(new DcbAttributes(RecordFormat.FIXED, 133, null),
                dcb(JOB, "//S EXEC PGM=P", "//X DD DSN=A,DCB=(RECFM=FBA,LRECL=133,BLKSIZE=1330,DSORG=PS)"));
        assertEquals(new DcbAttributes(RecordFormat.VARIABLE, 255, null),
                dcb(JOB, "//S EXEC PGM=P", "//X DD DSN=A,RECFM=VB,DCB=(RECFM=FB,LRECL=255,BUFNO=5)"));
        assertEquals(new DcbAttributes(RecordFormat.FIXED, 80, null), dcb(JOB, "//S1 EXEC PGM=P",
                "//A DD DSN=A,DCB=(RECFM=FB,LRECL=100)", "//S2 EXEC PGM=P", "//X DD DSN=B,DCB=(*.S1.A,LRECL=80)"));
        assertEquals(new DcbAttributes(null, 0, "MODEL.DSCB"),
                dcb(JOB, "//S EXEC PGM=P", "//X DD DSN=A,DCB=MODEL.DSCB"));
        assertTrue(dcb(JOB, "//S EXEC PGM=P", "//X DD DSN=L(M),DCB=(RECFM=U,BLKSIZE=32760)").isEmpty());
    }

    @Test
    @DisplayName("持たない様式と、つじつまの合わない記述は読む段で断る")
    void refusesWhatItCannotHonour() {
        assertTrue(refused("RECFM=VBS").contains("RECFM=VBS is not supported yet"));
        assertTrue(refused("RECFM=U").contains("RECFM=U is supported only for a library"));
        assertTrue(refused("LRECL=X").contains("LRECL must be 1 to 32760"));
        assertTrue(refused("DCB=(RECFM=FB,LRECL=80,BLKSIZE=100)").contains("BLKSIZE must be a multiple of LRECL"));
        assertTrue(refused("DCB=(KEYLEN=5)").contains("DCB does not support: KEYLEN"));
        assertTrue(refused("LRECL=80\n// DD DSN=B").contains("on a concatenated DD"));
    }

    @Test
    @DisplayName("カードを固定長のデータセットへ写せば、80 バイトに詰めて書く")
    void cardsBecomeFixedRecords() throws IOException {
        assertEquals(0, run(JOB, COPY, PRINT, "//SYSUT1   DD   *", "ONE", "TWO", "/*",
                "//SYSUT2   DD   DSN=OUT,DISP=(NEW,CATLG),",
                "//             DCB=(RECFM=FB,LRECL=80,BLKSIZE=800)").returnCode());

        assertEquals("ONE" + " ".repeat(77) + "TWO" + " ".repeat(77), read("OUT"));
        assertEquals(List.of("recfm=F", "lrecl=80", "codepage=IBM-1047"), sidecar("OUT"));
    }

    @Test
    @DisplayName("IEBGENER は固定長を可変長へ写し、長さの違う固定長へは写さない")
    void iebgenerChecksTheDescription() throws IOException {
        write("IN", "AAAAABBBBB", "F", 5);

        assertEquals(0, run(JOB, COPY, PRINT, "//SYSUT1 DD DSN=IN,DISP=SHR",
                "//SYSUT2 DD DSN=V,DISP=(NEW,CATLG),RECFM=VB,LRECL=84").returnCode());
        byte[] bytes = Files.readAllBytes(directory.resolve("V"));
        assertEquals(18, bytes.length);
        assertEquals(9, bytes[1]);
        assertEquals(List.of("recfm=V", "lrecl=80", "codepage=IBM-1047"), sidecar("V"));

        assertEquals(12, run(JOB, COPY, PRINT, "//SYSUT1 DD DSN=IN,DISP=SHR",
                "//SYSUT2 DD DSN=F,DISP=(NEW,CATLG),RECFM=F,LRECL=8").returnCode());
        assertTrue(output().contains("IEB311I CONFLICTING DCB PARAMETERS"), output());
    }

    @Test
    @DisplayName("SORT は SORTOUT の LRECL に詰め、REPRO は短いレコードを 2 進ゼロで埋める")
    void sortAndReproFitTheOutput() throws IOException {
        write("IN", "BBAA", "F", 2);

        assertEquals(0, run(JOB, "//S EXEC PGM=SORT", "//SYSOUT DD SYSOUT=*", "//SORTIN DD DSN=IN,DISP=SHR",
                "//SORTOUT DD DSN=S,DISP=(NEW,CATLG),DCB=(LRECL=4,RECFM=FB)", "//SYSIN DD *",
                " SORT FIELDS=(1,2,CH,A)", "/*").returnCode());
        assertEquals("AA  BB  ", read("S"));

        assertEquals(0, run(JOB, "//S EXEC PGM=IDCAMS", PRINT, "//I DD DSN=IN,DISP=SHR",
                "//O DD DSN=R,DISP=(NEW,CATLG),DCB=(LRECL=3,RECFM=FB)", "//SYSIN DD *",
                " REPRO INFILE(I) OUTFILE(O)", "/*").returnCode());
        assertEquals("BB\0AA\0", read("R"));
        assertEquals(12, run(JOB, "//S EXEC PGM=IDCAMS", PRINT, "//I DD DSN=IN,DISP=SHR",
                "//O DD DSN=R1,DISP=(NEW,CATLG),DCB=(LRECL=1,RECFM=FB)", "//SYSIN DD *",
                " REPRO INFILE(I) OUTFILE(O)", "/*").returnCode());
    }

    @Test
    @DisplayName("あるデータセットの記述と食い違う DD は、ステップを動かさない")
    void aDifferentDescriptionStopsTheStep() throws IOException {
        write("IN", "AAAAABBBBB", "F", 5);

        JobRunner.Result result = run(JOB, COPY, PRINT, "//SYSUT1 DD DSN=IN,DISP=SHR,LRECL=10",
                "//SYSUT2 DD DSN=OUT,DISP=(NEW,CATLG)");

        assertEquals(JobRunner.Status.FAILED, result.step("S").status());
        assertTrue(result.step("S").failure().contains("DCB DOES NOT MATCH THE DATA SET: IN (RECFM=F,LRECL=5)"));
        assertEquals("AAAAABBBBB", read("IN"));
        assertEquals(0, run(JOB, COPY, PRINT, "//SYSUT1 DD DSN=IN,DISP=SHR,DCB=(RECFM=FB,LRECL=5)",
                "//SYSUT2 DD DSN=OUT2,DISP=(NEW,CATLG),DCB=IN").returnCode());
        assertEquals(List.of("recfm=F", "lrecl=5", "codepage=IBM-1047"), sidecar("OUT2"));
    }

    @Test
    @DisplayName("覚え書きの無いデータセットは、DD の記述で切る")
    void theDdDescribesAnUndescribedDataSet() throws IOException {
        Files.write(directory.resolve("RAW"), CodePages.DEFAULT.encode("CCAABB"));

        assertEquals(0, run(JOB, "//S EXEC PGM=SORT", "//SYSOUT DD SYSOUT=*",
                "//SORTIN DD DSN=RAW,DISP=SHR,DCB=(RECFM=F,LRECL=2)", "//SORTOUT DD DSN=S,DISP=(NEW,CATLG)",
                "//SYSIN DD *", " SORT FIELDS=(1,2,CH,A)", "/*").returnCode());

        assertEquals("AABBCC", read("S"));
    }

    @Test
    @DisplayName("ライブラリに言った記述は、あとのジョブが作るメンバに効く")
    void theLibraryDescribesItsMembers() throws IOException {
        run(JOB, "//S EXEC PGM=IEFBR14",
                "//L DD DSN=LIB,DISP=(NEW,CATLG),SPACE=(TRK,(1,1,5)),",
                "//             DCB=(RECFM=FB,LRECL=80,DSORG=PO)");

        assertEquals(0, run(JOB, COPY, PRINT, "//SYSUT1 DD *", "ONE", "/*",
                "//SYSUT2 DD DSN=LIB(M),DISP=SHR").returnCode());

        assertEquals("ONE" + " ".repeat(77), CodePages.DEFAULT.decode(
                Files.readAllBytes(directory.resolve("LIB").resolve("M"))));
    }
}
