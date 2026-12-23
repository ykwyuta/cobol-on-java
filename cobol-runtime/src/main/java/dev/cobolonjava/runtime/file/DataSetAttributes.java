package dev.cobolonjava.runtime.file;

import dev.cobolonjava.runtime.codepage.CodePage;
import dev.cobolonjava.runtime.codepage.CodePages;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * データセットの属性 (要件 FR-110)。
 *
 * <p>データ本体とは<b>別に持つ</b>。ホストではデータセットのラベルにある情報であり、
 * バイト列の中には書かれていない。変換して保存すれば属性は要らなくなるが、
 * それでは L3 互換が原理的に成立しない。
 *
 * <p>サイドカーは {@code 本体のパス + ".meta"} に置く。書式は {@code 名前=値} の並びである。
 *
 * <pre>
 * recfm=F
 * lrecl=80
 * codepage=IBM-1047
 * </pre>
 *
 * <p>区分データセットはライブラリそのものにもサイドカーを持つ。そこに入るのは
 * ディレクトリブロックの数だけである — レコードの切り方を持っているのは<b>メンバのほう</b>
 * だからである。
 *
 * @param format       レコード様式
 * @param recordLength レコード長。行順では最大長として使う
 * @param codePage     文字の解釈。区切りの改行もここから引く
 * @param emptySlots   相対編成の空きスロットの番号 (1 起点)。ほかの編成では空
 * @param directoryBlocks 区分データセットのディレクトリブロックの数。ほかでは {@code 0}
 * @param cluster      {@code DEFINE CLUSTER} が言った編成と鍵 ({@code KSDS,長さ,位置} /
 *                     {@code ESDS} / {@code RRDS})。VSAM でなければ空
 */
public record DataSetAttributes(RecordFormat format, int recordLength, CodePage codePage,
                                List<Integer> emptySlots, int directoryBlocks, String cluster) {

    public DataSetAttributes {
        emptySlots = List.copyOf(emptySlots);
    }

    /** VSAM のクラスターではない構成。 */
    public DataSetAttributes(RecordFormat format, int recordLength, CodePage codePage,
                             List<Integer> emptySlots, int directoryBlocks) {
        this(format, recordLength, codePage, emptySlots, directoryBlocks, "");
    }

    /** ディレクトリを持たない構成。区分データセット以外はこちらである。 */
    public DataSetAttributes(RecordFormat format, int recordLength, CodePage codePage,
                             List<Integer> emptySlots) {
        this(format, recordLength, codePage, emptySlots, 0);
    }

    /** 空きスロットを持たない構成。順編成と行順編成はこちらである。 */
    public DataSetAttributes(RecordFormat format, int recordLength, CodePage codePage) {
        this(format, recordLength, codePage, List.of());
    }

    /** サイドカーがないときの既定。固定長 80 バイト、IBM-1047。 */
    public static DataSetAttributes standard() {
        return new DataSetAttributes(RecordFormat.FIXED, 80, CodePages.DEFAULT);
    }

    /** レコード長だけを差し替える。 */
    public DataSetAttributes withRecordLength(int value) {
        return new DataSetAttributes(format, value, codePage, emptySlots, directoryBlocks, cluster);
    }

    /** {@code DEFINE CLUSTER} が言った編成を差し替える。 */
    public DataSetAttributes withCluster(String value) {
        return new DataSetAttributes(format, recordLength, codePage, emptySlots,
                directoryBlocks, value);
    }

    /**
     * ディレクトリブロックの数を差し替える (要件 FR-113、暫定判断 P-059 の解消)。
     *
     * <p>{@code SPACE=} の 3 つ目である。<b>作ったジョブしか書いていない</b>ので、
     * ライブラリの覚え書きへ残さないと、あとからメンバを足すジョブが大きさを知らないまま
     * 動く。知らなければ限りなしになり、実機では使い切って止まるところで止まらない。
     *
     * <p>ホストでもこれはデータセットのラベル (DSCB) にある。レコード様式と同じ場所で
     * あり、同じサイドカーに置くのが素直である。
     */
    public DataSetAttributes withDirectoryBlocks(int value) {
        return new DataSetAttributes(format, recordLength, codePage, emptySlots, value, cluster);
    }

    /**
     * 空きスロットを差し替える (要件 FR-100)。
     *
     * <p>相対編成では<b>どのスロットが使われているか</b>がバイト列から分からない。
     * 消したスロットと空白だけのレコードは同じバイトになる。VSAM は制御情報として持っており、
     * レコードのバイト列の外にある。したがってサイドカーに持つ (暫定判断 P-039)。
     */
    public DataSetAttributes withEmptySlots(List<Integer> values) {
        return new DataSetAttributes(format, recordLength, codePage, values, directoryBlocks,
                cluster);
    }

    /** サイドカーのパス。 */
    public static Path sidecarOf(Path data) {
        return data.resolveSibling(data.getFileName() + ".meta");
    }

    /**
     * 別名なら指している先 (要件 FR-113、暫定判断 P-059 の解消)。
     *
     * <p>区分データセットの別名はディレクトリの項目であって、<b>覚え書きを別に持たない</b>。
     * 開いた側は別名だと知らずに読むのだから、レコードの切り方は指す先のものでなければ
     * ならない。引き直さないと、別名から読んだときだけ切れ目が変わる。
     */
    private static Path pointedTo(Path data) {
        try {
            return Files.isSymbolicLink(data)
                    ? data.resolveSibling(Files.readSymbolicLink(data))
                    : data;
        } catch (IOException e) {
            return data;
        }
    }

    /**
     * サイドカーを読む。なければ既定を返す。
     *
     * <p>属性が分からないまま読むと<b>レコードの切れ目が違う</b>。それでも既定で進めるのは、
     * 移行の途中でサイドカーを持たないファイルを扱えるようにするためである。
     */
    public static DataSetAttributes read(Path data) {
        return read(data, standard());
    }

    /**
     * サイドカーを読む。なければ与えられた既定を返す。
     *
     * <p>既定に使うのは<b>プログラムが宣言した様式</b>である。{@code OPEN OUTPUT} で新しく
     * 作るファイルにはサイドカーがなく、そのときに拠れるのは宣言だけである。逆にサイドカーが
     * あればそちらが勝つ。そこに置かれているバイト列を実際に切り分けたのはその属性であり、
     * 宣言と食い違っていてもバイト列の事実は変わらないためである。
     */
    public static DataSetAttributes read(Path data, DataSetAttributes fallback) {
        DataSetAttributes written = readRaw(data, fallback);
        // 経路は自分のレコードを持たない。切り方は基本クラスターのものである (暫定判断 P-203)
        return written.cluster().startsWith(AlternateIndexPath.PATH)
                ? readRaw(AlternateIndexPath.baseOf(data), fallback) : written;
    }

    /** サイドカーに書いてある {@code cluster=} の値。経路をたどらない。 */
    public static String clusterOf(Path data) {
        return readRaw(data, standard()).cluster();
    }

    /** ライブラリの覚え書きに持つ、これから作るメンバの様式と長さ。 */
    private static final String MEMBER_FORMAT = "member-recfm=";
    private static final String MEMBER_LENGTH = "member-lrecl=";
    /** {@code DD} が言った記述であり、まだ誰も書いていないという印。 */
    private static final String DESCRIBED = "described=dd";

    /**
     * {@code DD} の {@code RECFM} / {@code LRECL} を残す (設計 90、暫定判断 P-206)。
     *
     * <p>片方だけ書いてあれば、書いてあるほうだけを残す。残りはホストと同じく、開いたプログラムの
     * 宣言が決める。ライブラリなら、これから作るメンバの記述になる。
     *
     * @param format 書いていなければ {@code null}
     * @param length 書いていなければ {@code 0}。可変長では RDW を除いた長さ
     */
    public static void describe(Path data, RecordFormat format, int length) {
        boolean library = Files.isDirectory(data);
        List<String> lines = new ArrayList<>(library ? linesOf(data) : List.of());
        if (format != null) {
            lines.add((library ? MEMBER_FORMAT : "recfm=") + spelled(format));
        }
        if (length > 0) {
            lines.add((library ? MEMBER_LENGTH : "lrecl=") + length);
        }
        if (!library) {
            lines.add(DESCRIBED);
        }
        try {
            Files.write(sidecarOf(data), lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write " + sidecarOf(data), e);
        }
    }

    /**
     * レコードの記述があるか。覚え書きそのものか、メンバならライブラリの記述である。
     */
    public static boolean hasDescription(Path data) {
        return Files.isDirectory(data)
                ? linesOf(data).stream().anyMatch(DataSetAttributes::ofMembers)
                : Files.isReadable(sidecarOf(pointedTo(data))) || !inherited(data).isEmpty();
    }

    /** {@code DD} の記述だけがあり、まだ誰も書いていないデータセットか。 */
    public static boolean describedOnly(Path data) {
        return Files.isReadable(sidecarOf(data)) ? linesOf(data).contains(DESCRIBED)
                : !Files.exists(data) && !inherited(data).isEmpty();
    }

    /** これから作るメンバの記述。ライブラリが持っていなければ与えられた既定である。 */
    public static DataSetAttributes ofMembers(Path library, DataSetAttributes fallback) {
        DataSetAttributes attributes = fallback;
        for (String line : linesOf(library)) {
            if (ofMembers(line)) {
                attributes = apply(attributes, line.substring("member-".length()));
            }
        }
        return attributes;
    }

    private static boolean ofMembers(String line) {
        return line.startsWith(MEMBER_FORMAT) || line.startsWith(MEMBER_LENGTH);
    }

    /** ライブラリから受け継ぐ記述。メンバでないか、ライブラリが持っていなければ空。 */
    private static List<String> inherited(Path data) {
        Path parent = data.getParent();
        return parent == null || Files.isDirectory(data) ? List.of()
                : linesOf(parent).stream().filter(DataSetAttributes::ofMembers).toList();
    }

    private static List<String> linesOf(Path data) {
        Path sidecar = data.getFileName() == null ? null : sidecarOf(data);
        try {
            return sidecar != null && Files.isReadable(sidecar)
                    ? Files.readAllLines(sidecar, StandardCharsets.UTF_8) : List.of();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + sidecar, e);
        }
    }

    private static String spelled(RecordFormat format) {
        return switch (format) {
            case FIXED -> "F";
            case VARIABLE -> "V";
            case LINE -> "LINE";
        };
    }

    private static DataSetAttributes readRaw(Path data, DataSetAttributes fallback) {
        Path sidecar = sidecarOf(pointedTo(data));
        if (!Files.isReadable(sidecar)) {
            return inherited(pointedTo(data)).isEmpty() ? fallback
                    : ofMembers(pointedTo(data).getParent(), fallback);
        }
        DataSetAttributes attributes = fallback;
        try {
            for (String line : Files.readAllLines(sidecar, StandardCharsets.UTF_8)) {
                attributes = apply(attributes, line);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + sidecar, e);
        }
        return attributes;
    }

    private static DataSetAttributes apply(DataSetAttributes attributes, String line) {
        String text = line.trim();
        int equals = text.indexOf('=');
        if (text.isEmpty() || text.startsWith("#") || equals < 0) {
            return attributes;
        }
        String name = text.substring(0, equals).trim().toLowerCase(Locale.ROOT);
        String value = text.substring(equals + 1).trim();
        return switch (name) {
            case "recfm" -> new DataSetAttributes(RecordFormat.of(value),
                    attributes.recordLength(), attributes.codePage(), attributes.emptySlots(),
                    attributes.directoryBlocks(), attributes.cluster());
            case "lrecl" -> attributes.withRecordLength(Integer.parseInt(value));
            case "codepage" -> new DataSetAttributes(attributes.format(),
                    attributes.recordLength(), CodePages.forName(value), attributes.emptySlots(),
                    attributes.directoryBlocks(), attributes.cluster());
            case "empty" -> attributes.withEmptySlots(slotsOf(value));
            case "dirblks" -> attributes.withDirectoryBlocks(Integer.parseInt(value));
            case "cluster" -> attributes.withCluster(value);
            default -> attributes;
        };
    }

    /** {@code empty=2,5} の並びを読む。空きが 1 つもなければ行そのものを書かない。 */
    private static List<Integer> slotsOf(String value) {
        List<Integer> slots = new ArrayList<>();
        for (String part : value.split(",")) {
            String text = part.trim();
            if (!text.isEmpty()) {
                slots.add(Integer.valueOf(text));
            }
        }
        return slots;
    }

    private static String join(List<Integer> slots) {
        StringBuilder sb = new StringBuilder();
        for (int slot : slots) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(slot);
        }
        return sb.toString();
    }

    /**
     * サイドカーを書く。データセットを作った側が属性を残すために使う。
     *
     * <p>クラスターの定義は {@code DEFINE} から {@code DELETE} まで変わらない。中身を書き直した
     * だけのプログラムは定義を知らないので、いまあるものを残す。
     */
    public void write(Path data) {
        String kept = cluster.isEmpty() ? clusterOf(data) : cluster;
        String text = "recfm=" + spelled(format) + System.lineSeparator()
                + "lrecl=" + recordLength + System.lineSeparator()
                + "codepage=" + codePage.name() + System.lineSeparator()
                + (emptySlots.isEmpty() ? "" : "empty=" + join(emptySlots) + System.lineSeparator())
                + (directoryBlocks <= 0 ? ""
                        : "dirblks=" + directoryBlocks + System.lineSeparator())
                + (kept.isEmpty() ? "" : "cluster=" + kept + System.lineSeparator())
                + (Files.isDirectory(data) ? linesOf(data).stream().filter(DataSetAttributes::ofMembers)
                        .map(line -> line + System.lineSeparator())
                        .collect(java.util.stream.Collectors.joining()) : "");
        try {
            Files.writeString(sidecarOf(data), text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write " + sidecarOf(data), e);
        }
    }
}
