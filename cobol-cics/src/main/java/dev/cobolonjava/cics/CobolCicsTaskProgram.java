package dev.cobolonjava.cics;

import dev.cobolonjava.runtime.interop.CobolCallResult;
import dev.cobolonjava.runtime.interop.CobolRuntime;
import dev.cobolonjava.runtime.interop.CobolSession;
import dev.cobolonjava.runtime.interop.ProgramId;
import dev.cobolonjava.runtime.interop.RuntimeServices;
import dev.cobolonjava.runtime.interop.Termination;
import dev.cobolonjava.runtime.storage.Storage;
import java.util.Objects;
import java.util.Optional;

/** 翻訳済みCOBOLを一つのsessionで起動しXCTLを反復するproduction program port。 */
public final class CobolCicsTaskProgram implements CicsTaskProgramPort {

    private final CobolRuntime runtime;
    private final int maxTransfers;
    private final CicsEnvironment environment;

    /** 例外を投げない後始末。 */
    private interface Release extends AutoCloseable {
        @Override
        void close();
    }

    public CobolCicsTaskProgram(CobolRuntime runtime, int maxTransfers) {
        this(runtime, maxTransfers, CicsEnvironment.unconfigured());
    }

    public CobolCicsTaskProgram(CobolRuntime runtime, int maxTransfers, CicsEnvironment environment) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        if (maxTransfers <= 0) {
            throw new IllegalArgumentException("maxTransfers must be positive");
        }
        this.maxTransfers = maxTransfers;
        this.environment = Objects.requireNonNull(environment, "environment");
    }

    @Override
    public TaskCompletion execute(
            CicsTransactionDefinition definition,
            CicsPayload input,
            CicsTaskContext task,
            SyncpointPort syncpoints) {
        Objects.requireNonNull(definition, "definition");
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(task, "task");
        Objects.requireNonNull(syncpoints, "syncpoints");
        if (!task.transactionId().equals(definition.transId())) {
            throw new IllegalArgumentException(
                    "task TRANSID disagrees with transaction definition");
        }
        definition.validate(input);
        CicsExecution execution = new CicsExecution(task, input.commareaLength(), environment);
        execution.limitTo(task.startedAt().plus(definition.taskTimeout()));
        if (input.containerCount() > 0 || input.channelName().isPresent()) {
            // 名前を運ばない起動要求 (HTTP の入口) の channel は、名前の分からない現在のchannelにする。
            // RUN TRANSID の子は RUN の CHANNEL の名前で開く
            execution.openCurrentChannel(input.channelName().orElse(null), input.containers());
        }
        RuntimeServices.Builder builder = RuntimeServices.builder()
                .service(CicsExecution.class, execution);
        // Db2 の UOW を持つ境界は、EXEC SQL が同じ UOW へ届く service を足す (暫定判断 P-143)
        CicsTaskServices boundaryServices = syncpoints instanceof CicsTaskServices provided ? provided : null;
        if (boundaryServices != null) {
            boundaryServices.contribute(builder);
        }
        RuntimeServices services = builder.build();
        if (services.contains(CicsTaskConnection.class)) {
            execution.useTaskConnection(services.require(CicsTaskConnection.class));
        }
        boolean[] completedNormally = {false};
        // 資源は session より先に返す。task がどう終わっても (ABEND や例外でも) 持ち越さない
        try (CobolSession session = runtime.openSession(services);
             // 正常に返らなかった task の回復可能な一時データの変更は取り消す (設計 85 §7.2)
             Release queues = () -> {
                 if (!completedNormally[0]) {
                     environment.transientData().rollbackUnitOfWork(task.taskId());
                 }
             };
             Release ignored = () -> environment.enqueues().releaseTask(task.taskId());
             Release files = () -> environment.files().releaseTask(task.taskId());
             Release children = () -> environment.async().releaseTask(task.taskId())) {
            execution.bind(new DefaultCicsGateway(task, definition, session, syncpoints));
            if (boundaryServices != null) {
                boundaryServices.bind(session);
            }
            ProgramId program = definition.initialProgram();
            CicsPayload payload = input;
            int transfers = 0;
            Storage commarea = Storage.copyOf(payload.commarea());
            while (true) {
                execution.startProgram(program.value());
                execution.enterCommarea(commarea.size());
                try {
                    // XCTLで同じprogramへ戻っても、新しいWORKING-STORAGEで始まる
                    session.cancel(program.value());
                    CobolCallResult result = commarea.size() == 0
                            ? session.runMain(program.value())
                            : session.runMain(program.value(), commarea.whole());
                    if (result.termination() == Termination.STOP_RUN) {
                        throw new CicsTaskStateException(
                                "CICS program ended the execution unit with STOP RUN: "
                                        + program.value());
                    }
                    CicsPayload returned = new CicsPayload(commarea.array(),
                            execution.currentChannelContainers().orElse(payload.containers()));
                    // PUT CONTAINERで増えた分も、入力と同じ上限で断る
                    definition.validate(returned);
                    completedNormally[0] = true;
                    return new TaskCompletion(Optional.empty(), returned)
                            .withScreen(execution.terminalScreen())
                            .withAfterCommit(afterCommit(execution, task));
                } catch (CicsProgramTransfer transfer) {
                    if (transfer.control() instanceof TaskCompletion completion) {
                        completedNormally[0] = true;
                        return completion.withScreen(execution.terminalScreen())
                                .withAfterCommit(afterCommit(execution, task));
                    }
                    TransferControl control = (TransferControl) transfer.control();
                    if (++transfers > maxTransfers) {
                        throw new CicsTaskStateException(
                                "CICS XCTL transfer limit exceeded: " + maxTransfers);
                    }
                    program = control.target();
                    payload = control.payload();
                    commarea = Storage.copyOf(payload.commarea());
                } catch (CicsAbendExit exit) {
                    if (exit.level() != execution.currentLevel()) {
                        throw exit;
                    }
                    // abend exitのprogramは、終わったprogramのCOMMAREAを受け取る
                    program = exit.program();
                }
            }
        }
    }

    /**
     * 暗黙の同期点の commit のあとに行うこと。回復可能な一時データのキューの変更を確定し、PROTECT の START を登録する
     * (設計 85 §7.2、暫定判断 P-141)。commit に失敗して行われなければ、一時データの変更は確定しない。
     */
    private java.util.List<Runnable> afterCommit(CicsExecution execution, CicsTaskContext task) {
        java.util.List<Runnable> actions = new java.util.ArrayList<>();
        actions.add(() -> environment.transientData().commitUnitOfWork(task.taskId()));
        actions.addAll(execution.takeProtectedStarts());
        return actions;
    }
}
