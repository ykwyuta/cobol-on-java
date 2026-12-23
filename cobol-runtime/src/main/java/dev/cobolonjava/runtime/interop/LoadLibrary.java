package dev.cobolonjava.runtime.interop;

import dev.cobolonjava.runtime.file.PartitionedDataSet;
import dev.cobolonjava.runtime.program.CobolProgram;
import dev.cobolonjava.runtime.program.ProgramNotFoundException;
import dev.cobolonjava.runtime.program.ProgramSupport;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@code STEPLIB} / {@code JOBLIB} のライブラリから {@link LoadModule} を引く読み込み器
 * (設計 90 §13、暫定判断 P-204)。
 *
 * <p>ライブラリを並べた順に探し、無ければ親の読み込み器 (起動時に渡したクラスの置き場) を見る。
 * モジュールごとに読み込み器を分けるので、別々に結合したモジュールが同じ名前の副プログラムを
 * 抱えていても、それぞれ自分のものを呼ぶ。
 */
public final class LoadLibrary extends ClassLoader {

    private static final String PREFIX = ProgramSupport.GENERATED_PACKAGE + ".";

    private final List<Path> libraries;
    /** モジュールを直に指したもの ({@code PGM=*.ステップ.DD})。 */
    private final Map<String, Path> direct;
    private final Map<String, Optional<Module>> opened = new HashMap<>();

    public LoadLibrary(List<Path> libraries, Map<String, Path> direct, ClassLoader parent) {
        super(parent);
        this.libraries = List.copyOf(libraries);
        this.direct = Map.copyOf(direct);
    }

    /** モジュール 1 つのクラス。 */
    private static final class Module extends ClassLoader {
        private final LoadModule contents;

        Module(LoadModule contents, ClassLoader library) {
            super(library);
            this.contents = contents;
        }

        boolean owns(String className) {
            return contents.programs().stream().anyMatch(program -> program.className().equals(className));
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> known = findLoadedClass(name);
                if (known != null) {
                    return known;
                }
                for (LoadModule.Program program : contents.programs()) {
                    if (program.className().equals(name)) {
                        byte[] bytes = program.classFile();
                        return defineClass(name, bytes, 0, bytes.length);
                    }
                }
            }
            return super.loadClass(name, resolve);
        }
    }

    /** 名前で引いたモジュール。無ければ空。 */
    private synchronized Optional<Module> module(String name) {
        Optional<Module> known = opened.get(name);
        if (known != null) {
            return known;
        }
        Optional<Module> found = Optional.empty();
        Path file = direct.get(name);
        for (Path library : libraries) {
            if (file == null && PartitionedDataSet.validName(name)
                    && Files.isRegularFile(PartitionedDataSet.memberOf(library, name))) {
                file = PartitionedDataSet.memberOf(library, name);
            }
        }
        if (file != null) {
            try {
                byte[] bytes = Files.readAllBytes(file);
                if (LoadModule.startsAt(bytes, 0)) {
                    found = Optional.of(new Module(LoadModule.decode(bytes, 0), this));
                }
            } catch (IOException e) {
                throw new UncheckedIOException("cannot read the program module " + file, e);
            }
        }
        opened.put(name, found);
        return found;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (name.startsWith(PREFIX)) {
            Optional<Module> module = module(name.substring(PREFIX.length()))
                    .filter(candidate -> candidate.owns(name));
            if (module.isPresent()) {
                return module.orElseThrow().loadClass(name, resolve);
            }
        }
        return super.loadClass(name, resolve);
    }

    /**
     * メンバの名前でプログラムを引く。メンバの名前と {@code PROGRAM-ID} が違ってもよく、そのときは
     * モジュールの入口を返す。呼んだモジュールが抱えているプログラムは、ライブラリより先に見る。
     */
    public ProgramResolver resolver(ProgramResolver next) {
        return new ProgramResolver() {
            private Optional<Module> selected(ProgramId id, ClassLoader loader) {
                boolean bound = loader instanceof Module caller
                        && caller.owns(ProgramSupport.classNameOf(id.value()));
                return bound ? Optional.empty() : module(id.value());
            }

            @Override
            public CobolProgram resolve(ProgramId id, ClassLoader loader) {
                Optional<Module> module = selected(id, loader);
                if (module.isEmpty()) {
                    return next.resolve(id, loader);
                }
                try {
                    Class<?> type = Class.forName(module.orElseThrow().contents.entryClass(), true,
                            module.orElseThrow());
                    return (CobolProgram) type.getDeclaredConstructor().newInstance();
                } catch (ReflectiveOperationException | ClassCastException e) {
                    throw new ProgramNotFoundException(id.value(), e);
                }
            }

            @Override
            public boolean isResolvable(ProgramId id, ClassLoader loader) {
                return selected(id, loader).isPresent() || next.isResolvable(id, loader);
            }

            @Override
            public ProgramSignature signature(ProgramId id) {
                return module(id.value()).isPresent() ? null : next.signature(id);
            }
        };
    }
}
