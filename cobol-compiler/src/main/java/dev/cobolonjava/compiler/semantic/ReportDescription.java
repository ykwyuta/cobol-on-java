package dev.cobolonjava.compiler.semantic;

import dev.cobolonjava.compiler.parser.CobolParser;
import dev.cobolonjava.compiler.source.Origin;
import java.util.List;

/**
 * 報告書 1 個の記述 ({@code RD} とその下の報告集団、要件 FR-214)。
 *
 * <p>報告書作成機能は「どんな行を、紙のどこへ置くか」を宣言で書く仕組みである。
 * 手続きに書くのは {@code INITIATE} / {@code GENERATE} / {@code TERMINATE} の 3 つだけで、
 * 行送りも改頁も見出しの再掲も、宣言から<b>翻訳時に組み立てる</b>。
 *
 * <p>この処理系では、報告書を<b>普通の記述と普通の文へ落として</b>実現している
 * (要件 C-4 が言う「プリプロセッサ方式」を意味解析の段でやる)。専用の実行時機構を
 * 持たないので、転記も編集も行送りも、すでに確かめてある道をそのまま通る。
 *
 * @param name      報告書の名前
 * @param file      書き出す先の {@code FD} の名前
 * @param page      紙 1 枚の形
 * @param groups    報告集団
 * @param registers 数え札と作業用の項目
 * @param controls  制御項目。大きい切れ目 (FINAL) が先
 * @param sums      合計の数え札
 */
public record ReportDescription(String name, String file, PageShape page,
                                List<ReportGroup> groups, Registers registers,
                                List<Control> controls, List<Sum> sums, Origin origin) {

    public ReportDescription {
        groups = List.copyOf(groups);
        controls = List.copyOf(controls);
        sums = List.copyOf(sums);
    }

    /**
     * 制御項目 1 個。
     *
     * @param item    {@code CONTROL} 句に書かれた項目。{@code FINAL} なら {@code null}
     * @param saved   直前の {@code GENERATE} のときの値
     * @param current 切れ目の脚注を置くあいだ、いまの値を退けておく置き場
     */
    public record Control(CobolParser.IdentifierContext item, DataItem saved, DataItem current) {
    }

    /**
     * 合計の数え札 1 個 ({@code SUM} 句)。
     *
     * @param counter  数え札の実体
     * @param group    {@code SUM} 句を書いた報告集団の番号
     * @param operands 足すもの
     * @param upon     {@code UPON} の本文の集団。空ならどの {@code GENERATE} でも足す
     * @param reset    0 へ戻す切れ目の番号。どの切れ目でも戻さないなら負
     */
    public record Sum(DataItem counter, int group, List<SumOperand> operands, List<String> upon,
                      int reset) {

        public Sum {
            operands = List.copyOf(operands);
            upon = List.copyOf(upon);
        }
    }

    /**
     * 足すもの 1 個。
     *
     * @param item 項目。ほかの数え札なら {@code null}
     * @param sum  ほかの数え札の番号
     */
    public record SumOperand(CobolParser.IdentifierContext item, int sum) {
    }

    public ReportGroup group(String groupName) {
        for (ReportGroup group : groups) {
            if (groupName.equals(group.name())) {
                return group;
            }
        }
        return null;
    }

    /**
     * 報告書 1 個が持つ数え札と作業用の置き場。
     *
     * <p>{@code LINE-COUNTER} と {@code PAGE-COUNTER} は規格が決めた特殊レジスタである。
     * 残りはこの処理系が置いたもので、名前に {@code $} を含むため書かれた名前とは
     * ぶつからない。
     *
     * @param lineCounter 頁の何行目まで書いたか
     * @param pageCounter 何枚目か
     * @param target      次に書く行が頁の何行目か
     * @param advance     次の {@code WRITE} で送る行数。負なら改頁してから送る
     * @param started     最初の {@code GENERATE} が済んだか
     * @param eject       次の {@code WRITE} の前に改頁するか
     * @param written     紙の上で実際に何行目まで書いたか。{@code NEXT GROUP} は
     *                    {@code LINE-COUNTER} だけを進めるので、別に数える
     * @param last        集団の最後の行を置く行
     * @param turn        集団を置く前に頁を改めるか
     * @param nextPage    直前の集団に {@code NEXT GROUP NEXT PAGE} があったか
     * @param indicate    次の本文に {@code GROUP INDICATE} の欄を出すか
     * @param level       切れ目の番号
     * @param suppressed  {@code SUPPRESS PRINTING} が動いたか
     */
    public record Registers(DataItem lineCounter, DataItem pageCounter, DataItem target,
                            DataItem advance, DataItem started, DataItem eject,
                            DataItem written, DataItem last, DataItem turn, DataItem nextPage,
                            DataItem indicate, DataItem level, DataItem suppressed) {
    }

    /**
     * 紙 1 枚の形 (要件 FR-214)。
     *
     * <p>書かれなかった値は規格が決めた既定で埋める。{@code HEADING} が無ければ 1、
     * {@code FIRST DETAIL} が無ければ {@code HEADING} と同じ、{@code LAST DETAIL} が
     * 無ければ {@code FOOTING} (それも無ければ {@code PAGE LIMIT})、
     * {@code FOOTING} が無ければ {@code LAST DETAIL} (それも無ければ {@code PAGE LIMIT})。
     *
     * @param paged       {@code PAGE} 句があるか。無ければ頁の区切りを持たない
     * @param limit       1 枚に置ける行数
     * @param heading     見出しを置ける最初の行
     * @param firstDetail 本文を置ける最初の行
     * @param lastDetail  本文を置ける最後の行
     * @param footing     脚注を置ける最初の行
     */
    public record PageShape(boolean paged, int limit, int heading, int firstDetail, int lastDetail, int footing) {

        /** 書かれなかったところを既定で埋めた形。 */
        public static PageShape of(boolean paged, int limit, Integer heading, Integer firstDetail,
                                   Integer lastDetail, Integer footing) {
            int h = heading == null ? 1 : heading;
            int fd = firstDetail == null ? h : firstDetail;
            int ft = footing == null ? (lastDetail == null ? limit : lastDetail) : footing;
            int ld = lastDetail == null ? ft : lastDetail;
            return new PageShape(paged, limit, h, fd, ld, ft);
        }
    }
}
