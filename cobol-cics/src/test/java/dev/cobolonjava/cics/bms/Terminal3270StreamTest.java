package dev.cobolonjava.cics.bms;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.cobolonjava.cics.bms.BmsModel.BasicAttribute;
import dev.cobolonjava.cics.bms.BmsModel.Color;
import dev.cobolonjava.runtime.codepage.CodePage;
import dev.cobolonjava.runtime.codepage.CodePages;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** 3270 のデータストリームと画面の行き来 (設計 79 §8.6、暫定判断 P-207)。 */
@Tag("V1")
class Terminal3270StreamTest {

    private static final CodePage PAGE = CodePages.DEFAULT;
    private static final int WCC = 0xC3;

    private static byte[] hex(String text) {
        return HexFormat.of().parseHex(text.replace(" ", ""));
    }

    private static BmsScreenSnapshot write(String stream) {
        Terminal3270Stream screen = Terminal3270Stream.empty(PAGE);
        screen.write(WCC, hex(stream));
        return screen.snapshot();
    }

    private static byte[] read(BmsScreenSnapshot screen, BmsTerminalInput.FieldInput... fields) {
        Terminal3270Stream stream = Terminal3270Stream.of(screen, PAGE);
        stream.enter(screen, new BmsTerminalInput(BmsAid.ENTER, -1, List.of(fields)));
        return stream.modified();
    }

    @Test
    @DisplayName("番地と属性は公開された 6 bit の表の文字で表す")
    void encodesSixBitValues() {
        String table = "40C1C2C3C4C5C6C7C8C94A4B4C4D4E4F50D1D2D3D4D5D6D7D8D95A5B5C5D5E5F"
                + "6061E2E3E4E5E6E7E8E96A6B6C6D6E6FF0F1F2F3F4F5F6F7F8F97A7B7C7D7E7F";
        byte[] expected = hex(table);
        for (int i = 0; i < 64; i++) {
            assertEquals(expected[i] & 0xFF, Terminal3270Stream.graphic(i), "value " + i);
        }
    }

    @Test
    @DisplayName("field の無い画面は全体が 1 つの入力域で、書かれていない cell は送られない")
    void unformattedScreen() {
        BmsScreenSnapshot screen = write("C8C9");
        assertEquals(1, screen.fields().size());
        assertEquals(1920, screen.fields().get(0).length());

        assertArrayEquals(PAGE.encode("HIBOB"),
                read(screen, new BmsTerminalInput.FieldInput("@@", 1, "BOB", 160)));
        assertThrows(IllegalArgumentException.class,
                () -> read(screen, new BmsTerminalInput.FieldInput("@@", 1, "X".repeat(81), 160)));
        assertThrows(IllegalArgumentException.class,
                () -> read(screen, new BmsTerminalInput.FieldInput("@@", 1, "X", 5)));
    }

    @Test
    @DisplayName("SBA、SF、SFE、RA、IC から field を作り、変更された field だけを番地つきで読む")
    void formattedScreen() {
        // SBA(80) SF(保護) AB、SBA(90) SFE(非保護、赤) IC、RA(100 まで '-')、SF(保護)
        BmsScreenSnapshot screen = write("11C150 1DE8 C1C2 11C15A 2902 C040 42F2 13 3CC1E4 60 1DE8");

        assertEquals(List.of("@0080", "@0090", "@0100"),
                screen.fields().stream().map(field -> field.name().orElseThrow()).toList());
        BmsScreenSnapshot.FieldState input = screen.fields().get(1);
        assertEquals("---------", input.data());
        assertEquals(Color.RED, input.color().orElseThrow());
        assertEquals(Set.of(BasicAttribute.UNPROT, BasicAttribute.NORM), input.attributes());
        assertEquals(91, screen.cursorOffset());

        assertArrayEquals(hex("11C15B E9"), read(screen, new BmsTerminalInput.FieldInput("@0090", 1, "Z")));
        assertArrayEquals(new byte[0], read(screen));
        assertThrows(IllegalArgumentException.class,
                () -> read(screen, new BmsTerminalInput.FieldInput("@0080", 1, "Z")));
    }

    @Test
    @DisplayName("ERASE の無い書き込みは cursor から重ね、触らなかった map の field と map の名前を残す")
    void overlaysAMapScreen() {
        BmsModel.Mapset mapset = BmsParser.parse(String.join("\n",
                "OVRSET   DFHMSD TYPE=&SYSPARM,MODE=INOUT,LANG=COBOL,TIOAPFX=YES",
                "OVRMP    DFHMDI SIZE=(24,80)",
                "NAME     DFHMDF POS=(2,2),LENGTH=6,ATTRB=(UNPROT,IC)",
                "         DFHMDF POS=(2,9),LENGTH=1,ATTRB=(ASKIP)",
                "         DFHMSD TYPE=FINAL") + "\n");
        BmsModel.Map map = mapset.maps().get(0);
        BmsScreenSnapshot sent = BmsScreenComposer.send(mapset, map, java.util.Optional.empty(), null,
                new BmsScreenComposer.SendOptions(true, true, false, false, false, false,
                        java.util.OptionalInt.empty(), false), PAGE);

        Terminal3270Stream added = Terminal3270Stream.of(sent, PAGE);
        added.write(WCC, hex("11C260 1DE8 D6D2"));
        BmsScreenSnapshot both = added.snapshot();
        assertEquals("OVRMP", both.map());
        assertEquals("      ", both.field("NAME", 1).orElseThrow().data());
        assertTrue(BmsInputDecoder.receive(mapset, map, both, new BmsTerminalInput(BmsAid.ENTER, -1,
                List.of(new BmsTerminalInput.FieldInput("NAME", 1, "BOB"))), PAGE)
                instanceof BmsInputDecoder.Received);

        Terminal3270Stream broken = Terminal3270Stream.of(sent, PAGE);
        broken.write(WCC, hex("11C1D4 1DE8"));
        assertEquals("", broken.snapshot().map());
    }

    @Test
    @DisplayName("画面の先頭の属性の無い文字は、最後の field の続きとして残る")
    void keepsTextBeforeTheFirstField() {
        BmsScreenSnapshot screen = write("C8C9 1D40 13 11C15A 1DE8");
        assertEquals("HI", screen.field("@", 1).orElseThrow().data());
        // もう一度 cell に戻しても、余分な属性はできない
        assertEquals(screen, Terminal3270Stream.of(screen, PAGE).snapshot());
        assertArrayEquals(hex("11 40C3 D6D2"), read(screen, new BmsTerminalInput.FieldInput("@0002", 1, "OK", 0)));
    }

    @Test
    @DisplayName("SEND TEXT の画面には打つ場所が無く、バッファの読みは属性を SF で表す")
    void readsTextAndBuffer() {
        assertArrayEquals(new byte[0], read(Terminal3270Stream.ofText("DONE", true, false)));
        byte[] buffer = Terminal3270Stream.of(write("1DE8 C1"), PAGE).buffer();
        assertEquals(1921, buffer.length);
        assertArrayEquals(hex("1DE8 C1 00"), java.util.Arrays.copyOf(buffer, 4));
    }

    @Test
    @DisplayName("途中で終わる命令、画面の外の番地、表せない命令は断る")
    void rejectsWhatTheTerminalCannotTake() {
        for (String stream : List.of("11C1", "116F6F7F7F", "08C1", "2841F2", "01", "2901 43F1")) {
            assertThrows(IllegalArgumentException.class, () -> write(stream), stream);
        }
    }
}
