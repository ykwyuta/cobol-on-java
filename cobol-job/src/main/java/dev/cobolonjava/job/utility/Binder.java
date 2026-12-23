package dev.cobolonjava.job.utility;

import dev.cobolonjava.runtime.codepage.CodePage;
import dev.cobolonjava.runtime.file.DataSetIoException;
import dev.cobolonjava.runtime.file.PartitionedDataSet;
import dev.cobolonjava.runtime.interop.LoadModule;
import dev.cobolonjava.runtime.interop.StepFiles;
import dev.cobolonjava.runtime.program.ProgramContext;
import dev.cobolonjava.runtime.program.ProgramSupport;
import dev.cobolonjava.runtime.storage.DataView;
import dev.cobolonjava.runtime.storage.Storage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * {@code IEWL} — 結合 (設計 90 §13、暫定判断 P-204)。
 *
 * <p>{@code SYSLIN} に並んだ {@link LoadModule} を 1 つにまとめ、{@code SYSLMOD} のメンバへ置く。
 * 制御文は {@code INCLUDE}、{@code ENTRY}、{@code ALIAS}、{@code NAME} を読む。{@code NAME} は
 * モジュールの区切りなので、1 度のステップで何本でも作れる。
 *
 * <h2>足りないプログラムは SYSLIB から足す</h2>
 * <p>含めたクラスの文字定数に、{@code SYSLIB} のメンバと同じ名前があれば、そのメンバを足す。
 * 外部参照の表を持たないので、呼ばないプログラムを足すことはある。結び付かなかった名前は報せない。
 * 動かすときに {@code STEPLIB} とクラスの置き場から引き、そこにも無ければ {@code S806} になる。
 */
final class Binder extends UtilityProgram {

    private static final String SYSLIN = "SYSLIN";
    private static final String SYSLMOD = "SYSLMOD";
    private static final String SYSLIB = "SYSLIB";
    /** モジュールの属性だけを言う制御文。この処理系では効くところが無い。 */
    private static final Set<String> WITHOUT_EFFECT = Set.of("MODE", "SETOPT", "SETCODE", "SETSSI", "PAGE",
            "ORDER", "IDENTIFY", "EXPAND");

    private final List<LoadModule> held = new ArrayList<>();
    private final List<String> aliases = new ArrayList<>();
    private String entry;
    private int highest;
    private boolean saved;

    @Override
    public void run(Storage storage, ProgramContext context, DataView[] arguments) {
        if (!context.catalog().isAssigned(SYSLIN) || !context.catalog().isAssigned(SYSLMOD)) {
            fail(context, (context.catalog().isAssigned(SYSLIN) ? SYSLMOD : SYSLIN) + " IS NOT ALLOCATED");
            context.setReturnCode(highest);
            return;
        }
        for (Path part : context.catalog().parts(SYSLIN)) {
            read(context, part);
        }
        if (!held.isEmpty()) {
            save(context, null, true);
        } else if (!saved && highest == 0) {
            fail(context, "NO PROGRAM MODULE IN SYSLIN");
        }
        context.setReturnCode(highest);
    }

    /** 入れ物と制御文の行が混ざったデータセットを、並んだ順に読む。 */
    private void read(ProgramContext context, Path part) {
        byte[] bytes = readBytes(part);
        if (!LoadModule.startsAt(bytes, 0)) {
            for (String line : StepFiles.text(context, part).split("\n")) {
                statement(context, line);
            }
            return;
        }
        CodePage codePage = context.codePage();
        try {
            for (int at = 0; at < bytes.length;) {
                if (LoadModule.startsAt(bytes, at)) {
                    held.add(LoadModule.decode(bytes, at));
                    at += LoadModule.lengthAt(bytes, at);
                } else {
                    int end = Math.min(at + LoadModule.RECORD_LENGTH, bytes.length);
                    statement(context, codePage.decode(java.util.Arrays.copyOfRange(bytes, at, end)));
                    at = end;
                }
            }
        } catch (IllegalArgumentException damaged) {
            fail(context, damaged.getMessage().toUpperCase(Locale.ROOT));
        }
    }

    private void statement(ProgramContext context, String line) {
        String card = line.length() > 71 ? line.substring(0, 71) : line;
        if (card.isBlank() || card.startsWith("*")) {
            return;
        }
        print(context, "  " + card.strip());
        String[] words = card.strip().split("\\s+", 3);
        String operands = words.length > 1 ? words[1].toUpperCase(Locale.ROOT) : "";
        String operation = words[0].toUpperCase(Locale.ROOT);
        switch (operation) {
            case "INCLUDE" -> include(context, operands);
            case "ENTRY" -> entry = operands;
            case "ALIAS" -> aliases.addAll(List.of(operands.split(",")));
            case "NAME" -> {
                boolean replace = operands.endsWith("(R)");
                save(context, replace ? operands.substring(0, operands.length() - 3) : operands, replace);
            }
            default -> {
                if (!WITHOUT_EFFECT.contains(operation)) {
                    print(context, "CONTROL STATEMENT IS NOT SUPPORTED AND WAS IGNORED: " + operation);
                    highest = Math.max(highest, 4);
                }
            }
        }
    }

    /** {@code INCLUDE DD名} か {@code INCLUDE DD名(メンバ,...)}。 */
    private void include(ProgramContext context, String operands) {
        int open = operands.indexOf('(');
        String ddName = open < 0 ? operands : operands.substring(0, open);
        if (ddName.isEmpty() || !context.catalog().isAssigned(ddName)) {
            fail(context, "INCLUDE DD IS NOT ALLOCATED: " + ddName);
            return;
        }
        if (open < 0) {
            context.catalog().parts(ddName).forEach(part -> read(context, part));
            return;
        }
        for (String member : operands.substring(open + 1).replace(")", "").split(",")) {
            LoadModule found = library(context, ddName, member);
            if (found == null) {
                fail(context, "INCLUDE MEMBER IS NOT A PROGRAM MODULE: " + ddName + "(" + member + ")");
            } else {
                held.add(found);
            }
        }
    }

    private static LoadModule library(ProgramContext context, String ddName, String member) {
        for (Path library : context.catalog().parts(ddName)) {
            Path file = PartitionedDataSet.memberOf(library, member);
            if (Files.isRegularFile(file)) {
                byte[] bytes = readBytes(file);
                return LoadModule.startsAt(bytes, 0) ? LoadModule.decode(bytes, 0) : null;
            }
        }
        return null;
    }

    /** 溜めたものを 1 つのモジュールにして置く。 */
    private void save(ProgramContext context, String name, boolean replace) {
        List<LoadModule> modules = List.copyOf(held);
        List<String> names = List.copyOf(aliases);
        String start = entry;
        held.clear();
        aliases.clear();
        entry = null;
        if (modules.isEmpty()) {
            fail(context, "NO PROGRAM MODULE BEFORE NAME " + name);
            return;
        }
        LoadModule module = autocall(context, LoadModule.join(modules));
        if (start != null) {
            LoadModule chosen = module.withEntry(ProgramSupport.classNameOf(start));
            if (chosen == null) {
                fail(context, "ENTRY IS NOT IN THE MODULE: " + start);
                return;
            }
            module = chosen;
        }
        Path target = pathOf(context, SYSLMOD);
        boolean member = context.catalog().isMemberOfLibrary(SYSLMOD);
        Path library = member ? target.getParent() : target;
        String chosen = name != null ? name : member ? target.getFileName().toString() : null;
        if (chosen == null || !PartitionedDataSet.validName(chosen) || !Files.isDirectory(library)) {
            fail(context, chosen == null ? "NO MEMBER NAME FOR SYSLMOD"
                    : !PartitionedDataSet.validName(chosen) ? "INVALID MEMBER NAME: " + chosen
                            : "SYSLMOD IS NOT A LIBRARY");
            return;
        }
        Path file = PartitionedDataSet.memberOf(library, chosen);
        if (!replace && Files.exists(file)) {
            fail(context, "MODULE " + chosen + " ALREADY EXISTS AND REPLACE WAS NOT SPECIFIED");
            return;
        }
        store(context, library, chosen, module);
        for (String alias : names) {
            if (!PartitionedDataSet.validName(alias)) {
                fail(context, "INVALID ALIAS: " + alias);
                continue;
            }
            // 別名は、含んでいるプログラムの名前ならそこから入る
            LoadModule entered = module.withEntry(ProgramSupport.classNameOf(alias));
            store(context, library, alias, entered == null ? module : entered);
        }
    }

    private void store(ProgramContext context, Path library, String name, LoadModule module) {
        room(context, library, name);
        Path file = PartitionedDataSet.memberOf(library, name);
        try {
            // 前の別名が指す先を書き換えないように、項目を消してから作る
            PartitionedDataSet.unlink(library, name);
            Files.write(file, module.encode());
        } catch (IOException e) {
            throw new DataSetIoException("write", file, e);
        }
        new dev.cobolonjava.runtime.file.DataSetAttributes(dev.cobolonjava.runtime.file.RecordFormat.FIXED,
                LoadModule.RECORD_LENGTH, context.codePage()).write(file);
        saved = true;
        print(context, "MODULE " + name + " SAVED, " + module.programs().size() + " PROGRAM(S)");
    }

    /** {@code SYSLIB} から、含めたプログラムが名前を持っているメンバを足す。 */
    private static LoadModule autocall(ProgramContext context, LoadModule module) {
        if (!context.catalog().isAssigned(SYSLIB)) {
            return module;
        }
        Map<String, LoadModule> candidates = new LinkedHashMap<>();
        for (Path library : context.catalog().parts(SYSLIB)) {
            for (String member : PartitionedDataSet.members(library, context.codePage())) {
                if (Files.isRegularFile(PartitionedDataSet.memberOf(library, member))) {
                    byte[] bytes = readBytes(PartitionedDataSet.memberOf(library, member));
                    if (LoadModule.startsAt(bytes, 0)) {
                        candidates.putIfAbsent(member, LoadModule.decode(bytes, 0));
                    }
                }
            }
        }
        LoadModule out = module;
        for (int at = 0; at < out.programs().size(); at++) {
            for (String text : constants(out.programs().get(at).classFile())) {
                LoadModule found = candidates.remove(text);
                if (found != null) {
                    out = LoadModule.join(List.of(out, found));
                }
            }
        }
        return out;
    }

    /** クラスファイルの定数の表にある文字列を、名前の形 (大文字、末尾の空白なし) で並べる。 */
    static List<String> constants(byte[] classFile) {
        List<String> out = new ArrayList<>();
        ByteBuffer in = ByteBuffer.wrap(classFile);
        in.position(8);
        int count = in.getShort() & 0xFFFF;
        for (int i = 1; i < count; i++) {
            int tag = in.get();
            switch (tag) {
                case 1 -> {
                    byte[] text = new byte[in.getShort() & 0xFFFF];
                    in.get(text);
                    out.add(new String(text, StandardCharsets.UTF_8).strip().toUpperCase(Locale.ROOT));
                }
                case 5, 6 -> {
                    in.position(in.position() + 8);
                    i++;
                }
                case 7, 8, 16, 19, 20 -> in.position(in.position() + 2);
                case 15 -> in.position(in.position() + 3);
                default -> in.position(in.position() + 4);
            }
        }
        return out;
    }

    private void fail(ProgramContext context, String message) {
        print(context, message);
        highest = Math.max(highest, 12);
    }
}
