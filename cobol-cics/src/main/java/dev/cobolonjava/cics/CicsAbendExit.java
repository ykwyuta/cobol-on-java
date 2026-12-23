package dev.cobolonjava.cics;

import dev.cobolonjava.runtime.interop.ProgramId;
import dev.cobolonjava.runtime.program.ProgramControlTransfer;
import java.util.Objects;

/**
 * {@code HANDLE ABEND PROGRAM} の program へ、登録した LINK level で制御を渡す内部制御 (暫定判断 P-201)。
 *
 * <p>そのlevelの program は終わり、渡された program が代わりに動く。そこから戻れば1つ上のlevelへ戻る。
 */
final class CicsAbendExit extends ProgramControlTransfer {

    private static final long serialVersionUID = 1L;

    private final transient Object level;
    private final transient ProgramId program;

    CicsAbendExit(Object level, ProgramId program) {
        super("CICS abend exit program");
        this.level = Objects.requireNonNull(level, "level");
        this.program = Objects.requireNonNull(program, "program");
    }

    Object level() {
        return level;
    }

    ProgramId program() {
        return program;
    }
}
