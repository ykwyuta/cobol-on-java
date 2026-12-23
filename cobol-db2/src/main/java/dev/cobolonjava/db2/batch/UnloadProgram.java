package dev.cobolonjava.db2.batch;

import dev.cobolonjava.db2.SqlColumn;
import dev.cobolonjava.db2.SqlOutcome;
import dev.cobolonjava.db2.SqlRowSink;
import dev.cobolonjava.runtime.codepage.CodePage;
import dev.cobolonjava.runtime.data.PackedDecimal;
import dev.cobolonjava.runtime.decimal.Decimal;
import dev.cobolonjava.runtime.file.DataSetAttributes;
import dev.cobolonjava.runtime.file.RecordFormat;
import dev.cobolonjava.runtime.hfp.HexFloat;
import dev.cobolonjava.runtime.interop.StepFiles;
import dev.cobolonjava.runtime.program.ProgramContext;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code DSNTIAUL} — 問合せの行を {@code SYSREC00} からのデータセットへ書き出す (暫定判断 P-205)。
 *
 * <p>{@code SYSIN} は 1 行に 1 つの表の名前 (続けて {@code WHERE} などを書ける)、{@code PARMS('SQL')} なら
 * SQL の文である。レコードは列を Db2 の内部形式で並べた固定長で、NULL を許す列の後ろに 1 byte
 * (NULL なら {@code ?}、でなければ X'00') が付く。{@code SYSPUNCH} へは、同じデータを読む LOAD 文を書く。
 */
final class UnloadProgram extends Db2BatchProgram {

    private static final Pattern FROM = Pattern.compile("(?i)\\bFROM\\s+([^\\s,;()]+)");

    UnloadProgram() {
        super("DSNTIAUL");
    }

    @Override
    int run(ProgramContext context, String parm) {
        StepFiles.print(context, "DSNT490I SAMPLE DATA UNLOAD PROGRAM");
        List<String> statements = parm.toUpperCase(Locale.ROOT).matches("(.*[\\s,/])?SQL([\\s,].*)?")
                ? SqlScript.split(statements(context), ';').stream().map(SqlScript.Statement::text).toList()
                : statements(context).lines().map(line -> line.strip().replaceFirst("\\s*;$", ""))
                        .filter(line -> !line.isEmpty()).map(line -> "SELECT * FROM " + line).toList();
        List<String> punch = new ArrayList<>();
        int highest = 0;
        int data = 0;
        for (String statement : statements) {
            String verb = statement.split("\\s+", 2)[0].toUpperCase(Locale.ROOT);
            boolean query = verb.equals("SELECT") || verb.equals("WITH") || verb.equals("VALUES");
            String ddName = String.format("SYSREC%02d", data);
            if (query && !context.catalog().isAssigned(ddName)) {
                StepFiles.print(context, "DSNT496I DD " + ddName + " IS MISSING");
                highest = SEVERE;
                break;
            }
            Records records = new Records(context.codePage());
            SqlOutcome outcome = sql(statement, records);
            int code = returnCode(outcome);
            highest = Math.max(highest, code);
            if (code > 0) {
                StepFiles.print(context, "DSNT408I " + describe(outcome) + ": " + statement);
            }
            if (code >= ERROR) {
                break;
            }
            if (!query) {
                continue;
            }
            data++;
            StepFiles.store(context, ddName, records.out.toByteArray(), new DataSetAttributes(
                    RecordFormat.FIXED, Math.max(1, records.length), context.codePage()));
            Matcher from = FROM.matcher(statement);
            String table = from.find() ? from.group(1) : "TBLNAME";
            load(punch, ddName, table, records.columns);
            StepFiles.print(context, "DSNT495I SUCCESSFUL UNLOAD " + records.rows + " ROWS OF TABLE " + table);
        }
        if (context.catalog().isAssigned("SYSPUNCH")) {
            ByteArrayOutputStream cards = new ByteArrayOutputStream();
            for (String line : punch) {
                cards.writeBytes(text(context.codePage(), line, 80));
            }
            StepFiles.store(context, "SYSPUNCH", cards.toByteArray(),
                    new DataSetAttributes(RecordFormat.FIXED, 80, context.codePage()));
        }
        if (highest >= ERROR) {
            rollback();
        } else {
            commit();
        }
        return highest;
    }

    private static void load(List<String> punch, String ddName, String table, List<SqlColumn> columns) {
        punch.add("  LOAD DATA INDDN " + ddName + " LOG NO RESUME YES");
        punch.add("   EBCDIC INTO TABLE");
        punch.add("   " + table);
        int at = 1;
        for (int i = 0; i < columns.size(); i++) {
            SqlColumn column = columns.get(i);
            punch.add((i == 0 ? "   (" : "   ,") + "\"" + (column.name().isEmpty() ? "COL" + (i + 1) : column.name())
                    + "\"");
            String line = "      POSITION( " + at + " ) " + loadType(column);
            at += lengthOf(column);
            if (column.nullable()) {
                line += " NULLIF( " + at++ + " )='?'";
            }
            punch.add(line);
        }
        punch.add("   )");
    }

    private static String loadType(SqlColumn column) {
        int length = column.sqlLength();
        return switch (column.sqlType()) {
            case SqlColumn.SMALLINT -> "SMALLINT";
            case SqlColumn.INTEGER -> "INTEGER";
            case SqlColumn.BIGINT -> "BIGINT";
            case SqlColumn.DECIMAL -> "DECIMAL(" + (length >> 8) + "," + (length & 0xFF) + ")";
            case SqlColumn.FLOAT -> length == 4 ? "FLOAT(21)" : "FLOAT(53)";
            case SqlColumn.DATE -> "DATE EXTERNAL(10)";
            case SqlColumn.TIME -> "TIME EXTERNAL(8)";
            case SqlColumn.TIMESTAMP -> "TIMESTAMP EXTERNAL(26)";
            case SqlColumn.GRAPHIC -> "GRAPHIC(" + length + ")";
            case SqlColumn.VARGRAPHIC -> "VARGRAPHIC";
            case SqlColumn.BINARY -> "BINARY(" + length + ")";
            case SqlColumn.VARBINARY -> "VARBINARY";
            case SqlColumn.CHAR -> "CHAR(" + length + ")";
            default -> "VARCHAR";
        };
    }

    /** レコードの中で列が占める長さ。NULL の印は含めない。 */
    static int lengthOf(SqlColumn column) {
        int length = column.sqlLength();
        return switch (column.sqlType()) {
            case SqlColumn.DECIMAL -> (length >> 8) / 2 + 1;
            case SqlColumn.GRAPHIC -> 2 * length;
            case SqlColumn.VARGRAPHIC -> 2 + 2 * length;
            case SqlColumn.VARCHAR, SqlColumn.VARBINARY -> 2 + length;
            default -> length;
        };
    }

    /** 行を内部形式のレコードにする。 */
    private static final class Records implements SqlRowSink {
        private final CodePage codePage;
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private List<SqlColumn> columns = List.of();
        private int length;
        private long rows;

        Records(CodePage codePage) {
            this.codePage = codePage;
        }

        @Override
        public void columns(List<SqlColumn> found) {
            columns = List.copyOf(found);
            length = columns.stream().mapToInt(column -> lengthOf(column) + (column.nullable() ? 1 : 0)).sum();
        }

        @Override
        public void row(List<Object> values) {
            rows++;
            for (int i = 0; i < values.size(); i++) {
                SqlColumn column = columns.get(i);
                Object value = values.get(i);
                out.writeBytes(value == null ? new byte[lengthOf(column)] : field(codePage, column, value));
                if (column.nullable()) {
                    out.write(value == null ? codePage.encode("?")[0] : 0);
                }
            }
        }
    }

    private static byte[] field(CodePage codePage, SqlColumn column, Object value) {
        int length = lengthOf(column);
        return switch (column.sqlType()) {
            case SqlColumn.SMALLINT, SqlColumn.INTEGER, SqlColumn.BIGINT -> Arrays.copyOfRange(
                    ByteBuffer.allocate(8).putLong((Long) value).array(), 8 - length, 8);
            case SqlColumn.DECIMAL -> {
                BigDecimal decimal = (BigDecimal) value;
                yield PackedDecimal.encode(Decimal.of(decimal.unscaledValue(), decimal.scale()),
                        column.sqlLength() >> 8, column.sqlLength() & 0xFF, true);
            }
            case SqlColumn.FLOAT -> {
                BigDecimal decimal = new BigDecimal((Double) value);
                yield length == 4 ? HexFloat.encodeShortNearest(decimal) : HexFloat.encodeLongNearest(decimal);
            }
            case SqlColumn.BINARY -> Arrays.copyOf((byte[]) value, length);
            case SqlColumn.GRAPHIC -> graphic(value.toString(), length);
            case SqlColumn.VARGRAPHIC -> varying(value.toString().getBytes(StandardCharsets.UTF_16BE), length, 2);
            case SqlColumn.VARBINARY -> varying((byte[]) value, length, 1);
            case SqlColumn.VARCHAR -> varying(codePage.encode(value.toString()), length, 1);
            default -> text(codePage, value.toString(), length);
        };
    }

    private static byte[] varying(byte[] content, int length, int unit) {
        int size = Math.min(content.length, length - 2);
        return ByteBuffer.allocate(length).putShort((short) (size / unit)).put(content, 0, size).array();
    }

    private static byte[] graphic(String value, int length) {
        String padded = value + " ".repeat(Math.max(0, length / 2 - value.length()));
        return Arrays.copyOf(padded.getBytes(StandardCharsets.UTF_16BE), length);
    }

    /** 空白で埋めた固定長の文字。 */
    static byte[] text(CodePage codePage, String value, int length) {
        byte[] encoded = codePage.encode(value);
        byte[] out = Arrays.copyOf(encoded, length);
        if (encoded.length < length) {
            Arrays.fill(out, encoded.length, length, codePage.encode(" ")[0]);
        }
        return out;
    }
}
