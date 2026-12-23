package dev.cobolonjava.verify.execute;

import dev.cobolonjava.compiler.CobolCompiler;
import dev.cobolonjava.source.JavaSource;
import dev.cobolonjava.source.SourceNotes;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import javax.tools.ToolProvider;

/**
 * 翻訳したクラスを Java ソースへ戻し、{@code javac} で作り直したクラスへ取り替える (設計 92)。
 *
 * <p>既にある検査をそのまま流せば、Java の出力が元のクラスと同じに動くかを量で測れる。
 * {@code -Dverify.emitJava=true} で効く。{@code -Dverify.javaDirectory=...} を足すと、
 * 作った Java を残す。
 */
public final class JavaRoundTrip {

    private static final boolean ENABLED = Boolean.getBoolean("verify.emitJava");
    private static final String KEPT = System.getProperty("verify.javaDirectory");

    private JavaRoundTrip() {
    }

    /** 往復させるなら、名前と原文を載せる構成にする。 */
    public static CobolCompiler prepare(CobolCompiler compiler) {
        return ENABLED ? compiler.forJavaSource() : compiler;
    }

    /** 往復させないときは受け取ったものをそのまま返す。 */
    public static List<CobolCompiler.Compiled> apply(List<CobolCompiler.Compiled> programs) {
        return ENABLED ? recompile(programs) : programs;
    }

    static List<CobolCompiler.Compiled> recompile(List<CobolCompiler.Compiled> programs) {
        Map<String, byte[]> classes = new LinkedHashMap<>();
        Map<String, SourceNotes> notes = new LinkedHashMap<>();
        for (CobolCompiler.Compiled program : programs) {
            classes.put(program.className(), program.classFile());
            if (program.sourceNotes() != null) {
                notes.put(program.className(), program.sourceNotes());
            }
        }
        try {
            Path work = Files.createTempDirectory("java-round-trip-");
            try {
                List<String> arguments = new ArrayList<>(List.of("--release", "21", "-proc:none",
                        "-nowarn", "-encoding", "UTF-8",
                        "-classpath", System.getProperty("java.class.path"),
                        "-d", work.resolve("classes").toString()));
                for (var source : JavaSource.decompile(classes, notes).entrySet()) {
                    JavaSource.write(work, source.getKey(), source.getValue());
                    if (KEPT != null) {
                        JavaSource.write(Path.of(KEPT), source.getKey(), source.getValue());
                    }
                    arguments.add(work.resolve(source.getKey().replace('.', '/') + ".java").toString());
                }
                ByteArrayOutputStream messages = new ByteArrayOutputStream();
                if (ToolProvider.getSystemJavaCompiler().run(null, messages, messages,
                        arguments.toArray(String[]::new)) != 0) {
                    throw new IllegalStateException("javac: "
                            + messages.toString(StandardCharsets.UTF_8).lines().limit(3).toList());
                }
                List<CobolCompiler.Compiled> rebuilt = new ArrayList<>();
                for (CobolCompiler.Compiled program : programs) {
                    rebuilt.add(new CobolCompiler.Compiled(program.className(), Files.readAllBytes(
                            work.resolve("classes/" + program.className().replace('.', '/') + ".class")),
                            program.layout(), program.programSignature(), program.procedureManifest()));
                }
                return rebuilt;
            } finally {
                delete(work);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void delete(Path work) throws IOException {
        try (Stream<Path> files = Files.walk(work)) {
            for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }
}
