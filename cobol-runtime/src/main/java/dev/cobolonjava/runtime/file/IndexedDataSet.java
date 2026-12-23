package dev.cobolonjava.runtime.file;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 索引編成のデータセット (要件 FR-100, FR-101, FR-102)。
 *
 * <p>レコードを<b>中身の一部で引く</b>。鍵はレコードの中にあり、住所ではなく持ち物である。
 * ホストの VSAM KSDS にあたる。
 *
 * <h2>索引は持たずに組み直す</h2>
 * <p>鍵がレコードの中にある以上、<b>索引はデータから導ける</b>。したがってファイルに持つのは
 * レコードだけであり、開いたときに組み直す。索引を別に保存すると、本体と食い違う余地ができる。
 *
 * <p>鍵の場所はファイルではなく<b>プログラムが決める</b>。`RECORD KEY` に書いた項目の位置と
 * 長さであり、開くときに渡される。
 *
 * <h2>並びは主鍵の順である</h2>
 * <p>書き出すときは主鍵の順に並べる。移行してきた KSDS の抽出も鍵順になっているので、
 * 読み書きを往復しても並びが変わらない。
 */
public final class IndexedDataSet implements KeyedDataSet {

    /**
     * 鍵の場所。
     *
     * @param offset     レコードの先頭からの位置
     * @param length     長さ
     * @param duplicates 同じ値を許すか。主鍵では常に {@code false}
     */
    public record Key(int offset, int length, boolean duplicates) {
    }

    /**
     * 鍵の値。並べ替えのために順序を持つ。
     *
     * <p>比べるのは<b>符号なしのバイト</b>である。EBCDIC の照合順序はバイトの値そのもので
     * あり、コードページを通した解釈を挟む必要がない。
     */
    record ByteKey(byte[] bytes) implements Comparable<ByteKey> {

        @Override
        public int compareTo(ByteKey other) {
            return Arrays.compareUnsigned(bytes, other.bytes);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof ByteKey key && Arrays.equals(bytes, key.bytes);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(bytes);
        }
    }

    private final Path named;
    private final Key declaredPrimary;
    private final List<Key> declaredAlternates;
    /** 実際に読み書きするもの。経路を開いたときは基本クラスターである (暫定判断 P-203)。 */
    private Path path;
    private DataSetAttributes attributes;
    private Key primary;
    private List<Key> alternates;
    /** 開いたものが代替索引の経路か。プログラムの主鍵が、ここでは 1 つ目の副鍵になる。 */
    private boolean throughPath;

    private OpenMode mode;
    /** 主鍵からレコードを引く。並びは主鍵の順である。 */
    private TreeMap<ByteKey, byte[]> records;
    /** 副鍵ごとの索引。副鍵から主鍵の並びを引く。同じ副鍵のレコードは書いた順に並ぶ。 */
    private List<TreeMap<ByteKey, List<ByteKey>>> indexes;

    /** いま順に読んでいる索引。{@code 0} が主鍵、{@code 1} 以降が副鍵である。 */
    private int active;
    /** 主鍵順で次に読むもの。{@code null} は終わりである。 */
    private ByteKey nextPrimary;
    /** 副鍵順で次に読む鍵と、その中で何番目か。 */
    private ByteKey nextAlternate;
    private int nextWithin;
    /** 直前に読んだレコードの主鍵。{@code null} は指していない。 */
    private ByteKey current;
    private boolean atEnd;
    private int lastLength;
    /** 順アクセスの書き込みで、直前に書いた主鍵。昇順の検査に使う。 */
    private ByteKey lastWritten;
    /** ジョブが割り当てで決めたこと (要件 FR-113, FR-141)。 */
    private final DataSetAllocation allocation = new DataSetAllocation();

    public IndexedDataSet(Path path, DataSetAttributes attributes, Key primary,
                          List<Key> alternates) {
        this.named = path;
        this.path = path;
        this.attributes = attributes;
        this.declaredPrimary = primary;
        this.primary = primary;
        this.declaredAlternates = List.copyOf(alternates);
        this.alternates = declaredAlternates;
    }

    /** 属性をサイドカーから読んで開く用意をする。サイドカーがなければ宣言に拠る。 */
    public static IndexedDataSet at(Path path, DataSetAttributes declared, Key primary,
                                    List<Key> alternates) {
        return new IndexedDataSet(path, DataSetAttributes.read(path, declared), primary,
                alternates);
    }

    @Override
    public DataSetAttributes attributes() {
        return attributes;
    }

    @Override
    public void limit(long bytes) {
        allocation.limit(bytes);
    }

    @Override
    public void member(boolean value) {
        allocation.member(value);
    }

    @Override
    public boolean isOpen() {
        return mode != null;
    }

    /** いまの開き方。開いていなければ {@code null}。 */
    @Override
    public OpenMode mode() {
        return mode;
    }

    @Override
    public int lastLength() {
        return lastLength;
    }

    // ---- 開く・閉じる ----

    @Override
    public String open(OpenMode requested, boolean optional) {
        if (mode != null) {
            return FileStatus.ALREADY_OPEN;
        }
        String conflict = follow(requested);
        if (conflict != null) {
            return conflict;
        }
        String refused = allocation.opening(path, requested, optional, attributes.codePage());
        if (refused != null) {
            return refused;
        }
        boolean missing = !Files.isReadable(path);
        attributes = DataSetAttributes.read(path, attributes);
        records = new TreeMap<>();
        if (requested != OpenMode.OUTPUT && !missing) {
            RecordFraming.Framed framed = RecordFraming.split(readAll(), attributes, false);
            if (framed.damaged()) {
                // 読む順序が鍵の順である以上、どこまで読めるとは言えない (要件 FR-141)
                records = null;
                return FileStatus.IO_ERROR;
            }
            for (byte[] record : framed.records()) {
                records.put(keyOf(record, primary), record);
            }
        }
        rebuildIndexes();
        mode = requested;
        active = throughPath ? 1 : 0;
        rewind();
        current = null;
        lastWritten = null;
        lastLength = 0;
        return missing && requested != OpenMode.OUTPUT
                ? FileStatus.OPTIONAL_CREATED
                : FileStatus.OK;
    }

    /**
     * 経路なら基本クラスターへ替え、基本クラスターなら付いている代替索引を足す (暫定判断 P-203)。
     *
     * <p>代替索引は、プログラムが {@code ALTERNATE RECORD KEY} を書いていなくても効く。重複を許さない
     * 索引に同じ値を足す書き込みは、どのプログラムから書いても断られる。
     */
    private String follow(OpenMode requested) {
        AlternateIndexPath via = AlternateIndexPath.of(named);
        path = via == null ? named : via.base();
        primary = via == null ? declaredPrimary : via.primary();
        throughPath = via != null && via.alternate() != null;
        List<Key> keys = new ArrayList<>();
        if (throughPath) {
            Key used = via.alternate();
            // プログラムの鍵は代替索引の鍵でなければならない。中身を入れ替える開き方もできない
            if (requested == OpenMode.OUTPUT || !declaredAlternates.isEmpty() || !samePlace(declaredPrimary, used)) {
                return FileStatus.ATTRIBUTE_CONFLICT;
            }
            keys.add(used);
        } else {
            if (via != null && !samePlace(declaredPrimary, primary)) {
                return FileStatus.ATTRIBUTE_CONFLICT;
            }
            keys.addAll(declaredAlternates);
        }
        for (Key each : AlternateIndexPath.indexesOf(path)) {
            if (keys.stream().noneMatch(known -> samePlace(known, each))) {
                keys.add(each);
            }
        }
        alternates = List.copyOf(keys);
        return null;
    }

    private static boolean samePlace(Key left, Key right) {
        return left.offset() == right.offset() && left.length() == right.length();
    }

    @Override
    public String close() {
        if (mode == null) {
            return FileStatus.NOT_OPEN;
        }
        if (mode.canWrite()) {
            save();
        }
        mode = null;
        records = null;
        indexes = null;
        current = null;
        return FileStatus.OK;
    }

    private byte[] readAll() {
        try {
            return Files.readAllBytes(path);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + path, e);
        }
    }

    private void save() {
        List<byte[]> all = new ArrayList<>(records.values());
        try {
            Files.write(path, join(all), StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING);
            attributes.write(path);
            saveArrivalOrder();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write " + path, e);
        }
    }

    /**
     * 索引はデータから導ける。<b>開いたときだけ</b>組み直す。
     *
     * <p>ファイルはレコードだけを主鍵の順に持っているので、組み直した索引では
     * 同じ副鍵のレコードが主鍵の順に並ぶ。開いたあとの並びは、書いた順・書き換えた順で
     * 動く (暫定判断 P-087)。
     */
    private void rebuildIndexes() {
        indexes = new ArrayList<>();
        for (Key alternate : alternates) {
            TreeMap<ByteKey, List<ByteKey>> index = new TreeMap<>();
            for (Map.Entry<ByteKey, byte[]> entry : records.entrySet()) {
                index.computeIfAbsent(keyOf(entry.getValue(), alternate), k -> new ArrayList<>())
                        .add(entry.getKey());
            }
            indexes.add(index);
        }
        restoreArrivalOrder();
    }

    /** 同じ副鍵のレコードが<b>索引に入った順</b>を覚えておくファイル。 */
    private Path arrivalOrderFile() {
        return path.resolveSibling(path.getFileName() + ".aix");
    }

    /**
     * 重複を許す副鍵の並びを残す (暫定判断 P-087 の解消)。
     *
     * <p>索引そのものはデータから導けるが、<b>同じ副鍵のレコードの並び</b>だけは導けない。
     * ホストの副索引は入った順に返すので、閉じて開き直しても並びが変わらない。以前は
     * 開き直すと主鍵の順に戻っていた (ZCVS の ZF108A・ZF112A で見つかった)。
     *
     * <p>残すのは並びだけである。副索引ごとに、主鍵を索引の順 (副鍵の順、同じ副鍵の中では
     * 入った順) に 16 進で並べる。本体と食い違っても壊れない——読むときは本体から索引を
     * 組み直し、<b>このファイルは同じ副鍵の中の順番を決めるためだけに使う</b>。
     * ここに無いレコードは、その副鍵の並びの末尾に主鍵の順で付く。
     */
    private void saveArrivalOrder() throws IOException {
        Path file = arrivalOrderFile();
        StringBuilder text = new StringBuilder();
        java.util.Set<String> known = new java.util.HashSet<>();
        alternates.forEach(each -> known.add(placeOf(each)));
        // このプログラムが知らない副鍵の並びは、そのまま残す
        for (String line : Files.isReadable(file)
                ? Files.readAllLines(file, java.nio.charset.StandardCharsets.US_ASCII) : List.<String>of()) {
            int space = line.indexOf(' ');
            if (space > 0 && line.lastIndexOf(':', space) > 0 && !known.contains(line.substring(0, space))) {
                text.append(line).append('\n');
            }
        }
        for (int i = 0; i < alternates.size(); i++) {
            if (!alternates.get(i).duplicates()) {
                continue;
            }
            for (List<ByteKey> chain : indexes.get(i).values()) {
                if (chain.size() < 2) {
                    continue;
                }
                for (ByteKey key : chain) {
                    text.append(placeOf(alternates.get(i))).append(' ')
                            .append(java.util.HexFormat.of().formatHex(key.bytes())).append('\n');
                }
            }
        }
        if (!text.isEmpty()) {
            Files.writeString(file, text.toString(), java.nio.charset.StandardCharsets.US_ASCII);
        } else {
            Files.deleteIfExists(file);
        }
    }

    /** 副鍵を、並び順ではなく場所で指す。開いたプログラムによって並び順が違うからである。 */
    private static String placeOf(Key key) {
        return key.offset() + ":" + key.length();
    }

    /** 覚え書きの副鍵が、いまの何番目か。古い覚え書きは場所ではなく並び順の番号である。 */
    private int alternateAt(String written) {
        if (written.indexOf(':') < 0) {
            return Integer.parseInt(written);
        }
        for (int i = 0; i < alternates.size(); i++) {
            if (placeOf(alternates.get(i)).equals(written)) {
                return i;
            }
        }
        return Integer.MAX_VALUE;
    }

    private void restoreArrivalOrder() {
        Path file = arrivalOrderFile();
        if (!Files.isReadable(file)) {
            return;
        }
        List<Map<ByteKey, Integer>> ordinals = new ArrayList<>();
        for (int i = 0; i < alternates.size(); i++) {
            ordinals.add(new java.util.HashMap<>());
        }
        try {
            int ordinal = 0;
            for (String line : Files.readAllLines(file,
                    java.nio.charset.StandardCharsets.US_ASCII)) {
                int space = line.indexOf(' ');
                if (space <= 0) {
                    continue;
                }
                int index = alternateAt(line.substring(0, space));
                if (index < ordinals.size()) {
                    ordinals.get(index).put(new ByteKey(java.util.HexFormat.of()
                            .parseHex(line.substring(space + 1).trim())), ordinal++);
                }
            }
        } catch (IOException | IllegalArgumentException unreadable) {
            // 並びが読めなくても、索引は本体から組み直してある。主鍵の順のまま使う
            return;
        }
        for (int i = 0; i < indexes.size(); i++) {
            Map<ByteKey, Integer> order = ordinals.get(i);
            if (order.isEmpty()) {
                continue;
            }
            for (List<ByteKey> chain : indexes.get(i).values()) {
                // 安定な整列。覚えの無いレコードは末尾に主鍵の順で残る
                chain.sort(java.util.Comparator.comparingInt(
                        key -> order.getOrDefault(key, Integer.MAX_VALUE)));
            }
        }
    }

    /**
     * 索引にレコードを 1 本足す。同じ副鍵の並びの<b>末尾</b>に付く。
     *
     * <p>{@code WITH DUPLICATES} の副鍵で同じ値のレコードを順に読むと、
     * <b>索引に入った順</b>に返る。並び全体を組み直してしまうと主鍵の順に戻ってしまい、
     * あとから入ったレコードが先に返る (IX215A START-TEST-GF-09)。
     */
    private void indexInsert(ByteKey key, byte[] record) {
        for (int i = 0; i < alternates.size(); i++) {
            indexes.get(i)
                    .computeIfAbsent(keyOf(record, alternates.get(i)), k -> new ArrayList<>())
                    .add(key);
        }
    }

    /** 索引からレコードを 1 本外す。 */
    private void indexRemove(ByteKey key, byte[] record) {
        for (int i = 0; i < alternates.size(); i++) {
            removeFromChain(indexes.get(i), keyOf(record, alternates.get(i)), key);
        }
    }

    /**
     * 書き換えを索引へ映す。
     *
     * <p>値が変わらなかった副鍵は<b>並びを動かさない</b>。変わった副鍵では、元の並びから
     * 外して新しい並びの末尾へ付ける。ホストの副索引も、鍵が変わった項目だけを
     * 入れ替える。
     */
    private void indexUpdate(ByteKey key, byte[] before, byte[] after) {
        for (int i = 0; i < alternates.size(); i++) {
            Key alternate = alternates.get(i);
            ByteKey was = keyOf(before, alternate);
            ByteKey now = keyOf(after, alternate);
            if (was.equals(now)) {
                continue;
            }
            TreeMap<ByteKey, List<ByteKey>> index = indexes.get(i);
            removeFromChain(index, was, key);
            index.computeIfAbsent(now, k -> new ArrayList<>()).add(key);
        }
    }

    private static void removeFromChain(TreeMap<ByteKey, List<ByteKey>> index, ByteKey value,
                                        ByteKey key) {
        List<ByteKey> keys = index.get(value);
        if (keys == null) {
            return;
        }
        keys.remove(key);
        if (keys.isEmpty()) {
            index.remove(value);
        }
    }

    private static ByteKey keyOf(byte[] record, Key key) {
        int from = Math.min(key.offset(), record.length);
        int to = Math.min(key.offset() + key.length(), record.length);
        return new ByteKey(Arrays.copyOfRange(record, from, to));
    }

    private void rewind() {
        nextPrimary = records.isEmpty() ? null : records.firstKey();
        nextAlternate = indexes.isEmpty() || indexes.get(0).isEmpty()
                ? null
                : indexes.get(0).firstKey();
        nextWithin = 0;
        atEnd = false;
    }

    // ---- レコードの切り出し ----

    private byte[] join(List<byte[]> all) {
        if (attributes.format() == RecordFormat.VARIABLE) {
            int total = 0;
            for (byte[] record : all) {
                total += record.length + 4;
            }
            byte[] out = new byte[total];
            int at = 0;
            for (byte[] record : all) {
                int length = record.length + 4;
                out[at] = (byte) (length >> 8);
                out[at + 1] = (byte) length;
                System.arraycopy(record, 0, out, at + 4, record.length);
                at += length;
            }
            return out;
        }
        int length = attributes.recordLength();
        byte[] out = new byte[all.size() * length];
        Arrays.fill(out, attributes.codePage().space());
        for (int i = 0; i < all.size(); i++) {
            byte[] record = all.get(i);
            System.arraycopy(record, 0, out, i * length, Math.min(record.length, length));
        }
        return out;
    }

    // ---- 読む ----

    @Override
    public String read(byte[] into) {
        viaAlternate = active != 0;
        String checked = readable();
        if (checked != null) {
            return checked;
        }
        ByteKey key = active == 0 ? takeNextPrimary() : takeNextAlternate();
        if (key == null) {
            atEnd = true;
            current = null;
            return FileStatus.AT_END;
        }
        return moreWithSameKey(take(key, into));
    }

    /**
     * 副鍵で読んだあと、同じ副鍵のレコードがまだ続くなら {@code 02} にする。
     *
     * <p>以前は {@code 00} だけを返していた。重複のある副鍵をたどる資産は、
     * <b>02 のあいだ読み続け、00 で止める</b>と書く。00 しか返らないと 1 本目で止まる
     * (ZCVS の ZF108A・ZF112A で見つかった)。
     */
    private String moreWithSameKey(String status) {
        if (!FileStatus.OK.equals(status) || active == 0 || nextAlternate == null) {
            return status;
        }
        List<ByteKey> keys = indexes.get(active - 1).get(nextAlternate);
        return keys != null && nextWithin < keys.size()
                ? FileStatus.DUPLICATE_ALTERNATE : status;
    }

    /** 直前の要求が副索引を通ったか。VSAM の機能コードになる。 */
    private boolean viaAlternate;

    /**
     * 直前の要求の VSAM の機能コード。基本クラスタなら 0、副索引なら 2 である
     * (DFSMS Macro Instructions for Data Sets の RPL の機能コード)。
     *
     * <p>副鍵で読んだ・位置付けたとき、副鍵の並びをたどって読んだとき、重複を許さない
     * 副鍵がぶつかって断られたときが 2 である。<b>実機とは突き合わせていない</b>。
     * ZCVS (Zeus) の期待値と同じ読みにしてある。
     */
    public int vsamFunction() {
        return viaAlternate ? 2 : 0;
    }

    /** 書いたレコードが、重複を許す副鍵に同じ値を作ったか。 */
    private boolean duplicatesAlternate(ByteKey primaryKey, byte[] record) {
        for (int i = 0; i < alternates.size(); i++) {
            if (!alternates.get(i).duplicates()) {
                continue;
            }
            List<ByteKey> keys = indexes.get(i).get(keyOf(record, alternates.get(i)));
            if (keys == null) {
                continue;
            }
            for (ByteKey other : keys) {
                if (!other.equals(primaryKey)) {
                    return true;
                }
            }
        }
        return false;
    }

    private ByteKey takeNextPrimary() {
        ByteKey key = nextPrimary;
        if (key != null) {
            nextPrimary = records.higherKey(key);
        }
        return key;
    }

    private ByteKey takeNextAlternate() {
        TreeMap<ByteKey, List<ByteKey>> index = indexes.get(active - 1);
        while (nextAlternate != null) {
            List<ByteKey> keys = index.get(nextAlternate);
            if (keys != null && nextWithin < keys.size()) {
                return keys.get(nextWithin++);
            }
            // 同じ副鍵のレコードを読み切ったら次の副鍵へ移る
            nextAlternate = index.higherKey(nextAlternate);
            nextWithin = 0;
        }
        return null;
    }

    /**
     * 鍵で読む (要件 FR-101)。
     *
     * @param programKey {@code 0} が主鍵、{@code 1} 以降が {@code ALTERNATE RECORD KEY} の並び順
     */
    public String readKey(int programKey, byte[] key, byte[] into) {
        int keyIndex = programKey + (throughPath ? 1 : 0);
        viaAlternate = keyIndex != 0;
        String checked = readable();
        if (checked != null && !FileStatus.NOT_READABLE.equals(checked)) {
            return checked;
        }
        ByteKey wanted = new ByteKey(key.clone());
        ByteKey found;
        if (keyIndex == 0) {
            found = records.containsKey(wanted) ? wanted : null;
            if (found != null) {
                nextPrimary = records.higherKey(found);
            }
        } else {
            TreeMap<ByteKey, List<ByteKey>> index = indexes.get(keyIndex - 1);
            List<ByteKey> keys = index.get(wanted);
            found = keys == null || keys.isEmpty() ? null : keys.get(0);
            if (found != null) {
                nextAlternate = wanted;
                nextWithin = 1;
            }
        }
        if (found == null) {
            current = null;
            return FileStatus.NO_RECORD;
        }
        // 鍵で読んだあとの順次読みは、その索引の続きから始まる
        active = keyIndex;
        atEnd = false;
        return moreWithSameKey(take(found, into));
    }

    /**
     * 読める状態か。読めないなら状態コードを返す。
     *
     * <p>読めなかったら、直前に読んだレコードは<b>もう現在のものではない</b>。
     * 規格は {@code REWRITE} と {@code DELETE} の前の入出力文が「成功した
     * {@code READ}」であることを求めている (85 規格 VII-51, 4.6.4(5))。
     */
    private String readable() {
        if (mode == null) {
            current = null;
            // 開いていないファイルへの要求は、文ごとに決まった状態になる (85 規格 VII の
            // 入出力状態の表: READ / START は 47、WRITE は 48、REWRITE / DELETE は 49)。
            // 42 は開いていないファイルを CLOSE したときだけである
            return FileStatus.READ_NOT_ALLOWED;
        }
        if (!mode.canRead()) {
            current = null;
            return FileStatus.READ_NOT_ALLOWED;
        }
        if (atEnd) {
            current = null;
            return FileStatus.NOT_READABLE;
        }
        return null;
    }

    private String take(ByteKey key, byte[] into) {
        byte[] record = records.get(key);
        current = key;
        int length = Math.min(record.length, into.length);
        System.arraycopy(record, 0, into, 0, length);
        lastLength = length;
        if (attributes.format() == RecordFormat.VARIABLE) {
            return record.length > into.length ? FileStatus.LENGTH_MISMATCH : FileStatus.OK;
        }
        Arrays.fill(into, length, into.length, attributes.codePage().space());
        return record.length == into.length ? FileStatus.OK : FileStatus.LENGTH_MISMATCH;
    }

    /** 位置だけを決める (要件 FR-101)。 */
    public String start(int programKey, byte[] key, KeyRelation relation) {
        int keyIndex = programKey + (throughPath ? 1 : 0);
        viaAlternate = keyIndex != 0;
        String checked = readable();
        if (checked != null && !FileStatus.NOT_READABLE.equals(checked)) {
            return checked;
        }
        int declared = keyIndex == 0 ? primary.length() : alternates.get(keyIndex - 1).length();
        if (key.length > declared) {
            return FileStatus.NO_RECORD;
        }
        if (keyIndex == 0) {
            ByteKey found = locate(records.navigableKeySet(), key, declared, relation);
            if (found == null) {
                return FileStatus.NO_RECORD;
            }
            nextPrimary = found;
        } else {
            TreeMap<ByteKey, List<ByteKey>> index = indexes.get(keyIndex - 1);
            ByteKey found = locate(index.navigableKeySet(), key, declared, relation);
            if (found == null) {
                return FileStatus.NO_RECORD;
            }
            nextAlternate = found;
            nextWithin = 0;
        }
        active = keyIndex;
        atEnd = false;
        current = null;
        return FileStatus.OK;
    }

    /**
     * 関係を満たす鍵 (要件 FR-101)。
     *
     * <h2>短い鍵は「先頭が一致するもの」を指す</h2>
     * <p>{@code START} に書く項目は、鍵と<b>同じ位置から始まって短くてよい</b>。
     * 規格がそう決めている。短く書けば「先頭 n 文字が一致するレコード」を指す
     * (総称鍵)。値そのものではなく<b>範囲</b>を指すことになる。
     *
     * <p>範囲は、書かれた値の後ろを {@code 0x00} で埋めた下端と {@code 0xFF} で埋めた
     * 上端で表せる。あとは端から探すだけで、木の性質をそのまま使える。
     * 端を作らずに 1 件ずつ先頭を比べると、鍵の多いファイルで遅くなる。
     *
     * @param wanted   書かれた値。宣言した鍵より短くてよい
     * @param declared 宣言した鍵の長さ
     */
    private static ByteKey locate(java.util.NavigableSet<ByteKey> keys, byte[] wanted,
                                  int declared, KeyRelation relation) {
        ByteKey low = new ByteKey(padded(wanted, declared, (byte) 0x00));
        ByteKey high = new ByteKey(padded(wanted, declared, (byte) 0xFF));
        return switch (relation) {
            case EQUAL -> {
                ByteKey found = keys.ceiling(low);
                yield found != null && found.compareTo(high) <= 0 ? found : null;
            }
            case GREATER -> keys.higher(high);
            case NOT_LESS -> keys.ceiling(low);
            case LESS -> keys.lower(low);
            case NOT_GREATER -> keys.floor(high);
        };
    }

    /** 書かれた値の後ろを埋めて、宣言した鍵の長さに合わせる。 */
    private static byte[] padded(byte[] wanted, int length, byte filler) {
        byte[] out = new byte[length];
        System.arraycopy(wanted, 0, out, 0, Math.min(wanted.length, length));
        java.util.Arrays.fill(out, Math.min(wanted.length, length), length, filler);
        return out;
    }

    // ---- 書く ----

    /**
     * 順アクセスで書く (要件 FR-101, FR-102)。
     *
     * <p>順アクセスの書き込みは<b>主鍵の昇順でなければならない</b>。索引を作りながら
     * 書き出していく形だからである。順序が崩れれば {@code 21} である。
     */
    @Override
    public String write(byte[] from) {
        viaAlternate = false;
        String checked = writable();
        if (checked != null) {
            return checked;
        }
        ByteKey key = keyOf(from, primary);
        if (!throughPath && lastWritten != null && key.compareTo(lastWritten) <= 0) {
            return FileStatus.KEY_SEQUENCE;
        }
        String status = insert(key, from);
        if (FileStatus.succeeded(status)) {
            lastWritten = key;
        }
        return status;
    }

    /** 乱アクセスで書く (要件 FR-101)。順序は問わない。 */
    public String writeKey(byte[] from) {
        viaAlternate = false;
        String checked = writable();
        if (checked != null) {
            return checked;
        }
        return insert(keyOf(from, primary), from);
    }

    private String insert(ByteKey key, byte[] from) {
        if (records.containsKey(key)) {
            return FileStatus.DUPLICATE_KEY;
        }
        if (allocation.exceeded(occupied(), sizeOf(from))) {
            // 順編成の 34 にあたるものが、鍵で引く編成では 24 である (要件 FR-141)
            return FileStatus.BOUNDARY;
        }
        String conflict = alternateConflict(key, from);
        if (conflict != null) {
            return conflict;
        }
        boolean duplicated = duplicatesAlternate(key, from);
        records.put(key, from.clone());
        indexInsert(key, records.get(key));
        lastLength = from.length;
        current = null;
        return duplicated ? FileStatus.DUPLICATE_ALTERNATE : FileStatus.OK;
    }

    /** いま書き出したとしたら何バイトになるか (要件 FR-141)。 */
    private long occupied() {
        long total = 0;
        for (byte[] record : records.values()) {
            total += sizeOf(record);
        }
        return total;
    }

    /** レコード 1 つが占める大きさ。可変長なら {@code RDW} の 4 バイトが付く。 */
    private long sizeOf(byte[] record) {
        return attributes.format() == RecordFormat.VARIABLE
                ? record.length + 4L
                : attributes.recordLength();
    }

    /** {@code WITH DUPLICATES} を書いていない副鍵は、同じ値を 2 つ持てない。 */
    private String alternateConflict(ByteKey primaryKey, byte[] record) {
        for (int i = 0; i < alternates.size(); i++) {
            Key alternate = alternates.get(i);
            if (alternate.duplicates()) {
                continue;
            }
            List<ByteKey> keys = indexes.get(i).get(keyOf(record, alternate));
            if (keys == null || keys.isEmpty()) {
                continue;
            }
            if (keys.size() > 1 || !keys.get(0).equals(primaryKey)) {
                // 断ったのは副索引である
                viaAlternate = true;
                return FileStatus.DUPLICATE_KEY;
            }
        }
        return null;
    }

    /**
     * 直前に読んだレコードを書き換える (要件 FR-102)。
     *
     * <p>主鍵を変えることはできない。書き換えではなく<b>別のレコード</b>になってしまう。
     */
    @Override
    public String rewrite(byte[] from) {
        viaAlternate = false;
        String checked = changeable();
        if (checked != null) {
            return checked;
        }
        if (current == null) {
            return FileStatus.NO_CURRENT_RECORD;
        }
        return keysKept(current, from) ? replace(current, from) : FileStatus.KEY_SEQUENCE;
    }

    /** 鍵で引いて書き換える (要件 FR-101)。レコードの中の主鍵が相手を決める。 */
    public String rewriteKey(byte[] from) {
        viaAlternate = false;
        String checked = changeable();
        if (checked != null) {
            return checked;
        }
        ByteKey key = throughPath ? firstOf(keyOf(from, alternates.get(0))) : keyOf(from, primary);
        if (key == null || !records.containsKey(key)) {
            return FileStatus.NO_RECORD;
        }
        return keysKept(key, from) ? replace(key, from) : FileStatus.KEY_SEQUENCE;
    }

    /** 主鍵も、経路を通しているならその代替鍵も、書き換えでは変えられない。 */
    private boolean keysKept(ByteKey key, byte[] from) {
        return keyOf(from, primary).equals(key) && (!throughPath
                || keyOf(from, alternates.get(0)).equals(keyOf(records.get(key), alternates.get(0))));
    }

    /** 経路の鍵が指す最初のレコードの主鍵。無ければ {@code null}。 */
    private ByteKey firstOf(ByteKey alternate) {
        List<ByteKey> keys = indexes.get(0).get(alternate);
        return keys == null || keys.isEmpty() ? null : keys.get(0);
    }

    private String replace(ByteKey key, byte[] from) {
        // 副鍵のぶつかりは<b>書き換える前に</b>見る。索引を組み直して確かめてから戻すと、
        // 同じ副鍵の並びが主鍵の順に戻ってしまう
        String conflict = alternateConflict(key, from);
        if (conflict != null) {
            return conflict;
        }
        boolean duplicated = duplicatesAlternate(key, from);
        byte[] previous = records.put(key, from.clone());
        indexUpdate(key, previous, records.get(key));
        lastLength = from.length;
        current = null;
        return duplicated ? FileStatus.DUPLICATE_ALTERNATE : FileStatus.OK;
    }

    @Override
    public String delete() {
        viaAlternate = false;
        String checked = changeable();
        if (checked != null) {
            return checked;
        }
        if (current == null) {
            return FileStatus.NO_CURRENT_RECORD;
        }
        remove(current);
        return FileStatus.OK;
    }

    /** 鍵で引いて消す (要件 FR-101)。 */
    public String deleteKey(byte[] key) {
        viaAlternate = false;
        String checked = changeable();
        if (checked != null) {
            return checked;
        }
        ByteKey wanted = new ByteKey(key.clone());
        if (throughPath) {
            wanted = firstOf(wanted);
        }
        if (wanted == null || !records.containsKey(wanted)) {
            return FileStatus.NO_RECORD;
        }
        remove(wanted);
        return FileStatus.OK;
    }

    private void remove(ByteKey key) {
        byte[] record = records.remove(key);
        if (record != null) {
            indexRemove(key, record);
        }
        current = null;
    }

    private String writable() {
        if (mode == null) {
            return FileStatus.WRITE_NOT_ALLOWED;
        }
        return mode.canWrite() ? null : FileStatus.WRITE_NOT_ALLOWED;
    }

    private String changeable() {
        if (mode == null) {
            return FileStatus.REWRITE_NOT_ALLOWED;
        }
        return mode == OpenMode.IO ? null : FileStatus.REWRITE_NOT_ALLOWED;
    }
}
