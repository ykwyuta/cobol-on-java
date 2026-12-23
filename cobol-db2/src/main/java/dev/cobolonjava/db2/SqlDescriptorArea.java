package dev.cobolonjava.db2;

import dev.cobolonjava.runtime.codepage.CodePage;
import dev.cobolonjava.runtime.data.TruncMode;
import dev.cobolonjava.runtime.program.AddressSpace;
import dev.cobolonjava.runtime.storage.DataView;
import dev.cobolonjava.runtime.storage.Storage;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * SQLDA の読み書き (暫定判断 P-202)。
 *
 * <p>欄の並びは Db2 for z/OS SQL Reference の SQLDA の頁による。頭が 16 byte (SQLDAID 8、SQLDABC 4、
 * SQLN 2、SQLD 2)、SQLVAR が 1 個 44 byte (SQLTYPE 2、SQLLEN 2、SQLDATA 4、SQLIND 4、SQLNAME 2+30) である。
 */
final class SqlDescriptorArea {

    private static final int HEADER = 16;
    private static final int VARIABLE = 44;
    private static final int NAME = 30;
    /** PL/I の {@code NULL()} とは別に、旧い処理系が置く空の番地。 */
    private static final int OLD_NULL = 0xFF00_0000;

    private SqlDescriptorArea() {
    }

    /** {@code DESCRIBE} の結果を置く。SQLN が足りなければ SQLD だけを置いて +236 を返す。 */
    static SqlOutcome describe(CodePage codePage, DataView area, List<SqlColumn> columns) {
        require(area);
        byte[] bytes = area.toByteArray();
        ByteBuffer out = ByteBuffer.wrap(bytes);
        int capacity = Math.max(0, out.getShort(12));
        System.arraycopy(codePage.encode("SQLDA   "), 0, bytes, 0, 8);
        out.putInt(8, HEADER + VARIABLE * capacity);
        out.putShort(14, (short) columns.size());
        boolean enough = capacity >= columns.size();
        if (enough && !columns.isEmpty()) {
            if (HEADER + VARIABLE * columns.size() > bytes.length) {
                throw new SqlConditionException(-804, "07002",
                        "SQLN is larger than the SQLDA that was passed");
            }
            for (int i = 0; i < columns.size(); i++) {
                SqlColumn column = columns.get(i);
                int at = HEADER + VARIABLE * i;
                out.putShort(at, (short) (column.sqlType() + (column.nullable() ? 1 : 0)));
                out.putShort(at + 2, (short) column.sqlLength());
                byte[] name = codePage.encode(column.name());
                int length = Math.min(name.length, NAME);
                out.putShort(at + 12, (short) length);
                java.util.Arrays.fill(bytes, at + 14, at + 14 + NAME, codePage.space());
                System.arraycopy(name, 0, bytes, at + 14, length);
            }
        }
        area.setBytes(bytes);
        return enough ? SqlOutcome.success(-1) : new SqlOutcome(236, "01005", -1, List.of(), false);
    }

    /** SQLDA が指す host variable。型と長さと番地が使えなければ SQLCODE -804 にする。 */
    static List<SqlHostVariable> variables(CodePage codePage, AddressSpace addresses, DataView area,
                                           boolean input) {
        require(area);
        ByteBuffer in = ByteBuffer.wrap(area.toByteArray());
        int count = in.getShort(14);
        if (count < 0 || count > in.getShort(12) || HEADER + VARIABLE * count > in.capacity()) {
            throw invalid("SQLD " + count + " does not fit the SQLDA");
        }
        List<SqlHostVariable> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int at = HEADER + VARIABLE * i;
            int type = in.getShort(at);
            int length = in.getShort(at + 2) & 0xFFFF;
            Shape shape = shape(codePage, type & ~1, length);
            DataView indicator = (type & 1) == 0 ? null : view(addresses, in.getInt(at + 8), 2);
            DataView value = view(addresses, in.getInt(at + 4), shape.length());
            if (value == null) {
                if (!input || indicator == null || indicator.toByteArray()[0] >= 0) {
                    throw invalid("SQLDATA of entry " + (i + 1) + " is not a usable address");
                }
                // NULL を渡すなら、値の番地は見られない
                value = Storage.allocate(shape.length()).whole();
            }
            out.add(input ? SqlHostVariable.input(value, shape.descriptor(), indicator)
                    : SqlHostVariable.output(value, shape.descriptor(), indicator));
        }
        return out;
    }

    private record Shape(SqlValueDescriptor descriptor, int length) {
    }

    private static Shape shape(CodePage codePage, int type, int length) {
        Shape shape = switch (type) {
            case SqlColumn.CHAR, SqlColumn.DATE, SqlColumn.TIME, SqlColumn.TIMESTAMP ->
                    new Shape(new SqlValueDescriptor.FixedCharacter(codePage), length);
            case SqlColumn.VARCHAR, 456 -> new Shape(new SqlValueDescriptor.VariableCharacter(codePage),
                    length + 2);
            case SqlColumn.GRAPHIC -> new Shape(new SqlValueDescriptor.GraphicCharacter(codePage), 2 * length);
            case SqlColumn.FLOAT -> new Shape(new SqlValueDescriptor.FloatingPoint(), length);
            case SqlColumn.DECIMAL -> {
                int digits = length >> 8;
                int scale = length & 0xFF;
                if (digits < 1 || digits > 31 || scale > digits) {
                    throw invalid("SQLLEN X'" + Integer.toHexString(length) + "' is not a decimal shape");
                }
                yield new Shape(new SqlValueDescriptor.PackedDecimal(digits, scale, true), digits / 2 + 1);
            }
            case SqlColumn.SMALLINT -> binary(4, 2);
            case SqlColumn.INTEGER -> binary(9, 4);
            case SqlColumn.BIGINT -> binary(18, 8);
            default -> throw invalid("SQLTYPE " + type + " is not supported");
        };
        boolean valid = switch (type) {
            case SqlColumn.FLOAT -> length == 4 || length == 8;
            case SqlColumn.SMALLINT, SqlColumn.INTEGER, SqlColumn.BIGINT -> true;
            default -> length > 0;
        };
        if (!valid) {
            throw invalid("SQLLEN " + length + " is not valid for SQLTYPE " + type);
        }
        return shape;
    }

    private static Shape binary(int digits, int length) {
        return new Shape(new SqlValueDescriptor.BinaryInteger(digits, 0, TruncMode.BIN), length);
    }

    private static DataView view(AddressSpace addresses, int address, int length) {
        if (address == 0 || address == OLD_NULL) {
            return null;
        }
        AddressSpace.Location location = addresses.locate(address);
        if (location == null || location.offset() + length > location.storage().size()) {
            return null;
        }
        return location.storage().view(location.offset(), length);
    }

    private static void require(DataView area) {
        if (area.length() < HEADER) {
            throw invalid("the SQLDA is shorter than its header");
        }
    }

    private static SqlConditionException invalid(String message) {
        return new SqlConditionException(-804, "07002", message);
    }
}
