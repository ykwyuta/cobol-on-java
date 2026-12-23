package dev.cobolonjava.runtime.abend;

/**
 * 異常終了コード (要件 FR-141)。
 *
 * <p>ホストは実行を打ち切るとき、<b>何が起きたのかを 4 桁で言う</b>。{@code S} で始まる
 * ものはシステムが検出したもの、{@code U} で始まるものはプログラムや言語環境が自分で
 * 立てたものである。運用はこのコードを見て次にやることを決めるので、コードが合っていない
 * 実装は、動いても使えない。
 *
 * <h2>コードは条件そのものが持つ</h2>
 * <p>どの例外がどのコードになるかを 1 か所の対応表にすると、条件を足したときに<b>表を直し
 * 忘れる</b>。そうではなく、条件を表す例外自身が {@link AbendCause} としてコードを名乗る。
 *
 * <h2>同じ綴りは同じ値である</h2>
 * <p>利用者のコード ({@code U0000}〜{@code U4095}) はプログラムが決めるので、前もって並べられない。
 * 綴りごとに 1 つだけ作って使い回すので、{@code ==} で比べてよい。
 */
public final class AbendCode {

    private static final java.util.Map<String, AbendCode> CODES = new java.util.concurrent.ConcurrentHashMap<>();

    /** 10 進演算例外。数値項目に数値でないバイトが入っていた。 */
    public static final AbendCode S0C7 = known("S0C7", "data exception");

    /** 10 進除算例外。ゼロで割ったか、商が入りきらなかった。 */
    public static final AbendCode S0CB = known("S0CB", "decimal divide exception");

    /** 保護例外。渡されていない連絡節の項目を参照した。 */
    public static final AbendCode S0C4 = known("S0C4", "protection exception");

    /** 実行不可能命令。解決できない呼び先へ飛んだ。 */
    public static final AbendCode S0C1 = known("S0C1", "operation exception");

    /** 呼び先のロードモジュールが見つからない。 */
    public static final AbendCode S806 = known("S806", "module not found");

    /**
     * データセットを開けなかった。
     *
     * <p>割当ては通ったのに開けない、というところに立つ (要件 FR-113)。区分データセットの
     * <b>メンバが無い</b>か、区分データセットをメンバを言わずに開こうとした。データセット
     * そのものはあるので割当ての段では分からず、開く段で初めて分かる。
     */
    public static final AbendCode S013 = known("S013", "open failed");

    /**
     * 入出力の誤り。
     *
     * <p>装置に届かなかったか、届いた中身が<b>データセットの記述と合っていなかった</b>。
     * 固定長なのに長さが割り切れない、可変長なのに {@code RDW} がつながらない、という
     * 読めない形がここへ来る。
     */
    public static final AbendCode S001 = known("S001", "input/output error");

    /**
     * 出力データセットを広げられなかった。
     *
     * <p>ジョブが割り当てた領域を使い切ったということである。
     */
    public static final AbendCode S037 = known("S037", "output data set error");

    /**
     * 一次割当を使い切り、二次割当が無い (暫定判断 P-052)。
     */
    public static final AbendCode SD37 = known("SD37", "primary space exhausted and no secondary space");

    /**
     * 二次割当も使い切った (1 つのボリュームに 16 エクステント)。順編成である (暫定判断 P-052)。
     */
    public static final AbendCode SB37 = known("SB37", "end of volume and no more space");

    /**
     * 区分データセットがエクステントを使い切った。区分データセットはボリュームをまたげない
     * (暫定判断 P-052)。
     */
    public static final AbendCode SE37 = known("SE37", "no more extents for the partitioned data set");

    /**
     * 言語環境が検出した条件。
     *
     * <p>{@code SSRANGE} の範囲外参照や、{@code FILE STATUS} を書いていないファイルの異常が
     * ここへ来る。ホストでもメッセージ ({@code IGZ0006S} など) を出してこのコードで終わる。
     */
    public static final AbendCode U4038 = known("U4038", "condition detected by the language environment");

    /**
     * IMS の領域が、ほかの領域との競合で再試行を使い切った。
     *
     * <p>実機の IMS はロック待ちやデッドロックで領域を再スケジュールする。この綴りが実機の規定と
     * 一致するかは<b>確かめていない</b> (暫定判断 P-107)。JCL の {@code COND=} から見えるように、
     * ここに置いている。
     */
    public static final AbendCode U0777 = known("U0777", "IMS deadlock or conflict retry exhausted");

    private final String text;
    private final String reason;

    private AbendCode(String text, String reason) {
        this.text = text;
        this.reason = reason;
    }

    private static AbendCode known(String text, String reason) {
        return CODES.computeIfAbsent(text, key -> new AbendCode(key, reason));
    }

    /** 利用者のコード。{@code CEE3ABD} と {@code ABEND} が渡す 0〜4095 を 4 桁の 10 進で綴る。 */
    public static AbendCode user(int code) {
        if (code < 0 || code > 4095) {
            throw new IllegalArgumentException("user abend code must be 0 through 4095: " + code);
        }
        return known(String.format("U%04d", code), "user abend");
    }

    /** {@code S0C7} のような 4 桁の綴り。 */
    public String text() {
        return text;
    }

    /** 何が起きたのか。覚え書きに書く。 */
    public String reason() {
        return reason;
    }

    /**
     * 綴りから読む。
     *
     * @return システムのコードにも利用者のコードにも見えない綴りは {@code null}
     */
    public static AbendCode of(String written) {
        if (written == null) {
            return null;
        }
        String upper = written.trim().toUpperCase(java.util.Locale.ROOT);
        AbendCode code = CODES.get(upper);
        if (code != null) {
            return code;
        }
        if (upper.matches("S[0-9A-F]{3}")) {
            return known(upper, "system abend");
        }
        if (upper.matches("U[0-9]{4}") && Integer.parseInt(upper.substring(1)) <= 4095) {
            return user(Integer.parseInt(upper.substring(1)));
        }
        return null;
    }

    @Override
    public String toString() {
        return text;
    }
}
