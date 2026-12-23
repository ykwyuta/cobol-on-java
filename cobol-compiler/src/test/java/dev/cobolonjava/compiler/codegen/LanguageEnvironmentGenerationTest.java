package dev.cobolonjava.compiler.codegen;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.cobolonjava.compiler.CobolCompiler;
import dev.cobolonjava.compiler.source.LanguageEnvironmentCopyBookResolver;
import dev.cobolonjava.runtime.interop.CobolRuntime;
import dev.cobolonjava.runtime.interop.CobolSession;
import dev.cobolonjava.runtime.interop.ProgramCatalog;
import dev.cobolonjava.runtime.le.LanguageEnvironmentServices;
import dev.cobolonjava.runtime.program.CobolProgram;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** CEEIGZCT と LE の日付の callable service (暫定判断 P-139)。 */
@Tag("V1")
class LanguageEnvironmentGenerationTest {

    private static final class GeneratedLoader extends ClassLoader {
        private GeneratedLoader() {
            super(LanguageEnvironmentGenerationTest.class.getClassLoader());
        }

        Class<?> define(String name, byte[] classFile) {
            return defineClass(name, classFile, 0, classFile.length);
        }
    }

    private static CobolCompiler.Result compile(List<String> procedure) {
        List<String> lines = new java.util.ArrayList<>(List.of(
                "IDENTIFICATION DIVISION.",
                "PROGRAM-ID. LEDATES.",
                "DATA DIVISION.",
                "WORKING-STORAGE SECTION.",
                "01 WS-DATE.",
                "   03 WS-DATE-LEN PIC S9(4) BINARY VALUE 8.",
                "   03 WS-DATE-TEXT PIC X(8) VALUE '20260230'.",
                "01 WS-PIC.",
                "   03 WS-PIC-LEN PIC S9(4) BINARY VALUE 8.",
                "   03 WS-PIC-TEXT PIC X(8) VALUE 'YYYYMMDD'.",
                "01 WS-LILIAN PIC S9(9) BINARY.",
                "01 WS-MSG PIC 9(4).",
                "01 WS-OUT PIC 9(9).",
                "01 FC.",
                "   02 CONDITION-TOKEN-VALUE.",
                "   COPY CEEIGZCT.",
                "      03 CASE-1-CONDITION-ID.",
                "         04 SEVERITY PIC S9(4) BINARY.",
                "         04 MSG-NO PIC S9(4) BINARY.",
                "      03 CASE-SEV-CTL PIC X.",
                "      03 FACILITY-ID PIC XXX.",
                "   02 I-S-INFO PIC S9(9) BINARY.",
                "PROCEDURE DIVISION.",
                "MAIN-START."));
        lines.addAll(procedure);
        return CobolCompiler.with(new LanguageEnvironmentCopyBookResolver())
                .compile("LEDATES.cbl", lines.stream().map(line -> "       " + line + "\n").reduce("", String::concat));
    }

    @Test
    @DisplayName("COPY CEEIGZCTのCEE000で成否を見て、CEEDAYSのLilianの日とmessage番号を読む")
    void callsDateServices() {
        CobolCompiler.Result result = compile(List.of(
                "    CALL 'CEEDAYS' USING WS-DATE WS-PIC WS-LILIAN FC",
                "    MOVE MSG-NO OF FC TO WS-MSG",
                "    IF NOT CEE000 OF FC DISPLAY 'BAD ' WS-MSG END-IF",
                "    MOVE '20260915' TO WS-DATE-TEXT",
                "    CALL 'CEEDAYS' USING WS-DATE WS-PIC WS-LILIAN FC",
                "    MOVE WS-LILIAN TO WS-OUT",
                "    IF CEE000 OF FC DISPLAY 'LILIAN ' WS-OUT END-IF",
                "    GOBACK."));
        assertTrue(result.succeeded(), () -> "unexpected diagnostics: " + result.diagnostics());
        GeneratedLoader loader = new GeneratedLoader();
        Class<?> type = loader.define(result.className(), result.classFile());
        ProgramCatalog catalog = LanguageEnvironmentServices.register(ProgramCatalog.builder()
                .cobolProgram("LEDATES", () -> {
                    try {
                        return (CobolProgram) type.getDeclaredConstructor().newInstance();
                    } catch (ReflectiveOperationException failure) {
                        throw new IllegalStateException(failure);
                    }
                })).build();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (CobolSession session = CobolRuntime.builder(catalog).classLoader(loader).build().openSession(output)) {
            session.call("LEDATES");
        }

        String printed = output.toString(StandardCharsets.UTF_8);
        long lilian = LocalDate.of(2026, 9, 15).toEpochDay() - LocalDate.of(1582, 10, 14).toEpochDay();
        assertTrue(printed.contains("BAD") && printed.contains("2508"), printed);
        assertTrue(printed.contains("LILIAN") && printed.contains(Long.toString(lilian)), printed);
    }

    @Test
    @DisplayName("CEEIGZCTはCEE000だけを定義し、ほかの記号名は定義されていないとして止まる")
    void definesOnlyCee000() {
        CobolCompiler.Result result = compile(List.of(
                "    IF CEE2EC OF FC DISPLAY 'X' END-IF",
                "    GOBACK."));
        assertFalse(result.succeeded());
    }

    @Test
    @DisplayName("CEE3ABDは渡したコードの利用者異常終了になる")
    void abendsWithTheUserCode() throws ReflectiveOperationException {
        CobolCompiler.Result result = compile(List.of(
                "    MOVE 100 TO WS-LILIAN",
                "    CALL 'CEE3ABD' USING WS-LILIAN BY CONTENT 1",
                "    GOBACK."));
        assertTrue(result.succeeded(), () -> "unexpected diagnostics: " + result.diagnostics());
        CobolProgram program = (CobolProgram) new GeneratedLoader()
                .define(result.className(), result.classFile()).getDeclaredConstructor().newInstance();
        dev.cobolonjava.runtime.abend.Abend abend = org.junit.jupiter.api.Assertions.assertThrows(
                dev.cobolonjava.runtime.abend.Abend.class, program::runFresh);
        assertTrue(abend.abendCode() == dev.cobolonjava.runtime.abend.AbendCode.of("U0100"));
    }

    private static String source(String... lines) {
        StringBuilder out = new StringBuilder();
        for (String line : lines) {
            FixedFormatSource.append(out, line);
        }
        return out.toString();
    }

    /** 条件処理プログラム。結果の指図と新しい条件は、共有の EXTERNAL 項目で決める。 */
    private static final String HANDLER = source(
            "IDENTIFICATION DIVISION.",
            "PROGRAM-ID. HANDLER.",
            "DATA DIVISION.",
            "WORKING-STORAGE SECTION.",
            "01 WS-ACTION PIC S9(9) BINARY EXTERNAL.",
            "01 WS-Q PIC S9(9) BINARY VALUE 0.",
            "01 WS-Q-TEXT PIC 9(4).",
            "01 WS-FC PIC X(12).",
            "LINKAGE SECTION.",
            "01 LK-COND.",
            "   05 LK-SEV PIC S9(4) BINARY.",
            "   05 LK-MSG PIC S9(4) BINARY.",
            "   05 PIC X(8).",
            "01 LK-TOKEN PIC S9(9) BINARY.",
            "01 LK-RESULT PIC S9(9) BINARY.",
            "01 LK-NEW.",
            "   05 NEW-SEV PIC S9(4) BINARY.",
            "   05 NEW-MSG PIC S9(4) BINARY.",
            "   05 PIC X(8).",
            "PROCEDURE DIVISION USING LK-COND LK-TOKEN LK-RESULT LK-NEW.",
            "    CALL 'CEEGQDT' USING LK-COND WS-Q WS-FC",
            "    MOVE WS-Q TO WS-Q-TEXT",
            "    MOVE LK-TOKEN TO WS-Q",
            "    DISPLAY 'HANDLED ' LK-MSG ' Q=' WS-Q-TEXT",
            "    IF WS-ACTION = 30 OR WS-ACTION = 60",
            "        MOVE LK-COND TO LK-NEW MOVE 777 TO NEW-MSG",
            "    END-IF",
            "    MOVE WS-ACTION TO LK-RESULT",
            "    GOBACK.");

    private static String signal(int action, boolean feedback, String... before) {
        java.util.ArrayList<String> lines = new java.util.ArrayList<>(List.of(
                "IDENTIFICATION DIVISION.",
                "PROGRAM-ID. SIGNALER.",
                "DATA DIVISION.",
                "WORKING-STORAGE SECTION.",
                "01 WS-ACTION PIC S9(9) BINARY EXTERNAL.",
                "01 WS-PP PROCEDURE-POINTER.",
                "01 WS-TOKEN PIC S9(9) BINARY VALUE 5.",
                "01 WS-QDATA PIC S9(9) BINARY VALUE 1234.",
                "01 WS-COND.",
                "   05 WS-SEV PIC S9(4) BINARY VALUE 3.",
                "   05 WS-MSG PIC S9(4) BINARY VALUE 555.",
                "   05 PIC X VALUE X'58'.",
                "   05 PIC XXX VALUE 'ABC'.",
                "   05 PIC S9(9) BINARY VALUE 0.",
                "01 WS-FC.",
                "   05 FC-SEV PIC S9(4) BINARY.",
                "   05 FC-MSG PIC S9(4) BINARY.",
                "   05 PIC X(8).",
                "PROCEDURE DIVISION.",
                "    MOVE " + action + " TO WS-ACTION",
                "    SET WS-PP TO ENTRY 'HANDLER'"));
        lines.addAll(List.of(before));
        lines.addAll(List.of(
                "    CALL 'CEESGL' USING WS-COND WS-QDATA "
                        + (feedback ? "WS-FC" : "OMITTED"),
                "    DISPLAY 'FC=' FC-MSG",
                "    GOBACK."));
        return source(lines.toArray(String[]::new));
    }

    private static String runSignal(String main) {
        CobolCompiler compiler = CobolCompiler.standard();
        GeneratedLoader loader = new GeneratedLoader();
        ProgramCatalog.Builder catalog = ProgramCatalog.builder();
        for (String text : List.of(HANDLER, main)) {
            CobolCompiler.Result result = compiler.compile("SIGNAL.cbl", text);
            assertTrue(result.succeeded(), () -> "unexpected diagnostics: " + result.diagnostics());
            Class<?> type = loader.define(result.className(), result.classFile());
            catalog.cobolProgram(text == HANDLER ? "HANDLER" : "SIGNALER", () -> {
                try {
                    return (CobolProgram) type.getDeclaredConstructor().newInstance();
                } catch (ReflectiveOperationException failure) {
                    throw new IllegalStateException(failure);
                }
            });
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (CobolSession session = CobolRuntime.builder(catalog.build()).classLoader(loader).build()
                .openSession(output)) {
            session.call("SIGNALER");
        } catch (dev.cobolonjava.runtime.abend.Abend abend) {
            return output.toString(StandardCharsets.UTF_8) + abend.abendCode();
        }
        return output.toString(StandardCharsets.UTF_8);
    }

    private static final String REGISTER = "    CALL 'CEEHDLR' USING WS-PP WS-TOKEN WS-FC";

    private static void assertPrinted(String printed, String... parts) {
        String squeezed = printed.replaceAll("[ +0]+(?=[0-9])", "");
        for (String part : parts) {
            assertTrue(squeezed.contains(part), printed);
        }
    }

    @Test
    @DisplayName("CEEHDLRで登録したプログラムはCEESGLの条件とq_dataを受け、結果の指図どおりに続ける")
    void dispatchesSignaledConditions() {
        assertPrinted(runSignal(signal(10, true, REGISTER)), "HANDLED555 Q=1234", "FC=0");
        assertPrinted(runSignal(signal(20, true, REGISTER)), "HANDLED555", "FC=555");
        assertPrinted(runSignal(signal(30, true, REGISTER)), "HANDLED555", "FC=777");
        assertPrinted(runSignal(signal(60, true, REGISTER)), "HANDLED555", "FC=777");
        String unhandled = runSignal(signal(20, false, REGISTER));
        assertTrue(unhandled.contains("HANDLED") && unhandled.contains("4038"), unhandled);
    }

    @Test
    @DisplayName("登録の重なりは256、CEEHDLUで外したあとは呼ばれず、無い登録は252、入口でない番号は257")
    void registersAndUnregisters() {
        assertPrinted(runSignal(signal(10, true, REGISTER, REGISTER, "    DISPLAY 'DUP=' FC-MSG")),
                "DUP=256", "HANDLED555");
        String removed = runSignal(signal(10, true, REGISTER,
                "    CALL 'CEEHDLU' USING WS-PP WS-FC",
                "    CALL 'CEEHDLU' USING WS-PP WS-FC",
                "    DISPLAY 'NONE=' FC-MSG"));
        assertPrinted(removed, "NONE=252", "FC=555");
        assertFalse(removed.contains("HANDLED"), removed);
        assertPrinted(runSignal(signal(10, true, "    SET WS-PP TO ENTRY 'NOWHERE'", REGISTER,
                "    DISPLAY 'BAD=' FC-MSG")), "BAD=257");
    }
}
