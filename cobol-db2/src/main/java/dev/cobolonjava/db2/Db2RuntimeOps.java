package dev.cobolonjava.db2;

import dev.cobolonjava.runtime.codepage.CodePage;
import dev.cobolonjava.runtime.data.SignPosition;
import dev.cobolonjava.runtime.data.TruncMode;
import dev.cobolonjava.runtime.program.ProgramContext;
import dev.cobolonjava.runtime.storage.DataView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * 生成コードが EXEC SQL に使う runtime 操作 (要件 FR-150, FR-151)。
 *
 * <p>host variable の形は翻訳時に決めて整数の組で渡す。実行時に項目の宣言を読み直さない。
 * 結果は SQLCA へ書き戻す。JDBC から得られない field を推測で埋めない (SQLCA fidelity)。
 */
public final class Db2RuntimeOps {

    /** SQLCA の長さ。 */
    public static final int SQLCA_LENGTH = 136;

    /** shape の 1 組の長さ: 種類、桁数、小数桁、付加情報。 */
    public static final int SHAPE_WIDTH = 4;
    public static final int CHARACTER = 0;
    public static final int PACKED = 1;
    public static final int ZONED = 2;
    public static final int BINARY = 3;
    /** 動的SQLの文を持つ VARCHAR の群。2 byte の長さと文字。 */
    public static final int VARIABLE_TEXT = 4;

    /** 国別 (UTF-16) と 2 byte 文字と浮動小数点。 */
    public static final int NATIONAL = 5;
    public static final int GRAPHIC = 6;
    public static final int FLOATING = 7;
    /** SQLDA。指す先の host variable を、実行するときに引く。 */
    public static final int DESCRIPTOR = 8;

    /** この名で始まる診断は、続く番号の SQLWARN を立てる。 */
    static final String WARNING = "SQLWARN";
    private static final java.util.regex.Pattern FOR_UPDATE = java.util.regex.Pattern.compile(
            "(?i)(?:'[^']*'|[^'])*?\\bFOR\\s+UPDATE\\b.*");

    private static final int SQLCODE_OFFSET = 12;
    private static final int SQLERRML_OFFSET = 16;
    private static final int SQLERRMC_OFFSET = 18;
    private static final int SQLERRMC_LENGTH = 70;
    private static final int SQLERRP_OFFSET = 88;
    private static final int SQLERRD_OFFSET = 96;
    private static final int SQLWARN_OFFSET = 120;
    private static final int SQLWARN_LENGTH = 11;
    private static final int SQLSTATE_OFFSET = 131;

    private Db2RuntimeOps() {
    }

    /**
     * SQL を 1 文実行する。
     *
     * @param values     入力の host variable を先に、出力をあとに並べたもの
     * @param indicators 各 host variable の null 標識。無ければ要素が null
     * @param shape      各 host variable の {@link #SHAPE_WIDTH} 個組
     * @param inputCount 入力の数
     */
    public static void execute(ProgramContext context, String statementId, int operation,
                               String sql, String cursorName, boolean withHold,
                               DataView[] values, DataView[] indicators, int[] shape,
                               int inputCount, DataView sqlca) {
        Objects.requireNonNull(context, "context");
        SqlOperation op = SqlOperation.values()[operation];
        Db2Execution dynamicState = context.service(Db2Execution.class);
        try {
            run(context, dynamicState, statementId, op, sql, cursorName, withHold, values, indicators, shape,
                    inputCount, sqlca);
        } catch (SqlConditionException condition) {
            // SQLDA が使えないなど、データベースへ送る前に分かった誤り
            writeSqlca(context.codePage(), sqlca, condition.outcome());
        }
    }

    private static void run(ProgramContext context, Db2Execution dynamicState, String statementId,
                            SqlOperation op, String sql, String cursorName, boolean withHold,
                            DataView[] values, DataView[] indicators, int[] shape,
                            int inputCount, DataView sqlca) {
        dev.cobolonjava.runtime.program.AddressSpace addresses =
                dev.cobolonjava.runtime.program.AddressSpace.of(context);
        if (op == SqlOperation.UPDATE && (sql.startsWith("PREPARE ") || sql.startsWith("EXECUTE ")
                || sql.startsWith("DESCRIBE "))) {
            writeSqlca(context.codePage(), sqlca, dynamic(context.codePage(), addresses, dynamicState,
                    statementId, sql, values, indicators, shape));
            return;
        }
        if (sql.startsWith("STATEMENT ")) {
            // 準備した文の cursor。OPEN のときの文を、CLOSE まで使う
            java.util.Optional<String> text = op == SqlOperation.OPEN_CURSOR
                    ? dynamicState.prepared(sql.substring("STATEMENT ".length()))
                    : dynamicState.openedSql(cursorName);
            if (text.isEmpty()) {
                writeSqlca(context.codePage(), sqlca, op == SqlOperation.OPEN_CURSOR
                        ? failure(-514, "26501") : failure(-501, "24501"));
                return;
            }
            sql = text.orElseThrow();
            if (op == SqlOperation.OPEN_CURSOR) {
                dynamicState.opened(cursorName, sql);
            }
        }
        boolean cursor = op == SqlOperation.OPEN_CURSOR || op == SqlOperation.FETCH_CURSOR
                || op == SqlOperation.CLOSE_CURSOR;
        // WITH HOLD は承認された方針を持つまで実行しない (設計 77 §5.5)
        CursorOptions options = cursor
                ? new CursorOptions(cursorName, withHold,
                        withHold ? CursorHoldStrategy.REJECT_UNVERIFIED : CursorHoldStrategy.NOT_HELD,
                        false, false, FOR_UPDATE.matcher(sql).matches(), false)
                : CursorOptions.none();
        SqlPlan plan = new SqlPlan(statementId, "DB2", op, sql, options);
        SqlBindings bindings = bindingsOf(context.codePage(), addresses, values, indicators, shape,
                inputCount);
        SqlOutcome outcome = dynamicState.runtime().execute(plan, bindings, dynamicState.session());
        writeSqlca(context.codePage(), sqlca, outcome);
    }

    /**
     * {@code WHENEVER} の行き先。SQLCA を見て、当てはまる段落の番号を返す。無ければ -1。
     *
     * @param notFound SQLCODE が 100 のときの行き先。書いてなければ -1
     * @param error    SQLCODE が負のとき
     * @param warning  SQLCODE が 100 以外の正か、SQLWARN0 が W のとき
     */
    public static int whenever(ProgramContext context, DataView sqlca, int notFound, int error, int warning) {
        byte[] area = sqlca.toByteArray();
        int code = java.nio.ByteBuffer.wrap(area).getInt(SQLCODE_OFFSET);
        if (code < 0) {
            return error;
        }
        if (code == 100) {
            return notFound;
        }
        return code > 0 || area[SQLWARN_OFFSET] == context.codePage().encode("W")[0] ? warning : -1;
    }

    private static SqlOutcome failure(int code, String state) {
        return new SqlOutcome(code, state, -1, List.of(), false);
    }

    /**
     * PREPARE / EXECUTE / EXECUTE IMMEDIATE (暫定判断 P-202)。
     *
     * <p>PREPARE は文を覚えるだけで、文の誤りは EXECUTE か OPEN のときに分かる (Zeus と同じ)。
     */
    private static SqlOutcome dynamic(CodePage codePage,
            dev.cobolonjava.runtime.program.AddressSpace addresses, Db2Execution execution, String statementId,
            String sql, DataView[] values, DataView[] indicators, int[] shape) {
        String text;
        SqlBindings bindings = new SqlBindings(List.of());
        if (sql.startsWith("PREPARE ")) {
            int from = sql.indexOf(" FROM ");
            text = source(codePage, sql.substring(from + " FROM ".length()), values, shape);
            execution.prepare(sql.substring("PREPARE ".length(), from), text);
            int last = values.length - 1;
            // PREPARE ... INTO :sqlda は、続けて DESCRIBE したのと同じである
            return last >= 0 && shape[last * SHAPE_WIDTH] == DESCRIPTOR
                    ? describe(codePage, execution, text, values[last]) : SqlOutcome.success(-1);
        }
        if (sql.startsWith("DESCRIBE ")) {
            java.util.Optional<String> found = execution.prepared(sql.substring("DESCRIBE ".length()));
            return found.isEmpty() ? failure(-514, "26501")
                    : describe(codePage, execution, found.orElseThrow(), values[0]);
        }
        if (sql.startsWith("EXECUTE IMMEDIATE ")) {
            text = source(codePage, sql.substring("EXECUTE IMMEDIATE ".length()), values, shape);
        } else {
            java.util.Optional<String> found = execution.prepared(sql.substring("EXECUTE ".length()));
            if (found.isEmpty()) {
                return failure(-514, "26501");
            }
            text = found.orElseThrow();
            bindings = bindingsOf(codePage, addresses, values, indicators, shape, values.length);
        }
        if (text.isEmpty()) {
            return failure(-104, "42601");
        }
        String verb = text.split("\\s+", 2)[0].toUpperCase(java.util.Locale.ROOT);
        switch (verb) {
            case "COMMIT" -> {
                execution.runtime().commit();
                return SqlOutcome.success(-1);
            }
            case "ROLLBACK" -> {
                execution.runtime().rollback(new RollbackReason(RollbackReason.Kind.EXPLICIT, "SQL-ROLLBACK"));
                return SqlOutcome.success(-1);
            }
            case "SELECT", "WITH" -> {
                // 結果を返す文は EXECUTE できない。cursor で読む
                return failure(-518, "07003");
            }
            default -> {
                SqlOperation operation = switch (verb) {
                    case "INSERT" -> SqlOperation.INSERT;
                    case "DELETE" -> SqlOperation.DELETE;
                    // DDL なども、行を返さない文として同じ道で送る
                    default -> SqlOperation.UPDATE;
                };
                return execution.runtime().execute(new SqlPlan(statementId, "DB2", operation, text,
                        CursorOptions.none()), bindings, execution.session());
            }
        }
    }

    private static SqlOutcome describe(CodePage codePage, Db2Execution execution, String sql, DataView area) {
        List<SqlColumn> columns = new ArrayList<>();
        SqlOutcome outcome = execution.runtime().query(sql, true, columns::addAll, execution.session());
        return outcome.sqlCode() < 0 ? outcome : SqlDescriptorArea.describe(codePage, area, columns);
    }

    /** 文の源。定数か、固定長の文字か、VARCHAR の群。 */
    private static String source(CodePage codePage, String written, DataView[] values, int[] shape) {
        if (values.length == 0 || shape[0] == DESCRIPTOR) {
            return written.strip();
        }
        byte[] bytes = values[0].toByteArray();
        if (shape[0] == VARIABLE_TEXT) {
            int length = Math.min((bytes[0] & 0xFF) << 8 | bytes[1] & 0xFF, bytes.length - 2);
            bytes = Arrays.copyOfRange(bytes, 2, 2 + length);
        }
        return codePage.decode(bytes).strip();
    }

    /** SQL の COMMIT。CICS task では SYNCPOINT を使う。 */
    public static void commit(ProgramContext context, DataView sqlca) {
        context.service(Db2Execution.class).runtime().commit();
        writeSqlca(context.codePage(), sqlca, SqlOutcome.success(-1));
    }

    /** SQL の ROLLBACK。 */
    public static void rollback(ProgramContext context, DataView sqlca) {
        context.service(Db2Execution.class).runtime()
                .rollback(new RollbackReason(RollbackReason.Kind.EXPLICIT, "SQL-ROLLBACK"));
        writeSqlca(context.codePage(), sqlca, SqlOutcome.success(-1));
    }

    static SqlBindings bindingsOf(CodePage codePage, dev.cobolonjava.runtime.program.AddressSpace addresses,
                                  DataView[] values, DataView[] indicators, int[] shape, int inputCount) {
        if (values.length != indicators.length || shape.length != values.length * SHAPE_WIDTH
                || inputCount < 0 || inputCount > values.length) {
            throw new IllegalArgumentException("SQL host variable arrays do not agree");
        }
        List<SqlHostVariable> out = new ArrayList<>();
        for (int i = 0; i < values.length; i++) {
            int base = i * SHAPE_WIDTH;
            if (shape[base] == DESCRIPTOR) {
                out.addAll(SqlDescriptorArea.variables(codePage, addresses, values[i], i < inputCount));
                continue;
            }
            int digits = shape[base + 1];
            int scale = shape[base + 2];
            int extra = shape[base + 3];
            SqlValueDescriptor descriptor = switch (shape[base]) {
                case CHARACTER -> new SqlValueDescriptor.FixedCharacter(codePage);
                case PACKED -> new SqlValueDescriptor.PackedDecimal(digits, scale, extra == 1);
                case ZONED -> new SqlValueDescriptor.ZonedDecimal(digits, scale,
                        SignPosition.values()[extra], codePage);
                case BINARY -> new SqlValueDescriptor.BinaryInteger(digits, scale,
                        extra == 1 ? TruncMode.BIN : TruncMode.STD);
                case VARIABLE_TEXT -> new SqlValueDescriptor.VariableCharacter(codePage);
                case NATIONAL -> new SqlValueDescriptor.NationalCharacter();
                case GRAPHIC -> new SqlValueDescriptor.GraphicCharacter(codePage);
                case FLOATING -> new SqlValueDescriptor.FloatingPoint();
                default -> throw new IllegalArgumentException("unknown SQL host variable kind " + shape[base]);
            };
            out.add(i < inputCount
                    ? SqlHostVariable.input(values[i], descriptor, indicators[i])
                    : SqlHostVariable.output(values[i], descriptor, indicators[i]));
        }
        return new SqlBindings(out);
    }

    /**
     * SQLCA を書き戻す。SQLCAID、SQLCABC、SQLCODE、SQLSTATE は必ず置き、SQLERRD(3) は
     * 行数が得られたときだけ置く。得られない field は空白と 0 にする (暫定判断 P-121)。
     */
    static void writeSqlca(CodePage codePage, DataView sqlca, SqlOutcome outcome) {
        Objects.requireNonNull(sqlca, "sqlca");
        if (sqlca.length() != SQLCA_LENGTH) {
            throw new IllegalArgumentException("SQLCA must be " + SQLCA_LENGTH + " bytes, got "
                    + sqlca.length());
        }
        byte[] area = new byte[SQLCA_LENGTH];
        byte space = codePage.space();
        System.arraycopy(codePage.encode("SQLCA   "), 0, area, 0, 8);
        putFullword(area, 8, SQLCA_LENGTH);
        putFullword(area, SQLCODE_OFFSET, outcome.sqlCode());
        area[SQLERRML_OFFSET] = 0;
        area[SQLERRML_OFFSET + 1] = 0;
        Arrays.fill(area, SQLERRMC_OFFSET, SQLERRMC_OFFSET + SQLERRMC_LENGTH, space);
        Arrays.fill(area, SQLERRP_OFFSET, SQLERRP_OFFSET + 8, space);
        if (outcome.rowCount() >= 0) {
            putFullword(area, SQLERRD_OFFSET + 2 * 4,
                    (int) Math.min(Integer.MAX_VALUE, outcome.rowCount()));
        }
        Arrays.fill(area, SQLWARN_OFFSET, SQLWARN_OFFSET + SQLWARN_LENGTH, space);
        for (SqlDiagnostic diagnostic : outcome.diagnostics()) {
            if (diagnostic.messageId().startsWith(WARNING)) {
                byte raised = codePage.encode("W")[0];
                area[SQLWARN_OFFSET] = raised;
                area[SQLWARN_OFFSET + Integer.parseInt(diagnostic.messageId().substring(WARNING.length()))]
                        = raised;
            }
        }
        System.arraycopy(codePage.encode(outcome.sqlState()), 0, area, SQLSTATE_OFFSET, 5);
        sqlca.setBytes(area);
    }

    private static void putFullword(byte[] area, int offset, int value) {
        area[offset] = (byte) (value >>> 24);
        area[offset + 1] = (byte) (value >>> 16);
        area[offset + 2] = (byte) (value >>> 8);
        area[offset + 3] = (byte) value;
    }
}
