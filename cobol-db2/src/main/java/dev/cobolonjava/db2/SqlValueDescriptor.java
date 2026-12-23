package dev.cobolonjava.db2;

import dev.cobolonjava.runtime.codepage.CodePage;
import dev.cobolonjava.runtime.data.BinaryDecimal;
import dev.cobolonjava.runtime.data.SignPosition;
import dev.cobolonjava.runtime.data.TruncMode;
import java.util.Objects;

/** JDBC型を漏らさずCOBOL host variableの物理表現を記述する。 */
public sealed interface SqlValueDescriptor {

    /** 固定長文字。バイト長はhost variableのDataViewから得る。 */
    record FixedCharacter(CodePage codePage) implements SqlValueDescriptor {
        public FixedCharacter {
            Objects.requireNonNull(codePage, "codePage");
        }
    }

    /** VARCHAR の群。先頭 2 byte が長さ、残りが文字。 */
    record VariableCharacter(CodePage codePage) implements SqlValueDescriptor {
        public VariableCharacter {
            Objects.requireNonNull(codePage, "codePage");
        }
    }

    /** {@code USAGE NATIONAL}。UTF-16BE の固定長。 */
    record NationalCharacter() implements SqlValueDescriptor {
    }

    /** {@code USAGE DISPLAY-1}。シフト文字を持たない 2 byte 文字の固定長。 */
    record GraphicCharacter(CodePage codePage) implements SqlValueDescriptor {
        public GraphicCharacter {
            Objects.requireNonNull(codePage, "codePage");
        }
    }

    /** {@code COMP-1} (4 byte) と {@code COMP-2} (8 byte)。長さは host variable から得る。 */
    record FloatingPoint() implements SqlValueDescriptor {
    }

    /** JDBC で文字列として渡すか。 */
    default boolean isCharacter() {
        return this instanceof FixedCharacter || this instanceof VariableCharacter
                || this instanceof NationalCharacter || this instanceof GraphicCharacter;
    }

    /** COMP-3。 */
    record PackedDecimal(int digits, int scale, boolean signed)
            implements SqlValueDescriptor {
        public PackedDecimal {
            requireDecimalShape(digits, scale);
        }
    }

    /** 数字DISPLAY。 */
    record ZonedDecimal(
            int digits, int scale, SignPosition signPosition, CodePage codePage)
            implements SqlValueDescriptor {
        public ZonedDecimal {
            requireDecimalShape(digits, scale);
            Objects.requireNonNull(signPosition, "signPosition");
            Objects.requireNonNull(codePage, "codePage");
        }
    }

    /** COMP / BINARY。 */
    record BinaryInteger(int digits, int scale, TruncMode truncMode)
            implements SqlValueDescriptor {
        public BinaryInteger {
            requireDecimalShape(digits, scale);
            Objects.requireNonNull(truncMode, "truncMode");
            if (truncMode == TruncMode.OPT) {
                throw new IllegalArgumentException(
                        "SQL binary descriptor requires resolved TRUNC mode");
            }
            BinaryDecimal.byteLength(digits);
        }
    }

    private static void requireDecimalShape(int digits, int scale) {
        if (digits < 1 || scale < 0 || scale > digits) {
            throw new IllegalArgumentException(
                    "SQL decimal descriptor requires digits >= scale >= 0: "
                            + digits + ", " + scale);
        }
    }
}
