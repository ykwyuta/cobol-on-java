package dev.cobolonjava.db2;

import dev.cobolonjava.runtime.interop.CobolSession;

/** Spring JDBCまたはnative lease adapterが実装するSQL実行port。 */
public interface SqlExecutorPort {

    Db2ExecutionProfile profile();

    SqlOutcome execute(SqlPlan plan, SqlBindings bindings,
                       CobolSession session, UnitOfWork unitOfWork);

    /**
     * host variable を持たない文を、列の形を調べながら実行する。{@code DESCRIBE} と Db2 の見本プログラムが使う。
     *
     * @param describeOnly 列の形だけを調べ、文は実行しない
     */
    default SqlOutcome query(String sql, boolean describeOnly, SqlRowSink sink,
                             CobolSession session, UnitOfWork unitOfWork) {
        throw new UnsupportedOperationException("this SQL executor cannot describe a query");
    }
}
