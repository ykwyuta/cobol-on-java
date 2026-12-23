package dev.cobolonjava.source;

import java.util.List;

/**
 * 逆コンパイルした Java へ戻す、元の言語の情報。
 *
 * <p>中間クラスは文の始まりごとに {@link #MARKER_CLASS} の呼出しを持つ。逆コンパイルした
 * あとで、その呼出しを {@code statements} の同じ番号の原文へ置き換える。バイトコードの行番号表を
 * 使わないのは、逆コンパイラが式をまとめたり分岐を入れ替えたりすると対応がずれるためである。
 * 呼出しは副作用を持つので、並べ替えられず、文の境目に必ず残る。
 *
 * @param header     クラスの前に置く原文 (見出し部と環境部)
 * @param statements 文の印の番号順に並べた原文
 * @param methods    メソッドの前に置く原文
 * @param blocks     まとめて並べ直す {@code int} の定数。書いた順に出す
 */
public record SourceNotes(List<String> header, List<List<String>> statements,
                          List<Member> methods, List<Member> blocks) {

    /** 文の印に使うクラスの単純名。生成クラスと同じパッケージに置いたことにする。 */
    public static final String MARKER_CLASS = "Source__Mark";
    /** 文の印に使うメソッド。引数は {@code statements} の番号。 */
    public static final String MARKER_METHOD = "at";

    /**
     * 宣言とその原文。
     *
     * @param names 宣言の名前。{@code blocks} では使われなかった定数の名前を含んでよい
     */
    public record Member(List<String> names, List<String> source) {
        public Member {
            names = List.copyOf(names);
            source = List.copyOf(source);
        }
    }

    public SourceNotes {
        header = List.copyOf(header);
        statements = List.copyOf(statements);
        methods = List.copyOf(methods);
        blocks = List.copyOf(blocks);
    }
}
