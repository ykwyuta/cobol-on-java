package dev.cobolonjava.spring.boot4.db2;

import dev.cobolonjava.db2.CursorOptions;
import dev.cobolonjava.db2.Db2ExecutionProfile;
import dev.cobolonjava.db2.Db2ProfileMismatchException;
import dev.cobolonjava.db2.SqlBindings;
import dev.cobolonjava.db2.SqlCaFidelityMatrix;
import dev.cobolonjava.db2.SqlColumn;
import dev.cobolonjava.db2.SqlConditionException;
import dev.cobolonjava.db2.SqlDiagnostic;
import dev.cobolonjava.db2.SqlExecutorPort;
import dev.cobolonjava.db2.SqlHostVariable;
import dev.cobolonjava.db2.SqlOperation;
import dev.cobolonjava.db2.SqlOutcome;
import dev.cobolonjava.db2.SqlPlan;
import dev.cobolonjava.db2.SqlRow;
import dev.cobolonjava.db2.SqlRowSink;
import dev.cobolonjava.db2.SqlValueCodec;
import dev.cobolonjava.db2.SqlValueDescriptor;
import dev.cobolonjava.db2.UnitOfWork;
import dev.cobolonjava.runtime.interop.CobolSession;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DataSourceUtils;

/** Spring transaction-bound ConnectionでSQLと非hold cursorを実行するadapter。 */
public final class SpringManagedSqlExecutor implements SqlExecutorPort {

    private static final int MAX_DIAGNOSTICS = 64;

    private final DataSource dataSource;
    private final SqlValueCodec codec;
    private final Map<CobolSession, Map<String, SpringCursor>> cursors =
            new IdentityHashMap<>();

    public SpringManagedSqlExecutor(DataSource dataSource) {
        this(dataSource, new SqlValueCodec());
    }

    SpringManagedSqlExecutor(DataSource dataSource, SqlValueCodec codec) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.codec = Objects.requireNonNull(codec, "codec");
    }

    public DataSource dataSource() {
        return dataSource;
    }

    @Override
    public Db2ExecutionProfile profile() {
        return Db2ExecutionProfile.SPRING_MANAGED;
    }

    @Override
    public SqlOutcome execute(
            SqlPlan plan, SqlBindings bindings, CobolSession session, UnitOfWork unitOfWork) {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(bindings, "bindings");
        Objects.requireNonNull(session, "session");
        session.verifyUsable();
        SpringJdbcUnitOfWork springUnit = requireSpringUnit(unitOfWork);
        springUnit.verifyUsableBy(dataSource);
        requireSupported(plan, bindings);

        try {
            return switch (plan.operation()) {
                case OPEN_CURSOR -> openCursor(plan, bindings, session, springUnit);
                case FETCH_CURSOR -> fetchCursor(plan, bindings, session, springUnit);
                case CLOSE_CURSOR -> closeCursor(plan, session, springUnit);
                case INSERT, UPDATE, DELETE, SELECT_ONE ->
                        executeStatement(plan, bindings);
            };
        } catch (SqlConditionException condition) {
            return condition.outcome();
        }
    }

    @Override
    public SqlOutcome query(String sql, boolean describeOnly, SqlRowSink sink,
                            CobolSession session, UnitOfWork unitOfWork) {
        Objects.requireNonNull(session, "session").verifyUsable();
        requireSpringUnit(unitOfWork).verifyUsableBy(dataSource);
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try {
            connection.clearWarnings();
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                DataSourceUtils.applyTransactionTimeout(statement, dataSource);
                if (describeOnly) {
                    sink.columns(columnsOf(statement.getMetaData()));
                    return SqlOutcome.success(-1);
                }
                if (!statement.execute()) {
                    sink.columns(List.of());
                    return new SqlOutcome(0, "00000", Math.max(0, statement.getLargeUpdateCount()),
                            warnings(connection, statement, null), false, SqlCaFidelityMatrix.basic(true));
                }
                try (ResultSet result = statement.getResultSet()) {
                    List<SqlColumn> columns = columnsOf(result.getMetaData());
                    sink.columns(columns);
                    long rows = 0;
                    while (result.next()) {
                        sink.row(rowOf(result, columns));
                        rows++;
                    }
                    return new SqlOutcome(rows == 0 ? 100 : 0, rows == 0 ? "02000" : "00000", rows,
                            warnings(connection, statement, result), false,
                            SqlCaFidelityMatrix.derivedSqlCode(true));
                }
            }
        } catch (SQLException failure) {
            return failureOutcome(failure);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    private static List<SqlColumn> columnsOf(java.sql.ResultSetMetaData data) throws SQLException {
        List<SqlColumn> columns = new ArrayList<>();
        // 結果を返さない文は、列の情報を持たない
        for (int i = 1; data != null && i <= data.getColumnCount(); i++) {
            columns.add(SqlColumn.ofJdbc(data.getColumnLabel(i), data.getColumnType(i), data.getPrecision(i),
                    data.getScale(i), data.isNullable(i) != java.sql.ResultSetMetaData.columnNoNulls));
        }
        return columns;
    }

    private static List<Object> rowOf(ResultSet result, List<SqlColumn> columns) throws SQLException {
        List<Object> row = new ArrayList<>();
        for (int i = 1; i <= columns.size(); i++) {
            SqlColumn column = columns.get(i - 1);
            Object value;
            if (column.isInteger()) {
                value = result.getLong(i);
            } else if (column.sqlType() == SqlColumn.DECIMAL) {
                value = result.getBigDecimal(i);
            } else if (column.sqlType() == SqlColumn.FLOAT) {
                value = result.getDouble(i);
            } else if (column.isBinary()) {
                value = result.getBytes(i);
            } else {
                String text = result.getString(i);
                value = text == null ? null : column.datetimeText(text);
            }
            row.add(result.wasNull() ? null : value);
        }
        return row;
    }

    private SqlOutcome executeStatement(SqlPlan plan, SqlBindings bindings) {
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try {
            connection.clearWarnings();
            try (PreparedStatement statement = connection.prepareStatement(plan.normalizedSql())) {
                DataSourceUtils.applyTransactionTimeout(statement, dataSource);
                bindInputs(statement, bindings);
                return switch (plan.operation()) {
                    case INSERT, UPDATE, DELETE -> executeUpdate(connection, statement);
                    case SELECT_ONE -> executeSelectOne(connection, statement, bindings);
                    case OPEN_CURSOR, FETCH_CURSOR, CLOSE_CURSOR ->
                            throw new AssertionError("cursor operation passed statement dispatch");
                };
            }
        } catch (SQLException failure) {
            return failureOutcome(failure);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    private SpringJdbcUnitOfWork requireSpringUnit(UnitOfWork unitOfWork) {
        Objects.requireNonNull(unitOfWork, "unitOfWork");
        if (!(unitOfWork instanceof SpringJdbcUnitOfWork springUnit)) {
            throw new Db2ProfileMismatchException(
                    "Spring SQL executor requires a Spring-managed UOW from the same adapter");
        }
        return springUnit;
    }

    private static void requireSupported(SqlPlan plan, SqlBindings bindings) {
        if (!"DB2".equalsIgnoreCase(plan.dialect())) {
            throw new IllegalArgumentException(
                    "Spring Db2 SQL executor does not accept dialect " + plan.dialect());
        }
        if (plan.cursorOptions().withHold()) {
            throw new UnsupportedOperationException(
                    "WITH HOLD requires the DB2_DRIVER_MANAGED_HOLD profile: "
                            + plan.cursorOptions().cursorName());
        }
        if (plan.operation() == SqlOperation.OPEN_CURSOR
                && plan.cursorOptions().scrollable()) {
            throw new UnsupportedOperationException(
                    "scrollable Spring-managed cursors are not implemented");
        }
        if (plan.operation() == SqlOperation.OPEN_CURSOR
                && (plan.cursorOptions().sensitive()
                || plan.cursorOptions().returnsLobLocator())) {
            throw new UnsupportedOperationException(
                    "sensitive and LOB locator cursors are not implemented");
        }
        if (plan.operation() != SqlOperation.SELECT_ONE
                && plan.operation() != SqlOperation.FETCH_CURSOR
                && bindings.values().stream().anyMatch(value -> value.mode().isOutput())) {
            throw new IllegalArgumentException(
                    "only SELECT_ONE and FETCH may declare output host variables");
        }
        if (plan.operation() == SqlOperation.FETCH_CURSOR
                && bindings.values().stream().anyMatch(value -> value.mode().isInput())) {
            throw new IllegalArgumentException("FETCH must not declare input host variables");
        }
        if (plan.operation() == SqlOperation.CLOSE_CURSOR && !bindings.values().isEmpty()) {
            throw new IllegalArgumentException("CLOSE must not declare host variables");
        }
    }

    private SqlOutcome openCursor(
            SqlPlan plan, SqlBindings bindings, CobolSession session,
            SpringJdbcUnitOfWork unitOfWork) {
        String cursorName = cursorName(plan);
        requireCursorAbsent(session, cursorName);
        Connection connection = DataSourceUtils.getConnection(dataSource);
        PreparedStatement statement = null;
        ResultSet result = null;
        try {
            connection.clearWarnings();
            statement = connection.prepareStatement(plan.normalizedSql(),
                    ResultSet.TYPE_FORWARD_ONLY, plan.cursorOptions().forUpdate()
                            ? ResultSet.CONCUR_UPDATABLE : ResultSet.CONCUR_READ_ONLY,
                    ResultSet.CLOSE_CURSORS_AT_COMMIT);
            DataSourceUtils.applyTransactionTimeout(statement, dataSource);
            nameCursor(statement, plan);
            bindInputs(statement, bindings);
            result = statement.executeQuery();
            List<SqlDiagnostic> diagnostics = warnings(connection, statement, result);
            SpringCursor cursor = new SpringCursor(cursorName, plan.cursorOptions(), session,
                    unitOfWork, connection, statement, result);
            addCursor(cursor);
            try {
                unitOfWork.registerResource(cursor);
            } catch (RuntimeException | Error failure) {
                removeCursor(cursor);
                closeJdbc(result, statement, failure);
                throw failure;
            }
            return new SqlOutcome(0, "00000", 0, diagnostics, false,
                    SqlCaFidelityMatrix.basic(true));
        } catch (SQLException failure) {
            closeJdbc(result, statement, failure);
            return failureOutcome(failure);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    private SqlOutcome fetchCursor(
            SqlPlan plan, SqlBindings bindings, CobolSession session,
            SpringJdbcUnitOfWork unitOfWork) {
        SpringCursor cursor = requireCursor(plan, session, unitOfWork);
        List<SqlHostVariable> outputs = bindings.values().stream()
                .filter(value -> value.mode().isOutput()).toList();
        try {
            if (!cursor.result.next()) {
                return new SqlOutcome(100, "02000", 0,
                        warnings(cursor.connection, cursor.statement, cursor.result), false,
                        SqlCaFidelityMatrix.derivedSqlCode(true));
            }
            int columns = cursor.result.getMetaData().getColumnCount();
            SqlRow row = SqlRow.read(codec, outputs, columns,
                    (column, descriptor) -> readColumn(cursor.result, column, descriptor));
            return row.store(warnings(cursor.connection, cursor.statement, cursor.result));
        } catch (SQLException failure) {
            return failureOutcome(failure);
        }
    }

    private SqlOutcome closeCursor(
            SqlPlan plan, CobolSession session, SpringJdbcUnitOfWork unitOfWork) {
        SpringCursor cursor = requireCursor(plan, session, unitOfWork);
        List<SqlDiagnostic> diagnostics;
        try {
            diagnostics = warnings(cursor.connection, cursor.statement, cursor.result);
        } catch (SQLException failure) {
            try {
                cursor.close();
            } catch (SQLException cleanup) {
                failure.addSuppressed(cleanup);
            }
            return failureOutcome(failure);
        }
        try {
            cursor.close();
            return new SqlOutcome(0, "00000", 0, diagnostics, false,
                    SqlCaFidelityMatrix.basic(true));
        } catch (SQLException failure) {
            return failureOutcome(failure);
        }
    }

    /** {@code WHERE CURRENT OF} で指せるように、cursor の名前をドライバーへ告げる。 */
    private static void nameCursor(PreparedStatement statement, SqlPlan plan) throws SQLException {
        try {
            statement.setCursorName(CursorOptions.databaseName(plan.cursorOptions().cursorName()));
        } catch (java.sql.SQLFeatureNotSupportedException unnamed) {
            // 名前を持てないドライバーでは、位置づけの更新がデータベースの誤りになる
        }
    }

    private void bindInputs(PreparedStatement statement, SqlBindings bindings)
            throws SQLException {
        int parameter = 1;
        for (SqlHostVariable variable : bindings.values()) {
            if (!variable.mode().isInput()) {
                continue;
            }
            Object value = codec.toJdbcValue(variable);
            if (value == null) {
                statement.setNull(parameter++, jdbcType(variable.descriptor()));
            } else if (value instanceof String text) {
                statement.setString(parameter++, text);
            } else if (value instanceof Double number) {
                statement.setDouble(parameter++, number);
            } else if (value instanceof BigDecimal decimal) {
                statement.setBigDecimal(parameter++, decimal);
            } else {
                throw new AssertionError("unexpected codec input " + value.getClass());
            }
        }
    }

    private static int jdbcType(SqlValueDescriptor descriptor) {
        return switch (descriptor) {
            case SqlValueDescriptor.FixedCharacter ignored -> Types.CHAR;
            case SqlValueDescriptor.VariableCharacter ignored -> Types.VARCHAR;
            case SqlValueDescriptor.NationalCharacter ignored -> Types.CHAR;
            case SqlValueDescriptor.GraphicCharacter ignored -> Types.CHAR;
            case SqlValueDescriptor.FloatingPoint ignored -> Types.DOUBLE;
            case SqlValueDescriptor.PackedDecimal ignored -> Types.DECIMAL;
            case SqlValueDescriptor.ZonedDecimal ignored -> Types.DECIMAL;
            case SqlValueDescriptor.BinaryInteger ignored -> Types.BIGINT;
        };
    }

    private static SqlOutcome executeUpdate(
            Connection connection, PreparedStatement statement) throws SQLException {
        long count = statement.executeLargeUpdate();
        return new SqlOutcome(0, "00000", count,
                warnings(connection, statement, null), false,
                SqlCaFidelityMatrix.basic(true));
    }

    private SqlOutcome executeSelectOne(
            Connection connection, PreparedStatement statement, SqlBindings bindings)
            throws SQLException {
        try (ResultSet result = statement.executeQuery()) {
            if (!result.next()) {
                return new SqlOutcome(100, "02000", 0,
                        warnings(connection, statement, result), false,
                        SqlCaFidelityMatrix.derivedSqlCode(true));
            }
            List<SqlHostVariable> outputs = bindings.values().stream()
                    .filter(value -> value.mode().isOutput()).toList();
            int columns = result.getMetaData().getColumnCount();
            SqlRow row = SqlRow.read(codec, outputs, columns,
                    (column, descriptor) -> readColumn(result, column, descriptor));
            if (result.next()) {
                return new SqlOutcome(-811, "21000", -1,
                        List.of(new SqlDiagnostic(-811, "21000", "FETCH",
                                "DERIVED-CARDINALITY-MORE-THAN-ONE")), false,
                        SqlCaFidelityMatrix.derivedSqlCode(false));
            }
            return row.store(warnings(connection, statement, result));
        }
    }

    private static Object readColumn(
            ResultSet result, int column, SqlValueDescriptor descriptor) throws SQLException {
        Object value = descriptor.isCharacter() ? result.getString(column)
                : descriptor instanceof SqlValueDescriptor.FloatingPoint
                        ? (Object) result.getDouble(column) : result.getBigDecimal(column);
        return result.wasNull() ? null : value;
    }

    private static List<SqlDiagnostic> warnings(
            Connection connection, PreparedStatement statement, ResultSet result)
            throws SQLException {
        List<SqlDiagnostic> diagnostics = new ArrayList<>();
        addWarnings(diagnostics, connection.getWarnings(), "CONNECTION");
        addWarnings(diagnostics, statement.getWarnings(), "STATEMENT");
        if (result != null) {
            addWarnings(diagnostics, result.getWarnings(), "RESULT_SET");
        }
        return List.copyOf(diagnostics);
    }

    private static void addWarnings(
            List<SqlDiagnostic> target, SQLWarning warning, String phase) {
        Set<SQLWarning> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (SQLWarning current = warning; current != null;
                current = current.getNextWarning()) {
            if (target.size() >= MAX_DIAGNOSTICS || !seen.add(current)) {
                break;
            }
            String state = sqlState(current.getSQLState());
            target.add(new SqlDiagnostic(current.getErrorCode(), state, phase,
                    "JDBC-" + state + "-" + current.getErrorCode()));
        }
    }

    private static SqlOutcome failureOutcome(SQLException failure) {
        List<SqlDiagnostic> diagnostics = new ArrayList<>();
        Set<SQLException> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (SQLException current = failure; current != null;
                current = current.getNextException()) {
            if (diagnostics.size() >= MAX_DIAGNOSTICS || !seen.add(current)) {
                break;
            }
            String state = sqlState(current.getSQLState());
            diagnostics.add(new SqlDiagnostic(current.getErrorCode(), state, "EXECUTE",
                    "JDBC-" + state + "-" + current.getErrorCode()));
        }
        return new SqlOutcome(failure.getErrorCode(), sqlState(failure.getSQLState()), -1,
                diagnostics, false, SqlCaFidelityMatrix.basic(false));
    }

    private static String sqlState(String state) {
        if (state == null) {
            return "HY000";
        }
        String normalized = state.toUpperCase(Locale.ROOT);
        return normalized.matches("[0-9A-Z]{5}") ? normalized : "HY000";
    }

    private static String cursorName(SqlPlan plan) {
        return plan.cursorOptions().cursorName().toUpperCase(Locale.ROOT);
    }

    private synchronized void requireCursorAbsent(CobolSession session, String cursorName) {
        Map<String, SpringCursor> sessionCursors = cursors.get(session);
        if (sessionCursors != null && sessionCursors.containsKey(cursorName)) {
            throw new SqlConditionException(-502, "24502", "cursor is already open: " + cursorName);
        }
    }

    private synchronized void addCursor(SpringCursor cursor) {
        Map<String, SpringCursor> sessionCursors = cursors.computeIfAbsent(
                cursor.session, ignored -> new HashMap<>());
        if (sessionCursors.putIfAbsent(cursor.name, cursor) != null) {
            throw new IllegalStateException("cursor is already open: " + cursor.name);
        }
    }

    private synchronized SpringCursor requireCursor(
            SqlPlan plan, CobolSession session, SpringJdbcUnitOfWork unitOfWork) {
        String name = cursorName(plan);
        Map<String, SpringCursor> sessionCursors = cursors.get(session);
        SpringCursor cursor = sessionCursors == null ? null : sessionCursors.get(name);
        if (cursor == null) {
            throw new SqlConditionException(-501, "24501", "cursor is not open: " + name);
        }
        if (cursor.unitOfWork != unitOfWork) {
            throw new Db2ProfileMismatchException(
                    "cursor belongs to a different Spring UOW: " + name);
        }
        if (!cursor.options.equals(plan.cursorOptions())) {
            throw new IllegalArgumentException(
                    "cursor options differ from OPEN for " + name);
        }
        return cursor;
    }

    private synchronized void removeCursor(SpringCursor cursor) {
        Map<String, SpringCursor> sessionCursors = cursors.get(cursor.session);
        if (sessionCursors == null || sessionCursors.get(cursor.name) != cursor) {
            return;
        }
        sessionCursors.remove(cursor.name);
        if (sessionCursors.isEmpty()) {
            cursors.remove(cursor.session);
        }
    }

    private static void closeJdbc(
            ResultSet result, PreparedStatement statement, Throwable primary) {
        if (result != null) {
            try {
                result.close();
            } catch (SQLException cleanup) {
                primary.addSuppressed(cleanup);
            }
        }
        if (statement != null) {
            try {
                statement.close();
            } catch (SQLException cleanup) {
                primary.addSuppressed(cleanup);
            }
        }
    }

    private final class SpringCursor implements AutoCloseable {

        private final String name;
        private final dev.cobolonjava.db2.CursorOptions options;
        private final CobolSession session;
        private final SpringJdbcUnitOfWork unitOfWork;
        private final Connection connection;
        private final PreparedStatement statement;
        private final ResultSet result;
        private boolean closed;

        private SpringCursor(
                String name, dev.cobolonjava.db2.CursorOptions options,
                CobolSession session, SpringJdbcUnitOfWork unitOfWork,
                Connection connection, PreparedStatement statement, ResultSet result) {
            this.name = name;
            this.options = options;
            this.session = session;
            this.unitOfWork = unitOfWork;
            this.connection = connection;
            this.statement = statement;
            this.result = result;
        }

        @Override
        public void close() throws SQLException {
            if (closed) {
                return;
            }
            closed = true;
            unitOfWork.unregisterResource(this);
            removeCursor(this);
            SQLException failure = null;
            try {
                result.close();
            } catch (SQLException problem) {
                failure = problem;
            }
            try {
                statement.close();
            } catch (SQLException problem) {
                if (failure == null) {
                    failure = problem;
                } else {
                    failure.addSuppressed(problem);
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }
}
