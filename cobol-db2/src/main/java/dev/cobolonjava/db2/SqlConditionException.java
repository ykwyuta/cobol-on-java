package dev.cobolonjava.db2;

/**
 * データベースへ送る前後に処理系の側で分かった SQL の誤り (暫定判断 P-202)。
 *
 * <p>ホストでは Db2 が SQLCODE で報せる誤りなので、executor はこれを {@link SqlOutcome} に直す。
 */
public final class SqlConditionException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final int sqlCode;
    private final String sqlState;

    public SqlConditionException(int sqlCode, String sqlState, String message) {
        super(message);
        this.sqlCode = sqlCode;
        this.sqlState = sqlState;
    }

    public SqlOutcome outcome() {
        return new SqlOutcome(sqlCode, sqlState, -1, java.util.List.of(), false,
                SqlCaFidelityMatrix.derivedSqlCode(false));
    }
}
