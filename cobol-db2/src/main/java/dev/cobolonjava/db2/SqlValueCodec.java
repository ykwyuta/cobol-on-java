package dev.cobolonjava.db2;

import dev.cobolonjava.runtime.codepage.CodePage;
import dev.cobolonjava.runtime.data.BinaryDecimal;
import dev.cobolonjava.runtime.data.Dbcs;
import dev.cobolonjava.runtime.data.National;
import dev.cobolonjava.runtime.data.NumProcMode;
import dev.cobolonjava.runtime.data.PackedDecimal;
import dev.cobolonjava.runtime.data.TruncMode;
import dev.cobolonjava.runtime.data.ZonedDecimal;
import dev.cobolonjava.runtime.decimal.Decimal;
import dev.cobolonjava.runtime.item.FloatingItem;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/** COBOL bytesとJDBCへ渡せるString / BigDecimal / Doubleを相互変換する中立codec。 */
public final class SqlValueCodec {

    /** 出力をstorageへ反映する前に検証・符号化した値。 */
    public record EncodedOutput(byte[] valueBytes, byte[] indicatorBytes, boolean truncated) {
        public EncodedOutput(byte[] valueBytes, byte[] indicatorBytes) {
            this(valueBytes, indicatorBytes, false);
        }

        public EncodedOutput {
            valueBytes = valueBytes == null ? null : valueBytes.clone();
            indicatorBytes = indicatorBytes == null ? null : indicatorBytes.clone();
        }

        @Override
        public byte[] valueBytes() {
            return valueBytes == null ? null : valueBytes.clone();
        }

        @Override
        public byte[] indicatorBytes() {
            return indicatorBytes == null ? null : indicatorBytes.clone();
        }
    }

    public Object toJdbcValue(SqlHostVariable variable) {
        Objects.requireNonNull(variable, "variable");
        if (!variable.mode().isInput()) {
            throw new IllegalArgumentException("output-only host variable cannot be an input");
        }
        if (isNull(variable)) {
            return null;
        }
        byte[] bytes = variable.value().toByteArray();
        return switch (variable.descriptor()) {
            case SqlValueDescriptor.FixedCharacter text -> text.codePage().decode(bytes);
            case SqlValueDescriptor.PackedDecimal packed ->
                    decodePacked(bytes, packed).toBigDecimal();
            case SqlValueDescriptor.ZonedDecimal zoned -> ZonedDecimal.decode(
                    bytes, zoned.scale(), zoned.signPosition(), zoned.codePage(),
                    NumProcMode.NOPFD).toBigDecimal();
            case SqlValueDescriptor.BinaryInteger binary ->
                    BinaryDecimal.decode(bytes, binary.scale()).toBigDecimal();
            case SqlValueDescriptor.VariableCharacter text -> text.codePage().decode(
                    Arrays.copyOfRange(bytes, 2, 2 + Math.min(
                            (bytes[0] & 0xFF) << 8 | bytes[1] & 0xFF, bytes.length - 2)));
            case SqlValueDescriptor.NationalCharacter ignored ->
                    new String(bytes, StandardCharsets.UTF_16BE);
            case SqlValueDescriptor.GraphicCharacter text -> Dbcs.toText(bytes, text.codePage());
            case SqlValueDescriptor.FloatingPoint ignored -> floating(bytes.length).decode(bytes).doubleValue();
        };
    }

    public EncodedOutput encodeOutput(SqlHostVariable variable, Object jdbcValue) {
        Objects.requireNonNull(variable, "variable");
        if (!variable.mode().isOutput()) {
            throw new IllegalArgumentException("input-only host variable cannot receive output");
        }
        if (jdbcValue == null) {
            if (variable.nullIndicator() == null) {
                throw new SqlConditionException(-305, "22002",
                        "SQL NULL cannot be assigned without a null indicator");
            }
            return new EncodedOutput(null, indicatorBytes(-1));
        }
        if (variable.descriptor().isCharacter()) {
            return encodeText(variable, jdbcValue);
        }
        byte[] encoded = switch (variable.descriptor()) {
            case SqlValueDescriptor.FloatingPoint ignored -> floating(variable.value().length())
                    .encodeNearest(number(jdbcValue));
            case SqlValueDescriptor.PackedDecimal packed -> encodePacked(packed, jdbcValue);
            case SqlValueDescriptor.ZonedDecimal zoned -> encodeZoned(zoned, jdbcValue);
            case SqlValueDescriptor.BinaryInteger binary -> encodeBinary(binary, jdbcValue);
            default -> throw new AssertionError("character descriptor passed numeric dispatch");
        };
        return new EncodedOutput(encoded,
                variable.nullIndicator() == null ? null : indicatorBytes(0));
    }

    /** 全出力のencode成功後にだけ呼び、COBOL storageへ反映する。 */
    public void applyOutput(SqlHostVariable variable, EncodedOutput encoded) {
        Objects.requireNonNull(variable, "variable");
        Objects.requireNonNull(encoded, "encoded");
        byte[] valueBytes = encoded.valueBytes();
        byte[] indicatorBytes = encoded.indicatorBytes();
        if (valueBytes != null && valueBytes.length != variable.value().length()) {
            throw new IllegalArgumentException("encoded SQL value length does not match target");
        }
        if (indicatorBytes != null && (variable.nullIndicator() == null
                || indicatorBytes.length != variable.nullIndicator().length())) {
            throw new IllegalArgumentException("encoded SQL indicator does not match target");
        }
        if (variable.nullIndicator() != null && indicatorBytes == null) {
            throw new IllegalArgumentException("encoded SQL output omitted its indicator");
        }
        if (indicatorBytes != null) {
            boolean nullValue = BinaryDecimal.decode(indicatorBytes, 0).signum() < 0;
            if (nullValue != (valueBytes == null)) {
                throw new IllegalArgumentException(
                        "encoded SQL value and null indicator disagree");
            }
        } else if (valueBytes == null) {
            throw new IllegalArgumentException("encoded SQL output has neither value nor indicator");
        }
        if (valueBytes != null) {
            variable.value().setBytes(valueBytes);
        }
        if (indicatorBytes != null) {
            variable.nullIndicator().setBytes(indicatorBytes);
        }
    }

    private static boolean isNull(SqlHostVariable variable) {
        if (variable.nullIndicator() == null) {
            return false;
        }
        return BinaryDecimal.decode(variable.nullIndicator().toByteArray(), 0).signum() < 0;
    }

    /**
     * 文字の受取り。長すぎれば切り詰め、標識があれば元の長さを置く (Db2 の SQLWARN1 の規則)。
     * NATIONAL と GRAPHIC の長さは 2 byte の文字で数える。
     */
    private static EncodedOutput encodeText(SqlHostVariable variable, Object value) {
        if (!(value instanceof CharSequence characters)) {
            throw new IllegalArgumentException(
                    "character SQL output requires CharSequence, got " + value.getClass().getName());
        }
        int length = variable.value().length();
        int prefix = 0;
        int unit = 1;
        byte[] pad;
        byte[] bytes;
        switch (variable.descriptor()) {
            case SqlValueDescriptor.FixedCharacter text -> {
                bytes = encodeExact(text.codePage(), characters);
                pad = new byte[] {text.codePage().space()};
            }
            case SqlValueDescriptor.VariableCharacter text -> {
                bytes = encodeExact(text.codePage(), characters);
                pad = null;
                prefix = 2;
            }
            case SqlValueDescriptor.NationalCharacter ignored -> {
                bytes = characters.toString().getBytes(StandardCharsets.UTF_16BE);
                pad = new byte[] {0, National.SPACE};
                unit = 2;
            }
            case SqlValueDescriptor.GraphicCharacter text -> {
                bytes = Dbcs.fromText(characters.toString(), text.codePage());
                pad = new byte[] {Dbcs.SPACE, Dbcs.SPACE};
                unit = 2;
            }
            default -> throw new AssertionError("numeric descriptor passed character dispatch");
        }
        int stored = Math.min(bytes.length, length - prefix);
        // VARCHAR の長さより後ろは、元の内容を残す
        byte[] out = prefix == 0 ? new byte[length] : variable.value().toByteArray();
        System.arraycopy(bytes, 0, out, prefix, stored);
        if (pad == null) {
            out[0] = (byte) (stored >> 8);
            out[1] = (byte) stored;
        } else {
            for (int i = stored; i < length; i++) {
                out[i] = pad[i % pad.length];
            }
        }
        boolean truncated = stored < bytes.length;
        return new EncodedOutput(out, variable.nullIndicator() == null ? null
                : indicatorBytes(truncated ? Math.min(bytes.length / unit, Short.MAX_VALUE) : 0), truncated);
    }

    private static byte[] encodeExact(CodePage codePage, CharSequence characters) {
        try {
            ByteBuffer encoded = codePage.charset().newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(java.nio.CharBuffer.wrap(characters));
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            return bytes;
        } catch (CharacterCodingException failure) {
            throw new IllegalArgumentException(
                    "SQL character output is not representable in " + codePage.name(), failure);
        }
    }

    private static FloatingItem floating(int length) {
        return length == 4 ? FloatingItem.comp1() : FloatingItem.comp2();
    }

    private static byte[] encodePacked(
            SqlValueDescriptor.PackedDecimal descriptor, Object value) {
        Decimal decimal = scaledDecimal(value, descriptor.scale());
        byte[] bytes = PackedDecimal.encode(
                decimal, descriptor.digits(), descriptor.scale(), descriptor.signed());
        requireRoundTrip(decimal, PackedDecimal.decode(
                bytes, descriptor.scale(), NumProcMode.NOPFD), descriptor);
        return bytes;
    }

    private static Decimal decodePacked(
            byte[] bytes, SqlValueDescriptor.PackedDecimal descriptor) {
        Decimal decimal = PackedDecimal.decode(bytes, descriptor.scale(), NumProcMode.NOPFD);
        if (!decimal.fitsInDigits(descriptor.digits(), descriptor.scale())) {
            throw new IllegalArgumentException(
                    "packed SQL host variable contains digits outside its descriptor");
        }
        return decimal;
    }

    private static byte[] encodeZoned(
            SqlValueDescriptor.ZonedDecimal descriptor, Object value) {
        Decimal decimal = scaledDecimal(value, descriptor.scale());
        byte[] bytes = ZonedDecimal.encode(decimal, descriptor.digits(), descriptor.scale(),
                descriptor.signPosition(), descriptor.codePage());
        requireRoundTrip(decimal, ZonedDecimal.decode(bytes, descriptor.scale(),
                descriptor.signPosition(), descriptor.codePage(), NumProcMode.NOPFD), descriptor);
        return bytes;
    }

    private static byte[] encodeBinary(
            SqlValueDescriptor.BinaryInteger descriptor, Object value) {
        Decimal decimal = scaledDecimal(value, descriptor.scale());
        // Db2 は PICTURE の桁ではなく、2 進の記憶域の幅いっぱいまで使う
        byte[] bytes = BinaryDecimal.encode(decimal, descriptor.digits(), descriptor.scale(),
                TruncMode.BIN);
        requireRoundTrip(decimal, BinaryDecimal.decode(bytes, descriptor.scale()), descriptor);
        return bytes;
    }

    private static Decimal scaledDecimal(Object value, int scale) {
        // 受取側より細かい小数は、Db2 が切り捨てる
        BigDecimal scaled = number(value).setScale(scale, RoundingMode.DOWN);
        return Decimal.of(scaled.unscaledValue(), scale);
    }

    private static BigDecimal number(Object value) {
        if (value instanceof BigDecimal bigDecimal) {
            return bigDecimal;
        }
        if (value instanceof Byte || value instanceof Short
                || value instanceof Integer || value instanceof Long) {
            return BigDecimal.valueOf(((Number) value).longValue());
        }
        if (value instanceof Double || value instanceof Float) {
            return new BigDecimal(((Number) value).doubleValue());
        }
        throw new IllegalArgumentException(
                "numeric SQL output requires BigDecimal or Number, got " + value.getClass().getName());
    }

    private static void requireRoundTrip(
            Decimal expected, Decimal decoded, SqlValueDescriptor descriptor) {
        if (expected.toBigDecimal().abs().compareTo(decoded.toBigDecimal().abs()) != 0) {
            throw new SqlConditionException(-304, "22003",
                    "SQL numeric output does not fit COBOL host variable " + descriptor);
        }
    }

    private static byte[] indicatorBytes(int value) {
        return BinaryDecimal.encode(Decimal.of(value, 0), 4, 0, TruncMode.BIN);
    }
}
