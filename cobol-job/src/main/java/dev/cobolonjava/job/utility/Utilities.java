package dev.cobolonjava.job.utility;

import dev.cobolonjava.runtime.program.CobolProgram;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * ユーティリティの一覧 (要件 FR-137)。
 *
 * <p>ジョブが名指すプログラムのうち、<b>翻訳された資産ではないもの</b>をここで引き当てる。
 * 引き当たらなければ、翻訳されたクラスを探しに行く。名前が重なったときにユーティリティが
 * 勝つのは、ホストでもシステムのライブラリが先に見つかるからである。
 */
public final class Utilities {

    private Utilities() {
    }

    private static final Map<String, Supplier<CobolProgram>> PROGRAMS = programs();

    private static Map<String, Supplier<CobolProgram>> programs() {
        Map<String, Supplier<CobolProgram>> out = new LinkedHashMap<>();
        out.put("IEFBR14", Iefbr14::new);
        out.put("IEBGENER", Iebgener::new);
        // ICEGENER は IEBGENER を整列の道具で速くしたもので、制御文も動きも同じである
        out.put("ICEGENER", Iebgener::new);
        out.put("IEBCOPY", Iebcopy::new);
        out.put("IDCAMS", Idcams::new);
        // 整列は名前がいくつもある。呼ばれ方が違うだけで、動きは同じである
        out.put("SORT", Dfsort::new);
        out.put("DFSORT", Dfsort::new);
        out.put("ICEMAN", Dfsort::new);
        out.put("SYNCSORT", Dfsort::new);
        out.put("ICETOOL", Icetool::new);
        // 結合。名前は版ごとに違うが、動きは同じである
        for (String binder : java.util.List.of("IEWL", "IEWBLINK", "HEWL", "HEWLH096", "HEWLF064", "IEWLF128",
                "LINKEDIT")) {
            out.put(binder, Binder::new);
        }
        // バッチの TSO
        out.put("IKJEFT01", Ikjeft01::new);
        out.put("IKJEFT1A", Ikjeft01::new);
        out.put("IKJEFT1B", Ikjeft01::new);
        return Map.copyOf(out);
    }

    /**
     * 名前でユーティリティを引く。
     *
     * @return 知らない名前なら {@code null}
     */
    public static CobolProgram find(String name) {
        Supplier<CobolProgram> program = PROGRAMS.get(name.toUpperCase(Locale.ROOT));
        return program == null ? null : program.get();
    }

    /** 引き当てられる名前。 */
    public static java.util.Set<String> names() {
        return PROGRAMS.keySet();
    }
}
