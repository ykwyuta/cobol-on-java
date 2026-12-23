package dev.cobolonjava.cics;

import java.util.Objects;

/** EXEC CICS ABENDによる、task単位の構造化異常終了。 */
public final class CicsAbend extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final CicsTaskId taskId;
    private final CicsAbendCode code;
    private final boolean cancelHandlers;
    private final boolean dumpRequested;

    /** 処置の無い condition による異常終了。{@code detail} に命令と RESP を書く。 */
    CicsAbend(CicsTaskId taskId, CicsAbendCode code, String detail) {
        super("CICS task " + Objects.requireNonNull(taskId, "taskId").value()
                + " abended with " + Objects.requireNonNull(code, "code").value() + ": " + detail);
        this.taskId = taskId;
        this.code = code;
        this.cancelHandlers = false;
        this.dumpRequested = true;
    }

    public CicsAbend(CicsTaskId taskId, AbendCommand command) {
        super("CICS task " + Objects.requireNonNull(taskId, "taskId").value()
                + " abended with " + Objects.requireNonNull(command, "command")
                        .effectiveCode().value());
        this.taskId = taskId;
        this.code = command.effectiveCode();
        this.cancelHandlers = command.cancelHandlers();
        this.dumpRequested = command.dumpRequested();
    }

    public CicsTaskId taskId() {
        return taskId;
    }

    public CicsAbendCode code() {
        return code;
    }

    public boolean cancelHandlers() {
        return cancelHandlers;
    }

    public boolean dumpRequested() {
        return dumpRequested;
    }
}
