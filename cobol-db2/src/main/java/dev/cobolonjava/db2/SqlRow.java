package dev.cobolonjava.db2;

import java.util.ArrayList;
import java.util.List;

/**
 * 結果の 1 行を host variable の形へ直したもの。全部の列を直し終えてから記憶域へ入れる。
 *
 * <p>列と host variable の数が違うときは、少ないほうの数だけ入れる。列のほうが多ければ
 * SQLWARN3 を、文字を切り詰めれば SQLWARN1 を立てる (Db2 の SQLCA の規則)。
 */
public final class SqlRow {

    /** 列を読む。JDBC の型をこの module へ持ち込まないために分けてある。 */
    @FunctionalInterface
    public interface ColumnReader<E extends Exception> {
        Object read(int column, SqlValueDescriptor descriptor) throws E;
    }

    private final SqlValueCodec codec;
    private final List<SqlHostVariable> outputs;
    private final List<SqlValueCodec.EncodedOutput> encoded = new ArrayList<>();
    private final boolean moreColumns;

    private SqlRow(SqlValueCodec codec, List<SqlHostVariable> outputs, int columns) {
        this.codec = codec;
        this.outputs = outputs;
        this.moreColumns = columns > outputs.size();
    }

    public static <E extends Exception> SqlRow read(SqlValueCodec codec, List<SqlHostVariable> outputs,
                                                    int columns, ColumnReader<E> reader) throws E {
        SqlRow row = new SqlRow(codec, outputs, columns);
        for (int i = 0; i < Math.min(columns, outputs.size()); i++) {
            SqlHostVariable output = outputs.get(i);
            row.encoded.add(codec.encodeOutput(output, reader.read(i + 1, output.descriptor())));
        }
        return row;
    }

    public SqlOutcome store(List<SqlDiagnostic> diagnostics) {
        List<SqlDiagnostic> all = new ArrayList<>(diagnostics);
        String state = "00000";
        if (moreColumns) {
            state = "01503";
            all.add(new SqlDiagnostic(0, state, "ASSIGN", Db2RuntimeOps.WARNING + 3));
        }
        for (int i = 0; i < encoded.size(); i++) {
            codec.applyOutput(outputs.get(i), encoded.get(i));
        }
        if (encoded.stream().anyMatch(SqlValueCodec.EncodedOutput::truncated)) {
            state = "01004";
            all.add(new SqlDiagnostic(0, state, "ASSIGN", Db2RuntimeOps.WARNING + 1));
        }
        return new SqlOutcome(0, state, 1, all, false, SqlCaFidelityMatrix.basic(true));
    }
}
