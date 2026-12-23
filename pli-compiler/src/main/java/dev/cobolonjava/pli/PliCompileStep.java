package dev.cobolonjava.pli;

import dev.cobolonjava.runtime.interop.LoadModule;
import dev.cobolonjava.runtime.interop.SystemProgramProvider;
import dev.cobolonjava.runtime.interop.TranslationStep;
import dev.cobolonjava.runtime.program.CobolProgram;
import dev.cobolonjava.runtime.program.ProgramContext;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** {@code IBMZPLI} — JCL のステップとして動く PL/I の翻訳 (設計 90 §13、暫定判断 P-204)。 */
public final class PliCompileStep extends TranslationStep {

    private static final Set<String> NAMES = Set.of("IBMZPLI", "IEL1AA", "IEL0AA");

    /** ジョブ実行へ {@code IBMZPLI} と、以前の版の名前を差し込む。 */
    public static final class Provider implements SystemProgramProvider {
        @Override
        public CobolProgram find(String name, ClassLoader loader) {
            return NAMES.contains(name.toUpperCase(Locale.ROOT)) ? new PliCompileStep() : null;
        }
    }

    PliCompileStep() {
        super("COBOL-ON-JAVA PL/I COMPILER (IBMZPLI)");
    }

    @Override
    protected Translated translate(ProgramContext context, String name, String source, String parm) {
        // PARM の指定は、原文の *PROCESS より先に効く。先頭に *PROCESS を 1 行足し、診断の行番号を戻す
        int added = parm.isBlank() ? 0 : 1;
        PliCompiler compiler = new PliCompiler(new PliPreprocessor(member -> member(context, member)));
        PliCompiler.Result result = compiler.compile(name,
                added == 0 ? source : "*PROCESS " + parm + ";\n" + source);
        for (Diagnostic found : result.diagnostics()) {
            print(context, new Diagnostic(found.severity(), found.fileName(),
                    Math.max(0, found.line() - added), found.column(), found.message()).toString());
        }
        if (!result.succeeded()) {
            return new Translated(null, FAILED);
        }
        return new Translated(new LoadModule(List.of(
                new LoadModule.Program(result.className(), result.classFile()))),
                result.diagnostics().isEmpty() ? 0 : WARNED);
    }
}
