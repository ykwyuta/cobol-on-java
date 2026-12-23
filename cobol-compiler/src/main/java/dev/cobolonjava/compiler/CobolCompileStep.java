package dev.cobolonjava.compiler;

import dev.cobolonjava.compiler.parser.Diagnostic;
import dev.cobolonjava.compiler.source.CicsSystemCopyBookResolver;
import dev.cobolonjava.compiler.source.CompilerOptions;
import dev.cobolonjava.compiler.source.CopyBook;
import dev.cobolonjava.compiler.source.CopyBookResolver;
import dev.cobolonjava.compiler.source.Db2SystemCopyBookResolver;
import dev.cobolonjava.compiler.source.LanguageEnvironmentCopyBookResolver;
import dev.cobolonjava.compiler.source.ProcessStatement;
import dev.cobolonjava.runtime.interop.LoadModule;
import dev.cobolonjava.runtime.interop.SystemProgramProvider;
import dev.cobolonjava.runtime.interop.TranslationStep;
import dev.cobolonjava.runtime.program.CobolProgram;
import dev.cobolonjava.runtime.program.ProgramContext;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** {@code IGYCRCTL} — JCL のステップとして動く COBOL の翻訳 (設計 90 §13、暫定判断 P-204)。 */
public final class CobolCompileStep extends TranslationStep {

    /** ジョブ実行へ {@code IGYCRCTL} を差し込む。 */
    public static final class Provider implements SystemProgramProvider {
        @Override
        public CobolProgram find(String name, ClassLoader loader) {
            return "IGYCRCTL".equalsIgnoreCase(name) ? new CobolCompileStep() : null;
        }
    }

    CobolCompileStep() {
        super("COBOL-ON-JAVA COBOL COMPILER (IGYCRCTL)");
    }

    @Override
    protected Translated translate(ProgramContext context, String name, String source, String parm) {
        List<CopyBookResolver> system = List.of(new CicsSystemCopyBookResolver(),
                new Db2SystemCopyBookResolver(), new LanguageEnvironmentCopyBookResolver());
        CopyBookResolver copybooks = (text, library) -> member(context, text)
                .map(found -> new CopyBook(text, found))
                .or(() -> system.stream().map(resolver -> resolver.resolve(text, library))
                        .flatMap(Optional::stream).findFirst());
        CompilerOptions options;
        try {
            options = parm.isBlank() ? CompilerOptions.NONE : ProcessStatement.parse(parm);
        } catch (IllegalArgumentException invalid) {
            print(context, "PARM: " + invalid.getMessage());
            return new Translated(null, FAILED);
        }
        CobolCompiler.Result result = CobolCompiler.with(copybooks).withOptions(options).compile(name, source);
        result.diagnostics().forEach(diagnostic -> print(context, diagnostic.toString()));
        if (!result.succeeded()) {
            return new Translated(null, FAILED);
        }
        Map<String, LoadModule.Program> programs = new LinkedHashMap<>();
        result.programs().forEach(program -> programs.put(program.className(),
                new LoadModule.Program(program.className(), program.classFile())));
        boolean warned = result.diagnostics().stream().anyMatch(Diagnostic::isWarning);
        return new Translated(new LoadModule(List.copyOf(programs.values())), warned ? WARNED : 0);
    }
}
