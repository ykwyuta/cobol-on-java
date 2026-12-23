package dev.cobolonjava.verify.job;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.cobolonjava.job.JobRunner;
import dev.cobolonjava.job.jcl.Jcl;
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

/** 翻訳・結合・実行を JCL のステップだけで通す (設計 90 §13、暫定判断 P-204)。 */
@Tag("V1")
class TranslationStepTest {

    @TempDir
    Path directory;

    private final ByteArrayOutputStream output = new ByteArrayOutputStream();

    private JobRunner.Result run(String... cards) {
        Jcl.Result parsed = Jcl.read(String.join("\n", cards) + "\n");
        assertTrue(parsed.diagnostics().isEmpty(), () -> parsed.diagnostics().toString());
        output.reset();
        return JobRunner.at(directory.resolve("work"), getClass().getClassLoader(), output)
                .withBase(directory).run(parsed.job());
    }

    private String log() {
        return output.toString(StandardCharsets.UTF_8);
    }

    private static List<Integer> codes(JobRunner.Result result) {
        return result.steps().stream().map(JobRunner.StepOutcome::returnCode).toList();
    }

    private void library(String name, String member, String... lines) throws IOException {
        Path library = Files.createDirectories(directory.resolve(name));
        Files.writeString(library.resolve(member), String.join("\n", lines) + "\n");
    }

    private static final String[] SUBPROGRAM = {
        "       IDENTIFICATION DIVISION.",
        "       PROGRAM-ID. SUBPGM.",
        "       DATA DIVISION.",
        "       LINKAGE SECTION.",
        "       01  L-N PIC 9(4).",
        "       PROCEDURE DIVISION USING L-N.",
        "           ADD 1 TO L-N.",
        "           GOBACK.",
    };

    private static final String[] MAIN = {
        "       IDENTIFICATION DIVISION.",
        "       PROGRAM-ID. MAINPGM.",
        "       DATA DIVISION.",
        "       WORKING-STORAGE SECTION.",
        "       COPY COUNTER.",
        "       PROCEDURE DIVISION.",
        "           CALL 'SUBPGM' USING WS-N.",
        "           DISPLAY 'COUNT ' WS-N.",
        "           GOBACK.",
    };

    private static String[] joined(String[]... parts) {
        return java.util.Arrays.stream(parts).flatMap(java.util.Arrays::stream).toArray(String[]::new);
    }

    @Test
    @DisplayName("手続きで翻訳・結合・実行し、SYSLINの連結とDDNAME、PGM=の参照、PARM.ステップが効く")
    void compilesLinksAndGoes() throws IOException {
        library("SRC.COPY", "COUNTER", "       01  WS-N PIC 9(4) VALUE 41.");
        String[] procedure = {
            "//COBCLG   JOB  (ACCT)",
            "//CLG      PROC LNGPRFX='IGY'",
            "//COBOL    EXEC PGM=IGYCRCTL,REGION=0M",
            "//SYSPRINT DD   SYSOUT=*",
            "//SYSLIN   DD   DSNAME=&&LOADSET,UNIT=SYSALLDA,DISP=(MOD,PASS),",
            "//             SPACE=(TRK,(3,3))",
            "//SYSUT1   DD   UNIT=SYSALLDA,SPACE=(TRK,(10,10)),DSN=&&SYSUT1",
            "//LKED     EXEC PGM=IEWBLINK,COND=(8,LT,COBOL)",
            "//SYSPRINT DD   SYSOUT=*",
            "//SYSLIN   DD   DSNAME=&&LOADSET,DISP=(OLD,DELETE)",
            "//         DD   DDNAME=SYSIN",
            "//SYSLMOD  DD   DSNAME=&&GOSET(GO),SPACE=(TRK,(10,10,1)),",
            "//             UNIT=SYSALLDA,DISP=(MOD,PASS)",
            "//GO       EXEC PGM=*.LKED.SYSLMOD,COND=((8,LT,COBOL),(4,LT,LKED))",
            "//SYSOUT   DD   SYSOUT=*",
            "//         PEND",
            "//RUN      EXEC CLG,PARM.COBOL='SSRANGE'",
            "//COBOL.SYSLIB DD DSN=SRC.COPY,DISP=SHR",
            "//COBOL.SYSIN  DD *",
        };
        JobRunner.Result result = run(joined(procedure, MAIN, SUBPROGRAM_AFTER_MAIN, new String[] {"/*",
            "//LKED.SYSIN DD *", "  ENTRY MAINPGM", "/*"}));

        assertEquals(List.of(0, 0, 0), codes(result), log());
        assertTrue(log().contains("COUNT 0042"), log());
        assertTrue(log().contains("MODULE GO SAVED, 2 PROGRAM(S)"), log());
    }

    /** 1 本の原文に 2 つのプログラムを並べる。 */
    private static final String[] SUBPROGRAM_AFTER_MAIN = joined(
            new String[] {"       END PROGRAM MAINPGM."}, SUBPROGRAM, new String[] {"       END PROGRAM SUBPGM."});

    @Test
    @DisplayName("別々に翻訳したプログラムを、SYSLIBから足して結合し、STEPLIBとJOBLIB、別名で動かす")
    void linksFromLibrariesAndRunsFromStepLibrary() throws IOException {
        library("SRC.COPY", "COUNTER", "       01  WS-N PIC 9(4) VALUE 7.");
        library("SRC.COBOL", "SUBPGM", SUBPROGRAM);
        library("SRC.COBOL", "MAINPGM", MAIN);
        String[] cards = {
            "//BUILD    JOB  (ACCT)",
            "//C1       EXEC PGM=IGYCRCTL",
            "//SYSPRINT DD   SYSOUT=*",
            "//SYSIN    DD   DSN=SRC.COBOL(SUBPGM),DISP=SHR",
            "//SYSLIN   DD   DSN=&&OBJ1,DISP=(NEW,PASS)",
            "//L1       EXEC PGM=IEWL",
            "//SYSPRINT DD   SYSOUT=*",
            "//SYSLIN   DD   DSN=&&OBJ1,DISP=(OLD,DELETE)",
            "//SYSLMOD  DD   DSN=SUB.LOAD(SUBPGM),DISP=(NEW,CATLG),SPACE=(TRK,(5,5,5))",
            "//C2       EXEC PGM=IGYCRCTL",
            "//SYSPRINT DD   SYSOUT=*",
            "//SYSIN    DD   DSN=SRC.COBOL(MAINPGM),DISP=SHR",
            "//SYSLIB   DD   DSN=SRC.COBOL,DISP=SHR",
            "//         DD   DSN=SRC.COPY,DISP=SHR",
            "//SYSLIN   DD   DSN=&&OBJ2,DISP=(NEW,PASS)",
            "//L2       EXEC PGM=IEWL",
            "//SYSPRINT DD   SYSOUT=*",
            "//SYSLIB   DD   DSN=SUB.LOAD,DISP=SHR",
            "//OBJ      DD   DSN=&&OBJ2,DISP=(OLD,DELETE)",
            "//SYSLMOD  DD   DSN=APP.LOAD,DISP=(NEW,CATLG),SPACE=(TRK,(5,5,5))",
            "//SYSLIN   DD   *",
            "  INCLUDE OBJ",
            "  ALIAS OLDNAME",
            "  NAME PAYROLL(R)",
            "/*",
            "//G1       EXEC PGM=PAYROLL",
            "//STEPLIB  DD   DSN=APP.LOAD,DISP=SHR",
            "//SYSOUT   DD   SYSOUT=*",
        };
        JobRunner.Result built = run(cards);
        assertEquals(List.of(0, 0, 0, 0, 0), codes(built), log());
        assertTrue(log().contains("MODULE PAYROLL SAVED, 2 PROGRAM(S)"), log());
        assertTrue(log().contains("COUNT 0008"), log());

        JobRunner.Result again = run("//AGAIN    JOB  (ACCT)",
                "//JOBLIB   DD   DSN=SUB.LOAD,DISP=SHR",
                "//         DD   DSN=APP.LOAD,DISP=SHR",
                "//G2       EXEC PGM=OLDNAME",
                "//SYSOUT   DD   SYSOUT=*",
                "//G3       EXEC PGM=PAYROLL",
                "//STEPLIB  DD   DSN=SUB.LOAD,DISP=SHR",
                "//SYSOUT   DD   SYSOUT=*");
        assertEquals(0, again.step("G2").returnCode(), log());
        assertTrue(log().contains("COUNT 0008"), log());
        assertEquals("S806", again.step("G3").abendCode().text(), "STEPLIB replaces JOBLIB");
    }

    @Test
    @DisplayName("翻訳の誤りは復帰コード12で、後ろのステップはCONDで飛び、足りないものは結合が12で報せる")
    void reportsTranslationAndBindFailures() {
        JobRunner.Result result = run("//BAD      JOB  (ACCT)",
                "//C        EXEC PGM=IGYCRCTL",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSLIN   DD   DSN=&&OBJ,DISP=(NEW,PASS)",
                "//SYSIN    DD   *",
                "       IDENTIFICATION DIVISION.",
                "       PROGRAM-ID. BADPGM.",
                "       PROCEDURE DIVISION.",
                "           MOVE 1 TO NOWHERE.",
                "/*",
                "//SKIPPED  EXEC PGM=IEWL,COND=(8,LT,C)",
                "//L        EXEC PGM=IEWL",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSLIN   DD   DSN=&&OBJ,DISP=(OLD,DELETE)",
                "//SYSLMOD  DD   DSN=&&LIB(X),DISP=(NEW,PASS),SPACE=(TRK,(1,1,1))");

        assertEquals(List.of(12, -1, 12), codes(result), log());
        assertTrue(log().contains("NOWHERE"), log());
        assertTrue(log().contains("NO PROGRAM MODULE IN SYSLIN"), log());
    }

    @Test
    @DisplayName("IBMZPLIとASMA90が翻訳し、COBOLから呼べる1つのモジュールに結合できる。SYSPARMが届く")
    void translatesPliAndAssembler() {
        JobRunner.Result result = run("//MIXED    JOB  (ACCT)",
                "//P        EXEC PGM=IBMZPLI",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSLIN   DD   DSN=&&OBJ,DISP=(MOD,PASS)",
                "//SYSIN    DD   *",
                " PLIPGM: PROC OPTIONS(MAIN);",
                "   PUT SKIP LIST('FROM PLI');",
                " END PLIPGM;",
                "/*",
                "//LP       EXEC PGM=IEWL",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSLIN   DD   DSN=&&OBJ,DISP=(OLD,DELETE)",
                "//SYSLMOD  DD   DSN=&&LIB(PLIGO),DISP=(NEW,PASS),SPACE=(TRK,(1,1,1))",
                "//GP       EXEC PGM=*.LP.SYSLMOD",
                "//SYSPRINT DD   SYSOUT=*",
                "//A        EXEC PGM=ASMA90,PARM='OBJECT,SYSPARM(7)'",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSLIN   DD   DSN=&&OBJA,DISP=(NEW,PASS)",
                "//SYSIN    DD   *",
                "ASMPGM   CSECT",
                "         LA    15,&SYSPARM",
                "         BR    14",
                "         END",
                "/*",
                "//LA       EXEC PGM=IEWL",
                "//SYSPRINT DD   SYSOUT=*",
                "//SYSLIN   DD   DSN=&&OBJA,DISP=(OLD,DELETE)",
                "//SYSLMOD  DD   DSN=&&LIB(ASMGO),DISP=(OLD,PASS)",
                "//GA       EXEC PGM=ASMGO",
                "//STEPLIB  DD   DSN=&&LIB,DISP=(OLD,PASS)");

        assertEquals(List.of(0, 0, 0, 0, 0, 7), codes(result), log() + result.steps());
        assertTrue(log().contains("FROM PLI"), log());
    }
}
