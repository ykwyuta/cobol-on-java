package dev.cobolonjava.compiler.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.cobolonjava.cics.CicsEnvironment;
import dev.cobolonjava.cics.CicsPayload;
import dev.cobolonjava.cics.CicsTaskContext;
import dev.cobolonjava.cics.CicsTaskId;
import dev.cobolonjava.cics.CicsTerminalScreen;
import dev.cobolonjava.cics.CicsTransactionDefinition;
import dev.cobolonjava.cics.CobolCicsTaskProgram;
import dev.cobolonjava.cics.TaskCompletion;
import dev.cobolonjava.cics.TransId;
import dev.cobolonjava.cics.bms.BmsAid;
import dev.cobolonjava.cics.bms.BmsMapsetCatalog;
import dev.cobolonjava.cics.bms.BmsTerminalInput;
import dev.cobolonjava.cics.bms.BmsParser;
import dev.cobolonjava.cics.bms.BmsScreenSnapshot;
import dev.cobolonjava.compiler.CobolCompiler;
import dev.cobolonjava.compiler.source.BmsCopyBookResolver;
import dev.cobolonjava.compiler.source.CicsSystemCopyBookResolver;
import dev.cobolonjava.compiler.source.CopyBookResolver;
import dev.cobolonjava.runtime.codepage.CodePages;
import dev.cobolonjava.runtime.interop.CobolRuntime;
import dev.cobolonjava.runtime.interop.ProgramCatalog;
import dev.cobolonjava.runtime.interop.ProgramId;
import dev.cobolonjava.runtime.program.CobolProgram;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** BMS の記号マップ写し句を COPY した program から SEND 命令を発行する結合試験。 */
@Tag("V1")
class CicsTerminalGenerationTest {

    private static final class Loader extends ClassLoader {

        Loader() {
            super(CicsTerminalGenerationTest.class.getClassLoader());
        }

        Class<?> define(String name, byte[] classFile) {
            return defineClass(name, classFile, 0, classFile.length);
        }
    }

    @TempDir
    Path directory;

    private static String card(String body, boolean continued) {
        return continued ? String.format("%-71s*", body) : body;
    }

    private static final String BMS = String.join("\n",
            card("SCRSET   DFHMSD TYPE=&SYSPARM,MODE=INOUT,LANG=COBOL,STORAGE=AUTO,", true),
            card("               TIOAPFX=YES,EXTATT=YES,DSATTS=(COLOR,HILIGHT)", false),
            card("SCRMP    DFHMDI SIZE=(24,80)", false),
            card("         DFHMDF POS=(1,1),LENGTH=5,INITIAL='TITLE',ATTRB=(PROT,NORM)", false),
            card("CUSTNO   DFHMDF POS=(5,17),LENGTH=10,ATTRB=(NORM,NUM,IC)", false),
            card("MESSAGE  DFHMDF POS=(23,1),LENGTH=20,ATTRB=(BRT,PROT)", false),
            card("NAME     DFHMDF POS=(24,1),LENGTH=8,ATTRB=(UNPROT,NORM)", false),
            card("         DFHMSD TYPE=FINAL", false),
            card("         END", false)) + "\n";

    private CobolCompiler compiler() throws IOException {
        Files.writeString(directory.resolve("SCRSET.bms"), BMS);
        BmsCopyBookResolver bms = new BmsCopyBookResolver(directory);
        CicsSystemCopyBookResolver system = new CicsSystemCopyBookResolver();
        CopyBookResolver chain = (name, library) -> bms.resolve(name, library)
                .or(() -> system.resolve(name, library));
        return CobolCompiler.with(chain);
    }

    private static String program(String... procedure) {
        StringBuilder out = new StringBuilder();
        for (String line : List.of(
                "IDENTIFICATION DIVISION.",
                "PROGRAM-ID. SCREEN1.",
                "DATA DIVISION.",
                "WORKING-STORAGE SECTION.",
                "COPY SCRSET.",
                "COPY DFHAID.",
                "01  WS-RESP PIC S9(8) COMP.",
                "01  WS-NAME PIC X(8) VALUE 'SCRMP'.",
                "01  WS-SET PIC X(8) VALUE 'SCRSET'.",
                "01  WS-POS PIC S9(4) COMP VALUE 165.",
                "01  WS-TEXT PIC X(13) VALUE 'Session ended'.",
                "LINKAGE SECTION.",
                "01  LK-AREA PIC X(4).",
                "PROCEDURE DIVISION USING LK-AREA.")) {
            out.append("       ").append(line).append('\n');
        }
        for (String line : procedure) {
            out.append("           ").append(line).append('\n');
        }
        return out.toString();
    }

    private static TaskCompletion run(CobolCompiler.Result result, String input) {
        return run(result, input, new CicsTaskContext(new CicsTaskId("task_terminal_gen"),
                TransId.of("TX01"), "terminal-test", Instant.parse("2026-09-10T03:00:00Z")));
    }

    private static CicsEnvironment environment() {
        return CicsEnvironment.unconfigured()
                .withMapsets(BmsMapsetCatalog.of(List.of(BmsParser.parse(BMS))));
    }

    private static TaskCompletion run(CobolCompiler.Result result, String input, CicsTaskContext task) {
        return run(result, input, task, environment());
    }

    private static TaskCompletion run(CobolCompiler.Result result, String input, CicsTaskContext task,
                                      CicsEnvironment environment) {
        assertTrue(result.succeeded(), result.diagnostics().toString());
        Loader loader = new Loader();
        Class<?> type = loader.define(result.className(), result.classFile());
        ProgramCatalog catalog = ProgramCatalog.builder()
                .cobolProgram("SCREEN1", () -> {
                    try {
                        return (CobolProgram) type.getDeclaredConstructor().newInstance();
                    } catch (ReflectiveOperationException failure) {
                        throw new IllegalStateException(failure);
                    }
                })
                .build();
        return new CobolCicsTaskProgram(
                CobolRuntime.builder(catalog).classLoader(loader).build(), 2, environment)
                .execute(new CicsTransactionDefinition(TransId.of("TX01"), ProgramId.of("SCREEN1"),
                                Duration.ofSeconds(5), 16, 0, 0, 0, true),
                        CicsPayload.ofCommarea(CodePages.DEFAULT.encode(input)),
                        task, (action, ignored) -> { });
    }

    private static final String[] PROCEDURE = {
        "IF LK-AREA = 'RECV'",
        "    EXEC CICS RECEIVE MAP('SCRMP') MAPSET('SCRSET')",
        "         INTO(SCRMPI) RESP(WS-RESP)",
        "    END-EXEC",
        "    MOVE 'FAIL' TO LK-AREA",
        "    IF WS-RESP = DFHRESP(MAPFAIL)",
        "        MOVE 'MFAL' TO LK-AREA",
        "    END-IF",
        "    IF WS-RESP = 0 AND EIBAID = DFHENTER AND CUSTNOL = 3",
        "       AND CUSTNOI = '042'",
        "        MOVE 'GOT ' TO LK-AREA",
        "    END-IF",
        "    EXEC CICS RETURN TRANSID('NXT1') COMMAREA(LK-AREA)",
        "    END-EXEC",
        "END-IF",
        "IF LK-AREA = 'TEXT'",
        "    EXEC CICS SEND TEXT FROM(WS-TEXT) ERASE FREEKB",
        "    END-EXEC",
        "    EXEC CICS RETURN END-EXEC",
        "END-IF",
        "MOVE LOW-VALUES TO SCRMPO",
        "MOVE -1 TO CUSTNOL",
        "MOVE 'HELLO' TO MESSAGEO",
        "EXEC CICS SEND MAP('SCRMP') MAPSET('SCRSET')",
        "     FROM(SCRMPO) ERASE CURSOR FREEKB",
        "     RESP(WS-RESP)",
        "END-EXEC",
        "IF WS-RESP = 0",
        "    EXEC CICS SEND CONTROL ALARM END-EXEC",
        "END-IF",
        "EXEC CICS RETURN TRANSID('NXT1') COMMAREA(LK-AREA)",
        "END-EXEC.",
    };

    @Test
    @DisplayName("SEND MAPは記号マップから画面を作り、SEND CONTROLを重ね、task結果へ画面を残す")
    void sendsMapAndControlToTheTaskResult() throws IOException {
        TaskCompletion result = run(compiler().compile("SCREEN1.cbl", program(PROCEDURE)), "MAP ");

        BmsScreenSnapshot screen = ((CicsTerminalScreen.MapScreen) result.screen().orElseThrow())
                .snapshot();
        assertEquals("TITLE", screen.fields().get(0).data());
        assertEquals(String.format("%-20s", "HELLO"), screen.field("MESSAGE", 1).orElseThrow().data());
        assertEquals(4 * 80 + 17, screen.cursorOffset());
        assertTrue(screen.keyboardRestored());
        assertTrue(screen.alarm());
        assertEquals(Optional.of(TransId.of("NXT1")), result.nextTransaction());
    }

    @Test
    @DisplayName("RECEIVE MAPは要求の端末入力を直前の画面と照合して入力側の記号マップへ置き、CLEARはMAPFAIL")
    void receivesMapFromTheTerminalInput() throws IOException {
        CobolCompiler.Result compiled = compiler().compile("SCREEN1.cbl", program(PROCEDURE));
        BmsScreenSnapshot sent = ((CicsTerminalScreen.MapScreen) run(compiled, "MAP ").screen()
                .orElseThrow()).snapshot();
        CicsTaskContext base = new CicsTaskContext(new CicsTaskId("task_terminal_recv"),
                TransId.of("TX01"), "terminal-test", Instant.parse("2026-09-10T03:00:01Z"));

        TaskCompletion entered = run(compiled, "RECV", base.withTerminal(
                Optional.of(new BmsTerminalInput(BmsAid.ENTER, 4 * 80 + 20,
                        List.of(new BmsTerminalInput.FieldInput("CUSTNO", 1, "042")))),
                Optional.of(sent)));
        TaskCompletion cleared = run(compiled, "RECV", base.withTerminal(
                Optional.of(new BmsTerminalInput(BmsAid.CLEAR, -1, List.of())),
                Optional.of(sent)));

        assertEquals("GOT ", CodePages.DEFAULT.decode(entered.payload().commarea()));
        assertEquals("042       ", ((CicsTerminalScreen.MapScreen) entered.screen().orElseThrow())
                .snapshot().field("CUSTNO", 1).orElseThrow().data());
        assertEquals("MFAL", CodePages.DEFAULT.decode(cleared.payload().commarea()));
    }

    @Test
    @DisplayName("端末がUCTRANならRECEIVE MAPは英小文字を大文字にし、ASISなら変えない")
    void uppercasesInputForUctranTerminalsUnlessAsis() throws IOException {
        CobolCompiler compiler = compiler();
        CobolCompiler.Result plain = compiler.compile("SCREEN1.cbl", program(PROCEDURE));
        String[] asisProcedure = java.util.Arrays.stream(PROCEDURE)
                .map(line -> line.replace("INTO(SCRMPI) RESP(WS-RESP)", "INTO(SCRMPI) ASIS RESP(WS-RESP)"))
                .toArray(String[]::new);
        CobolCompiler.Result asis = compiler.compile("SCREEN1.cbl", program(asisProcedure));
        BmsScreenSnapshot sent = ((CicsTerminalScreen.MapScreen) run(plain, "MAP ").screen()
                .orElseThrow()).snapshot();
        CicsEnvironment environment = environment();
        environment.terminals().setUppercaseTranslation("T001", dev.cobolonjava.cics.CicsCvda.UCTRAN);
        CicsTaskContext task = new CicsTaskContext(new CicsTaskId("task_terminal_uctran"),
                TransId.of("TX01"), "terminal-test", Instant.parse("2026-09-10T03:00:02Z"))
                .withTerminalId(Optional.of("T001"))
                .withTerminal(Optional.of(new BmsTerminalInput(BmsAid.ENTER, 0,
                        List.of(new BmsTerminalInput.FieldInput("NAME", 1, "smith")))), Optional.of(sent));

        assertEquals("SMITH   ", ((CicsTerminalScreen.MapScreen) run(plain, "RECV", task, environment)
                .screen().orElseThrow()).snapshot().field("NAME", 1).orElseThrow().data());
        assertEquals("smith   ", ((CicsTerminalScreen.MapScreen) run(asis, "RECV", task, environment)
                .screen().orElseThrow()).snapshot().field("NAME", 1).orElseThrow().data());
    }

    @Test
    @DisplayName("SEND TEXTはmapを持たない画面を作る")
    void sendsText() throws IOException {
        TaskCompletion result = run(compiler().compile("SCREEN1.cbl", program(PROCEDURE)), "TEXT");

        assertEquals(Optional.of(new CicsTerminalScreen.TextScreen("Session ended", true, false)),
                result.screen());
    }

    @Test
    @DisplayName("HANDLE AIDはRECEIVEのあとkeyごとの段落へ移り、labelの無いkeyとENTER、RESPつきの命令では移らない")
    void transfersByAttentionKey() throws IOException {
        CobolCompiler compiler = compiler();
        String[] lines = {
            "EXEC CICS HANDLE AID PF3(KEY-3) ANYKEY(KEY-ANY) PF10 END-EXEC.",
            "EXEC CICS HANDLE CONDITION MAPFAIL(KEY-NONE) END-EXEC.",
            "MOVE LOW-VALUES TO SCRMPI.",
            "EXEC CICS RECEIVE MAP('SCRMP') MAPSET(WS-SET) END-EXEC.",
            "MOVE 'NEXT' TO LK-AREA.",
            "GO TO DONE.",
            "KEY-3.",
            "    MOVE 'PF3 ' TO LK-AREA.",
            "    IF CUSTNOI(1:3) = '042' MOVE 'PF3D' TO LK-AREA.",
            "    GO TO DONE.",
            "KEY-ANY.",
            "    MOVE 'ANY ' TO LK-AREA.",
            "    GO TO DONE.",
            "KEY-NONE.",
            "    MOVE 'FAIL' TO LK-AREA.",
            "DONE.",
            "    EXEC CICS RETURN TRANSID('NXT1') COMMAREA(LK-AREA)",
            "    END-EXEC.",
        };
        CobolCompiler.Result handled = compiler.compile("SCREEN1.cbl", program(lines));
        String[] suppressed = lines.clone();
        suppressed[3] = "EXEC CICS RECEIVE MAP('SCRMP') MAPSET(WS-SET)\n                NOHANDLE END-EXEC.";
        CobolCompiler.Result noHandle = compiler.compile("SCREEN1.cbl", program(suppressed));
        BmsScreenSnapshot sent = ((CicsTerminalScreen.MapScreen) run(
                compiler.compile("SCREEN1.cbl", program(PROCEDURE)), "MAP ").screen().orElseThrow()).snapshot();

        assertEquals("PF3D", key(handled, sent, BmsAid.PF3, true));
        assertEquals("ANY ", key(handled, sent, BmsAid.PF7, true));
        // MAPFAIL になる CLEAR でも、HANDLE AID を先に見る
        assertEquals("ANY ", key(handled, sent, BmsAid.CLEAR, false));
        assertEquals("NEXT", key(handled, sent, BmsAid.PF10, true));
        assertEquals("NEXT", key(handled, sent, BmsAid.ENTER, true));
        assertEquals("NEXT", key(noHandle, sent, BmsAid.PF3, true));
    }

    private static String key(CobolCompiler.Result compiled, BmsScreenSnapshot sent, BmsAid aid, boolean data) {
        CicsTaskContext task = new CicsTaskContext(new CicsTaskId("task_terminal_aid"),
                TransId.of("TX01"), "terminal-test", Instant.parse("2026-09-10T03:00:03Z")).withTerminal(
                Optional.of(new BmsTerminalInput(aid, data ? 0 : -1, data
                        ? List.of(new BmsTerminalInput.FieldInput("CUSTNO", 1, "042")) : List.of())),
                Optional.of(sent));
        return CodePages.DEFAULT.decode(run(compiled, "RECV", task).payload().commarea());
    }

    @Test
    @DisplayName("SEND MAPはMAPとCURSORのデータ名、省いたFROM、ERASEAUPを受け、SEND TEXTはLENGTHまで送る")
    void sendsWithDataNamesAndEraseAllUnprotected() throws IOException {
        CobolCompiler compiler = compiler();
        BmsScreenSnapshot named = ((CicsTerminalScreen.MapScreen) run(compiler.compile("SCREEN1.cbl", program(
                "MOVE LOW-VALUES TO SCRMPO",
                "MOVE 'HELLO' TO MESSAGEO",
                "MOVE 'ALICE' TO NAMEO",
                "EXEC CICS SEND MAP(WS-NAME) MAPSET(WS-SET) FROM(SCRMPO)",
                "     ERASE DEFAULT CURSOR(WS-POS) END-EXEC",
                "MOVE LOW-VALUES TO SCRMPO",
                "MOVE '7' TO CUSTNOO",
                "MOVE 85 TO WS-POS",
                "EXEC CICS SEND MAP('SCRMP') MAPSET('SCRSET') DATAONLY",
                "     ERASEAUP CURSOR(WS-POS) END-EXEC",
                "EXEC CICS RETURN END-EXEC.")), "MAP ").screen().orElseThrow()).snapshot();

        assertEquals("        ", named.field("NAME", 1).orElseThrow().data());
        assertEquals("7         ", named.field("CUSTNO", 1).orElseThrow().data());
        assertEquals(String.format("%-20s", "HELLO"), named.field("MESSAGE", 1).orElseThrow().data());
        assertEquals(85, named.cursorOffset());

        assertEquals(Optional.of(new CicsTerminalScreen.TextScreen("Session", true, false)),
                run(compiler.compile("SCREEN1.cbl", program(
                        "EXEC CICS SEND TEXT FROM(WS-TEXT) LENGTH(7) ERASE FREEKB",
                        "END-EXEC",
                        "EXEC CICS RETURN END-EXEC.")), "MAP ").screen());
    }

    @Test
    @DisplayName("SEND命令は合成規則を持たないoptionと、書き方の誤りを翻訳時に断る")
    void rejectsUnsupportedSendForms() throws IOException {
        CobolCompiler compiler = compiler();
        for (String[] rejected : List.of(
                new String[] {"EXEC CICS SEND MAP('NOMAP') ERASE END-EXEC", "NOMAPO"},
                new String[] {"EXEC CICS SEND MAP(WS-NAME) ERASE END-EXEC", "requires FROM"},
                new String[] {"EXEC CICS SEND MAP('SCRMP') MAPONLY DATAONLY END-EXEC",
                        "mutually exclusive"},
                new String[] {"EXEC CICS SEND MAP('SCRMP') ERASE ERASEAUP END-EXEC",
                        "ERASE and ERASEAUP are mutually exclusive"},
                new String[] {"EXEC CICS SEND MAP('SCRMP') CURSOR(WS-RESP) END-EXEC",
                        "CURSOR must be a halfword"},
                new String[] {"EXEC CICS HANDLE AID PF25(KEY-1) END-EXEC", "unsupported HANDLE AID option: PF25"},
                new String[] {"EXEC CICS SEND CONTROL CURSOR END-EXEC", "requires a position"},
                new String[] {"EXEC CICS SEND TEXT ERASE END-EXEC", "SEND TEXT requires FROM"},
                new String[] {"EXEC CICS SEND MAP('SCRMP') FROM(WS-RESP) END-EXEC",
                        "alphanumeric or group"},
                // 72 桁を越えると END-EXEC が切れる。受けない option の診断は INTO の検査より先に出る
                new String[] {"EXEC CICS RECEIVE MAP('SCRMP') FROM(SCRMPI) END-EXEC",
                        "unsupported RECEIVE MAP option: FROM"},
                new String[] {"EXEC CICS RECEIVE MAP(WS-NAME) END-EXEC",
                        "RECEIVE MAP requires INTO"})) {
            CobolCompiler.Result result = compiler.compile("SCREEN1.cbl",
                    program(rejected[0], "GOBACK."));

            assertFalse(result.succeeded(), rejected[0]);
            assertTrue(result.diagnostics().stream()
                            .anyMatch(diagnostic -> diagnostic.message().contains(rejected[1])),
                    rejected[0] + " " + result.diagnostics());
        }
    }

    /** SEND FROM の見出しと入力域。SBA(0) SF(保護) NAME: SF(非保護) IC、SBA(20) SF(保護)。 */
    private static final String[] STREAM = {
        "IF LK-AREA = 'SEND'",
        "    MOVE X'1140401DE8D5C1D4C57A1D4013' TO WS-TEXT",
        "    EXEC CICS SEND FROM(WS-TEXT) LENGTH(13) ERASE",
        "         CTLCHAR('C') RESP(WS-RESP) END-EXEC",
        "    EXEC CICS RETURN TRANSID('NXT1') COMMAREA(LK-AREA)",
        "    END-EXEC",
        "END-IF",
    };

    private static String[] stream(String... receive) {
        return java.util.stream.Stream.concat(java.util.Arrays.stream(STREAM), java.util.Arrays.stream(receive))
                .toArray(String[]::new);
    }

    private static CicsTaskContext entered(BmsTerminalInput input, BmsScreenSnapshot screen) {
        return new CicsTaskContext(new CicsTaskId("task_terminal_stream"), TransId.of("TX01"), "terminal-test",
                Instant.parse("2026-09-10T03:00:04Z")).withTerminal(Optional.of(input), Optional.of(screen));
    }

    @Test
    @DisplayName("mapを使わないSENDは3270のストリームからfieldを作り、RECEIVEは変更されたfieldを番地つきで返す")
    void sendsAndReceivesWithoutMaps() throws IOException {
        CobolCompiler.Result compiled = compiler().compile("SCREEN1.cbl", program(stream(
                "MOVE 13 TO WS-POS",
                "EXEC CICS RECEIVE INTO(WS-TEXT) LENGTH(WS-POS)",
                "     RESP(WS-RESP) END-EXEC",
                "MOVE 'FAIL' TO LK-AREA",
                "IF WS-RESP = 0 AND WS-POS = 6 AND WS-TEXT(1:1) = X'11'",
                "   AND WS-TEXT(4:3) = 'BOB' MOVE 'GOT ' TO LK-AREA.",
                "IF WS-RESP = 0 AND WS-POS = 0 MOVE 'NONE' TO LK-AREA.",
                "EXEC CICS RETURN TRANSID('NXT1') COMMAREA(LK-AREA)",
                "END-EXEC.")));
        BmsScreenSnapshot sent = ((CicsTerminalScreen.MapScreen) run(compiled, "SEND").screen().orElseThrow())
                .snapshot();

        assertEquals("NAME:", sent.field("@0000", 1).orElseThrow().data());
        assertEquals(7, sent.cursorOffset());
        assertTrue(sent.keyboardRestored());

        TaskCompletion typed = run(compiled, "RECV", entered(new BmsTerminalInput(BmsAid.ENTER, 10,
                List.of(new BmsTerminalInput.FieldInput("@0006", 1, "BOB", 0))), sent));
        TaskCompletion cleared = run(compiled, "RECV", entered(
                new BmsTerminalInput(BmsAid.CLEAR, -1, List.of()), sent));

        assertEquals("GOT ", CodePages.DEFAULT.decode(typed.payload().commarea()));
        assertEquals("NONE", CodePages.DEFAULT.decode(cleared.payload().commarea()));
    }

    @Test
    @DisplayName("長い入力はLENGERRで切り、NOTRUNCATEなら残りを次のRECEIVEが読む。最初の入力はtransaction IDである")
    void receivesInPieces() throws IOException {
        CobolCompiler compiler = compiler();
        String finish = "EXEC CICS RETURN TRANSID('NXT1') COMMAREA(LK-AREA)\n                END-EXEC.";
        CobolCompiler.Result cut = compiler.compile("SCREEN1.cbl", program(
                "MOVE 2 TO WS-POS",
                "EXEC CICS RECEIVE INTO(LK-AREA) LENGTH(WS-POS)",
                "     RESP(WS-RESP) END-EXEC",
                "IF WS-RESP = DFHRESP(LENGERR) AND WS-POS = 4",
                "    MOVE '!!' TO LK-AREA(3:2).", finish));
        CobolCompiler.Result kept = compiler.compile("SCREEN1.cbl", program(
                "EXEC CICS RECEIVE INTO(LK-AREA) LENGTH(WS-POS)",
                "     MAXLENGTH(1) NOTRUNCATE END-EXEC",
                "EXEC CICS RECEIVE INTO(WS-TEXT) LENGTH(WS-POS)",
                "     MAXLENGTH(LENGTH OF WS-TEXT) END-EXEC",
                "IF WS-POS = 3 MOVE WS-TEXT(1:3) TO LK-AREA(1:3).", finish));

        assertEquals("TX!!", CodePages.DEFAULT.decode(run(cut, "    ").payload().commarea()));
        assertEquals("X01 ", CodePages.DEFAULT.decode(run(kept, "    ").payload().commarea()));
    }

    @Test
    @DisplayName("mapを使わないSEND / RECEIVEは、持たないoptionと書き方の誤りを翻訳時に断る")
    void rejectsUnsupportedStreamForms() throws IOException {
        CobolCompiler compiler = compiler();
        for (String[] rejected : List.of(
                new String[] {"EXEC CICS SEND FROM(WS-TEXT) STRFIELD END-EXEC", "unsupported SEND option: STRFIELD"},
                new String[] {"EXEC CICS SEND ERASE END-EXEC", "SEND requires FROM"},
                new String[] {"EXEC CICS SEND FROM(WS-TEXT) DEFAULT END-EXEC", "DEFAULT requires ERASE"},
                new String[] {"EXEC CICS SEND FROM(WS-TEXT) LENGTH(WS-RESP) END-EXEC", "halfword"},
                new String[] {"EXEC CICS SEND FROM(WS-TEXT) CTLCHAR(WS-SET) END-EXEC", "1-byte"},
                new String[] {"EXEC CICS RECEIVE BUFFER END-EXEC", "BUFFER requires INTO or SET"},
                new String[] {"EXEC CICS RECEIVE PARTN(WS-SET) END-EXEC", "unsupported RECEIVE option: PARTN"})) {
            CobolCompiler.Result result = compiler.compile("SCREEN1.cbl", program(rejected[0], "GOBACK."));
            assertFalse(result.succeeded(), rejected[0]);
            assertTrue(result.diagnostics().stream()
                    .anyMatch(diagnostic -> diagnostic.message().contains(rejected[1])),
                    rejected[0] + " " + result.diagnostics());
        }
    }
}
