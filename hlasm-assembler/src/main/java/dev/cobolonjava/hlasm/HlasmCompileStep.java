package dev.cobolonjava.hlasm;

import dev.cobolonjava.runtime.interop.LoadModule;
import dev.cobolonjava.runtime.interop.SystemProgramProvider;
import dev.cobolonjava.runtime.interop.TranslationStep;
import dev.cobolonjava.runtime.program.CobolProgram;
import dev.cobolonjava.runtime.program.ProgramContext;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** {@code ASMA90} — JCL のステップとして動く HLASM の組み立て (設計 90 §13、暫定判断 P-204)。 */
public final class HlasmCompileStep extends TranslationStep {

    private static final Set<String> NAMES = Set.of("ASMA90", "ASMAHL", "IEV90");
    /** {@code SYSPARM(値)} または {@code SYSPARM('値')}。値の大文字小文字とコンマはそのまま残す。 */
    private static final Pattern SYSPARM = Pattern.compile(
            "(?i)(?:^|,)\\s*SYSPARM\\(\\s*(?:'((?:[^']|'')*)'|((?:[^()]|\\([^()]*\\))*))\\s*\\)\\s*(?=,|$)");

    /** ジョブ実行へ {@code ASMA90} と、別の名前を差し込む。 */
    public static final class Provider implements SystemProgramProvider {
        @Override
        public CobolProgram find(String name, ClassLoader loader) {
            return NAMES.contains(name.toUpperCase(Locale.ROOT)) ? new HlasmCompileStep() : null;
        }
    }

    HlasmCompileStep() {
        super("COBOL-ON-JAVA HIGH LEVEL ASSEMBLER (ASMA90)");
    }

    @Override
    protected Translated translate(ProgramContext context, String name, String source, String parm) {
        Matcher parameter = SYSPARM.matcher(parm);
        String value = !parameter.find() ? ""
                : parameter.group(1) != null ? parameter.group(1).replace("''", "'") : parameter.group(2);
        HlasmCompiler.Result result = HlasmCompiler.withLibrary(new SourceLibrary() {
            @Override
            public String find(String member) {
                return member(context, member).orElse(null);
            }

            @Override
            public String parameter() {
                return value;
            }
        }).compile(name, source);
        result.diagnostics().forEach(diagnostic -> print(context, diagnostic.toString()));
        if (!result.succeeded()) {
            return new Translated(null, FAILED);
        }
        boolean warned = result.diagnostics().stream()
                .anyMatch(diagnostic -> diagnostic.severity() == Diagnostic.Severity.WARNING);
        return new Translated(new LoadModule(List.of(
                new LoadModule.Program(result.className(), result.classFile()))), warned ? WARNED : 0);
    }
}
