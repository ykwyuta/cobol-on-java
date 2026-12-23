package dev.cobolonjava.db2;

import dev.cobolonjava.runtime.interop.CobolSession;
import java.util.Objects;

/**
 * 生成 COBOL の EXEC SQL が task の Db2 実行へ届くための session service (設計 77 §5.1)。
 *
 * <p>{@link SqlExecutorPort} は SQL を発行した session を要求する。session は service を登録して
 * から開くので、開いたあとに {@link #bind} で結び付ける。
 */
public final class Db2Execution {

    private final java.util.function.Supplier<Db2TaskRuntime> starter;
    private Db2TaskRuntime runtime;
    private CobolSession session;
    /** PREPARE した文。名前ごとに SQL の文字を持つ。 */
    private final java.util.Map<String, String> prepared = new java.util.HashMap<>();
    /** 準備した文で開いた cursor の、OPEN したときの SQL。 */
    private final java.util.Map<String, String> opened = new java.util.HashMap<>();

    public Db2Execution(Db2TaskRuntime runtime) {
        this.starter = null;
        this.runtime = Objects.requireNonNull(runtime, "runtime");
    }

    /** 1 つのステップで何本もプログラムを動かすバッチのための形。最初の SQL で始め、{@link #endProgram} で終える。 */
    public Db2Execution(java.util.function.Supplier<Db2TaskRuntime> starter) {
        this.starter = Objects.requireNonNull(starter, "starter");
    }

    /** プログラムが終わった。正常なら確定し、異常終了なら戻す。準備した文と cursor は残らない。 */
    public synchronized void endProgram(boolean abended) {
        prepared.clear();
        opened.clear();
        Db2TaskRuntime ending = runtime;
        if (ending == null || starter == null) {
            return;
        }
        runtime = null;
        if (abended) {
            ending.abort(new RollbackReason(RollbackReason.Kind.RESOURCE_CLEANUP, "PROGRAM-ABEND"));
        } else {
            ending.complete();
        }
    }

    public synchronized void bind(CobolSession value) {
        Objects.requireNonNull(value, "session");
        if (session != null) {
            throw new IllegalStateException("Db2 execution is already bound to a session");
        }
        session = value;
    }

    public synchronized Db2TaskRuntime runtime() {
        if (runtime == null) {
            runtime = Objects.requireNonNull(starter.get(), "runtime");
        }
        return runtime;
    }

    public synchronized CobolSession session() {
        if (session == null) {
            throw new IllegalStateException("Db2 execution is not bound to a session");
        }
        return session;
    }

    synchronized void prepare(String name, String sql) {
        prepared.put(name, sql);
    }

    synchronized java.util.Optional<String> prepared(String name) {
        return java.util.Optional.ofNullable(prepared.get(name));
    }

    synchronized void opened(String cursor, String sql) {
        opened.put(cursor, sql);
    }

    synchronized java.util.Optional<String> openedSql(String cursor) {
        return java.util.Optional.ofNullable(opened.get(cursor));
    }
}
