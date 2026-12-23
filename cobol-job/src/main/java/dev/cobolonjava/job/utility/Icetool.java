package dev.cobolonjava.job.utility;

import dev.cobolonjava.runtime.codepage.CodePage;
import dev.cobolonjava.runtime.file.DataSetAttributes;
import dev.cobolonjava.runtime.file.DataSetCatalog;
import dev.cobolonjava.runtime.file.RecordFormat;
import dev.cobolonjava.runtime.program.ProgramContext;
import dev.cobolonjava.runtime.sort.SortKey;
import dev.cobolonjava.runtime.sort.SortWork;
import dev.cobolonjava.runtime.storage.DataView;
import dev.cobolonjava.runtime.storage.Storage;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * {@code ICETOOL} (要件 FR-137)。
 *
 * <p>{@code TOOLIN} に書いた操作を上から順に実行する道具である。整列そのものは持たず、
 * <b>{@code SORT} を呼び出す</b>。だから鍵の扱いが 2 か所に分かれない。
 * {@code ICETOOL} が足しているのは「同じ入力を何度も通す」「重なりを見つける」
 * 「数える」という、整列の周りの仕事である。
 *
 * <h2>操作ごとに復帰コードが立ち、いちばん大きいものが残る</h2>
 * <p>{@code MODE STOP} (既定) なら、失敗した操作のところで打ち切る。
 * {@code MODE CONTINUE} なら最後まで通す。「消してから作る」のような並びが
 * 成り立つかどうかがこれで変わる。
 *
 * <h2>操作は「数を答えるもの」と「形を変えるもの」に分かれる (暫定判断 P-047 の解消)</h2>
 * <p>{@code COUNT} / {@code STATS} / {@code RANGE} / {@code UNIQUE} / {@code VERIFY} は
 * <b>データセットを作らない</b>。答えは覚え書きの行と復帰コードだけである。だから
 * {@code TO} を持たず、{@code MODE CONTINUE} と組み合わせて「入力が空なら後を飛ばす」
 * のような並びを作るために使われる。
 *
 * <p>{@code COPY} / {@code SORT} / {@code MERGE} / {@code SELECT} / {@code SPLICE} /
 * {@code SUBSET} / {@code RESIZE} は書き先を持つ。このうち {@code SPLICE} と
 * {@code RESIZE} は<b>レコードの中身と長さを変える</b>ので、書き先の様式が入力と違う。
 */
public final class Icetool extends UtilityProgram {

    /** 操作を書く入り口。 */
    private static final String TOOLIN = "TOOLIN";
    /** 覚え書きの出し先。 */
    private static final String TOOLMSG = "TOOLMSG";
    /** 呼び出した {@code SORT} の覚え書きの出し先。 */
    private static final String DFSMSG = "DFSMSG";

    private int highest;
    /** 失敗した操作のところで打ち切るか。 */
    private boolean stopping = true;
    /** いま動いている操作の復帰コード。 */
    private int code;

    @Override
    public void run(Storage storage, ProgramContext context, DataView[] arguments) {
        highest = 0;
        boolean scanning = false;
        for (String statement : statements(control(context, TOOLIN))) {
            List<String> words = words(statement);
            if (!words.isEmpty() && words.get(0).equalsIgnoreCase("MODE")) {
                // MODE は打ち切りも解く。次の MODE までが 1 つの区切りである
                print(context, TOOLMSG, "ICE627I MODE");
                mode(context, words);
                scanning = words.size() > 1 && words.get(1).equalsIgnoreCase("SCAN");
                continue;
            }
            if (scanning) {
                continue;
            }
            code = 0;
            execute(context, statement);
            if (stopping && code >= 8) {
                print(context, TOOLMSG, "ICE602I OPERATION SEQUENCE STOPPED");
                scanning = true;
            }
        }
        print(context, TOOLMSG, "ICE052I 0 END OF ICETOOL. RETURN CODE IS " + highest);
        context.setReturnCode(highest);
    }

    /**
     * 操作をつなぐ。
     *
     * <p>行末のハイフンは次へ続く。1 桁目の {@code *} は注釈である。
     */
    private static List<String> statements(List<String> lines) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : lines) {
            if (line.startsWith("*")) {
                continue;
            }
            String text = line.strip();
            if (text.isEmpty()) {
                continue;
            }
            boolean continued = text.endsWith("-");
            if (continued) {
                text = text.substring(0, text.length() - 1).stripTrailing();
            }
            current.append(current.isEmpty() ? "" : " ").append(text);
            if (!continued) {
                out.add(current.toString());
                current.setLength(0);
            }
        }
        if (!current.isEmpty()) {
            out.add(current.toString());
        }
        return out;
    }

    private void execute(ProgramContext context, String statement) {
        List<String> words = words(statement);
        if (words.isEmpty()) {
            return;
        }
        String operator = words.get(0).toUpperCase(Locale.ROOT);
        print(context, TOOLMSG, "ICE627I " + operator);
        String unknown = unknownOperand(operator, statement);
        if (unknown != null) {
            // 読み飛ばすと、頼まれたことをせずに正常で終わる
            print(context, TOOLMSG, "ICE600I " + operator + " OPERAND IS NOT SUPPORTED YET: "
                    + unknown);
            fail(12);
            return;
        }
        switch (operator) {
            case "COPY" -> copy(context, statement);
            case "SORT" -> sort(context, statement);
            case "COUNT" -> count(context, statement);
            case "DISPLAY" -> display(context, statement);
            case "OCCUR", "OCCURS" -> occur(context, statement);
            case "SELECT" -> select(context, statement);
            case "MERGE" -> merge(context, statement);
            case "STATS" -> stats(context, statement);
            case "RANGE" -> range(context, statement);
            case "UNIQUE" -> unique(context, statement);
            case "VERIFY" -> verify(context, statement);
            case "SPLICE" -> splice(context, statement);
            case "SUBSET" -> subset(context, statement);
            case "RESIZE" -> resize(context, statement);
            case "DEFAULTS" -> print(context, TOOLMSG, "ICE628I DEFAULTS ARE IN EFFECT");
            default -> {
                print(context, TOOLMSG, "ICE600I OPERATOR IS NOT SUPPORTED YET: " + operator);
                fail(12);
            }
        }
    }

    /** 操作ごとに書ける語。{@code VSAMTYPE} はどれにも書ける。 */
    private static final Map<String, Set<String>> OPERANDS = Map.ofEntries(
            Map.entry("COPY", Set.of("FROM", "TO", "USING", "SERIAL")),
            Map.entry("SORT", Set.of("FROM", "TO", "USING", "SERIAL")),
            Map.entry("MERGE", Set.of("FROM", "TO", "USING", "SERIAL")),
            Map.entry("COUNT", Set.of("FROM", "EMPTY", "NOTEMPTY", "HIGHER", "LOWER", "EQUAL",
                    "NOTEQUAL", "RC4", "RC8", "RC12", "SUB", "ADD")),
            Map.entry("DISPLAY", Set.of("FROM", "LIST", "ON", "TITLE", "BLANK")),
            Map.entry("OCCUR", Set.of("FROM", "LIST", "ON", "TITLE", "BLANK", "ALLDUPS", "NODUPS",
                    "HIGHER", "LOWER", "EQUAL")),
            Map.entry("OCCURS", Set.of("FROM", "LIST", "ON", "TITLE", "BLANK", "ALLDUPS", "NODUPS",
                    "HIGHER", "LOWER", "EQUAL")),
            Map.entry("SELECT", Set.of("FROM", "TO", "DISCARD", "ON", "ALLDUPS", "NODUPS",
                    "HIGHER", "LOWER", "EQUAL", "FIRST", "LAST", "FIRSTDUP", "LASTDUP")),
            Map.entry("STATS", Set.of("FROM", "ON")),
            Map.entry("RANGE", Set.of("FROM", "ON", "HIGHER", "LOWER", "EQUAL", "NOTEQUAL")),
            Map.entry("UNIQUE", Set.of("FROM", "ON")),
            Map.entry("VERIFY", Set.of("FROM", "ON", "NOSIGN", "LIMIT")),
            Map.entry("SPLICE", Set.of("FROM", "TO", "ON", "WITH", "WITHALL", "WITHANY",
                    "WITHEACH", "KEEPNODUPS", "KEEPBASE")),
            Map.entry("SUBSET", Set.of("FROM", "TO", "DISCARD", "KEEP", "REMOVE", "INPUT",
                    "OUTPUT", "HEADER", "TRAILER", "FIRST", "LAST", "RRN")),
            Map.entry("RESIZE", Set.of("FROM", "TO", "TOLEN")));

    /**
     * 書けない語。
     *
     * @return 無ければ {@code null}
     */
    private static String unknownOperand(String operator, String statement) {
        Set<String> known = OPERANDS.get(operator);
        if (known == null) {
            return null;
        }
        // 引用符の中と括弧の中を落とせば、語だけが残る
        StringBuilder bare = new StringBuilder();
        int depth = 0;
        boolean quoted = false;
        for (char c : statement.toCharArray()) {
            if (c == '\'') {
                quoted = !quoted;
            } else if (!quoted && c == '(') {
                depth++;
            } else if (!quoted && c == ')') {
                depth--;
                bare.append(' ');
            } else if (!quoted && depth == 0) {
                bare.append(c);
            }
        }
        List<String> words = words(bare.toString());
        for (String word : words.subList(1, words.size())) {
            String key = word.toUpperCase(Locale.ROOT);
            if (!known.contains(key) && !key.equals("VSAMTYPE")) {
                return key;
            }
        }
        return null;
    }

    /** {@code MODE STOP} と {@code MODE CONTINUE} と {@code MODE SCAN}。 */
    private void mode(ProgramContext context, List<String> words) {
        String written = words.size() < 2 ? "" : words.get(1).toUpperCase(Locale.ROOT);
        switch (written) {
            case "STOP" -> stopping = true;
            case "CONTINUE" -> stopping = false;
            case "SCAN" -> {
                // 次の MODE まで、綴りを見るだけで動かさない
            }
            default -> {
                print(context, TOOLMSG, "ICE600I MODE IS NOT VALID: " + written);
                fail(12);
            }
        }
    }

    // ---- 写しと整列 ----

    /** {@code COPY FROM(dd) TO(dd,...) [USING(cccc)]}。 */
    private void copy(ProgramContext context, String statement) {
        transfer(context, statement, false);
    }

    /** {@code SORT FROM(dd) TO(dd,...) USING(cccc)}。 */
    private void sort(ProgramContext context, String statement) {
        transfer(context, statement, true);
    }

    /**
     * 入力を出力へ通す。
     *
     * <p>{@code USING} があれば {@code SORT} を呼び、その制御文で通す。無ければそのまま
     * 写す。<b>整列の規則を持たない</b>のがこの道具の要点である。
     */
    private void transfer(ProgramContext context, String statement, boolean sorting) {
        Path from = ddOf(context, statement, "FROM");
        List<Path> to = ddsOf(context, statement, "TO");
        String using = parameter(statement, "USING");
        if (from == null || to.isEmpty()) {
            print(context, TOOLMSG, "ICE601I THE OPERATION NEEDS FROM AND TO");
            fail(12);
            return;
        }
        if (sorting && using == null) {
            print(context, TOOLMSG, "ICE601I SORT NEEDS USING");
            fail(12);
            return;
        }
        if (!Files.isReadable(from)) {
            print(context, TOOLMSG, "ICE603I INPUT DATA SET NOT FOUND");
            fail(12);
            return;
        }
        if (using != null) {
            int code = delegate(context, List.of(from), to.get(0), using, false, !sorting);
            fail(code);
            if (code >= 12) {
                return;
            }
        } else {
            copyBytes(context, from, to.get(0));
        }
        for (int i = 1; i < to.size(); i++) {
            copyBytes(context, to.get(0), to.get(i));
        }
        print(context, TOOLMSG, "ICE606I RECORDS PROCESSED: " + recordsIn(context, to.get(0)));
    }

    /**
     * {@code SORT} を呼ぶ (要件 FR-137)。
     *
     * <p>DD 名を付け替えた目録を渡すだけである。{@code SORT} から見れば普通に
     * {@code SORTIN} を読んで {@code SORTOUT} へ書いている。
     *
     * @param merging {@code MERGE} なら入力を {@code SORTINnn} へ結び付ける
     * @param copying {@code COPY} なら {@code OPTION COPY} を渡す。制御文に {@code SORT} は要らない
     * @param using {@code USING(cccc)} の名前。制御文は {@code ccccCNTL} にある
     * @return 呼び先の復帰コード
     */
    private int delegate(ProgramContext context, List<Path> from, Path to, String using,
                         boolean merging, boolean copying) {
        DataSetCatalog catalog = new DataSetCatalog(context.catalog().directory());
        if (merging) {
            for (int i = 0; i < from.size(); i++) {
                catalog.assign(String.format("SORTIN%02d", i + 1), from.get(i));
            }
        } else {
            catalog.assign("SORTIN", from.get(0));
        }
        catalog.assign("SORTOUT", to);
        catalog.assign("SYSIN", context.catalog().resolve(using + "CNTL"));
        if (context.catalog().isAssigned("SYMNAMES")) {
            catalog.assign("SYMNAMES", context.catalog().resolve("SYMNAMES"));
        }
        if (context.catalog().isAssigned(DFSMSG)) {
            catalog.assign("SYSPRINT", context.catalog().resolve(DFSMSG));
        }
        ProgramContext sub = context.withCatalog(catalog);
        new Dfsort(copying).runFresh(sub, new DataView[0]);
        return sub.returnCode();
    }

    // ---- 数える ----

    /**
     * {@code COUNT FROM(dd)}。
     *
     * <p>{@code EMPTY} などを書けば、<b>その条件に当てはまるとき</b>に復帰コードが立つ
     * (DFSORT の手引きの「COUNT operator」)。既定は 12 で、{@code RC4} と {@code RC8} で変わる。
     * 「入力が空なら後続を飛ばす」という並びがこれで書ける。
     */
    private void count(ProgramContext context, String statement) {
        Path from = ddOf(context, statement, "FROM");
        if (from == null || !Files.isReadable(from)) {
            print(context, TOOLMSG, "ICE603I INPUT DATA SET NOT FOUND");
            fail(12);
            return;
        }
        int records = Math.max(0, recordsIn(context, from) - amount(statement, "SUB"))
                + amount(statement, "ADD");
        print(context, TOOLMSG, "ICE628I RECORD COUNT: " + records);
        Boolean met = expectation(statement, records);
        if (met != null && met) {
            print(context, TOOLMSG, "ICE607I THE RECORD COUNT MEETS THE CRITERION");
            fail(hasWord(statement, "RC4") ? 4 : hasWord(statement, "RC8") ? 8 : 12);
        }
    }

    private static int amount(String statement, String key) {
        String written = parameter(statement, key);
        return written == null ? 0 : number(written, 0);
    }

    /**
     * 件数についての条件に当てはまるか。
     *
     * @return 書かれていなければ {@code null}
     */
    private static Boolean expectation(String statement, int records) {
        if (hasWord(statement, "EMPTY")) {
            return records == 0;
        }
        if (hasWord(statement, "NOTEMPTY")) {
            return records > 0;
        }
        String higher = parameter(statement, "HIGHER");
        if (higher != null) {
            return records > number(higher, -1);
        }
        String lower = parameter(statement, "LOWER");
        if (lower != null) {
            return records < number(lower, -1);
        }
        String equal = parameter(statement, "EQUAL");
        if (equal != null) {
            return records == number(equal, -1);
        }
        String other = parameter(statement, "NOTEQUAL");
        if (other != null) {
            return records != number(other, -1);
        }
        return null;
    }

    // ---- 見せる ----

    /** {@code DISPLAY FROM(dd) LIST(dd) ON(p,l,fmt)...}。 */
    private void display(ProgramContext context, String statement) {
        Path from = ddOf(context, statement, "FROM");
        String list = name(statement, "LIST");
        List<SortField> fields = fieldsOf(context, statement);
        if (from == null || list == null || fields == null) {
            fail(12);
            return;
        }
        if (!Files.isReadable(from)) {
            print(context, TOOLMSG, "ICE603I INPUT DATA SET NOT FOUND");
            fail(12);
            return;
        }
        String title = quoted(statement, "TITLE");
        if (title != null) {
            print(context, list, title);
        }
        CodePage codePage = context.codePage();
        for (byte[] record : recordsOf(context, from)) {
            List<String> columns = new ArrayList<>();
            for (SortField field : fields) {
                columns.add(shown(record, field, codePage));
            }
            print(context, list, String.join("  ", columns));
        }
    }

    /**
     * {@code OCCUR FROM(dd) LIST(dd) ON(p,l,fmt) ON(VALCNT)}。
     *
     * <p>違う値を並べる。件数は {@code ON(VALCNT)} を書いたときに付く。どの値が何件あるかを知りたいだけのときに、整列と
     * 数え上げをジョブへ書かずに済む。
     */
    private void occur(ProgramContext context, String statement) {
        Path from = ddOf(context, statement, "FROM");
        String list = name(statement, "LIST");
        List<SortField> fields = fieldsOf(context, statement);
        if (from == null || list == null || fields == null || fields.isEmpty()) {
            fail(12);
            return;
        }
        if (!Files.isReadable(from)) {
            print(context, TOOLMSG, "ICE603I INPUT DATA SET NOT FOUND");
            fail(12);
            return;
        }
        CodePage codePage = context.codePage();
        String title = quoted(statement, "TITLE");
        if (title != null) {
            print(context, list, title);
        }
        boolean counted = allOf(statement, "ON").stream().anyMatch(Icetool::isCount);
        for (List<byte[]> group : groups(ordered(recordsOf(context, from), fields, codePage),
                fields, codePage)) {
            Boolean met = expectation(statement, group.size());
            boolean keep = met != null ? met
                    : hasWord(statement, "ALLDUPS") ? group.size() > 1
                    : !hasWord(statement, "NODUPS") || group.size() == 1;
            if (!keep) {
                continue;
            }
            List<String> columns = new ArrayList<>();
            for (SortField field : fields) {
                columns.add(shown(group.get(0), field, codePage));
            }
            if (counted) {
                columns.add(String.format("%15d", group.size()));
            }
            print(context, list, String.join("  ", columns));
        }
    }

    /** {@code ON(VALCNT)}。場所ではなく件数を言う。 */
    private static boolean isCount(List<String> parts) {
        return parts.size() == 1 && parts.get(0).equalsIgnoreCase("VALCNT");
    }

    // ---- 選ぶ ----

    /**
     * {@code SELECT FROM(dd) TO(dd) ON(p,l,fmt) 選び方}。
     *
     * <p>重なりを見つけるのがこの操作である。{@code ALLDUPS} は重なっているものすべて、
     * {@code NODUPS} は 1 件しかないもの、{@code FIRST} と {@code LAST} は各組の端である。
     */
    private void select(ProgramContext context, String statement) {
        Path from = ddOf(context, statement, "FROM");
        List<Path> to = ddsOf(context, statement, "TO");
        List<Path> discard = ddsOf(context, statement, "DISCARD");
        List<SortField> fields = fieldsOf(context, statement);
        if (from == null || (to.isEmpty() && discard.isEmpty()) || fields == null
                || fields.isEmpty()) {
            print(context, TOOLMSG, "ICE601I SELECT NEEDS FROM, TO AND ON");
            fail(12);
            return;
        }
        if (!Files.isReadable(from)) {
            print(context, TOOLMSG, "ICE603I INPUT DATA SET NOT FOUND");
            fail(12);
            return;
        }
        DataSetAttributes attributes = DataSetAttributes.read(from);
        CodePage codePage = context.codePage();
        List<byte[]> records = ordered(recordsOf(context, from), fields, codePage);
        List<byte[]> chosen = new ArrayList<>();
        List<byte[]> rest = new ArrayList<>();
        for (List<byte[]> group : groups(records, fields, codePage)) {
            for (int i = 0; i < group.size(); i++) {
                Boolean keep = chooses(statement, i, group.size());
                if (keep == null) {
                    print(context, TOOLMSG, "ICE601I SELECT NEEDS A WAY TO CHOOSE");
                    fail(12);
                    return;
                }
                (keep ? chosen : rest).add(group.get(i));
            }
        }
        put(context, to, chosen, attributes, false);
        put(context, discard, rest, attributes, false);
        print(context, TOOLMSG, "ICE606I RECORDS SELECTED: " + chosen.size());
    }

    /**
     * 組の中の 1 本を選ぶか。
     *
     * <p>{@code FIRST(n)} は先頭の n 本、{@code FIRSTDUP(n)} と {@code LASTDUP} は
     * <b>2 本以上ある組</b>だけを見る。
     *
     * @param index 組の中で何本目か。0 から
     * @param size 組の大きさ
     * @return 選び方が書かれていなければ {@code null}
     */
    private static Boolean chooses(String statement, int index, int size) {
        if (mentions(statement, "FIRST")) {
            return index < extent(statement, "FIRST");
        }
        if (mentions(statement, "FIRSTDUP")) {
            return size > 1 && index < extent(statement, "FIRSTDUP");
        }
        if (hasWord(statement, "LAST")) {
            return index == size - 1;
        }
        if (hasWord(statement, "LASTDUP")) {
            return size > 1 && index == size - 1;
        }
        if (hasWord(statement, "ALLDUPS")) {
            return size > 1;
        }
        if (hasWord(statement, "NODUPS")) {
            return size == 1;
        }
        return expectation(statement, size);
    }

    /** 鍵が等しいものをまとめる。並べ替えたあとなので隣り合っている。 */
    private static List<List<byte[]>> groups(List<byte[]> records, List<SortField> fields,
                                             CodePage codePage) {
        List<List<byte[]>> out = new ArrayList<>();
        for (byte[] record : records) {
            if (!out.isEmpty() && sameKey(out.get(out.size() - 1).get(0), record, fields,
                    codePage)) {
                out.get(out.size() - 1).add(record);
                continue;
            }
            List<byte[]> group = new ArrayList<>();
            group.add(record);
            out.add(group);
        }
        return out;
    }

    private static boolean sameKey(byte[] left, byte[] right, List<SortField> fields,
                                   CodePage codePage) {
        for (SortField field : fields) {
            if (field.compare(left, right, codePage) != 0) {
                return false;
            }
        }
        return true;
    }

    /** 並べ替えは {@link SortWork} に任せる。COBOL の {@code SORT} と同じ道である。 */
    private static List<byte[]> ordered(List<byte[]> records, List<SortField> fields,
                                        CodePage codePage) {
        List<SortKey> keys = new ArrayList<>();
        for (SortField field : fields) {
            keys.add(field.key(codePage));
        }
        SortWork work = new SortWork(keys, codePage);
        records.forEach(work::release);
        work.sort();
        return new ArrayList<>(work.all());
    }

    // ---- 併合 ----

    /**
     * {@code MERGE FROM(dd,dd,...) TO(dd) USING(cccc)} (要件 FR-137)。
     *
     * <p>{@code SORT} と同じく {@code SORT} ユーティリティへ渡す。違うのは入力が
     * 2 つ以上あることだけで、{@code SORTIN01} から順に結び付ける。<b>すでに整列済みの
     * ものを突き合わせる</b>ので、入力が並んでいなければ答えは狂う。それを見張るのは
     * ホストでも呼び先の仕事である。
     */
    private void merge(ProgramContext context, String statement) {
        List<Path> from = readsOf(context, statement, "FROM");
        List<Path> to = ddsOf(context, statement, "TO");
        String using = parameter(statement, "USING");
        if (from.isEmpty() || to.isEmpty() || using == null) {
            print(context, TOOLMSG, "ICE601I MERGE NEEDS FROM, TO AND USING");
            fail(12);
            return;
        }
        for (Path path : from) {
            if (!Files.isReadable(path)) {
                print(context, TOOLMSG, "ICE603I INPUT DATA SET NOT FOUND");
                fail(12);
                return;
            }
        }
        int code = delegate(context, from, to.get(0), using, true, false);
        fail(code);
        if (code >= 12) {
            return;
        }
        for (int i = 1; i < to.size(); i++) {
            copyBytes(context, to.get(0), to.get(i));
        }
        print(context, TOOLMSG, "ICE606I RECORDS PROCESSED: " + recordsIn(context, to.get(0)));
    }

    // ---- 数を答える ----

    /**
     * {@code STATS FROM(dd) ON(p,l,fmt)...} (要件 FR-137)。
     *
     * <p>場所ごとに最小・最大・平均・合計を出す。<b>データセットは作らない</b>。
     * 「金額欄の合計が締めの数と合うか」を、整列を書かずに 1 行で確かめるのに使う。
     *
     * <p>平均は小数を切り捨てる。ホストの {@code ICETOOL} も整数で出す。
     */
    private void stats(ProgramContext context, String statement) {
        Path from = ddOf(context, statement, "FROM");
        List<SortField> fields = fieldsOf(context, statement);
        List<byte[]> records = input(context, from, fields);
        if (records == null || broken(context, records, fields)) {
            return;
        }
        CodePage codePage = context.codePage();
        for (SortField field : fields) {
            if (records.isEmpty()) {
                print(context, TOOLMSG, "ICE609I 0 THERE ARE NO RECORDS TO REPORT ON");
                continue;
            }
            BigDecimal least = null;
            BigDecimal most = null;
            BigDecimal total = BigDecimal.ZERO;
            for (byte[] record : records) {
                BigDecimal value = field.number(record, codePage).toBigDecimal();
                least = least == null || value.compareTo(least) < 0 ? value : least;
                most = most == null || value.compareTo(most) > 0 ? value : most;
                total = total.add(value);
            }
            BigDecimal average = total.divide(BigDecimal.valueOf(records.size()), 0,
                    RoundingMode.DOWN);
            print(context, TOOLMSG, "ICE607I 0 MINIMUM: " + least.toPlainString()
                    + ", MAXIMUM: " + most.toPlainString());
            print(context, TOOLMSG, "ICE608I 0 AVERAGE: " + average.toPlainString()
                    + ", TOTAL: " + total.toPlainString());
        }
    }

    /**
     * {@code RANGE FROM(dd) ON(p,l,fmt) HIGHER(n)/LOWER(n)/EQUAL(n)/NOTEQUAL(n)}。
     *
     * <p>範囲に入っている値の数を出す。{@code COUNT} との違いは<b>復帰コードを立てない</b>
     * ことである。{@code COUNT} は「件数がこうでなければ止める」ための道具、
     * {@code RANGE} は「いくつあるか報せる」ための道具である。
     */
    private void range(ProgramContext context, String statement) {
        Path from = ddOf(context, statement, "FROM");
        List<SortField> fields = fieldsOf(context, statement);
        List<byte[]> records = input(context, from, fields);
        if (records == null || broken(context, records, fields)) {
            return;
        }
        BigDecimal higher = bound(statement, "HIGHER");
        BigDecimal lower = bound(statement, "LOWER");
        BigDecimal equal = bound(statement, "EQUAL");
        BigDecimal other = bound(statement, "NOTEQUAL");
        if (higher == null && lower == null && equal == null && other == null) {
            print(context, TOOLMSG, "ICE601I RANGE NEEDS HIGHER, LOWER, EQUAL OR NOTEQUAL");
            fail(12);
            return;
        }
        CodePage codePage = context.codePage();
        int inside = 0;
        for (byte[] record : records) {
            boolean keep = true;
            for (SortField field : fields) {
                BigDecimal value = field.number(record, codePage).toBigDecimal();
                keep = keep
                        && (higher == null || value.compareTo(higher) > 0)
                        && (lower == null || value.compareTo(lower) < 0)
                        && (equal == null || value.compareTo(equal) == 0)
                        && (other == null || value.compareTo(other) != 0);
            }
            if (keep) {
                inside++;
            }
        }
        print(context, TOOLMSG, "ICE610I 0 NUMBER OF VALUES IN RANGE: " + inside);
    }

    /**
     * {@code UNIQUE FROM(dd) ON(p,l,fmt)...}。
     *
     * <p>違う値がいくつあるかを出す。{@code SELECT ... NODUPS} が「重なっていないレコード」
     * を取り出すのに対し、こちらは<b>数だけ</b>を答える。
     */
    private void unique(ProgramContext context, String statement) {
        Path from = ddOf(context, statement, "FROM");
        List<SortField> fields = fieldsOf(context, statement);
        List<byte[]> records = input(context, from, fields);
        if (records == null) {
            return;
        }
        CodePage codePage = context.codePage();
        int unique = groups(ordered(records, fields, codePage), fields, codePage).size();
        print(context, TOOLMSG, "ICE609I 0 NUMBER OF UNIQUE VALUES: " + unique);
    }

    /**
     * {@code VERIFY FROM(dd) ON(p,l,fmt)...} (要件 FR-137, FR-141)。
     *
     * <p>10 進数の欄が<b>数として読めるか</b>を確かめる。読めない欄をそのまま計算へ渡すと、
     * ホストでは {@code S0C7} で落ちる。落ちてから探すより、流す前に見つけるほうが早い。
     * これが実資産で {@code VERIFY} が書かれる理由である。
     *
     * <p>だから、ふるい分けが読めないバイトを 0 とみなすのと違い、ここでは
     * {@link SortField#valid} を使って握り潰さない。{@code NOSIGN} なら符号は見ず、
     * {@code LIMIT(n)} (既定は 200) に届いたら打ち切る。
     */
    private void verify(ProgramContext context, String statement) {
        Path from = ddOf(context, statement, "FROM");
        List<SortField> fields = fieldsOf(context, statement);
        List<byte[]> records = input(context, from, fields);
        if (records == null) {
            return;
        }
        for (SortField field : fields) {
            if (field.format() != SortField.Format.ZD && field.format() != SortField.Format.PD) {
                print(context, TOOLMSG,
                        "ICE601I VERIFY NEEDS A DECIMAL FORMAT: " + field.format());
                fail(12);
                return;
            }
        }
        CodePage codePage = context.codePage();
        boolean signs = !hasWord(statement, "NOSIGN");
        String limit = parameter(statement, "LIMIT");
        int most = limit == null ? 200 : Math.max(1, number(limit, 200));
        int broken = 0;
        for (int i = 0; i < records.size() && broken < most; i++) {
            for (SortField field : fields) {
                if (broken >= most || field.valid(records.get(i), signs, codePage)) {
                    continue;
                }
                print(context, TOOLMSG, "ICE612I 0 RECORD " + (i + 1)
                        + " HAS AN INVALID DECIMAL VALUE AT " + (field.offset() + 1));
                broken++;
            }
        }
        print(context, TOOLMSG, "ICE611I 0 INVALID DECIMAL VALUES: " + broken);
        if (broken > 0) {
            fail(12);
        }
    }

    // ---- 形を変える ----

    /**
     * {@code SPLICE FROM(dd) TO(dd) ON(p,l,fmt)... WITH(p,l)... [KEEPNODUPS]} (要件 FR-137)。
     *
     * <p>鍵が同じレコードを<b>1 本につなぐ</b>。片方に無い欄をもう片方から持ってくる仕掛け
     * であり、実資産では 2 つのファイルを突き合わせるのに使われる。
     *
     * <p>組の 1 本目を土台にし、{@code WITH} の場所を重ね書きする。重ねる相手は語で変わる。
     * <ul>
     *   <li>何も書かなければ<b>最後の 1 本だけ</b>。間のものは見ない
     *   <li>{@code WITHALL} は 2 本目からのそれぞれについて 1 本ずつ作る
     *   <li>{@code WITHANY} は空白でない場所を順に重ねる
     *   <li>{@code WITHEACH} は n 番目の {@code WITH} を n 本目の相手から取る
     * </ul>
     * <p>{@code KEEPBASE} を書けば、土台もそのまま前に出る。
     *
     * <p>既定では組になったものだけを出す。1 本しかないものも出したければ
     * {@code KEEPNODUPS} と書く。「両方にあるものだけ」と「片方にしかないものも」を
     * この 1 語で言い分ける。
     */
    private void splice(ProgramContext context, String statement) {
        Path from = ddOf(context, statement, "FROM");
        List<Path> to = ddsOf(context, statement, "TO");
        List<SortField> fields = fieldsOf(context, statement);
        List<List<String>> with = allOf(statement, "WITH");
        if (to.isEmpty() || with.isEmpty()) {
            print(context, TOOLMSG, "ICE601I SPLICE NEEDS FROM, TO, ON AND WITH");
            fail(12);
            return;
        }
        List<int[]> places = places(context, with);
        List<byte[]> records = input(context, from, fields);
        if (places == null || records == null) {
            return;
        }
        CodePage codePage = context.codePage();
        boolean nodups = hasWord(statement, "KEEPNODUPS");
        List<byte[]> out = new ArrayList<>();
        for (List<byte[]> group : groups(ordered(records, fields, codePage), fields, codePage)) {
            byte[] base = group.get(0);
            if (group.size() == 1) {
                if (nodups) {
                    out.add(base);
                }
                continue;
            }
            if (hasWord(statement, "KEEPBASE")) {
                out.add(base);
            }
            List<byte[]> rest = group.subList(1, group.size());
            if (hasWord(statement, "WITHALL")) {
                for (byte[] each : rest) {
                    byte[] made = base.clone();
                    places.forEach(place -> overlay(made, each, place, codePage));
                    out.add(made);
                }
                continue;
            }
            byte[] spliced = base.clone();
            if (hasWord(statement, "WITHANY")) {
                for (byte[] each : rest) {
                    for (int[] place : places) {
                        if (!blank(SortField.slice(each, place[0], place[1], codePage.space()),
                                codePage)) {
                            overlay(spliced, each, place, codePage);
                        }
                    }
                }
            } else if (hasWord(statement, "WITHEACH")) {
                for (int i = 0; i < Math.min(rest.size(), places.size()); i++) {
                    overlay(spliced, rest.get(i), places.get(i), codePage);
                }
            } else {
                for (int[] place : places) {
                    overlay(spliced, rest.get(rest.size() - 1), place, codePage);
                }
            }
            out.add(spliced);
        }
        put(context, to, out, DataSetAttributes.read(from), false);
        print(context, TOOLMSG, "ICE606I RECORDS SPLICED: " + out.size());
    }

    /**
     * {@code WITH(p,l)} の並び。
     *
     * @return 読めなければ {@code null}
     */
    private List<int[]> places(ProgramContext context, List<List<String>> with) {
        List<int[]> out = new ArrayList<>();
        for (List<String> written : with) {
            int position = written.size() < 2 ? -1 : number(written.get(0), -1);
            int length = written.size() < 2 ? -1 : number(written.get(1), -1);
            if (position < 1 || length < 1) {
                print(context, TOOLMSG, "ICE601I WITH NEEDS A POSITION AND LENGTH: " + written);
                fail(12);
                return null;
            }
            out.add(new int[] {position - 1, length});
        }
        return out;
    }

    /** 場所 1 つを重ね書きする。土台からはみ出す分は捨てる。 */
    private static void overlay(byte[] into, byte[] from, int[] place, CodePage codePage) {
        int offset = place[0];
        byte[] taken = SortField.slice(from, offset, place[1], codePage.space());
        int room = Math.min(taken.length, into.length - offset);
        if (offset >= 0 && room > 0) {
            System.arraycopy(taken, 0, into, offset, room);
        }
    }

    private static boolean blank(byte[] bytes, CodePage codePage) {
        for (byte each : bytes) {
            if (each != codePage.space()) {
                return false;
            }
        }
        return true;
    }

    /**
     * {@code SUBSET FROM(dd) TO(dd) [DISCARD(dd)] [KEEP|REMOVE] FIRST(n)/LAST(n)/RRN(n,...)}。
     *
     * <p><b>中身ではなく順番で</b>選ぶ操作である。見出し行と末尾行を落とす、先頭の数件だけ
     * 見る、といった使い方をする。{@code INCLUDE} では書けない。
     *
     * <p>{@code DISCARD} を書けば、選ばれなかったほうもデータセットとして残る。
     * 落とした見出し行を別に取っておく形がこれである。
     */
    private void subset(ProgramContext context, String statement) {
        Path from = ddOf(context, statement, "FROM");
        List<Path> to = ddsOf(context, statement, "TO");
        List<Path> discard = ddsOf(context, statement, "DISCARD");
        if (to.isEmpty() && discard.isEmpty()) {
            print(context, TOOLMSG, "ICE601I SUBSET NEEDS FROM AND TO");
            fail(12);
            return;
        }
        List<byte[]> records = input(context, from, List.of());
        if (records == null) {
            return;
        }
        boolean[] named = named(context, statement, records.size());
        if (named == null) {
            return;
        }
        boolean keeping = !hasWord(statement, "REMOVE");
        List<byte[]> kept = new ArrayList<>();
        List<byte[]> dropped = new ArrayList<>();
        for (int i = 0; i < records.size(); i++) {
            if (named[i] == keeping) {
                kept.add(records.get(i));
            } else {
                dropped.add(records.get(i));
            }
        }
        DataSetAttributes attributes = DataSetAttributes.read(from);
        put(context, to, kept, attributes, false);
        if (!discard.isEmpty()) {
            put(context, discard, dropped, attributes, false);
        }
        print(context, TOOLMSG, "ICE606I RECORDS SELECTED: " + kept.size());
    }

    /**
     * どのレコードが名指されているか。
     *
     * <p>{@code FIRST} は {@code HEADER}、{@code LAST} は {@code TRAILER} とも書ける。
     * {@code RRN(q)} は 1 本、{@code RRN(q,r)} は<b>範囲</b>、{@code RRN(q,*)} は終わりまでで、
     * 何度書いてもよい。何も書かなければ全部である。
     *
     * @return 選び方が読めなければ {@code null}
     */
    private boolean[] named(ProgramContext context, String statement, int count) {
        boolean[] out = new boolean[count];
        boolean said = false;
        for (String key : List.of("FIRST", "HEADER")) {
            if (mentions(statement, key)) {
                Arrays.fill(out, 0, Math.min(count, extent(statement, key)), true);
                said = true;
            }
        }
        for (String key : List.of("LAST", "TRAILER")) {
            if (mentions(statement, key)) {
                Arrays.fill(out, count - Math.min(count, extent(statement, key)), count, true);
                said = true;
            }
        }
        for (List<String> written : allOf(statement, "RRN")) {
            int from = written.isEmpty() ? -1 : number(written.get(0), -1);
            int to = written.size() < 2 ? from
                    : written.get(1).equals("*") ? Integer.MAX_VALUE : number(written.get(1), -1);
            if (from < 1 || to < 1 || written.size() > 2) {
                print(context, TOOLMSG, "ICE601I RRN IS NOT VALID: " + written);
                fail(12);
                return null;
            }
            int first = Math.min(from, to);
            Arrays.fill(out, Math.min(count, first - 1), Math.min(count, Math.max(from, to)), true);
            said = true;
        }
        if (!said) {
            Arrays.fill(out, true);
        }
        return out;
    }

    /** {@code FIRST} とも {@code FIRST(n)} とも書ける。 */
    private static boolean mentions(String statement, String key) {
        return hasWord(statement, key) || indexOfKey(statement, key, 0) >= 0;
    }

    /** {@code FIRST} は 1 件、{@code FIRST(n)} は n 件である。 */
    private static int extent(String statement, String key) {
        String written = parameter(statement, key);
        return written == null ? 1 : Math.max(number(written, 1), 0);
    }

    /**
     * {@code RESIZE FROM(dd) TO(dd) TOLEN(n)} (要件 FR-137)。
     *
     * <p>レコードの長さを変える。長くすれば<b>丸ごと入るだけの本数</b>を 1 本にし、短くすれば
     * 1 本を何本かに切る。レコードが 2 本の出力にまたがることは無く、余りは空白で埋まる。
     *
     * <p>可変長では長さが 1 つに決まらないので断る。ホストの {@code RESIZE} も固定長を
     * 前提にしている。
     */
    private void resize(ProgramContext context, String statement) {
        Path from = ddOf(context, statement, "FROM");
        List<Path> to = ddsOf(context, statement, "TO");
        String written = parameter(statement, "TOLEN");
        int length = written == null ? -1 : number(written, -1);
        if (to.isEmpty() || length < 1) {
            print(context, TOOLMSG, "ICE601I RESIZE NEEDS FROM, TO AND TOLEN");
            fail(12);
            return;
        }
        List<byte[]> records = input(context, from, List.of());
        if (records == null) {
            return;
        }
        DataSetAttributes attributes = DataSetAttributes.read(from);
        if (attributes.format() != RecordFormat.FIXED) {
            print(context, TOOLMSG, "ICE600I RESIZE NEEDS A FIXED LENGTH DATA SET");
            fail(12);
            return;
        }
        byte space = context.codePage().space();
        int width = Math.max(1, records.stream().mapToInt(each -> each.length).max().orElse(1));
        List<byte[]> out = new ArrayList<>();
        if (width <= length) {
            int many = length / width;
            for (int at = 0; at < records.size(); at += many) {
                byte[] made = new byte[length];
                Arrays.fill(made, space);
                for (int i = at; i < Math.min(at + many, records.size()); i++) {
                    System.arraycopy(records.get(i), 0, made, (i - at) * width,
                            records.get(i).length);
                }
                out.add(made);
            }
        } else {
            for (byte[] record : records) {
                for (int at = 0; at < record.length; at += length) {
                    byte[] piece = Arrays.copyOfRange(record, at,
                            Math.min(at + length, record.length));
                    out.add(SortField.padded(piece, length, space));
                }
            }
        }
        put(context, to, out,
                new DataSetAttributes(RecordFormat.FIXED, length, context.codePage()), false);
        print(context, TOOLMSG, "ICE606I RECORDS RESIZED: " + out.size());
    }

    // ---- 入出力の下ごしらえ ----

    /**
     * 入力を読む。読めなければ報せて {@code null} を返す。
     *
     * @param fields {@code null} なら {@code ON} が読めなかったということ。空なら要らない
     */
    private List<byte[]> input(ProgramContext context, Path from, List<SortField> fields) {
        if (fields == null) {
            fail(12);
            return null;
        }
        if (from == null) {
            print(context, TOOLMSG, "ICE601I THE OPERATION NEEDS FROM");
            fail(12);
            return null;
        }
        if (!Files.isReadable(from)) {
            print(context, TOOLMSG, "ICE603I INPUT DATA SET NOT FOUND");
            fail(12);
            return null;
        }
        return recordsOf(context, from);
    }

    /** 書き先へ同じものを配る。 */
    private static void put(ProgramContext context, List<Path> to, List<byte[]> records,
                            DataSetAttributes attributes, boolean reformatted) {
        Records.Framed joined = Records.join(records, attributes, context.codePage(), reformatted);
        for (Path path : to) {
            store(context, path, joined);
        }
    }

    /** 1 つの書き先へ書く。DD の記述があれば、それに合わせる。 */
    private static void store(ProgramContext context, Path path, Records.Framed joined) {
        DataSetAttributes target = Records.target(path, joined.attributes());
        Records.Framed framed = Records.alike(joined.attributes(), target) ? joined
                : Records.fitted(path, Records.split(joined.bytes(), joined.attributes()), joined.attributes(),
                        target, context.codePage().space());
        writeSound(context, path, framed.bytes());
        framed.attributes().write(path);
    }

    // ---- 制御文の読み取り ----

    /**
     * {@code ON(p,l,fmt)} の並び。
     *
     * @return 読めなければ {@code null}
     */
    private List<SortField> fieldsOf(ProgramContext context, String statement) {
        List<SortField> out = new ArrayList<>();
        for (List<String> parts : allOf(statement, "ON")) {
            if (isCount(parts)) {
                continue;
            }
            if (parts.size() < 3) {
                print(context, TOOLMSG, "ICE601I ON NEEDS A POSITION, LENGTH AND FORMAT");
                return null;
            }
            int position = number(parts.get(0), -1);
            int length = number(parts.get(1), -1);
            SortField.Format format = SortField.formatOf(parts.get(2));
            if (position < 1 || length < 1 || format == null) {
                print(context, TOOLMSG, "ICE601I ON IS NOT VALID: " + parts);
                return null;
            }
            SortField field = SortField.at(position - 1, length, format);
            if (!field.supported()) {
                print(context, TOOLMSG,
                        "ICE600I FI FIELD LENGTH IS NOT SUPPORTED YET: " + length);
                return null;
            }
            out.add(field);
        }
        if (out.isEmpty()) {
            print(context, TOOLMSG, "ICE601I THE OPERATION NEEDS ON");
            return null;
        }
        return out;
    }

    /**
     * 同じ鍵が何度も書かれるもの ({@code ON} と {@code WITH}) の中身を並べる。
     *
     * <p>コンマも空白も区切りとして扱う。{@code ON(1,5,CH)} と {@code ON(1 5 CH)} は
     * ホストでも同じである。
     */
    private static List<List<String>> allOf(String statement, String key) {
        List<List<String>> out = new ArrayList<>();
        int at = 0;
        while (true) {
            int found = indexOfKey(statement, key, at);
            if (found < 0) {
                return out;
            }
            int open = statement.indexOf('(', found);
            int close = closing(statement, open);
            at = close + 1;
            out.add(words(statement.substring(open + 1, close).replace(",", " ")));
        }
    }

    /**
     * {@code HIGHER(n)} のような境の値。
     *
     * @return 書かれていなければ {@code null}
     */
    private static BigDecimal bound(String statement, String key) {
        String written = parameter(statement, key);
        if (written == null) {
            return null;
        }
        try {
            return new BigDecimal(written.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 計算する前に、読めない 10 進数を報せる。
     *
     * @return 報せたか
     */
    private boolean broken(ProgramContext context, List<byte[]> records, List<SortField> fields) {
        for (int i = 0; i < records.size(); i++) {
            for (SortField field : fields) {
                if (!field.valid(records.get(i), true, context.codePage())) {
                    print(context, TOOLMSG, "ICE612I 0 RECORD " + (i + 1)
                            + " HAS AN INVALID DECIMAL VALUE AT " + (field.offset() + 1));
                    fail(12);
                    return true;
                }
            }
        }
        return false;
    }

    /** 場所の値を、見せるための文字にする。読めない 10 進数は {@code *} で埋める。 */
    private static String shown(byte[] record, SortField field, CodePage codePage) {
        if (field.format() == SortField.Format.CH) {
            return codePage.decode(field.slice(record, codePage));
        }
        if (!field.valid(record, true, codePage)) {
            return "*".repeat(field.digits());
        }
        return field.number(record, codePage).toBigDecimal().toPlainString();
    }

    private static Path ddOf(ProgramContext context, String statement, String key) {
        String written = name(statement, key);
        return written == null ? null : opened(context, written);
    }

    /** {@code TO(dd,dd)} は<b>書き先</b>である。無くてよいし、ディレクトリの空きを見る。 */
    private static List<Path> ddsOf(ProgramContext context, String statement, String key) {
        List<Path> out = new ArrayList<>();
        String written = parameter(statement, key);
        if (written == null) {
            return out;
        }
        for (String each : words(written.replace(",", " "))) {
            out.add(created(context, each.toUpperCase(Locale.ROOT)));
        }
        return out;
    }

    /**
     * {@code FROM(dd,dd,...)} の読み先。{@code MERGE} だけが 2 つ以上を取る。
     */
    private static List<Path> readsOf(ProgramContext context, String statement, String key) {
        List<Path> out = new ArrayList<>();
        String written = parameter(statement, key);
        if (written == null) {
            return out;
        }
        for (String each : words(written.replace(",", " "))) {
            out.add(opened(context, each.toUpperCase(Locale.ROOT)));
        }
        return out;
    }

    private static String name(String statement, String key) {
        String written = parameter(statement, key);
        return written == null ? null : written.trim().toUpperCase(Locale.ROOT);
    }

    /** {@code TITLE('...')} の中身。 */
    private static String quoted(String statement, String key) {
        String written = parameter(statement, key);
        if (written == null) {
            return null;
        }
        String text = written.trim();
        if (text.length() >= 2 && text.startsWith("'") && text.endsWith("'")) {
            return text.substring(1, text.length() - 1).replace("''", "'");
        }
        return text;
    }

    /** {@code 鍵(値)} の値。書かれていなければ {@code null}。 */
    private static String parameter(String statement, String key) {
        int at = indexOfKey(statement, key, 0);
        if (at < 0) {
            return null;
        }
        int open = statement.indexOf('(', at);
        return statement.substring(open + 1, closing(statement, open));
    }

    /** 括弧が続く鍵の位置。前後が英数字でないものだけを当てる。 */
    private static int indexOfKey(String statement, String key, int from) {
        String upper = statement.toUpperCase(Locale.ROOT);
        int at = from;
        while (true) {
            at = upper.indexOf(key, at);
            if (at < 0) {
                return -1;
            }
            int after = at + key.length();
            boolean standalone = at == 0 || !Character.isLetterOrDigit(upper.charAt(at - 1));
            if (standalone && after < statement.length() && statement.charAt(after) == '(') {
                return at;
            }
            at = after;
        }
    }

    /** 値を取らない語が書かれているか。{@code ALLDUPS} などがこれである。 */
    private static boolean hasWord(String statement, String word) {
        for (String each : words(statement)) {
            if (each.equalsIgnoreCase(word)) {
                return true;
            }
        }
        return false;
    }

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

    // ---- データセット ----

    private static List<byte[]> recordsOf(ProgramContext context, Path path) {
        return Records.split(readSound(context, path), DataSetAttributes.read(path));
    }

    private static int recordsIn(ProgramContext context, Path path) {
        return Files.isReadable(path) ? recordsOf(context, path).size() : 0;
    }

    private static void copyBytes(ProgramContext context, Path from, Path to) {
        store(context, to, new Records.Framed(readSound(context, from), DataSetAttributes.read(from)));
    }

    private void fail(int code) {
        this.code = Math.max(this.code, code);
        highest = Math.max(highest, code);
    }
}
