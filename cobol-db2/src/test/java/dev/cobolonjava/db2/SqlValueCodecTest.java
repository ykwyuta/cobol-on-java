package dev.cobolonjava.db2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.cobolonjava.runtime.codepage.CodePages;
import dev.cobolonjava.runtime.data.BinaryDecimal;
import dev.cobolonjava.runtime.data.NumProcMode;
import dev.cobolonjava.runtime.data.PackedDecimal;
import dev.cobolonjava.runtime.data.SignPosition;
import dev.cobolonjava.runtime.data.TruncMode;
import dev.cobolonjava.runtime.data.ZonedDecimal;
import dev.cobolonjava.runtime.decimal.Decimal;
import dev.cobolonjava.runtime.storage.DataView;
import dev.cobolonjava.runtime.storage.Storage;
import java.math.BigDecimal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("V1")
class SqlValueCodecTest {

    private final SqlValueCodec codec = new SqlValueCodec();

    @Test
    @DisplayName("固定長EBCDICと3種のCOBOL数値をJDBC値へ変換する")
    void decodesCobolStorageForJdbc() {
        assertEquals("AB  ", codec.toJdbcValue(SqlHostVariable.input(
                view(CodePages.IBM_1047.encode("AB  ")),
                new SqlValueDescriptor.FixedCharacter(CodePages.IBM_1047), null)));
        assertEquals(new BigDecimal("123.45"), codec.toJdbcValue(SqlHostVariable.input(
                view(PackedDecimal.encode(Decimal.parse("123.45"), 5, 2, true)),
                new SqlValueDescriptor.PackedDecimal(5, 2, true), null)));
        assertEquals(new BigDecimal("-12.3"), codec.toJdbcValue(SqlHostVariable.input(
                view(ZonedDecimal.encode(Decimal.parse("-12.3"), 3, 1,
                        SignPosition.TRAILING, CodePages.IBM_1047)),
                new SqlValueDescriptor.ZonedDecimal(3, 1, SignPosition.TRAILING,
                        CodePages.IBM_1047), null)));
        assertEquals(new BigDecimal("42"), codec.toJdbcValue(SqlHostVariable.input(
                view(BinaryDecimal.encode(Decimal.of(42, 0), 4, 0, TruncMode.BIN)),
                new SqlValueDescriptor.BinaryInteger(4, 0, TruncMode.BIN), null)));
    }

    @Test
    @DisplayName("負のnull indicatorはvalue bytesを読まずJDBC nullにする")
    void decodesNullIndicator() {
        DataView invalidPacked = view(new byte[] {(byte) 0xFA, 0x0A});
        DataView indicator = view(BinaryDecimal.encode(
                Decimal.of(-1, 0), 4, 0, TruncMode.BIN));

        assertNull(codec.toJdbcValue(SqlHostVariable.input(invalidPacked,
                new SqlValueDescriptor.PackedDecimal(3, 0, true), indicator)));
    }

    @Test
    @DisplayName("SQL出力をCOBOL表現へ正確に符号化してindicatorをzeroにする")
    void encodesJdbcOutputExactly() {
        DataView value = Storage.allocate(PackedDecimal.byteLength(5)).whole();
        DataView indicator = Storage.allocate(2).whole();
        SqlHostVariable variable = SqlHostVariable.output(value,
                new SqlValueDescriptor.PackedDecimal(5, 2, true), indicator);

        codec.applyOutput(variable,
                codec.encodeOutput(variable, new BigDecimal("123.45")));

        assertEquals(Decimal.parse("123.45"), PackedDecimal.decode(
                value.toByteArray(), 2, NumProcMode.NOPFD));
        assertEquals(0, BinaryDecimal.decode(indicator.toByteArray(), 0).signum());

        DataView zonedValue = Storage.allocate(3).whole();
        SqlHostVariable zoned = SqlHostVariable.output(zonedValue,
                new SqlValueDescriptor.ZonedDecimal(3, 1, SignPosition.TRAILING,
                        CodePages.IBM_1047), null);
        codec.applyOutput(zoned, codec.encodeOutput(zoned, new BigDecimal("-12.3")));
        assertEquals(Decimal.parse("-12.3"), ZonedDecimal.decode(zonedValue.toByteArray(),
                1, SignPosition.TRAILING, CodePages.IBM_1047, NumProcMode.NOPFD));

        DataView binaryValue = Storage.allocate(2).whole();
        SqlHostVariable binary = SqlHostVariable.output(binaryValue,
                new SqlValueDescriptor.BinaryInteger(4, 0, TruncMode.BIN), null);
        codec.applyOutput(binary, codec.encodeOutput(binary, 42));
        assertEquals(Decimal.of(42, 0), BinaryDecimal.decode(binaryValue.toByteArray(), 0));
    }

    @Test
    @DisplayName("SQL NULLでは値を変更せずindicatorだけを-1にする")
    void appliesNullWithoutChangingValue() {
        DataView value = view(CodePages.IBM_1047.encode("KEEP"));
        DataView indicator = Storage.allocate(2).whole();
        SqlHostVariable variable = SqlHostVariable.output(value,
                new SqlValueDescriptor.FixedCharacter(CodePages.IBM_1047), indicator);

        codec.applyOutput(variable, codec.encodeOutput(variable, null));

        assertArrayEquals(CodePages.IBM_1047.encode("KEEP"), value.toByteArray());
        assertEquals(-1, BinaryDecimal.decode(indicator.toByteArray(), 0).signum());
    }

    @Test
    @DisplayName("桁あふれ、丸め、indicatorなしNULLを黙って受け入れない")
    void rejectsLossyOutputs() {
        SqlHostVariable numeric = SqlHostVariable.output(
                Storage.allocate(PackedDecimal.byteLength(3)).whole(),
                new SqlValueDescriptor.PackedDecimal(3, 1, true), null);
        SqlHostVariable text = SqlHostVariable.output(Storage.allocate(2).whole(),
                new SqlValueDescriptor.FixedCharacter(CodePages.IBM_1047), null);

        assertThrows(SqlConditionException.class,
                () -> codec.encodeOutput(numeric, new BigDecimal("123.4")));
        // 受取側より細かい小数と長い文字は、Db2 と同じく切り捨てる
        assertEquals("1.2", codec.encodeOutput(numeric, new BigDecimal("1.29")).truncated() ? "" :
                PackedDecimal.decode(codec.encodeOutput(numeric, new BigDecimal("1.29")).valueBytes(), 1,
                        NumProcMode.NOPFD).toBigDecimal().toPlainString());
        assertEquals("AB", CodePages.IBM_1047.decode(codec.encodeOutput(text, "ABC").valueBytes()));
        assertEquals(true, codec.encodeOutput(text, "ABC").truncated());
        assertThrows(IllegalArgumentException.class,
                () -> codec.encodeOutput(text, "😀"));
        assertEquals(-305, assertThrows(SqlConditionException.class,
                () -> codec.encodeOutput(text, null)).outcome().sqlCode());
    }

    @Test
    @DisplayName("記述子とCOBOL storage長の不一致を構築時に拒否する")
    void validatesDescriptorStorageShape() {
        assertThrows(IllegalArgumentException.class, () -> SqlHostVariable.input(
                Storage.allocate(2).whole(),
                new SqlValueDescriptor.PackedDecimal(5, 0, true), null));
        assertThrows(IllegalArgumentException.class, () -> new SqlHostVariable(
                Storage.allocate(1).whole(), SqlBindingMode.INPUT,
                new SqlValueDescriptor.FixedCharacter(CodePages.IBM_1047),
                Storage.allocate(4).whole()));
    }

    @Test
    @DisplayName("VARCHAR・浮動小数点・国別・GRAPHIC を往復し、切り詰めた長さを標識に置く (P-202)")
    void convertsTheOtherShapes() {
        DataView varchar = view(new byte[] {0, 2, (byte) 0xC1, (byte) 0xC2, (byte) 0xC3});
        SqlValueDescriptor shape = new SqlValueDescriptor.VariableCharacter(CodePages.IBM_1047);
        assertEquals("AB", codec.toJdbcValue(SqlHostVariable.input(varchar, shape, null)));
        DataView indicator = view(new byte[2]);
        SqlHostVariable output = SqlHostVariable.output(varchar, shape, indicator);
        codec.applyOutput(output, codec.encodeOutput(output, "AAAAA"));
        assertArrayEquals(new byte[] {0, 3, (byte) 0xC1, (byte) 0xC1, (byte) 0xC1}, varchar.toByteArray());
        assertArrayEquals(new byte[] {0, 5}, indicator.toByteArray());

        DataView floating = view(new byte[8]);
        SqlHostVariable number = new SqlHostVariable(floating, SqlBindingMode.OUTPUT,
                new SqlValueDescriptor.FloatingPoint(), null);
        codec.applyOutput(number, codec.encodeOutput(number, 1.5));
        assertArrayEquals(new byte[] {0x41, 0x18, 0, 0, 0, 0, 0, 0}, floating.toByteArray());
        assertEquals(1.5, codec.toJdbcValue(SqlHostVariable.input(floating,
                new SqlValueDescriptor.FloatingPoint(), null)));

        DataView national = view(new byte[4]);
        SqlHostVariable text = SqlHostVariable.output(national, new SqlValueDescriptor.NationalCharacter(), null);
        codec.applyOutput(text, codec.encodeOutput(text, "\u3042"));
        assertArrayEquals(new byte[] {0x30, 0x42, 0, 0x20}, national.toByteArray());
    }

    private static DataView view(byte[] bytes) {
        return Storage.copyOf(bytes).whole();
    }
}
