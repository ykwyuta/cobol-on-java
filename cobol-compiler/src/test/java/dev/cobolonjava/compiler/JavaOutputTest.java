package dev.cobolonjava.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.cobolonjava.runtime.program.CobolProgram;
import dev.cobolonjava.runtime.program.ProgramContext;
import java.io.ByteArrayOutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Java の出力に COBOL の情報が残り、しかも同じに動くことを確かめる (設計 92)。 */
class JavaOutputTest {

    @TempDir
    Path work;

    /** 出力した Java を返す。同時に、作り直したクラスがクラスの出力と同じ印字をすることを見る。 */
    private String emit(String name, List<String> expected, String source) throws Exception {
        Path file = work.resolve(name + ".cbl");
        Files.writeString(file, source, StandardCharsets.UTF_8);
        Path binary = work.resolve("binary");
        Path generated = work.resolve("generated");
        Path recompiled = work.resolve("recompiled");
        Main.main(new String[] {"-I", work.toString(), "-d", binary.toString(), file.toString()});
        Main.main(new String[] {"--emit-java", "-I", work.toString(), "-d", generated.toString(),
                file.toString()});
        List<String> arguments = new java.util.ArrayList<>(List.of("--release", "21", "-classpath",
                System.getProperty("java.class.path"), "-encoding", "UTF-8",
                "-d", recompiled.toString()));
        try (Stream<Path> files = Files.walk(generated)) {
            files.filter(path -> path.toString().endsWith(".java"))
                    .forEach(path -> arguments.add(path.toString()));
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                arguments.toArray(String[]::new)));
        assertEquals(expected, run(binary, name));
        assertEquals(expected, run(recompiled, name));
        String text = Files.readString(generated.resolve("cobol/generated/" + name + ".java"));
        assertFalse(text.contains("Source__Mark"), text);
        return text;
    }

    private static List<String> run(Path root, String name) throws Exception {
        try (URLClassLoader loader = new URLClassLoader(new URL[] {root.toUri().toURL()},
                JavaOutputTest.class.getClassLoader())) {
            CobolProgram program = (CobolProgram) loader.loadClass("cobol.generated." + name)
                    .getDeclaredConstructor().newInstance();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            program.runFresh(ProgramContext.capturing(out));
            return out.toString(StandardCharsets.UTF_8).lines().toList();
        }
    }

    /** 前後の空白を除いた行が、この順に現れる。 */
    private static void inOrder(String text, String... wanted) {
        List<String> lines = text.lines().map(String::strip).toList();
        int at = 0;
        for (String line : wanted) {
            int found = lines.subList(at, lines.size()).indexOf(line);
            assertTrue(found >= 0, "missing after line " + at + ": " + line + "\n" + text);
            at += found + 1;
        }
    }

    @Test
    @DisplayName("文の原文と注釈が、対応する Java の直前に付く")
    void statementsCarryTheirSource() throws Exception {
        String text = emit("PAYROLL", List.of("SMALL", "B"), """
                       IDENTIFICATION DIVISION.
                       PROGRAM-ID. PAYROLL.
                      * MONTHLY PAYROLL
                       DATA DIVISION.
                       WORKING-STORAGE SECTION.
                       01  WS-TOTAL     PIC 9(3) VALUE 5.
                       01  WS-KIND      PIC X VALUE 'B'.
                           88  KIND-A   VALUE 'A'.
                       PROCEDURE DIVISION.
                       MAIN-PARA.
                      * COMPARE THE TOTAL
                           IF WS-TOTAL > 100 AND WS-TOTAL < 200
                               DISPLAY 'BIG'
                           ELSE
                               DISPLAY 'SMALL'
                           END-IF.
                           EVALUATE WS-KIND
                               WHEN 'A'
                                   DISPLAY 'A'
                               WHEN OTHER
                                   DISPLAY 'B'
                           END-EVALUATE.
                           STOP RUN.
                """);
        inOrder(text, "// * MONTHLY PAYROLL", "public final class PAYROLL implements CobolProgram {",
                "// 01  WS-TOTAL     PIC 9(3) VALUE 5.", "private static final int OFFSET_WS_TOTAL = 0;",
                "//     88  KIND-A   VALUE 'A'.",
                "// MAIN-PARA.", "// * COMPARE THE TOTAL", "// IF WS-TOTAL > 100 AND WS-TOTAL < 200",
                "// DISPLAY 'BIG'", "Ops.display(TEXT_BIG, context, true, false);", "} else {",
                "// ELSE", "//     DISPLAY 'SMALL'", "Ops.display(TEXT_SMALL, context, true, false);",
                "// EVALUATE WS-KIND", "// WHEN 'A'", "// WHEN OTHER");
    }

    @Test
    @DisplayName("コピー句の中の項目と文も原文を伴い、注釈の \\u は Java の文字指定にならない")
    void copybooksAndUnicodeEscapesAreSafe() throws Exception {
        Files.writeString(work.resolve("ITEMS.cpy"), """
                      * SHARED ITEMS
                       01  WS-SHARED    PIC X(3) VALUE 'ABC'.
                """);
        Files.writeString(work.resolve("SHOW.cpy"), """
                           DISPLAY WS-SHARED.
                """);
        String text = emit("COPYING", List.of("ABC", "\\u000A"), """
                       IDENTIFICATION DIVISION.
                       PROGRAM-ID. COPYING.
                       DATA DIVISION.
                       WORKING-STORAGE SECTION.
                           COPY ITEMS.
                       PROCEDURE DIVISION.
                       MAIN-PARA.
                           COPY SHOW.
                      * C:\\users\\u000A
                           DISPLAY '\\u000A'.
                           STOP RUN.
                """);
        inOrder(text, "// * SHARED ITEMS", "// 01  WS-SHARED    PIC X(3) VALUE 'ABC'.",
                "// DISPLAY WS-SHARED.", "// DISPLAY '\\\\u000A'.");
    }

    @Test
    @DisplayName("節の PERFORM は 1 行の呼び出しになり、段落の番号には名前が付く")
    void sectionPerformStaysOneLine() throws Exception {
        String text = emit("SECTS", List.of("ONE", "BACK"), """
                       IDENTIFICATION DIVISION.
                       PROGRAM-ID. SECTS.
                       PROCEDURE DIVISION.
                       MAIN-SEC SECTION.
                       MAIN-PARA.
                           PERFORM SUB-SEC.
                           DISPLAY 'BACK'.
                           STOP RUN.
                       SUB-SEC SECTION.
                       SUB-FIRST.
                           DISPLAY 'ONE'.
                       SUB-LAST.
                           EXIT.
                """);
        assertTrue(text.contains("this.performSection(\"SUB-SEC\", PARAGRAPH_SUB_SEC, "
                + "PARAGRAPH_SUB_LAST, \"MAIN-PARA\", "), text);
        inOrder(text, "// PERFORM SUB-SEC.", "// SUB-FIRST.", "case PARAGRAPH_SUB_LAST:");
        assertFalse(text.contains("return -1;"), text);
    }

    @Test
    @DisplayName("入れ子のプログラム、ALTER、SIZE ERROR でも原文と動きが保たれる")
    void nestedProgramsAlterAndSizeError() throws Exception {
        String text = emit("OUTERP", List.of("SECOND", "OVER", "INNER"), """
                       IDENTIFICATION DIVISION.
                       PROGRAM-ID. OUTERP.
                       DATA DIVISION.
                       WORKING-STORAGE SECTION.
                       01  SMALL-NUM    PIC 9 VALUE 9.
                       PROCEDURE DIVISION.
                       MAIN-PARA.
                           ALTER SWITCH-PARA TO PROCEED TO SECOND-PARA.
                       SWITCH-PARA.
                           GO TO FIRST-PARA.
                       FIRST-PARA.
                           DISPLAY 'FIRST'.
                       SECOND-PARA.
                           DISPLAY 'SECOND'.
                           ADD 1 TO SMALL-NUM
                               ON SIZE ERROR DISPLAY 'OVER'
                           END-ADD.
                           CALL 'INNERP'.
                           STOP RUN.
                       IDENTIFICATION DIVISION.
                       PROGRAM-ID. INNERP.
                       PROCEDURE DIVISION.
                       INNER-PARA.
                           DISPLAY 'INNER'.
                           GOBACK.
                       END PROGRAM INNERP.
                       END PROGRAM OUTERP.
                """);
        inOrder(text, "// ALTER SWITCH-PARA TO PROCEED TO SECOND-PARA.", "// SWITCH-PARA.",
                "// GO TO FIRST-PARA.", "// ON SIZE ERROR DISPLAY 'OVER'");
        assertTrue(text.contains("altered$[PARAGRAPH_SWITCH_PARA] = PARAGRAPH_SECOND_PARA;"), text);
        assertFalse(text.contains("DISPLAY 'INNER'"), "別のクラスの原文は載せない");
        try (Stream<Path> files = Files.walk(work.resolve("generated"))) {
            assertTrue(files.filter(path -> path.toString().endsWith(".java")).anyMatch(path -> {
                try {
                    return Files.readString(path).contains("// DISPLAY 'INNER'.");
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }));
        }
    }
}
