package dev.cobolonjava.db2.batch;

import dev.cobolonjava.db2.SqlColumn;
import dev.cobolonjava.db2.SqlOutcome;
import dev.cobolonjava.db2.SqlRowSink;
import dev.cobolonjava.db2.batch.LoadStatement.Field;
import dev.cobolonjava.db2.batch.LoadStatement.Type;
import dev.cobolonjava.runtime.codepage.CodePage;
import dev.cobolonjava.runtime.data.NumProcMode;
import dev.cobolonjava.runtime.data.PackedDecimal;
import dev.cobolonjava.runtime.data.SignPosition;
import dev.cobolonjava.runtime.data.ZonedDecimal;
import dev.cobolonjava.runtime.decimal.DataException;
import dev.cobolonjava.runtime.file.DataSetAttributes;
import dev.cobolonjava.runtime.file.DataSetIoException;
import dev.cobolonjava.runtime.file.RecordFormat;
import dev.cobolonjava.runtime.file.RecordFraming;
import dev.cobolonjava.runtime.hfp.HexFloat;
import dev.cobolonjava.runtime.interop.StepFiles;
import dev.cobolonjava.runtime.program.ProgramContext;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;

/**
 * {@code DSNUTILB} — LOAD (暫定判断 P-205)。
 *
 * <p>入力のレコードを {@code INSERT} で表へ入れる。索引や制約はデータベースがいつも守るので、
 * {@code ENFORCE NO} や {@code LOG NO} は効かない。入らなかったレコードは {@code DISCARDDN} へ書き、復帰コードは
 * 4 である。{@code RESUME YES} も {@code REPLACE} も書かなければ、空の表にしか入れない。ほかのユーティリティ
 * ({@code REORG} や {@code RUNSTATS} など) は無い。
 */
final class LoadUtility extends Db2BatchProgram {

    /** 1 つの INSERT にまとめる行数。 */
    private static final int CHUNK = 100;

    /** 入れられないレコード。 */
    private static final class RejectedRecord extends RuntimeException {
        private static final long serialVersionUID = 1L;

        RejectedRecord(String message) {
            super(message);
        }
    }

    /** これ以上続けられない SQL の誤り。 */
    private static final class Stopped extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Stopped(String message) {
            super(message);
        }
    }

    /** 表へ入れる値にしたレコード。 */
    private record Row(int number, byte[] record, String values) {
    }

    LoadUtility() {
        super("DSNUTILB");
    }

    /** 複数の行を 1 つの INSERT に書けるデータベースか。1 度断られたら、あとは 1 行ずつ入れる。 */
    private boolean multipleRows = true;

    @Override
    int run(ProgramContext context, String parm) {
        StepFiles.print(context, "DSNU000I DSNUGUTC - OUTPUT START FOR UTILITY");
        String text = statements(context);
        text.lines().filter(line -> !line.isBlank())
                .forEach(line -> StepFiles.print(context, "DSNU050I DSNUGUTC - " + line.strip()));
        int highest = 0;
        try {
            for (LoadStatement statement : LoadStatement.parse(text, context.codePage()::decode)) {
                highest = Math.max(highest, load(context, statement));
                commit();
            }
        } catch (LoadStatement.SyntaxError invalid) {
            StepFiles.print(context, "DSNU082I DSNUGPAR - " + invalid.getMessage());
            highest = ERROR;
        } catch (Stopped stopped) {
            rollback();
            StepFiles.print(context, "DSNU016I DSNUGBAC - LOAD TERMINATED: " + stopped.getMessage());
            highest = ERROR;
        }
        StepFiles.print(context, (highest >= ERROR ? "DSNU012I DSNUGBAC - UTILITY EXECUTION TERMINATED"
                : "DSNU010I DSNUGBAC - UTILITY EXECUTION COMPLETE") + ", HIGHEST RETURN CODE=" + highest);
        return highest;
    }

    private int load(ProgramContext context, LoadStatement statement) {
        List<SqlColumn> columns = new ArrayList<>();
        require(describe("SELECT * FROM " + statement.table, columns::addAll), statement.table);
        List<Field> fields = statement.fields.isEmpty() ? columns.stream()
                .map(column -> new Field(column.name(), null, -1, 0, -1, -1, 0, null)).toList() : statement.fields;
        List<SqlColumn> targets = fields.stream().map(field -> columns.stream()
                .filter(column -> column.name().equals(field.name())).findFirst()
                .orElseThrow(() -> new Stopped("NO COLUMN " + field.name() + " IN " + statement.table))).toList();
        if (!context.catalog().isAssigned(statement.input)) {
            throw new Stopped("DD " + statement.input + " IS NOT ALLOCATED");
        }
        if (statement.replace) {
            require(sql("DELETE FROM " + statement.table), "DELETE FROM " + statement.table);
        } else if (!statement.resume && hasRows(statement.table)) {
            throw new Stopped("RESUME NO WAS SPECIFIED AND " + statement.table + " IS NOT EMPTY");
        }

        String head = "INSERT INTO " + statement.table + " (" + fields.stream()
                .map(field -> '"' + field.name().replace("\"", "\"\"") + '"').collect(Collectors.joining(", "))
                + ") VALUES ";
        Charset charset = switch (statement.encoding) {
            case "ASCII" -> StandardCharsets.ISO_8859_1;
            case "UNICODE" -> StandardCharsets.UTF_8;
            default -> null;
        };
        ByteArrayOutputStream discards = new ByteArrayOutputStream();
        List<Row> held = new ArrayList<>();
        long[] counts = new long[2];
        int number = 0;
        List<byte[]> records = new ArrayList<>();
        DataSetAttributes attributes = null;
        for (Path part : context.catalog().parts(statement.input)) {
            attributes = read(context, part, !statement.encoding.isEmpty(), records);
        }
        for (byte[] record : records) {
            number++;
            try {
                List<Object> values = statement.delimited
                        ? delimited(decoded(context.codePage(), charset, record).stripTrailing(), statement,
                                fields.size())
                        : positional(context.codePage(), charset, record, fields, targets);
                List<String> literals = new ArrayList<>();
                for (int i = 0; i < values.size(); i++) {
                    literals.add(literal(targets.get(i), values.get(i)));
                }
                held.add(new Row(number, record, "(" + String.join(", ", literals) + ")"));
            } catch (RejectedRecord | DataException rejected) {
                reject(context, statement, new Row(number, record, null), rejected.getMessage(), attributes, discards,
                        counts);
            }
            if (held.size() == CHUNK) {
                insert(context, statement, head, held, attributes, discards, counts);
            }
        }
        insert(context, statement, head, held, attributes, discards, counts);
        if (statement.discards != null && context.catalog().isAssigned(statement.discards)) {
            StepFiles.store(context, statement.discards, discards.toByteArray(),
                    attributes == null ? DataSetAttributes.standard() : attributes);
        }
        StepFiles.print(context, "DSNU304I DSNURWT - (RE)LOAD PHASE STATISTICS - NUMBER OF RECORDS=" + counts[0]
                + " FOR TABLE " + statement.table);
        if (counts[1] > 0) {
            StepFiles.print(context, "DSNU399I DSNURWT - NUMBER OF RECORDS DISCARDED=" + counts[1]);
        }
        return counts[1] > 0 ? WARNING : 0;
    }

    private static void require(SqlOutcome outcome, String what) {
        if (failed(outcome)) {
            throw new Stopped(describe(outcome) + ", " + what);
        }
    }

    private boolean hasRows(String table) {
        long[] count = new long[1];
        require(sql("SELECT COUNT(*) FROM " + table, new SqlRowSink() {
            @Override
            public void columns(List<SqlColumn> columns) {
            }

            @Override
            public void row(List<Object> values) {
                count[0] = ((Number) values.get(0)).longValue();
            }
        }), table);
        return count[0] > 0;
    }

    private void insert(ProgramContext context, LoadStatement statement, String head, List<Row> held,
                        DataSetAttributes attributes, ByteArrayOutputStream discards, long[] counts) {
        if (multipleRows && held.size() > 1) {
            if (!failed(sql(head + held.stream().map(Row::values).collect(Collectors.joining(", "))))) {
                counts[0] += held.size();
                held.clear();
                return;
            }
        }
        int inserted = 0;
        for (Row row : held) {
            SqlOutcome outcome = sql(head + row.values());
            if (outcome.databaseRolledBackUnitOfWork() || returnCode(outcome) == SEVERE && outcome.sqlCode() != -803) {
                throw new Stopped(describe(outcome));
            }
            if (failed(outcome)) {
                reject(context, statement, row, describe(outcome), attributes, discards, counts);
            } else {
                inserted++;
            }
        }
        counts[0] += inserted;
        if (held.size() > 1 && inserted == held.size()) {
            // どの行も単独では入った。まとめた書き方を受けないデータベースである
            multipleRows = false;
        }
        held.clear();
    }

    private static void reject(ProgramContext context, LoadStatement statement, Row row, String why,
                               DataSetAttributes attributes, ByteArrayOutputStream discards, long[] counts) {
        StepFiles.print(context, "DSNU334I INPUT RECORD " + row.number() + " DISCARDED: " + why);
        counts[1]++;
        if (attributes.format() == RecordFormat.VARIABLE) {
            int length = row.record().length + 4;
            discards.writeBytes(new byte[] {(byte) (length >> 8), (byte) length, 0, 0});
        }
        discards.writeBytes(row.record());
        if (attributes.format() == RecordFormat.LINE) {
            discards.writeBytes(attributes.codePage().encode("\n"));
        }
        if (statement.maxDiscards > 0 && counts[1] >= statement.maxDiscards) {
            throw new Stopped("THE NUMBER OF DISCARDED RECORDS REACHED DISCARDS " + statement.maxDiscards);
        }
    }

    /** 覚え書きの無い ASCII / UNICODE のデータは、X'0A' (その前の X'0D' も) で終わる行として読む。 */
    private static DataSetAttributes read(ProgramContext context, Path path, boolean ascii, List<byte[]> out) {
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(path);
        } catch (IOException e) {
            throw new DataSetIoException("read", path, e);
        }
        if (ascii && !Files.exists(DataSetAttributes.sidecarOf(path))) {
            int start = 0;
            for (int i = 0; i <= bytes.length; i++) {
                if (i == bytes.length ? i > start : bytes[i] == '\n') {
                    out.add(Arrays.copyOfRange(bytes, start, i > start && bytes[i - 1] == '\r' ? i - 1 : i));
                    start = i + 1;
                }
            }
            return new DataSetAttributes(RecordFormat.LINE, 132, context.codePage());
        }
        DataSetAttributes attributes = DataSetAttributes.read(path);
        out.addAll(RecordFraming.split(bytes, attributes, false).records());
        return attributes;
    }

    private static String decoded(CodePage codePage, Charset charset, byte[] bytes) {
        return charset == null ? codePage.decode(bytes) : new String(bytes, charset);
    }

    /** 区切りのあるレコード。何も書いていない値は NULL である。 */
    static List<Object> delimited(String line, LoadStatement statement, int count) {
        List<Object> out = new ArrayList<>();
        StringBuilder value = new StringBuilder();
        boolean quoted = false;
        boolean inside = false;
        for (int i = 0; i <= line.length(); i++) {
            char c = i < line.length() ? line.charAt(i) : 0;
            if (inside && i < line.length()) {
                if (c != statement.stringDelimiter) {
                    value.append(c);
                } else if (i + 1 < line.length() && line.charAt(i + 1) == c) {
                    value.append(c);
                    i++;
                } else {
                    inside = false;
                }
            } else if (i == line.length() || c == statement.columnDelimiter) {
                out.add(value.isEmpty() && !quoted ? null : quoted || statement.decimalPoint == '.' ? value.toString()
                        : value.toString().replace(statement.decimalPoint, '.'));
                value.setLength(0);
                quoted = false;
            } else if (c == statement.stringDelimiter && value.toString().isBlank()) {
                value.setLength(0);
                inside = true;
                quoted = true;
            } else {
                value.append(c);
            }
        }
        if (inside) {
            throw new RejectedRecord("A CHARACTER STRING DELIMITER IS MISSING");
        }
        // 後ろの列を書いていないレコードでは、残りが NULL になる
        while (out.size() < count) {
            out.add(null);
        }
        return out.subList(0, count);
    }

    /** 位置で切るレコード。 */
    private static List<Object> positional(CodePage codePage, Charset charset, byte[] record, List<Field> fields,
                                           List<SqlColumn> targets) {
        List<Object> out = new ArrayList<>();
        List<byte[]> contents = new ArrayList<>();
        int at = 0;
        for (int i = 0; i < fields.size(); i++) {
            Field field = fields.get(i);
            Type type = field.type() == null ? typeOf(targets.get(i)) : field.type();
            int start = field.start() >= 0 ? field.start() : at + field.gap();
            boolean varying = type == Type.VARCHAR || type == Type.VARBINARY || type == Type.VARGRAPHIC;
            int length = field.end() >= 0 ? field.end() - start : varying
                    ? 2 + (type == Type.VARGRAPHIC ? 2 : 1) * new BigInteger(1, cut(record, start, 2, field)).intValue()
                    : lengthOf(type, field, targets.get(i));
            at = start + length;
            byte[] content = cut(record, start, length, field);
            contents.add(varying ? Arrays.copyOfRange(content, Math.min(2, content.length), content.length) : content);
            boolean isNull = field.nullIf() != null && isNull(codePage, charset, record, field, fields, contents);
            out.add(isNull ? null : value(codePage, charset, type, field, targets.get(i), contents.get(i)));
        }
        return out;
    }

    private static byte[] cut(byte[] record, int start, int length, Field field) {
        if (length < 0 || start + length > record.length) {
            throw new RejectedRecord("FIELD " + field.name() + " IS NOT ENTIRELY WITHIN THE RECORD");
        }
        return Arrays.copyOfRange(record, start, start + length);
    }

    private static boolean isNull(CodePage codePage, Charset charset, byte[] record, Field field,
                                  List<Field> fields, List<byte[]> contents) {
        LoadStatement.NullIf condition = field.nullIf();
        byte[] wanted = condition.value() instanceof byte[] bytes ? bytes
                : charset == null ? codePage.encode((String) condition.value())
                        : ((String) condition.value()).getBytes(charset);
        byte[] actual;
        if (condition.field() == null) {
            int end = condition.end() < 0 ? condition.start() + wanted.length : condition.end();
            actual = cut(record, condition.start(), end - condition.start(), field);
        } else {
            int index = 0;
            while (index < contents.size() && !fields.get(index).name().equals(condition.field())) {
                index++;
            }
            if (index == contents.size()) {
                throw new Stopped("NULLIF NAMES A FIELD THAT DOES NOT COME BEFORE: " + condition.field());
            }
            actual = contents.get(index);
        }
        if (wanted.length < actual.length && condition.value() instanceof String) {
            int from = wanted.length;
            wanted = Arrays.copyOf(wanted, actual.length);
            Arrays.fill(wanted, from, wanted.length, charset == null ? codePage.encode(" ")[0] : (byte) ' ');
        }
        return Arrays.equals(wanted, actual);
    }

    private static Type typeOf(SqlColumn column) {
        return switch (column.sqlType()) {
            case SqlColumn.SMALLINT -> Type.SMALLINT;
            case SqlColumn.INTEGER -> Type.INTEGER;
            case SqlColumn.BIGINT -> Type.BIGINT;
            case SqlColumn.DECIMAL -> Type.PACKED;
            case SqlColumn.FLOAT -> Type.FLOAT;
            case SqlColumn.DATE, SqlColumn.TIME, SqlColumn.TIMESTAMP -> Type.EXTERNAL;
            case SqlColumn.CHAR -> Type.CHAR;
            case SqlColumn.GRAPHIC -> Type.GRAPHIC;
            case SqlColumn.VARGRAPHIC -> Type.VARGRAPHIC;
            case SqlColumn.BINARY -> Type.BINARY;
            case SqlColumn.VARBINARY -> Type.VARBINARY;
            default -> Type.VARCHAR;
        };
    }

    private static int lengthOf(Type type, Field field, SqlColumn column) {
        int written = field.length();
        return switch (type) {
            case SMALLINT -> 2;
            case INTEGER -> 4;
            case BIGINT -> 8;
            case FLOAT -> (written < 0 ? column.sqlType() == SqlColumn.FLOAT && column.sqlLength() == 4 : written <= 21)
                    ? 4 : 8;
            case PACKED -> digits(field, column) / 2 + 1;
            case ZONED -> digits(field, column);
            case GRAPHIC -> 2 * (written < 0 ? column.sqlLength() : written);
            default -> {
                if (written < 0 && (column.isInteger() || column.sqlType() == SqlColumn.DECIMAL
                        || column.sqlType() == SqlColumn.FLOAT)) {
                    throw new Stopped("FIELD " + field.name() + " NEEDS A LENGTH");
                }
                yield written < 0 ? column.sqlLength() : written;
            }
        };
    }

    private static int digits(Field field, SqlColumn column) {
        if (field.length() < 0 && column.sqlType() != SqlColumn.DECIMAL) {
            throw new Stopped("FIELD " + field.name() + " NEEDS A LENGTH");
        }
        return field.length() < 0 ? column.sqlLength() >> 8 : field.length();
    }

    private static Object value(CodePage codePage, Charset charset, Type type, Field field, SqlColumn column,
                                byte[] bytes) {
        int scale = field.length() < 0 && column.sqlType() == SqlColumn.DECIMAL
                ? column.sqlLength() & 0xFF : field.scale();
        return switch (type) {
            case SMALLINT, INTEGER, BIGINT -> new BigDecimal(new BigInteger(bytes));
            case PACKED -> PackedDecimal.decode(bytes, scale, NumProcMode.NOPFD).toBigDecimal();
            case ZONED -> ZonedDecimal.decode(bytes, scale, SignPosition.TRAILING, codePage, NumProcMode.NOPFD)
                    .toBigDecimal();
            case FLOAT -> bytes.length == 4 ? HexFloat.decodeShort(bytes) : HexFloat.decodeLong(bytes);
            case BINARY, VARBINARY -> bytes;
            case GRAPHIC, VARGRAPHIC -> new String(bytes, StandardCharsets.UTF_16BE);
            case EXTERNAL -> {
                String text = decoded(codePage, charset, bytes).strip();
                // 小数点を書いていない DECIMAL EXTERNAL(p,s) は、下の s 桁が小数である
                yield field.scale() > 0 && text.matches("[+-]?\\d+")
                        ? new BigDecimal(new BigInteger(text), field.scale()) : text;
            }
            default -> decoded(codePage, charset, bytes);
        };
    }

    /** 列の型に合わせた SQL の定数。 */
    private static String literal(SqlColumn column, Object value) {
        if (value == null) {
            return "NULL";
        }
        if (value instanceof byte[] bytes) {
            return "BX'" + HexFormat.of().withUpperCase().formatHex(bytes) + "'";
        }
        if (column.isInteger() || column.sqlType() == SqlColumn.DECIMAL || column.sqlType() == SqlColumn.FLOAT) {
            BigDecimal number;
            try {
                number = value instanceof BigDecimal decimal ? decimal : new BigDecimal(value.toString().strip());
            } catch (NumberFormatException invalid) {
                throw new RejectedRecord("CONVERSION ERROR FOR " + column.name() + ": " + value);
            }
            return column.sqlType() == SqlColumn.FLOAT
                    ? number.unscaledValue() + "E" + -number.scale() : number.toPlainString();
        }
        String text = value instanceof BigDecimal decimal ? decimal.toPlainString() : value.toString();
        boolean varying = column.sqlType() == SqlColumn.VARCHAR || column.sqlType() == SqlColumn.VARGRAPHIC;
        return "'" + (varying ? text : text.stripTrailing()).replace("'", "''") + "'";
    }
}
