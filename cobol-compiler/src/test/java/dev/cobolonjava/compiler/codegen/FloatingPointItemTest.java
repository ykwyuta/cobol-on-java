package dev.cobolonjava.compiler.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.cobolonjava.compiler.CobolCompiler;
import dev.cobolonjava.runtime.codepage.CodePages;
import dev.cobolonjava.runtime.program.CobolProgram;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** COMP-1 / COMP-2 項目の転記・COMPUTE・比較 (暫定判断 P-127)。 */
@Tag("V1")
class FloatingPointItemTest {

    private static final class Loader extends ClassLoader {

        Loader() {
            super(FloatingPointItemTest.class.getClassLoader());
        }

        Class<?> define(String name, byte[] classFile) {
            return defineClass(name, classFile, 0, classFile.length);
        }
    }

    private static String source(String... procedure) {
        StringBuilder out = new StringBuilder();
        for (String line : List.of("IDENTIFICATION DIVISION.", "PROGRAM-ID. FLOATS.",
                "DATA DIVISION.", "WORKING-STORAGE SECTION.",
                "01  OUT.",
                "    03  R PIC 9(4)V99.",
                "    03  S PIC S9(10)V99 SIGN LEADING SEPARATE.",
                "    03  FLAGS PIC X(3) VALUE '---'.",
                "01  F1 COMP-1.",
                "01  F2 COMP-2.",
                "PROCEDURE DIVISION.")) {
            out.append("       ").append(line).append('\n');
        }
        for (String line : procedure) {
            out.append("           ").append(line).append('\n');
        }
        return out.toString();
    }

    @Test
    @DisplayName("浮動小数点から固定小数点へは最下位の桁で丸め、比較は格納した値で行う")
    void roundsIntoFixedPointAndCompares() throws ReflectiveOperationException {
        CobolCompiler.Result result = CobolCompiler.standard().compile("FLOATS.cbl", source(
                "COMPUTE F1 = FUNCTION NUMVAL('1.23')",
                // COMP-1 の 1.23 は 1.2299995... である。切り捨てなら 1.22 になる
                "MOVE F1 TO R",
                "MOVE 0 TO F2",
                "IF F2 = ZERO MOVE 'Z' TO FLAGS(1:1) END-IF",
                "COMPUTE F2 = FUNCTION NUMVAL('12.34')",
                "COMPUTE F2 = F2 * -1",
                "MOVE F2 TO S",
                "IF F2 < 0 MOVE 'N' TO FLAGS(2:1) END-IF",
                "IF F1 > 9999.99 MOVE 'G' TO FLAGS(3:1) END-IF",
                "GOBACK."));
        assertTrue(result.succeeded(), result.diagnostics().toString());

        CobolProgram program = (CobolProgram) new Loader().define(result.className(), result.classFile())
                .getDeclaredConstructor().newInstance();
        byte[] storage = program.runFresh().array();

        assertEquals("000123-000000001234ZN-",
                CodePages.DEFAULT.decode(Arrays.copyOfRange(storage, 0, 22)));
    }

    private static String run(String... statements) throws ReflectiveOperationException {
        CobolCompiler.Result result = CobolCompiler.standard().compile("FLOATS.cbl", source(statements));
        assertTrue(result.succeeded(), result.diagnostics().toString());
        CobolProgram program = (CobolProgram) new Loader().define(result.className(), result.classFile())
                .getDeclaredConstructor().newInstance();
        java.io.ByteArrayOutputStream sink = new java.io.ByteArrayOutputStream();
        program.runFresh(dev.cobolonjava.runtime.program.ProgramContext.capturing(sink));
        return sink.toString(java.nio.charset.StandardCharsets.UTF_8).replace(System.lineSeparator(), "|");
    }

    @Test
    @DisplayName("除算とべき乗は浮動小数点で計算し、固定小数点へは四捨五入で入れる")
    void dividesAndRaisesInFloatingPoint() throws ReflectiveOperationException {
        assertEquals("+000000000067|+000000000141|+000000000800|", run(
                "MOVE 2 TO F2",
                "COMPUTE S = F2 / 3 DISPLAY S",
                "COMPUTE S = F2 ** 0.5 DISPLAY S",
                "COMPUTE S = F2 ** 3 DISPLAY S",
                "GOBACK."));
    }

    @Test
    @DisplayName("ADD / SUBTRACT / MULTIPLY / DIVIDE と PERFORM VARYING に浮動小数点を書ける")
    void arithmeticStatementsAndLoops() throws ReflectiveOperationException {
        assertEquals("+000000000350|+000000000700|+000000000100|+000000000150|+000000000200|", run(
                "MOVE 1.5 TO F2 ADD 2 TO F2",
                "MOVE F2 TO S DISPLAY S",
                "MULTIPLY 2 BY F2 MOVE F2 TO S DISPLAY S",
                "DIVIDE 7 INTO F2",
                "PERFORM VARYING F2 FROM F2 BY 0.5 UNTIL F2 > 2",
                "MOVE F2 TO S DISPLAY S END-PERFORM",
                "GOBACK."));
    }

    @Test
    @DisplayName("SIZE ERROR は 0 での除算と受取項目のあふれで起き、項目を変えない")
    void detectsSizeErrors() throws ReflectiveOperationException {
        assertEquals("DIV|BIG|+000000000500|", run(
                "MOVE 5 TO F2 MOVE 0 TO F1",
                "COMPUTE F2 = F2 / F1", "ON SIZE ERROR DISPLAY 'DIV' END-COMPUTE",
                "COMPUTE R = F2 * 10000", "ON SIZE ERROR DISPLAY 'BIG' END-COMPUTE",
                "MOVE F2 TO S DISPLAY S",
                "GOBACK."));
    }

    @Test
    @DisplayName("DIVIDE ... REMAINDER に浮動小数点は書けない")
    void refusesRemainder() {
        CobolCompiler.Result result = CobolCompiler.standard().compile("FLOATS.cbl",
                source("DIVIDE F2 BY 3 GIVING R REMAINDER S", "GOBACK."));
        assertFalse(result.succeeded());
        assertTrue(result.diagnostics().toString().contains("REMAINDER"), result.diagnostics().toString());
    }
}
