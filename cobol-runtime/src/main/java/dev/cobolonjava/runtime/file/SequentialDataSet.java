package dev.cobolonjava.runtime.file;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 順編成のデータセット (要件 FR-100, FR-102, FR-110)。
 *
 * <p>中身は<b>生バイト</b>である。どこでレコードが切れるかは
 * {@link DataSetAttributes} が決める。バイト列の中には書かれていない。
 *
 * <h2>状態を持つのは開き方と位置だけ</h2>
 * <p>入出力文の意味論は「いま開いているか」「どこまで読んだか」で決まる。
 * 開いていないのに読めば {@code 42}、終わりまで読んだあとにまた読めば {@code 46} である。
 * <b>誤りの種類が状態から決まる</b>ため、状態はここが持つ。
 *
 * <h2>いちどに読み込む</h2>
 * <p>いまの段では、開いたときにファイル全体を読み、閉じるときに書き出す。順に読む使い方では
 * 差が出ず、レコードの切り出しに集中できる。大きなデータセットを流す形は
 * 未解決である (暫定判断 P-038)。
 *
 * <h2>割当てが決めることは別に持つ</h2>
 * <p>取った領域の大きさと、指しているのが区分データセットのメンバかどうかは、
 * <b>編成によらず同じこと</b>である。{@link DataSetAllocation} に置いて、
 * 相対編成・索引編成と分け合う (暫定判断 P-053 の解消)。
 */
public final class SequentialDataSet implements DataSet {

    private final Path path;
    /** 開くたびにサイドカーから読み直す。バイト列を切り分けた属性が正だからである。 */
    private DataSetAttributes attributes;

    private OpenMode mode;
    private List<byte[]> records;
    private int position;
    private int lineOffset;
    private boolean atEnd;
    /**
     * 直前に読んだレコードの番号。{@code REWRITE} が書き換える相手である。
     *
     * <p>{@code -1} は「いま指しているレコードがない」ことを表す。読む前、書いたあと、
     * 書き換えたあとがそれにあたる。
     */
    private int current = -1;
    private int lastLength;
    /**
     * 形が壊れている位置。{@code -1} は壊れていないことを表す。
     *
     * <p>開いたときにバイト列を切り分けると、途中で<b>それ以上切れない</b>ことがある。
     * 固定長で長さが割り切れない、可変長で {@code RDW} がつながらない、という形である。
     * 壊れた場所まで読み進めたときに初めて誤りにするのは、そこまでのレコードは
     * 実際に読めているからである。ホストも同じで、装置の誤りは読んだ時点で立つ。
     */
    private int damagedAt = -1;

    /** 磁気テープか。巻の境目を持つ。 */
    private boolean tape;
    /** 2 本目からの各巻が始まるレコードの番号。書いたときに作り、開くときに読む。 */
    private List<Integer> volumeStarts = new ArrayList<>();
    /** 読んでいる巻 (0 から)。 */
    private int volume;

    @Override
    public void tape(boolean value) {
        tape = value;
    }

    /** 巻の境目を置くファイル。データの隣に置く。 */
    private Path volumesFile() {
        return path.resolveSibling(path.getFileName() + ".volumes");
    }

    private int volumeStart(int index) {
        return index == 0 ? 0 : volumeStarts.get(index - 1);
    }

    private int volumeEnd(int index) {
        return index < volumeStarts.size() ? volumeStarts.get(index) : records.size();
    }

    @Override
    public String nextVolume() {
        if (mode == null) {
            return FileStatus.NOT_OPEN;
        }
        if (!tape) {
            return FileStatus.NON_REEL;
        }
        if (mode.canWrite()) {
            // 書いている巻を閉じ、次の巻を始める。何も書かずに閉じれば空の巻になる
            volumeStarts.add(records.size());
        } else {
            // 読んでいる巻の残りを飛ばし、次の巻の頭へ。最後の巻の先は終わりである
            volume++;
            position = volume <= volumeStarts.size() ? volumeStart(volume) : records.size();
            current = -1;
        }
        return FileStatus.OK;
    }

    @Override
    public String reverse() {
        if (!tape) {
            return FileStatus.OPEN_CONFLICT;
        }
        // 逆から読む。巻の境目は逆にしても読む順には効かないので捨てる
        records = new ArrayList<>(records);
        java.util.Collections.reverse(records);
        volumeStarts = new ArrayList<>();
        return FileStatus.OK;
    }
    /** ジョブが割り当てで決めたこと (要件 FR-113, FR-141)。 */
    private final DataSetAllocation allocation = new DataSetAllocation();

    public SequentialDataSet(Path path, DataSetAttributes attributes) {
        this.path = path;
        this.attributes = attributes;
    }

    /** 属性をサイドカーから読んで開く用意をする。 */
    public static SequentialDataSet at(Path path) {
        return new SequentialDataSet(path, DataSetAttributes.read(path));
    }

    /**
     * 属性をサイドカーから読んで開く用意をする。サイドカーがなければ宣言に拠る。
     *
     * @param declared プログラムが {@code SELECT} と {@code FD} に書いた様式
     */
    public static SequentialDataSet at(Path path, DataSetAttributes declared) {
        SequentialDataSet file =
                new SequentialDataSet(path, DataSetAttributes.read(path, declared));
        file.declared = declared;
        return file;
    }

    /** プログラムが宣言した様式。宣言を知らずに用意したファイルでは {@code null}。 */
    private DataSetAttributes declared;

    /**
     * 置かれているファイルの属性が、宣言と食い違っているか。
     *
     * <p>様式 (固定長か可変長か) と、固定長のレコード長を見る。可変長の最大長は、宣言の
     * ほうが短くても読めるレコードがあるので見ない。以前は置かれている属性を黙って使い、
     * 9 byte と宣言したファイルで 8 byte のレコードを読んでいた (ZCVS の ZF109A)。
     */
    private boolean conflictsWithDeclaration() {
        if (declared == null) {
            return false;
        }
        return declared.format() != attributes.format()
                || (declared.format() == RecordFormat.FIXED
                    && declared.recordLength() != attributes.recordLength());
    }

    public DataSetAttributes attributes() {
        return attributes;
    }

    @Override
    public void limit(long bytes) {
        allocation.limit(bytes);
    }

    @Override
    public void secondary(boolean value) {
        allocation.secondary(value);
    }

    @Override
    public dev.cobolonjava.runtime.abend.AbendCode spaceAbend() {
        return allocation.spaceAbend();
    }

    @Override
    public void member(boolean value) {
        allocation.member(value);
    }

    /** 開いているかどうか。 */
    public boolean isOpen() {
        return mode != null;
    }

    /** いまの開き方。開いていなければ {@code null}。 */
    @Override
    public OpenMode mode() {
        return mode;
    }

    /**
     * 開く (要件 FR-102)。
     *
     * @return ファイル状態コード
     */
    public String open(OpenMode requested) {
        return open(requested, false);
    }

    /**
     * 開く (要件 FR-102, FR-103)。
     *
     * <p>{@code OUTPUT} 以外は<b>ファイルがあることを前提とする</b>。ないなら {@code 35} で
     * ある。{@code SELECT OPTIONAL} と書いてあるときだけ、空のファイルとして作って
     * {@code 05} を返す。黙って空のファイルを作ると、入力を取り違えたジョブが
     * 「0 件処理した」と言って正常終了してしまう。
     *
     * <p>区分データセットのメンバだけは<b>状態コードにならない</b> (要件 FR-113)。
     * 割当ては通っている — データセットはあるのだから — のにメンバが無い、というのは
     * この {@code OPEN} 文の失敗ではなく、開くという操作の失敗である。
     * {@link DataSetOpenException} で止める。
     *
     * @param optional {@code SELECT OPTIONAL} と書かれているか
     * @return ファイル状態コード
     */
    public String open(OpenMode requested, boolean optional) {
        if (mode != null) {
            return FileStatus.ALREADY_OPEN;
        }
        String refused = allocation.opening(path, requested, optional, attributes.codePage());
        if (refused != null) {
            return refused;
        }
        boolean missing = !Files.isReadable(path);
        // 置かれているものを書き直す OUTPUT では、これまでどおり見ない。DD の記述だけがあるときは、
        // その記述と宣言が食い違えばホストと同じく開けない (暫定判断 P-206)
        if ((requested == OpenMode.OUTPUT ? DataSetAttributes.describedOnly(path) : !missing)
                && conflictsWithDeclaration()) {
            return FileStatus.ATTRIBUTE_CONFLICT;
        }
        damagedAt = -1;
        if (requested == OpenMode.OUTPUT || missing) {
            records = new ArrayList<>();
        } else {
            byte[] bytes;
            try {
                bytes = Files.readAllBytes(path);
            } catch (IOException e) {
                throw new DataSetIoException("read", path, e);
            }
            RecordFraming.Framed framed = RecordFraming.split(bytes, attributes, false);
            records = new ArrayList<>(framed.records());
            damagedAt = framed.damagedAt();
        }
        volume = 0;
        volumeStarts = new ArrayList<>();
        if (tape && requested != OpenMode.OUTPUT && Files.isReadable(volumesFile())) {
            try {
                for (String line : Files.readAllLines(volumesFile())) {
                    if (!line.isBlank()) {
                        volumeStarts.add(Integer.parseInt(line.trim()));
                    }
                }
            } catch (IOException e) {
                throw new DataSetIoException("read", volumesFile(), e);
            }
        }
        mode = requested;
        // EXTEND は末尾から書き足す。ほかは先頭から
        position = requested == OpenMode.EXTEND ? records.size() : 0;
        lineOffset = 0;
        atEnd = false;
        current = -1;
        lastLength = 0;
        return missing && requested != OpenMode.OUTPUT
                ? FileStatus.OPTIONAL_CREATED
                : FileStatus.OK;
    }

    /** {@code CODE-SET} の変換の表。中の字 → 外の字、外の字 → 中の字。無ければ変換しない。 */
    private byte[] toExternal;
    private byte[] toInternal;

    /**
     * 外のレコードを ASCII にする ({@code CODE-SET IS} STANDARD-1 の符号系)。
     *
     * <p>書くときに実行時のコードページから ASCII へ、読むときに戻す。ASCII に無い字は
     * 置換文字 (X'1A') になる。REWRITE は持たない (CODE-SET のファイルは順に読むか書くかで
     * ある)。変換の表は実機と突き合わせていない。
     */
    public void codeSetAscii() {
        toExternal = new byte[256];
        toInternal = new byte[256];
        java.util.Arrays.fill(toExternal, (byte) 0x1A);
        java.util.Arrays.fill(toInternal, (byte) 0x3F);
        for (int b = 0; b < 256; b++) {
            char c = attributes.codePage().decode(new byte[] {(byte) b}).charAt(0);
            if (c < 0x80) {
                toExternal[b] = (byte) c;
                toInternal[c] = (byte) b;
            }
        }
    }

    private static void translate(byte[] bytes, int length, byte[] table) {
        if (table != null) {
            for (int i = 0; i < length; i++) {
                bytes[i] = table[bytes[i] & 0xFF];
            }
        }
    }

    /**
     * 1 レコード読む (要件 FR-102)。
     *
     * @param into 読み込む先。足りなければ空白で埋め、あふれれば切り捨てる
     * @return ファイル状態コード
     */
    public String read(byte[] into) {
        if (mode == null || !mode.canRead()) {
            // 開いていないのは「読める開き方ではない」に含まれる。規格の 47 は
            // 「INPUT でも I-O でもないファイルへの READ」であり、閉じたファイルも
            // そこに入る (85 規格 VII-5, 1.3.5(4)F)。42 は CLOSE のための番号である
            current = -1;
            return FileStatus.READ_NOT_ALLOWED;
        }
        // 読めなかったら、直前に読んだレコードは<b>もう現在のものではない</b>。
        // 規格は REWRITE の前の入出力文が「成功した READ」であることを求めている
        // (85 規格 VII-51, 4.6.4(5))。消しておかないと、終わりまで読んだあとの
        // REWRITE が 1 本前のレコードを書き換えてしまう
        if (atEnd) {
            // 終わりまで読んだあとにまた読むのは、位置が定まっていない
            current = -1;
            return FileStatus.NOT_READABLE;
        }
        if (position == damagedAt) {
            // 切り分けが途中で行き詰まった場所である。ここから先は読めない
            current = -1;
            return FileStatus.IO_ERROR;
        }
        // 読み終えた巻 (空の巻も) は、次の巻へ自動で移る
        while (volume < volumeStarts.size() && position >= volumeEnd(volume)) {
            volume++;
        }
        if (position >= records.size()) {
            atEnd = true;
            current = -1;
            return FileStatus.AT_END;
        }
        byte[] record = records.get(position++);
        current = position - 1;
        if (attributes.format() == RecordFormat.LINE) {
            int remaining = record.length - lineOffset;
            int length = Math.min(remaining, into.length);
            System.arraycopy(record, lineOffset, into, 0, length);
            translate(into, length, toInternal);
            Arrays.fill(into, length, into.length, attributes.codePage().space());
            lastLength = length;
            // z/OS UNIX の LINE SEQUENTIAL は短い領域に収まらない分を次の READ に回す。
            if (length < remaining && length != 0) {
                lineOffset += length;
                position--;
            } else {
                lineOffset = 0;
            }
            return FileStatus.OK;
        }
        int length = Math.min(record.length, into.length);
        System.arraycopy(record, 0, into, 0, length);
        translate(into, length, toInternal);
        lastLength = length;
        if (attributes.format() == RecordFormat.VARIABLE) {
            // 可変長では受取領域の余りに触らない。規格上そこの中身は決まっていない
            return record.length > into.length ? FileStatus.LENGTH_MISMATCH : FileStatus.OK;
        }
        Arrays.fill(into, length, into.length, attributes.codePage().space());
        return record.length == into.length ? FileStatus.OK : FileStatus.LENGTH_MISMATCH;
    }

    /**
     * 直前に読み書きしたレコードの長さ。
     *
     * <p>可変長では<b>長さそのものがデータである</b>。{@code DEPENDING ON} の項目へ返すために
     * 要る (要件 FR-106)。
     */
    public int lastLength() {
        return lastLength;
    }

    /**
     * 1 レコード書く (要件 FR-102)。
     *
     * @return ファイル状態コード
     */
    public String write(byte[] from) {
        // 順編成の WRITE は OUTPUT か EXTEND だけである。I-O で開いたファイルへは
        // 書けない——読みながら書き戻すのは REWRITE の仕事だからである。
        // 開いていないのも同じ番号に入る (85 規格 VII-5, 1.3.5(4)G)
        if (mode != OpenMode.OUTPUT && mode != OpenMode.EXTEND) {
            return FileStatus.WRITE_NOT_ALLOWED;
        }
        if (allocation.exceeded(written(), sizeOf(from))) {
            return FileStatus.NO_SPACE;
        }
        byte[] record = from.clone();
        translate(record, record.length, toExternal);
        records.add(record);
        position = records.size();
        current = -1;
        lastLength = from.length;
        return FileStatus.OK;
    }

    /**
     * 直前に読んだレコードを書き換える (要件 FR-102)。
     *
     * <p>順編成の {@code REWRITE} は<b>読んだ直後にしか書けない</b>。書き換える相手は
     * 「いま指しているレコード」であり、読まなければ何も指していないからである。
     * 開き方も {@code I-O} に限る。読みながら書き戻す使い方だけが意味を持つ。
     *
     * @return ファイル状態コード
     */
    public String rewrite(byte[] from) {
        if (toExternal != null) {
            throw new UnsupportedOperationException(
                    "REWRITE on a CODE-SET file is not supported yet");
        }
        if (mode == null) {
            return FileStatus.REWRITE_NOT_ALLOWED;
        }
        if (mode != OpenMode.IO) {
            return FileStatus.REWRITE_NOT_ALLOWED;
        }
        if (current < 0) {
            return FileStatus.NO_CURRENT_RECORD;
        }
        if (from.length != records.get(current).length) {
            // 順編成では<b>長さを変えられない</b>。あとのレコードの位置がずれてしまう。
            // 可変長でも同じである——規格は「書き換えるレコードの文字位置の数は、
            // 置き換えられるレコードの文字位置の数と等しくなければならない」と決めて
            // いる (85 規格 VII-48)。CCVS85 の SQ227A / SQ228A がここを見ている
            return FileStatus.REWRITE_LENGTH;
        }
        records.set(current, from.clone());
        lastLength = from.length;
        current = -1;
        return FileStatus.OK;
    }

    /**
     * 閉じる (要件 FR-102)。書いていれば、ここでファイルへ流し込む。
     *
     * @return ファイル状態コード
     */
    public String close() {
        if (mode == null) {
            return FileStatus.NOT_OPEN;
        }
        if (mode.canWrite()) {
            try {
                Files.write(path, join(records), StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                attributes.write(path);
                if (tape) {
                    StringBuilder text = new StringBuilder();
                    volumeStarts.forEach(start -> text.append(start).append('\n'));
                    Files.writeString(volumesFile(), text);
                }
            } catch (IOException e) {
                throw new DataSetIoException("write", path, e);
            }
        }
        mode = null;
        records = null;
        current = -1;
        return FileStatus.OK;
    }

    // ---- 領域の勘定 ----

    /** いま書き出したとしたら何バイトになるか。 */
    private long written() {
        long total = 0;
        for (byte[] record : records) {
            total += sizeOf(record);
        }
        return total;
    }

    /**
     * レコード 1 つが占める大きさ。
     *
     * <p>様式によって、レコードの中身のほかに付くものが違う。可変長なら {@code RDW} の
     * 4 バイト、行順なら区切りの 1 バイトである。固定長は中身の長さによらず
     * <b>つねにレコード長</b>を占める。
     */
    private long sizeOf(byte[] record) {
        return switch (attributes.format()) {
            case FIXED -> attributes.recordLength();
            case VARIABLE -> record.length + 4L;
            case LINE -> record.length + 1L;
        };
    }

    /** レコードをバイト列へ戻す。 */
    private byte[] join(List<byte[]> all) {
        return switch (attributes.format()) {
            case FIXED -> joinFixed(all);
            case VARIABLE -> joinVariable(all);
            case LINE -> joinLines(all);
        };
    }

    private byte[] joinFixed(List<byte[]> all) {
        int length = attributes.recordLength();
        byte[] out = new byte[all.size() * length];
        Arrays.fill(out, attributes.codePage().space());
        for (int i = 0; i < all.size(); i++) {
            byte[] record = all.get(i);
            System.arraycopy(record, 0, out, i * length, Math.min(record.length, length));
        }
        return out;
    }

    private static byte[] joinVariable(List<byte[]> all) {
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

    /** 行順で書くときは<b>末尾の空白を落とす</b>。 */
    private byte[] joinLines(List<byte[]> all) {
        byte newline = newline();
        byte space = attributes.codePage().space();
        int total = 0;
        List<byte[]> trimmed = new ArrayList<>();
        for (byte[] record : all) {
            int end = record.length;
            while (end > 0 && record[end - 1] == space) {
                end--;
            }
            byte[] one = Arrays.copyOf(record, end);
            trimmed.add(one);
            total += end + 1;
        }
        byte[] out = new byte[total];
        int at = 0;
        for (byte[] record : trimmed) {
            System.arraycopy(record, 0, out, at, record.length);
            at += record.length;
            out[at++] = newline;
        }
        return out;
    }

    /**
     * 区切りの改行。
     *
     * <p>コードページのものを使う。EBCDIC なら {@code 0x15} であり、{@code 0x0A} ではない。
     * 生バイトで持つと決めた以上、区切りもそのコードページのものになる。
     */
    private byte newline() {
        return attributes.codePage().encode("\n")[0];
    }
}
