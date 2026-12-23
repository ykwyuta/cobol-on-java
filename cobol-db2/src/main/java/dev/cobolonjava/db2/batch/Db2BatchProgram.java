package dev.cobolonjava.db2.batch;

import dev.cobolonjava.db2.Db2Execution;
import dev.cobolonjava.db2.RollbackReason;
import dev.cobolonjava.db2.SqlConditionException;
import dev.cobolonjava.db2.SqlOutcome;
import dev.cobolonjava.db2.SqlRowSink;
import dev.cobolonjava.runtime.interop.MissingRuntimeServiceException;
import dev.cobolonjava.runtime.interop.StepFiles;
import dev.cobolonjava.runtime.program.CobolProgram;
import dev.cobolonjava.runtime.program.ProgramContext;
import dev.cobolonjava.runtime.storage.DataView;
import dev.cobolonjava.runtime.storage.Storage;
import java.util.stream.Collectors;

/** Db2 に付いてくるバッチのプログラムの下支え。 */
abstract class Db2BatchProgram implements CobolProgram {

    /** 警告。 */
    static final int WARNING = 4;
    /** SQL の誤り。 */
    static final int ERROR = 8;
    /** データセットが無い、接続が無い、SQLCODE が -8nn か -9nn など、続けられない誤り。 */
    static final int SEVERE = 12;

    private final String name;
    private Db2Execution execution;

    Db2BatchProgram(String name) {
        this.name = name;
    }

    abstract int run(ProgramContext context, String parm);

    @Override
    public byte[] initialStorage() {
        return new byte[0];
    }

    @Override
    public void run(Storage storage, ProgramContext context, DataView[] arguments) {
        try {
            execution = context.service(Db2Execution.class);
        } catch (MissingRuntimeServiceException none) {
            StepFiles.print(context, name + ": NO DB2 CONNECTION IS CONFIGURED (cobol.db2.url OR COBOL_DB2_URL)");
            context.setReturnCode(SEVERE);
            return;
        }
        context.setReturnCode(run(context, StepFiles.parm(context, arguments)));
    }

    /** {@code SYSIN} の 1 から 72 桁目。 */
    static String statements(ProgramContext context) {
        if (!context.catalog().isAssigned("SYSIN")) {
            return "";
        }
        return context.catalog().parts("SYSIN").stream()
                .flatMap(part -> StepFiles.text(context, part).lines())
                .map(line -> line.length() > 72 ? line.substring(0, 72) : line)
                .collect(Collectors.joining("\n"));
    }

    final SqlOutcome sql(String text, SqlRowSink sink) {
        return query(text, false, sink);
    }

    /** 結果を捨てる。 */
    final SqlOutcome sql(String text) {
        return query(text, false, columns -> { });
    }

    final SqlOutcome describe(String text, SqlRowSink sink) {
        return query(text, true, sink);
    }

    private SqlOutcome query(String text, boolean describeOnly, SqlRowSink sink) {
        try {
            return execution.runtime().query(text, describeOnly, sink, execution.session());
        } catch (SqlConditionException condition) {
            return condition.outcome();
        }
    }

    final void commit() {
        execution.runtime().commit();
    }

    final void rollback() {
        execution.runtime().rollback(new RollbackReason(RollbackReason.Kind.EXPLICIT, "BATCH-ROLLBACK"));
    }

    /** 誤りか。Db2 でないドライバは SQLCODE の符号を決めていないので、SQLSTATE のクラスも見る。 */
    static boolean failed(SqlOutcome outcome) {
        return outcome.sqlCode() < 0 || !outcome.sqlState().matches("0[012].*");
    }

    static int returnCode(SqlOutcome outcome) {
        if (failed(outcome)) {
            return outcome.sqlCode() <= -800 && outcome.sqlCode() > -1000 ? SEVERE : ERROR;
        }
        return outcome.sqlCode() > 0 && outcome.sqlCode() != 100 ? WARNING : 0;
    }

    static String describe(SqlOutcome outcome) {
        return "SQLCODE = " + outcome.sqlCode() + ", SQLSTATE = " + outcome.sqlState();
    }
}
