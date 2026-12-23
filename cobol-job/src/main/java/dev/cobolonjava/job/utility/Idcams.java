package dev.cobolonjava.job.utility;

import dev.cobolonjava.job.GenerationDataGroup;
import dev.cobolonjava.job.SystemCatalog;
import dev.cobolonjava.runtime.codepage.CodePage;
import dev.cobolonjava.runtime.file.AlternateIndexPath;
import dev.cobolonjava.runtime.file.DataSetAttributes;
import dev.cobolonjava.runtime.file.PartitionedDataSet;
import dev.cobolonjava.runtime.file.RecordFormat;
import dev.cobolonjava.runtime.program.ProgramContext;
import dev.cobolonjava.runtime.storage.DataView;
import dev.cobolonjava.runtime.storage.Storage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code IDCAMS} (要件 FR-137)。
 *
 * <p>VSAM のデータセットを扱うユーティリティである。{@code SYSIN} に書いた制御文を
 * 上から順に実行する。実装したのは {@code REPRO}、{@code DELETE}、
 * {@code DEFINE CLUSTER}、{@code DEFINE GDG}、{@code DEFINE ALTERNATEINDEX}、
 * {@code DEFINE PATH}、{@code BLDINDEX}、{@code LISTCAT} である。
 *
 * <h2>復帰コードはいちばん大きいものが残る</h2>
 * <p>制御文ごとに復帰コードが立ち、ジョブステップの復帰コードは<b>そのうちいちばん大きい
 * もの</b>になる。1 つ失敗しても後続の制御文は動く。これがホストの決まりであり、
 * 「消してから作る」という書き方が成り立つ理由である。
 */
public final class Idcams extends UtilityProgram {

    /** {@code MAXCC}。{@code SET} で書き換えられる。 */
    private int highest;
    /** {@code LASTCC}。直前の制御文の条件コードである。 */
    private int last;
    /** いま開いている {@code DO} の並び。 */
    private final Deque<Group> open = new ArrayDeque<>();
    /** 直前の {@code IF} が成り立ったか。{@code ELSE} が見る。無ければ {@code null}。 */
    private Boolean decided;

    /**
     * {@code DO} から {@code END} まで。
     *
     * @param active 中の制御文を動かすか
     * @param decided 閉じたあとの {@code ELSE} が見る答え
     */
    private record Group(boolean active, Boolean decided) {
    }

    @Override
    public void run(Storage storage, ProgramContext context, DataView[] arguments) {
        highest = 0;
        for (String statement : statements(control(context, SYSIN))) {
            step(context, statement);
        }
        print(context, "IDC0002I IDCAMS PROCESSING COMPLETE. MAXIMUM CONDITION CODE WAS "
                + highest);
        context.setReturnCode(highest);
    }

    /**
     * 制御文をつなぐ。
     *
     * <p>ハイフンかプラスで終わる行は次へ続く。{@code DEFINE} のように括弧が閉じていない行も
     * 続く。注釈はどこにでも書けて、行をまたいでもよい。
     */
    private static List<String> statements(List<String> lines) {
        String text = Pattern.compile("/\\*.*?(\\*/|\\z)", Pattern.DOTALL)
                .matcher(String.join("\n", lines)).replaceAll("");
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int depth = 0;
        for (String line : text.split("\n")) {
            String each = line.strip();
            boolean continued = each.endsWith("-") || each.endsWith("+");
            if (continued) {
                each = each.substring(0, each.length() - 1).stripTrailing();
            }
            current.append(current.isEmpty() || each.isEmpty() ? "" : " ").append(each);
            depth += depthOf(each);
            if (!continued && depth <= 0) {
                if (!current.isEmpty()) {
                    out.add(current.toString());
                }
                current.setLength(0);
                depth = 0;
            }
        }
        if (!current.isEmpty()) {
            out.add(current.toString());
        }
        return out;
    }

    // ---- 条件で動きを変える制御文 ----

    private boolean active() {
        return open.isEmpty() || open.peek().active();
    }

    /** {@code IF} / {@code ELSE} / {@code DO} / {@code END} / {@code SET} を捌く。 */
    private void step(ProgramContext context, String statement) {
        List<String> words = words(statement);
        if (words.isEmpty()) {
            return;
        }
        switch (words.get(0).toUpperCase(Locale.ROOT)) {
            case "IF" -> condition(context, statement);
            case "ELSE" -> {
                boolean run = decided != null && !decided;
                decided = null;
                branch(context, statement.substring(4), run, null);
            }
            case "END" -> {
                if (!open.isEmpty()) {
                    decided = open.pop().decided();
                }
            }
            case "SET" -> {
                decided = null;
                if (active()) {
                    set(statement);
                }
            }
            default -> {
                decided = null;
                if (active()) {
                    last = 0;
                    execute(context, statement);
                    print(context, "IDC0001I FUNCTION COMPLETED, HIGHEST CONDITION CODE WAS "
                            + last);
                }
            }
        }
    }

    /** {@code IF LASTCC|MAXCC 比較 n THEN 制御文 [ELSE 制御文]}。 */
    private void condition(ProgramContext context, String statement) {
        Matcher matcher = Pattern.compile("(?is)IF\\s+(LASTCC|MAXCC)\\s*"
                + "(EQ|NE|GT|LT|GE|LE|\\^=|¬=|>=|<=|=|>|<)\\s*(\\d+)\\s+THEN\\b(.*)")
                .matcher(statement);
        if (!matcher.matches()) {
            print(context, "IDC3202I IF IS NOT VALID: " + statement);
            fail(12);
            return;
        }
        int left = matcher.group(1).equalsIgnoreCase("MAXCC") ? highest : last;
        int right = Integer.parseInt(matcher.group(3));
        boolean met = switch (matcher.group(2).toUpperCase(Locale.ROOT)) {
            case "EQ", "=" -> left == right;
            case "NE", "^=", "¬=" -> left != right;
            case "GT", ">" -> left > right;
            case "LT", "<" -> left < right;
            case "GE", ">=" -> left >= right;
            default -> left <= right;
        };
        String rest = matcher.group(4);
        Matcher other = Pattern.compile("(?i)\\sELSE\\b").matcher(rest);
        boolean both = !rest.strip().toUpperCase(Locale.ROOT).startsWith("IF ") && other.find();
        branch(context, both ? rest.substring(0, other.start()) : rest, met, met);
        if (both) {
            decided = null;
            branch(context, rest.substring(other.end()), !met, null);
        }
    }

    /**
     * {@code THEN} か {@code ELSE} の後ろを動かす。
     *
     * @param run 動かすか
     * @param answer 続く {@code ELSE} が見る答え
     */
    private void branch(ProgramContext context, String text, boolean run, Boolean answer) {
        String body = text.strip();
        if (body.toUpperCase(Locale.ROOT).matches("(?s)DO(\\s.*)?")) {
            open.push(new Group(active() && run, answer));
            decided = null;
            if (body.length() > 2) {
                step(context, body.substring(2).strip());
            }
            return;
        }
        if (!body.isEmpty()) {
            open.push(new Group(active() && run, null));
            step(context, body);
            open.pop();
        }
        decided = answer;
    }

    /** {@code SET MAXCC|LASTCC = n}。 */
    private void set(String statement) {
        Matcher matcher = Pattern.compile("(?i)SET\\s+(LASTCC|MAXCC)\\s*(?:=|EQ)\\s*(\\d+)\\s*")
                .matcher(statement);
        if (!matcher.matches()) {
            return;
        }
        int value = Math.min(16, Integer.parseInt(matcher.group(2)));
        if (matcher.group(1).equalsIgnoreCase("MAXCC")) {
            highest = value;
        } else {
            last = value;
        }
    }

    private static int depthOf(String text) {
        int depth = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '(') {
                depth++;
            } else if (text.charAt(i) == ')') {
                depth--;
            }
        }
        return depth;
    }

    private void execute(ProgramContext context, String statement) {
        List<String> words = words(statement);
        if (words.isEmpty()) {
            return;
        }
        String command = words.get(0).toUpperCase(Locale.ROOT);
        switch (command) {
            case "REPRO" -> repro(context, statement);
            case "PRINT" -> dump(context, statement);
            case "DELETE", "DEL" -> delete(context, statement);
            case "DEFINE", "DEF" -> define(context, statement);
            case "LISTCAT", "LISTC" -> listcat(context, statement);
            case "BLDINDEX", "BIX" -> buildIndex(context, statement);
            case "VERIFY", "VFY" -> {
                // 閉じ損ねた VSAM の終わりを直す命令である。置き場のファイルには要らない
            }
            default -> {
                print(context, "IDC3003I COMMAND NOT SUPPORTED YET: " + command);
                fail(12);
            }
        }
    }

    /**
     * {@code REPRO INFILE(dd) OUTFILE(dd)} と {@code INDATASET/OUTDATASET}。
     *
     * <p>書き先が VSAM のクラスターなら<b>足し込む</b>。同じ鍵がもうあれば、そのレコードは
     * 写さずに報せる ({@code REPLACE} を書けば置き換える)。VSAM でなければ書き直しである。
     */
    private void repro(ProgramContext context, String statement) {
        Path from = input(context, statement);
        Path to = target(context, statement, "OUTFILE|OFILE", "OUTDATASET|ODS", true);
        if (from == null || to == null) {
            print(context, "IDC3202I REPRO NEEDS AN INPUT AND AN OUTPUT");
            fail(12);
            return;
        }
        if (!Files.isReadable(from)) {
            print(context, "IDC3300I INPUT DATA SET NOT FOUND");
            fail(12);
            return;
        }
        byte[] bytes = readSound(context, from);
        String cluster = DataSetAttributes.read(to).cluster();
        if (cluster.isEmpty() && parameter(statement, "SKIP") == null
                && parameter(statement, "COUNT") == null) {
            DataSetAttributes supplied = DataSetAttributes.read(from);
            if (!Records.alike(supplied, Records.target(to, supplied))) {
                List<byte[]> all = Records.split(bytes, supplied);
                if (fitted(context, to, all, supplied)) {
                    print(context, "IDC0005I NUMBER OF RECORDS PROCESSED WAS " + all.size());
                }
                return;
            }
            writeSound(context, to, bytes);
            supplied.write(to);
            print(context, "IDC0005I NUMBER OF RECORDS PROCESSED WAS " + records(from, bytes));
            return;
        }
        List<byte[]> records = extent(Records.split(bytes, DataSetAttributes.read(from)),
                statement);
        DataSetAttributes attributes = DataSetAttributes.read(cluster.isEmpty() ? from : to);
        int longest = records.stream().mapToInt(each -> each.length).max().orElse(0);
        if (!cluster.isEmpty() && longest > attributes.recordLength()) {
            print(context, "IDC3302I ACTION ERROR: RECORD LENGTH " + longest
                    + " IS GREATER THAN " + attributes.recordLength());
            fail(12);
            return;
        }
        int refused = 0;
        if (cluster.startsWith("KSDS,")) {
            String[] parts = cluster.split(",");
            int length = number(parts[1], 0);
            int offset = number(parts[2], 0);
            boolean replacing = said(words(statement), "REPLACE") || said(words(statement), "REP");
            TreeMap<byte[], byte[]> held = new TreeMap<>(SortField::compareBytes);
            for (byte[] each : Records.split(readSound(context, to), attributes)) {
                held.put(SortField.slice(each, offset, length, (byte) 0), each);
            }
            for (byte[] each : records) {
                byte[] key = SortField.slice(each, offset, length, (byte) 0);
                if (held.containsKey(key) && !replacing) {
                    refused++;
                } else {
                    held.put(key, each);
                }
            }
            write(context, to, new ArrayList<>(held.values()), attributes);
        } else if (!cluster.isEmpty()) {
            List<byte[]> held = new ArrayList<>(Records.split(readSound(context, to), attributes));
            held.addAll(records);
            write(context, to, held, attributes);
        } else if (!Records.alike(attributes, Records.target(to, attributes))) {
            if (!fitted(context, to, records, attributes)) {
                return;
            }
        } else {
            write(context, to, records, attributes);
        }
        if (refused > 0) {
            print(context, "IDC3314I " + refused + " RECORD(S) WITH DUPLICATE KEYS NOT COPIED");
            fail(8);
        }
        print(context, "IDC0005I NUMBER OF RECORDS PROCESSED WAS " + (records.size() - refused));
    }

    /**
     * DD の記述に合わせて書く。固定長より短いレコードは 2 進ゼロで埋め、長ければ断る (暫定判断 P-206)。
     *
     * @return 書いたか
     */
    private boolean fitted(ProgramContext context, Path to, List<byte[]> records, DataSetAttributes supplied) {
        DataSetAttributes target = Records.target(to, supplied);
        int longest = supplied.format() == RecordFormat.FIXED ? supplied.recordLength()
                : records.stream().mapToInt(each -> each.length).max().orElse(0);
        if (target.format() == RecordFormat.FIXED && longest > target.recordLength()) {
            print(context, "IDC3302I ACTION ERROR: RECORD LENGTH " + longest
                    + " IS GREATER THAN " + target.recordLength());
            fail(12);
            return false;
        }
        // 改行で切った行は、もとは空白で埋まった 80 バイトのカードである
        byte fill = supplied.format() == RecordFormat.LINE ? context.codePage().space() : (byte) 0;
        Records.Framed framed = Records.fitted(to, records, supplied, target, fill);
        writeSound(context, to, framed.bytes());
        framed.attributes().write(to);
        return true;
    }

    private static void write(ProgramContext context, Path to, List<byte[]> records,
                              DataSetAttributes attributes) {
        writeSound(context, to,
                Records.join(records, attributes, context.codePage(), false).bytes());
        attributes.write(to);
    }

    /** {@code SKIP(n)} と {@code COUNT(n)} の分だけを取る。 */
    private static List<byte[]> extent(List<byte[]> records, String statement) {
        String skip = parameter(statement, "SKIP");
        String count = parameter(statement, "COUNT");
        int from = Math.min(records.size(), skip == null ? 0 : Math.max(0, number(skip, 0)));
        int many = count == null ? records.size() : Math.max(0, number(count, records.size()));
        return records.subList(from, Math.min(records.size(), from + many));
    }

    /** {@code PRINT INFILE(dd) [CHARACTER|HEX|DUMP] [SKIP(n)] [COUNT(n)]}。 */
    private void dump(ProgramContext context, String statement) {
        Path from = input(context, statement);
        if (from == null || !Files.isReadable(from)) {
            print(context, "IDC3300I INPUT DATA SET NOT FOUND");
            fail(12);
            return;
        }
        List<String> words = words(statement);
        boolean hex = said(words, "HEX") || said(words, "DUMP");
        List<byte[]> records = extent(Records.split(readSound(context, from),
                DataSetAttributes.read(from)), statement);
        for (int i = 0; i < records.size(); i++) {
            print(context, "RECORD " + (i + 1) + ": " + (hex
                    ? java.util.HexFormat.of().withUpperCase().formatHex(records.get(i))
                    : context.codePage().decode(records.get(i)).stripTrailing()));
        }
        print(context, "IDC0005I NUMBER OF RECORDS PROCESSED WAS " + records.size());
    }

    private static Path input(ProgramContext context, String statement) {
        return target(context, statement, "INFILE|IFILE", "INDATASET|IDS", false);
    }

    /** {@code DELETE 名前} と {@code DELETE (名前 名前)}。 */
    private void delete(ProgramContext context, String statement) {
        String rest = statement.substring(words(statement).get(0).length()).strip();
        List<String> names;
        List<String> options;
        if (rest.startsWith("(")) {
            int close = closing(rest, 0);
            names = words(rest.substring(1, close).replace(",", " "));
            options = words(rest.substring(Math.min(rest.length(), close + 1)));
        } else {
            options = words(rest);
            names = options.isEmpty() ? List.of() : List.of(options.get(0));
        }
        if (names.isEmpty()) {
            print(context, "IDC3202I DELETE NEEDS A NAME");
            fail(12);
            return;
        }
        for (String each : names) {
            String name = unwrap(each);
            // 世代データグループは、種類を書かなくても基底の名前で消せる
            if (said(options, "GDG") || said(options, "GENERATIONDATAGROUP")
                    || groupsOf(context).defined(name.toUpperCase(Locale.ROOT))) {
                deleteGroup(context, name, said(options, "FORCE") || said(options, "FRC"));
            } else {
                deleteOne(context, name);
            }
        }
    }

    /** VSAM の目録から消すのにあたるのは、ファイルを消すことである。 */
    private void deleteOne(ProgramContext context, String name) {
        Path path = context.catalog().resolve(name);
        if (!Files.exists(path)) {
            print(context, "IDC3012I ENTRY " + name + " NOT FOUND");
            // 消せなかったのは異常だが、後続の制御文は動く
            fail(8);
            return;
        }
        for (String each : dependents(path)) {
            Path dependent = path.resolveSibling(each);
            if (Files.exists(dependent)) {
                deleteOne(context, each);
            }
        }
        String[] index = DataSetAttributes.clusterOf(path).split(",");
        if (index[0].equals("AIX") && index.length == 5) {
            relate(path.resolveSibling(index[4]), path.getFileName().toString(), false);
        }
        remove(path);
        remove(DataSetAttributes.sidecarOf(path));
        remove(path.resolveSibling(path.getFileName() + ".aix"));
        print(context, "IDC0550I ENTRY (A) " + name + " DELETED");
    }

    /** 消すと一緒に消えるもの。基本クラスターの代替索引と、それを指す経路である。 */
    private static List<String> dependents(Path path) {
        String cluster = DataSetAttributes.clusterOf(path);
        if (!cluster.startsWith("KSDS,") && !cluster.startsWith(AlternateIndexPath.INDEX)) {
            return List.of();
        }
        String[] parts = cluster.split(",");
        List<String> out = new ArrayList<>(cluster.startsWith("KSDS,")
                ? List.of(parts).subList(3, parts.length) : List.of());
        String pointing = AlternateIndexPath.PATH + path.getFileName();
        try (var files = Files.list(path.toAbsolutePath().getParent())) {
            files.map(each -> each.getFileName().toString()).filter(each -> each.endsWith(".meta"))
                    .map(each -> each.substring(0, each.length() - ".meta".length()))
                    .filter(each -> pointing.equals(DataSetAttributes.clusterOf(path.resolveSibling(each))))
                    .sorted().forEach(out::add);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot list the entries around " + path, e);
        }
        return out;
    }

    /** 基本クラスターの覚え書きへ、代替索引の名前を足すか外す。 */
    private static void relate(Path base, String index, boolean adding) {
        DataSetAttributes attributes = DataSetAttributes.read(base);
        if (!attributes.cluster().startsWith("KSDS,")) {
            return;
        }
        List<String> parts = new ArrayList<>(List.of(attributes.cluster().split(",")));
        parts.subList(3, parts.size()).removeIf(index::equals);
        if (adding) {
            parts.add(index);
        }
        attributes.withCluster(String.join(",", parts)).write(base);
    }

    /**
     * {@code DEFINE ALTERNATEINDEX (NAME(名前) RELATE(基本クラスター) KEYS(長さ 位置) [UNIQUEKEY])}
     * (暫定判断 P-203)。
     *
     * <p>重複を許すかの既定は {@code NONUNIQUEKEY}、鍵の既定は 64 バイト、位置 0 である。
     * {@code NOUPGRADE} は受けるが、索引はいつもデータから組むので古くはならない。
     */
    private void defineIndex(ProgramContext context, String statement, Path path) {
        String relate = parameter(statement, "RELATE|REL");
        if (relate == null) {
            print(context, "IDC3202I DEFINE ALTERNATEINDEX NEEDS RELATE()");
            fail(12);
            return;
        }
        Path base = context.catalog().resolve(unwrap(relate));
        String cluster = DataSetAttributes.clusterOf(base);
        if (!Files.exists(base) || !cluster.startsWith("KSDS,")) {
            print(context, Files.exists(base) ? "IDC3202I RELATE(" + unwrap(relate) + ") IS NOT A KSDS"
                    : "IDC3012I ENTRY " + unwrap(relate) + " NOT FOUND");
            fail(12);
            return;
        }
        String keys = parameter(statement, "KEYS");
        List<String> parts = keys == null ? List.of("64", "0") : words(keys.replace(",", " "));
        int length = number(parts.get(0), 0);
        int offset = parts.size() > 1 ? number(parts.get(1), -1) : 0;
        DataSetAttributes attributes = DataSetAttributes.read(base);
        if (length < 1 || length > 255 || offset < 0 || offset + length > attributes.recordLength()) {
            print(context, "IDC3202I KEYS() DOES NOT FIT THE BASE CLUSTER RECORD");
            fail(12);
            return;
        }
        List<String> options = words(statement.replaceAll("[(),]", " "));
        boolean unique = said(options, "UNIQUEKEY") || said(options, "UNQK");
        writeBytes(path, new byte[0]);
        attributes.withCluster(AlternateIndexPath.INDEX + length + "," + offset + "," + (unique ? "U" : "N")
                + "," + base.getFileName()).write(path);
        relate(base, path.getFileName().toString(), true);
        defined(context);
    }

    /** {@code DEFINE PATH (NAME(名前) PATHENTRY(代替索引か基本クラスター))}。 */
    private void definePath(ProgramContext context, String statement, Path path) {
        String entry = parameter(statement, "PATHENTRY|PENT");
        Path target = entry == null ? null : context.catalog().resolve(unwrap(entry));
        String cluster = target == null || !Files.exists(target) ? "" : DataSetAttributes.clusterOf(target);
        if (!cluster.startsWith("KSDS,") && !cluster.startsWith(AlternateIndexPath.INDEX)) {
            print(context, entry == null ? "IDC3202I DEFINE PATH NEEDS PATHENTRY()"
                    : "IDC3012I ENTRY " + unwrap(entry) + " NOT FOUND");
            fail(12);
            return;
        }
        writeBytes(path, new byte[0]);
        DataSetAttributes.read(target).withCluster(AlternateIndexPath.PATH + target.getFileName()).write(path);
        defined(context);
    }

    private static void defined(ProgramContext context) {
        print(context, "IDC0508I DATA ALLOCATION STATUS FOR VOLUME LOCAL IS 0");
        print(context, "IDC0181I STORAGECLASS USED IS LOCAL");
    }

    /**
     * {@code BLDINDEX INDATASET(基本クラスター) OUTDATASET(代替索引か経路)}。
     *
     * <p>索引はデータから組むので、書き出すものは無い。確かめるのは、{@code UNIQUEKEY} の索引に
     * 同じ値のレコードが無いことである。
     */
    private void buildIndex(ProgramContext context, String statement) {
        String from = named(statement, "INFILE|IFILE", "INDATASET|IDS");
        String to = named(statement, "OUTFILE|OFILE", "OUTDATASET|ODS");
        if (from == null || to == null) {
            print(context, "IDC3202I BLDINDEX NEEDS AN INPUT AND AN OUTPUT");
            fail(12);
            return;
        }
        Path base = AlternateIndexPath.baseOf(context.catalog().resolve(from));
        Path index = context.catalog().resolve(to);
        String cluster = DataSetAttributes.clusterOf(index);
        if (cluster.startsWith(AlternateIndexPath.PATH)) {
            index = index.resolveSibling(cluster.substring(AlternateIndexPath.PATH.length()));
            cluster = DataSetAttributes.clusterOf(index);
        }
        String[] parts = cluster.split(",");
        if (!cluster.startsWith(AlternateIndexPath.INDEX) || !parts[4].equals(base.getFileName().toString())) {
            print(context, "IDC3202I " + to + " IS NOT AN ALTERNATE INDEX OVER " + from);
            fail(12);
            return;
        }
        if (parts[3].equals("U")) {
            java.util.Set<String> seen = new java.util.HashSet<>();
            int repeated = 0;
            for (byte[] each : Records.split(readSound(context, base), DataSetAttributes.read(base))) {
                byte[] key = SortField.slice(each, number(parts[2], 0), number(parts[1], 0), (byte) 0);
                if (!seen.add(java.util.HexFormat.of().formatHex(key))) {
                    repeated++;
                }
            }
            if (repeated > 0) {
                print(context, repeated + " RECORD(S) REPEAT AN ALTERNATE KEY OF THE UNIQUEKEY INDEX " + to);
                fail(8);
                return;
            }
        }
        print(context, "IDC0652I " + to + " SUCCESSFULLY BUILT");
    }

    private static String named(String statement, String byDd, String byName) {
        String written = parameter(statement, byDd);
        written = written == null ? parameter(statement, byName) : written;
        return written == null ? null : unwrap(written);
    }

    /**
     * {@code DEFINE CLUSTER (NAME(名前) ...)}。
     *
     * <p>作るのは<b>空のデータセットとその属性</b>である。{@code RECORDSIZE} と
     * {@code KEYS} と {@code INDEXED} を読み、サイドカーへ残す。
     */
    private void define(ProgramContext context, String statement) {
        String group = parameter(statement, "GDG|GENERATIONDATAGROUP");
        if (group != null) {
            defineGroup(context, group);
            return;
        }
        String name = parameter(statement, "NAME");
        if (name == null) {
            print(context, "IDC3202I DEFINE NEEDS NAME()");
            fail(12);
            return;
        }
        Path path = context.catalog().resolve(name);
        if (Files.exists(path)) {
            print(context, "IDC3013I DUPLICATE DATA SET NAME " + name);
            fail(12);
            return;
        }
        Matcher type = Pattern.compile("(?i)\\S+\\s+(ALTERNATEINDEX|AIX|PATH)\\b.*", Pattern.DOTALL)
                .matcher(statement.strip());
        if (type.matches()) {
            if (type.group(1).equalsIgnoreCase("PATH")) {
                definePath(context, statement, path);
            } else {
                defineIndex(context, statement, path);
            }
            return;
        }
        boolean clustered = parameter(statement, "CLUSTER|CL") != null;
        // クラスターの既定は 4089 である
        int length = clustered ? 4089 : 80;
        String size = parameter(statement, "RECORDSIZE|RECSZ");
        if (size != null) {
            // (平均 最大) の形である。切り出し方を決めるのは最大のほうである
            List<String> parts = words(size.replace(",", " "));
            length = number(parts.get(parts.size() - 1), length);
        }
        writeBytes(path, new byte[0]);
        new DataSetAttributes(RecordFormat.FIXED, length, context.codePage())
                .withCluster(clustered ? organization(statement) : "").write(path);
        print(context, "IDC0508I DATA ALLOCATION STATUS FOR VOLUME LOCAL IS 0");
        print(context, "IDC0181I STORAGECLASS USED IS LOCAL");
    }

    /** 編成と鍵。{@code KEYS} を書かない索引編成は、頭の 64 バイトが鍵である。 */
    private static String organization(String statement) {
        List<String> words = words(statement.replaceAll("[(),]", " "));
        if (said(words, "NONINDEXED") || said(words, "NIXD")) {
            return "ESDS";
        }
        if (said(words, "NUMBERED") || said(words, "NUMD")) {
            return "RRDS";
        }
        String keys = parameter(statement, "KEYS");
        List<String> parts = keys == null ? List.of("64", "0") : words(keys.replace(",", " "));
        return "KSDS," + parts.get(0) + "," + (parts.size() > 1 ? parts.get(1) : "0");
    }

    /**
     * {@code DEFINE GDG(NAME(基底名) LIMIT(数) [EMPTY|NOEMPTY] [SCRATCH|NOSCRATCH])}
     * (要件 FR-114)。
     *
     * <p>作るのは<b>データセットではなく登録</b>である。世代そのものはあとでジョブが
     * {@code 基底名(+1)} と書いて作る。だから {@code DEFINE GDG} をしただけでは置き場に
     * 何も現れない。
     *
     * <p>{@code LIMIT} は必須である。書き忘れたまま通すと、あふれる境目が無いことになり、
     * 実機なら制御文の誤りで止まるジョブが<b>世代を溜め続けて</b>動いてしまう。
     */
    private void defineGroup(ProgramContext context, String operands) {
        String name = parameter(operands, "NAME");
        if (name == null) {
            print(context, "IDC3202I DEFINE GDG NEEDS NAME()");
            fail(12);
            return;
        }
        name = unwrap(name).toUpperCase(Locale.ROOT);
        String limit = parameter(operands, "LIMIT");
        int kept = limit == null ? 0 : number(unwrap(limit), 0);
        if (kept <= 0) {
            print(context, "IDC3202I DEFINE GDG NEEDS LIMIT()");
            fail(12);
            return;
        }
        GenerationDataGroup groups = groupsOf(context);
        if (groups.defined(name)) {
            print(context, "IDC3013I DUPLICATE DATA SET NAME " + name);
            fail(12);
            return;
        }
        List<String> options = words(operands.replace(",", " "));
        groups.define(new GenerationDataGroup.Definition(name, kept,
                said(options, "EMPTY"), said(options, "SCRATCH")));
        print(context, "IDC0508I DATA ALLOCATION STATUS FOR VOLUME LOCAL IS 0");
        print(context, "IDC0181I STORAGECLASS USED IS LOCAL");
    }

    /**
     * {@code DELETE 基底名 GDG [FORCE]} (要件 FR-114)。
     *
     * <p>世代が残っている基底は {@code FORCE} を書かないと消せない。書かずに消せると、
     * <b>誰も名前で指せない世代</b>が置き場に残る。ホストが同じ守りを入れているのは
     * そのためである。
     */
    private void deleteGroup(ProgramContext context, String name, boolean force) {
        GenerationDataGroup groups = groupsOf(context);
        String base = name.toUpperCase(Locale.ROOT);
        if (!groups.defined(base)) {
            print(context, "IDC3012I ENTRY " + base + " NOT FOUND");
            fail(8);
            return;
        }
        Path volume = context.catalog().directory();
        SystemCatalog system = new SystemCatalog(volume);
        List<Integer> generations = GenerationDataGroup.generations(volume, system, base);
        if (!generations.isEmpty() && !force) {
            print(context, "IDC3211I ENTRY " + base + " IS NOT EMPTY - FORCE IS REQUIRED");
            fail(8);
            return;
        }
        for (int generation : generations) {
            String victim = GenerationDataGroup.nameOf(base, generation);
            Path path = volume.resolve(victim);
            remove(path);
            remove(DataSetAttributes.sidecarOf(path));
            system.forget(victim);
            print(context, "IDC0550I ENTRY (A) " + victim + " DELETED");
        }
        groups.undefine(base);
        print(context, "IDC0550I ENTRY (B) " + base + " DELETED");
    }

    /** 世代データグループの登録。置き場の上に載っている。 */
    private static GenerationDataGroup groupsOf(ProgramContext context) {
        return new GenerationDataGroup(context.catalog().directory());
    }

    /** その語が書いてあるか。{@code NOEMPTY} は {@code EMPTY} ではない。 */
    private static boolean said(List<String> words, String word) {
        return words.stream().anyMatch(each -> each.equalsIgnoreCase(word));
    }

    /** {@code LISTCAT}。目録の一覧にあたるのは、置き場にあるファイルの一覧である。 */
    private void listcat(ProgramContext context, String statement) {
        String entries = parameter(statement, "ENTRIES|ENT");
        String level = parameter(statement, "LEVEL|LVL");
        Path directory = context.catalog().directory();
        GenerationDataGroup groups = groupsOf(context);
        // 並べるのは目録である。置き場に残っていても、載っていなければ名前では引けない
        SystemCatalog system = new SystemCatalog(directory);
        List<String> names = new ArrayList<>();
        if (entries != null) {
            for (String entry : words(entries.replace(",", " "))) {
                names.add(unwrap(entry));
            }
        } else {
            for (String name : listing(directory, context.codePage())) {
                if (system.isCataloged(name)) {
                    names.add(name);
                }
            }
            // 基底は置き場にファイルを持たないので、登録のほうから足す (要件 FR-114)
            names.addAll(groups.bases());
            names.sort(PartitionedDataSet.order(context.codePage()));
        }
        if (level != null) {
            String prefix = unwrap(level).toUpperCase(Locale.ROOT) + ".";
            names.removeIf(name -> !name.toUpperCase(Locale.ROOT).startsWith(prefix));
        }
        for (String name : names) {
            Path path = context.catalog().resolve(name);
            if (groups.defined(name)) {
                // 基底は置き場に実体を持たない。登録だけがある (要件 FR-114)
                print(context, "GDG ----------- " + name);
            } else if (Files.exists(path) && system.isCataloged(name)) {
                String cluster = DataSetAttributes.clusterOf(path);
                print(context, (cluster.isEmpty() ? "NONVSAM ------- "
                        : cluster.startsWith(AlternateIndexPath.INDEX) ? "AIX ----------- "
                        : cluster.startsWith(AlternateIndexPath.PATH) ? "PATH ---------- "
                        : "CLUSTER ------- ") + name);
            } else {
                print(context, "IDC3012I ENTRY " + name + " NOT FOUND");
                fail(4);
            }
        }
    }

    /**
     * 置き場にある名前を並べる。
     *
     * <p>並べ方は<b>コードページの順</b>である (要件 FR-053)。目録の並びは名前を
     * そのまま比べた順であり、EBCDIC では英字が数字より前に来る。Java の順で並べると
     * {@code A.PAY1} と {@code A.PAYA} が逆に出る。区分データセットのディレクトリと
     * 同じ決まりなので、同じ場所から引く。
     */
    private static List<String> listing(Path directory, CodePage codePage) {
        List<String> names = new ArrayList<>();
        if (!Files.isDirectory(directory)) {
            return names;
        }
        try (var stream = Files.list(directory)) {
            stream.map(path -> path.getFileName().toString())
                    // 点で始まるのは覚え書きである。データセットの名前は点で始まらない
                    .filter(name -> !name.endsWith(".meta") && !name.endsWith(".aix") && !name.startsWith("."))
                    .forEach(names::add);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot list " + directory, e);
        }
        names.sort(PartitionedDataSet.order(codePage));
        return names;
    }

    // ---- 制御文の読み取り ----

    /**
     * {@code INFILE(dd)} なら DD 名、{@code INDATASET(名前)} ならデータセット名である。
     *
     * @param writing 書き先か。書き先は<b>無くてよい</b> — これから作るのだから
     */
    private static Path target(ProgramContext context, String statement, String byDd,
                               String byName, boolean writing) {
        String dd = parameter(statement, byDd);
        if (dd != null) {
            return writing ? created(context, unwrap(dd)) : opened(context, unwrap(dd));
        }
        String name = parameter(statement, byName);
        if (name == null) {
            return null;
        }
        return writing ? created(context, unwrap(name)) : opened(context, unwrap(name));
    }

    /**
     * {@code 鍵(値)} の値。書かれていなければ {@code null}。
     *
     * @param keys 綴りと省いた綴りを {@code |} でつないだもの
     */
    private static String parameter(String statement, String keys) {
        for (String key : keys.split("\\|")) {
            String value = one(statement, key);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String one(String statement, String key) {
        String upper = statement.toUpperCase(Locale.ROOT);
        int at = 0;
        while (true) {
            at = upper.indexOf(key, at);
            if (at < 0) {
                return null;
            }
            int after = at + key.length();
            boolean standalone = at == 0 || !Character.isLetterOrDigit(upper.charAt(at - 1));
            // 鍵と括弧の間は空いていてもよい
            int paren = after;
            while (paren < statement.length() && statement.charAt(paren) == ' ') {
                paren++;
            }
            if (standalone && paren < statement.length() && statement.charAt(paren) == '(') {
                return statement.substring(paren + 1, closing(statement, paren));
            }
            at = after;
        }
    }

    /** 対応する閉じ括弧の位置。 */
    private static int closing(String text, int open) {
        int depth = 0;
        for (int i = open; i < text.length(); i++) {
            if (text.charAt(i) == '(') {
                depth++;
            } else if (text.charAt(i) == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return text.length();
    }

    private static String unwrap(String text) {
        String value = text.trim();
        while (value.startsWith("(") && value.endsWith(")")) {
            value = value.substring(1, value.length() - 1).trim();
        }
        // 括弧の中に修飾語が続く形 (名前 CLUSTER) は、先頭だけが名前である
        int blank = value.indexOf(' ');
        return blank < 0 ? value : value.substring(0, blank);
    }

    private static List<String> words(String text) {
        List<String> out = new ArrayList<>();
        for (String word : text.split("[\\s]+")) {
            if (!word.isEmpty()) {
                out.add(word);
            }
        }
        return out;
    }

    private static int number(String text, int fallback) {
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int records(Path from, byte[] bytes) {
        DataSetAttributes attributes = DataSetAttributes.read(from);
        if (attributes.format() == RecordFormat.FIXED && attributes.recordLength() > 0) {
            return (bytes.length + attributes.recordLength() - 1) / attributes.recordLength();
        }
        return lines(bytes, attributes.codePage()).size();
    }

    private static void remove(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot delete " + path, e);
        }
    }

    private void fail(int code) {
        last = Math.max(last, code);
        highest = Math.max(highest, code);
    }
}
