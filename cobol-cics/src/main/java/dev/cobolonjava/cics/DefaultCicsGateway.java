package dev.cobolonjava.cics;

import dev.cobolonjava.runtime.interop.CobolCallResult;
import dev.cobolonjava.runtime.interop.CobolSession;
import dev.cobolonjava.runtime.interop.ProgramId;
import dev.cobolonjava.runtime.interop.Termination;
import dev.cobolonjava.runtime.program.ProgramNotFoundException;
import dev.cobolonjava.runtime.storage.DataView;
import dev.cobolonjava.runtime.storage.Storage;
import java.util.Objects;

/** 同じ同期threadとCobolSessionでCICS制御commandを解釈する標準gateway。 */
public final class DefaultCicsGateway implements CicsGateway {

    public static final int NORMAL_RESPONSE = CicsResponseCode.NORMAL;

    private final CicsTaskContext task;
    private final CicsTransactionDefinition definition;
    private final CobolSession session;
    private final SyncpointPort syncpoints;
    private final Thread owner;

    public DefaultCicsGateway(
            CicsTaskContext task,
            CicsTransactionDefinition definition,
            CobolSession session,
            SyncpointPort syncpoints) {
        this.task = Objects.requireNonNull(task, "task");
        this.definition = Objects.requireNonNull(definition, "definition");
        this.session = Objects.requireNonNull(session, "session");
        this.syncpoints = Objects.requireNonNull(syncpoints, "syncpoints");
        if (!task.transactionId().equals(definition.transId())) {
            throw new IllegalArgumentException("task TRANSID disagrees with transaction definition");
        }
        this.owner = Thread.currentThread();
    }

    /** LINK levelの状態の持ち主。{@link CicsExecution#bind}が入れる。 */
    private CicsExecution execution;

    void attach(CicsExecution value) {
        execution = Objects.requireNonNull(value, "value");
    }

    /** programがtaskの中にあるか ({@code INQUIRE PROGRAM})。 */
    boolean programExists(String program) {
        return session.isProgramResolvable(program);
    }

    @Override
    public CicsCommandOutcome execute(CicsCommand command, CicsTaskContext currentTask) {
        Objects.requireNonNull(command, "command");
        requireOwner(currentTask);
        return switch (command) {
            case LinkCommand link -> executeLink(link);
            case XctlCommand xctl -> {
                definition.validate(xctl.payload());
                if (!session.isProgramResolvable(xctl.target().value())) {
                    yield new CicsCommandOutcome(
                            CicsResponseCode.PGMIDERR, 1,
                            new ContinueControl(xctl.payload()));
                }
                yield normal(new TransferControl(xctl.target(), xctl.payload()));
            }
            case ReturnCommand returned -> {
                definition.validate(returned.payload());
                yield normal(new TaskCompletion(
                        returned.nextTransaction(), returned.payload(), returned.immediate()));
            }
            case SyncpointCommand syncpoint -> {
                syncpoints.syncpoint(syncpoint.action(), task);
                yield normal(new SyncpointCompletion(syncpoint.action()));
            }
            case AbendCommand abend -> throw new CicsAbend(task.taskId(), abend);
        };
    }

    /**
     * 1つ下のLINK levelでprogramを動かす。
     *
     * <p>そのlevelで出した{@code RETURN}はここへ戻り、{@code XCTL}は同じlevelの次のprogramへ移る。
     * どちらもtaskの外側までは抜けない。LINKのたびに新しいWORKING-STORAGEを使う。
     */
    private CicsCommandOutcome executeLink(LinkCommand link) {
        definition.validate(link.payload());
        Storage commarea = Storage.copyOf(link.payload().commarea());
        int callerLength = execution == null ? 0 : execution.enterCommarea(commarea.size());
        try {
            ProgramId program = link.target();
            Storage passed = commarea;
            boolean entered = false;
            while (true) {
                try {
                    if (!session.active(program.value())) {
                        session.cancel(program.value());
                    }
                    CobolCallResult result = passed.size() == 0
                            ? session.call(program.value())
                            : session.call(program.value(), passed.whole());
                    if (result.termination() == Termination.STOP_RUN) {
                        throw new CicsTaskStateException(
                                "LINK target ended the execution unit with STOP RUN: " + program.value());
                    }
                    break;
                } catch (ProgramNotFoundException missing) {
                    if (session.failed() || entered) {
                        // LINK先へ入ったあとの未解決CALLは、そのprogram自身の実行障害である。
                        // LINK対象が未登録だったPGMIDERRへ丸めてはならない。
                        throw missing;
                    }
                    return new CicsCommandOutcome(
                            CicsResponseCode.PGMIDERR, 1, new ContinueControl(link.payload()));
                } catch (CicsProgramTransfer transfer) {
                    if (!(transfer.control() instanceof TransferControl control)) {
                        break;
                    }
                    program = control.target();
                    passed = Storage.copyOf(control.payload().commarea());
                } catch (CicsAbendExit exit) {
                    if (execution == null || exit.level() != execution.currentLevel()) {
                        throw exit;
                    }
                    program = exit.program();
                }
                entered = true;
                if (execution != null) {
                    execution.startProgram(program.value());
                    execution.enterCommarea(passed.size());
                }
            }
        } finally {
            if (execution != null) {
                execution.enterCommarea(callerLength);
            }
        }
        CicsPayload returned = new CicsPayload(commarea.array(), link.payload().containers());
        return normal(new ContinueControl(returned));
    }

    private void requireOwner(CicsTaskContext currentTask) {
        Objects.requireNonNull(currentTask, "currentTask");
        if (!task.equals(currentTask)) {
            throw new CicsTaskStateException("CICS gateway belongs to another task");
        }
        if (Thread.currentThread() != owner) {
            throw new CicsTaskStateException(
                    "CICS task belongs to thread " + owner.getName());
        }
    }

    private static CicsCommandOutcome normal(CicsControl control) {
        return new CicsCommandOutcome(NORMAL_RESPONSE, 0, control);
    }
}
