package dev.cobolonjava.runtime.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.cobolonjava.runtime.codepage.CodePages;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 索引編成のデータセット (要件 FR-100, FR-101, FR-102, FR-103)。
 *
 * <p>レコードを<b>中身の一部で引く</b>。鍵はレコードの中にあり、住所ではなく持ち物である。
 * 索引はデータから導けるので、ファイルに持つのはレコードだけである。
 */
@Tag("V1")
class IndexedDataSetTest {

    @TempDir
    Path directory;

    /** レコードは 8 バイト。主鍵が先頭 3 バイト、副鍵が次の 2 バイトである。 */
    private static final DataSetAttributes LAYOUT =
            new DataSetAttributes(RecordFormat.FIXED, 8, CodePages.DEFAULT);
    private static final IndexedDataSet.Key PRIMARY = new IndexedDataSet.Key(0, 3, false);

    private IndexedDataSet at(String name, IndexedDataSet.Key... alternates) {
        return new IndexedDataSet(directory.resolve(name), LAYOUT, PRIMARY, List.of(alternates));
    }

    private static byte[] area() {
        byte[] out = new byte[8];
        java.util.Arrays.fill(out, CodePages.DEFAULT.space());
        return out;
    }

    private static String decode(byte[] bytes) {
        return CodePages.DEFAULT.decode(bytes);
    }

    private static byte[] record(String key, String alternate, String rest) {
        return CodePages.DEFAULT.encode(key + alternate + rest);
    }

    private static byte[] key(String text) {
        return CodePages.DEFAULT.encode(text);
    }

    /** 主鍵 B / A / C の順に書いたデータセット。 */
    private IndexedDataSet seeded(String name, IndexedDataSet.Key... alternates) {
        IndexedDataSet file = at(name, alternates);
        file.open(OpenMode.OUTPUT, false);
        file.writeKey(record("BBB", "y1", "two"));
        file.writeKey(record("AAA", "x1", "one"));
        file.writeKey(record("CCC", "x1", "thr"));
        file.close();
        return at(name, alternates);
    }

    @Test
    @DisplayName("書き出す並びは主鍵の順である (FR-100)")
    void recordsAreStoredInKeyOrder() throws IOException {
        seeded("K.DAT");

        assertEquals("AAAx1oneBBBy1twoCCCx1thr",
                decode(Files.readAllBytes(directory.resolve("K.DAT"))));
    }

    @Test
    @DisplayName("経路を開くと代替鍵が主鍵になり、基本クラスターの書き込みは代替索引の一意性に従う (P-203)")
    void pathsUseTheAlternateKeyAsThePrimeKey() throws IOException {
        seeded("K.DAT");
        Files.createFile(directory.resolve("K.AIX"));
        Files.createFile(directory.resolve("K.PATH"));
        LAYOUT.withCluster("KSDS,3,0,K.AIX").write(directory.resolve("K.DAT"));
        LAYOUT.withCluster("AIX,2,3,N,K.DAT").write(directory.resolve("K.AIX"));
        LAYOUT.withCluster("PATH,K.AIX").write(directory.resolve("K.PATH"));
        IndexedDataSet.Key alternate = new IndexedDataSet.Key(3, 2, false);
        IndexedDataSet path = new IndexedDataSet(directory.resolve("K.PATH"), LAYOUT, alternate, List.of());

        assertEquals("00", path.open(OpenMode.IO, false));
        byte[] into = area();
        assertEquals("02", path.read(into));
        assertEquals("AAAx1one", decode(into));
        assertEquals("00", path.read(into));
        assertEquals("CCCx1thr", decode(into));
        assertEquals("21", path.rewrite(record("CCC", "z1", "thr")));
        assertEquals("00", path.readKey(0, key("y1"), into));
        assertEquals("BBBy1two", decode(into));
        assertEquals("00", path.rewrite(record("BBB", "y1", "new")));
        assertEquals("02", path.writeKey(record("ABA", "x1", "add")));
        assertEquals("00", path.deleteKey(key("x1")));
        assertEquals("23", path.readKey(0, key("q9"), into));
        path.close();

        // 書いた順が、開き直しても、どちらから開いても残る
        path = new IndexedDataSet(directory.resolve("K.PATH"), LAYOUT, alternate, List.of());
        path.open(OpenMode.INPUT, false);
        path.read(into);
        assertEquals("CCCx1thr", decode(into));
        path.read(into);
        assertEquals("ABAx1add", decode(into));
        path.close();

        assertEquals("39", new IndexedDataSet(directory.resolve("K.PATH"), LAYOUT, PRIMARY, List.of())
                .open(OpenMode.INPUT, false));
        assertEquals("39", new IndexedDataSet(directory.resolve("K.AIX"), LAYOUT, alternate, List.of())
                .open(OpenMode.INPUT, false));

        LAYOUT.withCluster("AIX,2,3,U,K.DAT").write(directory.resolve("K.AIX"));
        IndexedDataSet base = at("K.DAT");
        base.open(OpenMode.IO, false);
        assertEquals("22", base.writeKey(record("ZZZ", "y1", "dup")));
        assertEquals(2, base.vsamFunction());
        assertEquals("00", base.writeKey(record("ZZZ", "y2", "new")));
        base.close();
    }

    @Test
    @DisplayName("順次読みは主鍵の順に返す (FR-102)")
    void sequentialReadingFollowsTheKeyOrder() {
        IndexedDataSet file = seeded("K.DAT");

        file.open(OpenMode.INPUT, false);
        byte[] record = area();
        file.read(record);
        assertEquals("AAAx1one", decode(record));
        file.read(record);
        assertEquals("BBBy1two", decode(record));
        file.read(record);
        assertEquals("CCCx1thr", decode(record));
        assertEquals(FileStatus.AT_END, file.read(record));
    }

    @Test
    @DisplayName("主鍵で引ける (FR-101)")
    void recordsAreReadByPrimaryKey() {
        IndexedDataSet file = seeded("K.DAT");

        file.open(OpenMode.INPUT, false);
        byte[] record = area();
        assertEquals(FileStatus.OK, file.readKey(0, key("BBB"), record));
        assertEquals("BBBy1two", decode(record));
        assertEquals(FileStatus.NO_RECORD, file.readKey(0, key("ZZZ"), record));
    }

    @Test
    @DisplayName("鍵で読んだあとの順次読みはその次から続く (FR-101)")
    void sequentialReadingResumesAfterAKeyedRead() {
        IndexedDataSet file = seeded("K.DAT");

        file.open(OpenMode.INPUT, false);
        byte[] record = area();
        file.readKey(0, key("AAA"), record);
        file.read(record);
        assertEquals("BBBy1two", decode(record));
    }

    @Test
    @DisplayName("同じ主鍵は 2 つ持てない (FR-103)")
    void aDuplicatePrimaryKeyIsRejected() {
        IndexedDataSet file = seeded("K.DAT");

        file.open(OpenMode.IO, false);
        assertEquals(FileStatus.DUPLICATE_KEY, file.writeKey(record("AAA", "z9", "dup")));
    }

    @Test
    @DisplayName("順アクセスの書き込みは昇順でなければならない (FR-103)")
    void sequentialWritesMustAscend() {
        IndexedDataSet file = at("K.DAT");

        file.open(OpenMode.OUTPUT, false);
        assertEquals(FileStatus.OK, file.write(record("AAA", "x1", "one")));
        assertEquals(FileStatus.OK, file.write(record("BBB", "y1", "two")));
        assertEquals(FileStatus.KEY_SEQUENCE, file.write(record("ABC", "z1", "bad")));
    }

    @Test
    @DisplayName("START は読まずに位置を決める (FR-101)")
    void startPositionsWithoutReading() {
        IndexedDataSet file = seeded("K.DAT");
        file.open(OpenMode.INPUT, false);
        byte[] record = area();

        assertEquals(FileStatus.OK, file.start(0, key("BBB"), KeyRelation.NOT_LESS));
        file.read(record);
        assertEquals("BBBy1two", decode(record));

        assertEquals(FileStatus.OK, file.start(0, key("BBB"), KeyRelation.GREATER));
        file.read(record);
        assertEquals("CCCx1thr", decode(record));

        // 小さいほうを探す関係では、満たす最後のレコードが位置になる
        assertEquals(FileStatus.OK, file.start(0, key("CCC"), KeyRelation.LESS));
        file.read(record);
        assertEquals("BBBy1two", decode(record));

        assertEquals(FileStatus.NO_RECORD, file.start(0, key("ZZZ"), KeyRelation.GREATER));
    }

    @Test
    @DisplayName("副鍵で引ける (FR-100, FR-101)")
    void recordsAreReadByAnAlternateKey() {
        IndexedDataSet.Key alternate = new IndexedDataSet.Key(3, 2, true);
        IndexedDataSet file = seeded("K.DAT", alternate);

        file.open(OpenMode.INPUT, false);
        byte[] record = area();
        assertEquals(FileStatus.OK, file.readKey(1, key("y1"), record));
        assertEquals("BBBy1two", decode(record));
        assertEquals(FileStatus.NO_RECORD, file.readKey(1, key("zz"), record));
    }

    @Test
    @DisplayName("副鍵の重複は書いた順に返る (FR-100)")
    void duplicateAlternateKeysComeBackInOrder() {
        IndexedDataSet.Key alternate = new IndexedDataSet.Key(3, 2, true);
        IndexedDataSet file = seeded("K.DAT", alternate);

        file.open(OpenMode.INPUT, false);
        byte[] record = area();
        // 同じ副鍵のレコードがまだ続くあいだは 02 である (85 規格 VII-3, 1.3.5(1)B)。
        // 以前は 00 を期待していた。並びだけを見るつもりの検査が、状態も固定していた
        assertEquals(FileStatus.DUPLICATE_ALTERNATE, file.readKey(1, key("x1"), record));
        assertEquals("AAAx1one", decode(record));
        // 同じ副鍵の続きは、主鍵の順にたどる。並びの最後は 00 である
        assertEquals(FileStatus.OK, file.read(record));
        assertEquals("CCCx1thr", decode(record));
        // 副鍵を読み切れば次の副鍵へ移る
        assertEquals(FileStatus.OK, file.read(record));
        assertEquals("BBBy1two", decode(record));
    }

    @Test
    @DisplayName("副鍵を書き換えたレコードは、同じ値の並びの末尾へ移る (FR-102)")
    void rewritingAnAlternateKeyMovesTheRecordToTheEndOfItsChain() {
        // 索引はレコードから導けるが、<b>並びまでは導けない</b>。組み直すと主鍵の順に
        // 戻ってしまい、あとから入ったレコードが先に返る (IX215A START-TEST-GF-09)
        IndexedDataSet.Key alternate = new IndexedDataSet.Key(3, 2, true);
        IndexedDataSet file = seeded("K.DAT", alternate);

        file.open(OpenMode.IO, false);
        byte[] record = area();
        // BBB の副鍵を y1 から x1 へ変える。x1 の並びはすでに AAA / CCC である
        // 書き換えが副鍵の重複を作ったので 02 である
        assertEquals(FileStatus.DUPLICATE_ALTERNATE,
                file.rewriteKey(record("BBB", "x1", "two")));

        assertEquals(FileStatus.DUPLICATE_ALTERNATE, file.readKey(1, key("x1"), record));
        assertEquals("AAAx1one", decode(record));
        assertEquals(FileStatus.DUPLICATE_ALTERNATE, file.read(record));
        assertEquals("CCCx1thr", decode(record));
        // 主鍵の順なら BBB が CCC より先に来る。書き換えた順だから末尾である
        assertEquals(FileStatus.OK, file.read(record));
        assertEquals("BBBx1two", decode(record));
    }

    @Test
    @DisplayName("副鍵の値が変わらない書き換えは並びを動かさない (FR-102)")
    void rewritingWithoutChangingTheAlternateKeyKeepsThePosition() {
        IndexedDataSet.Key alternate = new IndexedDataSet.Key(3, 2, true);
        IndexedDataSet file = seeded("K.DAT", alternate);

        file.open(OpenMode.IO, false);
        byte[] record = area();
        assertEquals(FileStatus.DUPLICATE_ALTERNATE,
                file.rewriteKey(record("AAA", "x1", "ONE")));

        assertEquals(FileStatus.DUPLICATE_ALTERNATE, file.readKey(1, key("x1"), record));
        assertEquals("AAAx1ONE", decode(record));
        assertEquals(FileStatus.OK, file.read(record));
        assertEquals("CCCx1thr", decode(record));
    }

    @Test
    @DisplayName("重複を許さない副鍵は同じ値を 2 つ持てない (FR-103)")
    void anAlternateWithoutDuplicatesRejectsTheSecond() {
        IndexedDataSet.Key alternate = new IndexedDataSet.Key(3, 2, false);
        IndexedDataSet file = at("K.DAT", alternate);

        file.open(OpenMode.OUTPUT, false);
        assertEquals(FileStatus.OK, file.writeKey(record("AAA", "x1", "one")));
        assertEquals(FileStatus.DUPLICATE_KEY, file.writeKey(record("BBB", "x1", "two")));
        assertEquals(FileStatus.OK, file.writeKey(record("CCC", "x2", "thr")));
    }

    @Test
    @DisplayName("副鍵の順に順次読みできる (FR-101)")
    void startCanFollowAnAlternateIndex() {
        IndexedDataSet.Key alternate = new IndexedDataSet.Key(3, 2, true);
        IndexedDataSet file = seeded("K.DAT", alternate);

        file.open(OpenMode.INPUT, false);
        assertEquals(FileStatus.OK, file.start(1, key("x1"), KeyRelation.NOT_LESS));
        byte[] record = area();
        file.read(record);
        assertEquals("AAAx1one", decode(record));
        file.read(record);
        assertEquals("CCCx1thr", decode(record));
        file.read(record);
        assertEquals("BBBy1two", decode(record));
        assertEquals(FileStatus.AT_END, file.read(record));
    }

    @Test
    @DisplayName("書き換えで主鍵は変えられない (FR-103)")
    void rewritingCannotChangeThePrimaryKey() {
        IndexedDataSet file = seeded("K.DAT");

        file.open(OpenMode.IO, false);
        byte[] record = area();
        file.read(record);
        assertEquals(FileStatus.KEY_SEQUENCE, file.rewrite(record("ZZZ", "x1", "one")));
        assertEquals(FileStatus.OK, file.rewrite(record("AAA", "x9", "ONE")));
    }

    @Test
    @DisplayName("鍵で引いた書き換えと削除ができる (FR-101)")
    void recordsAreChangedByKey() {
        IndexedDataSet file = seeded("K.DAT");

        file.open(OpenMode.IO, false);
        assertEquals(FileStatus.OK, file.rewriteKey(record("BBB", "y9", "TWO")));
        assertEquals(FileStatus.NO_RECORD, file.rewriteKey(record("ZZZ", "y9", "non")));
        assertEquals(FileStatus.OK, file.deleteKey(key("AAA")));
        assertEquals(FileStatus.NO_RECORD, file.deleteKey(key("AAA")));
        file.close();

        IndexedDataSet back = at("K.DAT");
        back.open(OpenMode.INPUT, false);
        byte[] record = area();
        back.read(record);
        assertEquals("BBBy9TWO", decode(record));
        back.read(record);
        assertEquals("CCCx1thr", decode(record));
        assertEquals(FileStatus.AT_END, back.read(record));
    }

    @Test
    @DisplayName("読んだあとなら削除できる (FR-102)")
    void deletingFollowsARead() {
        IndexedDataSet file = seeded("K.DAT");

        file.open(OpenMode.IO, false);
        assertEquals(FileStatus.NO_CURRENT_RECORD, file.delete());
        file.read(area());
        assertEquals(FileStatus.OK, file.delete());
        assertEquals(FileStatus.NO_CURRENT_RECORD, file.delete());
    }

    @Test
    @DisplayName("I-O 以外での書き換えと削除は 49 になる (FR-103)")
    void changingOutsideInputOutputReportsFortyNine() {
        IndexedDataSet file = seeded("K.DAT");

        file.open(OpenMode.INPUT, false);
        file.read(area());
        assertEquals(FileStatus.REWRITE_NOT_ALLOWED, file.rewrite(record("AAA", "x1", "one")));
        assertEquals(FileStatus.REWRITE_NOT_ALLOWED, file.delete());
    }

    @Test
    @DisplayName("開いていないファイルへの要求は、文ごとに決まった状態になる (FR-103)")
    void everyOperationNeedsAnOpenFile() {
        // 以前はどの操作も 42 になることを検査していた。順編成はもとから 47 / 48 / 49 を
        // 返しており、編成で番号が違っていた。42 は開いていないファイルの CLOSE だけである
        // (85 規格 VII の入出力状態の表。ZCVS の ZF104A で見つかった)
        IndexedDataSet file = at("K.DAT");

        assertEquals(FileStatus.READ_NOT_ALLOWED, file.read(area()));
        assertEquals(FileStatus.READ_NOT_ALLOWED, file.readKey(0, key("AAA"), area()));
        assertEquals(FileStatus.WRITE_NOT_ALLOWED, file.write(record("AAA", "x1", "one")));
        assertEquals(FileStatus.WRITE_NOT_ALLOWED, file.writeKey(record("AAA", "x1", "one")));
        assertEquals(FileStatus.REWRITE_NOT_ALLOWED, file.rewrite(record("AAA", "x1", "one")));
        assertEquals(FileStatus.REWRITE_NOT_ALLOWED, file.delete());
        assertEquals(FileStatus.READ_NOT_ALLOWED, file.start(0, key("AAA"), KeyRelation.EQUAL));
        assertEquals(FileStatus.NOT_OPEN, file.close());
    }

    @Test
    @DisplayName("ないファイルは OUTPUT 以外では 35 になる (FR-103)")
    void aMissingFileNeedsOutputOrOptional() {
        assertEquals(FileStatus.NOT_FOUND, at("NONE.DAT").open(OpenMode.INPUT, false));
        assertEquals(FileStatus.OPTIONAL_CREATED, at("NONE.DAT").open(OpenMode.INPUT, true));
    }

    // ---- 割当てが決めること (要件 FR-113, FR-141) ----

    @Test
    @DisplayName("形が壊れていれば、開いた時点で 30 になる (FR-141)")
    void aDamagedDataSetCannotBeOpened() throws IOException {
        Path path = directory.resolve("K.DAT");
        Files.write(path, CodePages.DEFAULT.encode("AAAx1oneBBBy1"));
        LAYOUT.write(path);
        IndexedDataSet file = at("K.DAT");

        // 読む順序は鍵の順であり、バイト列の位置と対応しない。
        // だから順編成のように「壊れた場所まで読める」とは言えない
        assertEquals(FileStatus.IO_ERROR, file.open(OpenMode.INPUT, false));
        assertEquals(FileStatus.READ_NOT_ALLOWED, file.read(area()));
    }

    @Test
    @DisplayName("割り当てた領域を越えれば 24 になる (FR-141)")
    void writingPastTheAllocationReportsTwentyFour() {
        IndexedDataSet file = at("K.DAT");
        file.limit(16);

        file.open(OpenMode.OUTPUT, false);
        assertEquals(FileStatus.OK, file.writeKey(record("AAA", "x1", "one")));
        assertEquals(FileStatus.OK, file.writeKey(record("BBB", "y1", "two")));
        assertEquals(FileStatus.BOUNDARY, file.writeKey(record("CCC", "z1", "thr")));
    }

    @Test
    @DisplayName("無いメンバは開けない (FR-113)")
    void aMissingMemberCannotBeOpened() {
        IndexedDataSet file = at("K.DAT");
        file.member(true);

        assertThrows(DataSetOpenException.class, () -> file.open(OpenMode.INPUT, false));
    }

    @Test
    @DisplayName("区分データセットそのものは開けない (FR-113)")
    void aLibraryIsNotOpenedByItself() throws IOException {
        Files.createDirectory(directory.resolve("K.LIB"));
        IndexedDataSet file = at("K.LIB");

        assertThrows(DataSetOpenException.class, () -> file.open(OpenMode.INPUT, false));
    }

    @Test
    @DisplayName("同じ副鍵の並びは、閉じて開き直しても入った順のままである (P-087)")
    void duplicateChainsKeepArrivalOrderAcrossClose() {
        IndexedDataSet.Key alternate = new IndexedDataSet.Key(3, 2, true);
        IndexedDataSet file = at("ARRIVE.DAT", alternate);

        file.open(OpenMode.OUTPUT, false);
        file.close();
        file.open(OpenMode.IO, false);
        // 主鍵の順とは逆に入れる。CCC が先、AAA があと
        assertEquals(FileStatus.OK, file.writeKey(record("CCC", "x1", "thr")));
        assertEquals(FileStatus.DUPLICATE_ALTERNATE, file.writeKey(record("AAA", "x1", "one")));
        file.close();

        file.open(OpenMode.INPUT, false);
        byte[] record = area();
        // 開き直して主鍵の順に戻っていれば、AAA が先に返る
        assertEquals(FileStatus.DUPLICATE_ALTERNATE, file.readKey(1, key("x1"), record));
        assertEquals("CCCx1thr", decode(record));
        assertEquals(FileStatus.OK, file.read(record));
        assertEquals("AAAx1one", decode(record));
    }
}
