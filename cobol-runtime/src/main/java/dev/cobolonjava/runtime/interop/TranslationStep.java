package dev.cobolonjava.runtime.interop;

import dev.cobolonjava.runtime.file.DataSetAttributes;
import dev.cobolonjava.runtime.file.PartitionedDataSet;
import dev.cobolonjava.runtime.file.RecordFormat;
import dev.cobolonjava.runtime.program.CobolProgram;
import dev.cobolonjava.runtime.program.ProgramContext;
import dev.cobolonjava.runtime.storage.DataView;
import dev.cobolonjava.runtime.storage.Storage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * JCL のステップとして動く翻訳系の下支え (設計 90 §13、暫定判断 P-204)。
 *
 * <p>{@code SYSIN} の原文を読み、{@code SYSLIB} から写し句を引き、{@code SYSPRINT} へ診断を書き、
 * {@code SYSLIN} へ {@link LoadModule} を置く。言語ごとの翻訳は {@link #translate} が行う。
 */
public abstract class TranslationStep implements CobolProgram {

    /** 翻訳できないときの復帰コード。 */
    protected static final int FAILED = 12;
    /** 警告だけのときの復帰コード。 */
    protected static final int WARNED = 4;
    /** 原文を読めないなど、翻訳を始められないときの復帰コード。 */
    private static final int TERMINATED = 16;

    /** 翻訳した結果。失敗すれば {@code module} は {@code null}。 */
    public record Translated(LoadModule module, int returnCode) {
    }

    private final String title;

    protected TranslationStep(String title) {
        this.title = title;
    }

    /**
     * 原文を翻訳する。診断は {@link #print} で書く。
     *
     * @param name 診断に書く原文の名前
     * @param parm {@code PARM=} の中身。無ければ空
     */
    protected abstract Translated translate(ProgramContext context, String name, String source, String parm);

    @Override
    public byte[] initialStorage() {
        return new byte[0];
    }

    @Override
    public void run(Storage storage, ProgramContext context, DataView[] arguments) {
        if (!context.catalog().isAssigned("SYSIN")) {
            print(context, title + ": SYSIN is not allocated");
            context.setReturnCode(TERMINATED);
            return;
        }
        String name = String.valueOf(context.catalog().resolve("SYSIN").getFileName())
                .replaceFirst("\\.(inline|concat|dummy)$", "");
        print(context, title + "  SOURCE " + name);
        String source = context.catalog().parts("SYSIN").stream()
                .map(part -> StepFiles.text(context, part)).collect(Collectors.joining());
        Translated result = translate(context, name, source, StepFiles.parm(context, arguments));
        if (result.module() != null && context.catalog().isAssigned("SYSLIN")) {
            StepFiles.store(context, "SYSLIN", result.module().encode(), new DataSetAttributes(
                    RecordFormat.FIXED, LoadModule.RECORD_LENGTH, context.codePage()));
        }
        print(context, "END OF TRANSLATION, RETURN CODE " + result.returnCode());
        context.setReturnCode(result.returnCode());
    }

    /** {@code SYSLIB} のメンバの原文。並べた順に探す。 */
    protected static Optional<String> member(ProgramContext context, String name) {
        if (!context.catalog().isAssigned("SYSLIB") || !PartitionedDataSet.validName(
                name.toUpperCase(java.util.Locale.ROOT))) {
            return Optional.empty();
        }
        List<Path> libraries = context.catalog().parts("SYSLIB");
        for (Path library : libraries) {
            Path member = PartitionedDataSet.memberOf(library, name);
            if (Files.isRegularFile(member)) {
                return Optional.of(StepFiles.text(context, member));
            }
        }
        return Optional.empty();
    }

    /** {@code SYSPRINT} へ 1 行書く。 */
    protected static void print(ProgramContext context, String line) {
        StepFiles.print(context, line);
    }
}
