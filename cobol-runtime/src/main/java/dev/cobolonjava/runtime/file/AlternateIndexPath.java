package dev.cobolonjava.runtime.file;

import dev.cobolonjava.runtime.codepage.CodePage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 代替索引 ({@code DEFINE ALTERNATEINDEX}) と経路 ({@code DEFINE PATH}) (暫定判断 P-203)。
 *
 * <p>索引はデータから導けるので、代替索引も経路も<b>中身を持たない</b>。置くのは空のファイルと、
 * サイドカーの {@code cluster=} の行である。
 *
 * <pre>
 * 基本クラスター  cluster=KSDS,長さ,位置,代替索引の名前,...
 * 代替索引        cluster=AIX,長さ,位置,U か N,基本クラスターの名前
 * 経路            cluster=PATH,代替索引か基本クラスターの名前
 * </pre>
 *
 * <p>どれも同じ置き場にある。経路を開くと基本クラスターのレコードを、代替索引の鍵の順に読む。
 *
 * @param base      基本クラスターの在り処
 * @param primary   基本クラスターの主鍵
 * @param alternate 代替索引の鍵。基本クラスターそのものを指す経路では {@code null}
 */
public record AlternateIndexPath(Path base, IndexedDataSet.Key primary, IndexedDataSet.Key alternate) {

    public static final String PATH = "PATH,";
    public static final String INDEX = "AIX,";
    private static final String CLUSTER = "KSDS,";

    /** 経路ならその中身。経路でなければ {@code null}。 */
    public static AlternateIndexPath of(Path data) {
        String written = DataSetAttributes.clusterOf(data);
        if (!written.startsWith(PATH)) {
            return null;
        }
        Path entry = data.resolveSibling(written.substring(PATH.length()));
        String target = DataSetAttributes.clusterOf(entry);
        if (target.startsWith(CLUSTER)) {
            return new AlternateIndexPath(entry, key(target.split(","), false), null);
        }
        String[] index = target.split(",");
        if (!target.startsWith(INDEX) || index.length != 5) {
            throw new DataSetOpenException("the path entry is not a cluster or an alternate index", data);
        }
        Path base = data.resolveSibling(index[4]);
        String cluster = DataSetAttributes.clusterOf(base);
        if (!cluster.startsWith(CLUSTER)) {
            throw new DataSetOpenException("the base cluster of the path is not a KSDS", data);
        }
        return new AlternateIndexPath(base, key(cluster.split(","), false), key(index, index[3].equals("N")));
    }

    /** 経路なら基本クラスター、そうでなければそのもの。 */
    public static Path baseOf(Path data) {
        AlternateIndexPath path = of(data);
        return path == null ? data : path.base();
    }

    /** 基本クラスターに付いている代替索引の鍵。 */
    static List<IndexedDataSet.Key> indexesOf(Path base) {
        List<IndexedDataSet.Key> out = new ArrayList<>();
        String[] cluster = DataSetAttributes.clusterOf(base).split(",");
        for (int i = 3; cluster[0].equals("KSDS") && i < cluster.length; i++) {
            String[] index = DataSetAttributes.clusterOf(base.resolveSibling(cluster[i])).split(",");
            if (index[0].equals("AIX") && index.length == 5) {
                out.add(key(index, index[3].equals("N")));
            }
        }
        return out;
    }

    private static IndexedDataSet.Key key(String[] parts, boolean duplicates) {
        return new IndexedDataSet.Key(Integer.parseInt(parts[2]), Integer.parseInt(parts[1]), duplicates);
    }

    /** 経路を通した並びのレコード。 */
    public static List<byte[]> records(Path data) {
        DataSetAttributes attributes = DataSetAttributes.read(data);
        AlternateIndexPath path = of(data);
        IndexedDataSet.Key used = path.alternate() == null ? path.primary() : path.alternate();
        IndexedDataSet file = new IndexedDataSet(data, attributes, used, List.of());
        String opened = file.open(OpenMode.INPUT, false);
        if (!FileStatus.succeeded(opened)) {
            throw new DataSetOpenException("the path cannot be opened: " + opened, data);
        }
        List<byte[]> out = new ArrayList<>();
        byte[] buffer = new byte[Math.max(1, attributes.recordLength())];
        while (FileStatus.succeeded(file.read(buffer))) {
            out.add(java.util.Arrays.copyOf(buffer, file.lastLength()));
        }
        file.close();
        return out;
    }

    /** 経路を通した並びを、基本クラスターの様式のバイト列にしたもの。 */
    public static byte[] bytes(Path data) {
        DataSetAttributes attributes = DataSetAttributes.read(data);
        CodePage codePage = attributes.codePage();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] record : records(data)) {
            if (attributes.format() == RecordFormat.VARIABLE) {
                int length = record.length + 4;
                out.writeBytes(new byte[] {(byte) (length >> 8), (byte) length, 0, 0});
            }
            out.writeBytes(record);
            for (int i = record.length; attributes.format() == RecordFormat.FIXED
                    && i < attributes.recordLength(); i++) {
                out.write(codePage.space());
            }
        }
        return out.toByteArray();
    }

    static boolean isIndexOrPath(Path data) {
        if (!Files.isRegularFile(data)) {
            return false;
        }
        String cluster = DataSetAttributes.clusterOf(data);
        return cluster.startsWith(PATH) || cluster.startsWith(INDEX);
    }
}
