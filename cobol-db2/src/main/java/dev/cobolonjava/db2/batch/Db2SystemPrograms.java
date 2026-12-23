package dev.cobolonjava.db2.batch;

import dev.cobolonjava.runtime.interop.SystemProgramProvider;
import dev.cobolonjava.runtime.program.CobolProgram;
import java.util.Locale;

/** ジョブ実行へ、Db2 に付いてくるバッチのプログラムを差し込む (設計 90 §14、暫定判断 P-205)。 */
public final class Db2SystemPrograms implements SystemProgramProvider {

    @Override
    public CobolProgram find(String name, ClassLoader loader) {
        String program = name.toUpperCase(Locale.ROOT);
        return switch (program) {
            case "DSNTEP2", "DSNTEP4", "DSNTIAD" -> new SqlScriptProgram(program);
            case "DSNTIAUL" -> new UnloadProgram();
            case "DSNUTILB" -> new LoadUtility();
            default -> null;
        };
    }
}
