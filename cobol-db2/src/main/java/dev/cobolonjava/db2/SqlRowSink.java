package dev.cobolonjava.db2;

import java.util.List;

/** 問合せの列の形と行を受ける。行は溜めずに 1 行ずつ渡す。 */
public interface SqlRowSink {

    /** 列の形。結果を返さない文では空である。最初の行より先に、1 度だけ呼ぶ。 */
    void columns(List<SqlColumn> columns);

    /**
     * 1 行。値は {@code Long}、{@code BigDecimal}、{@code Double}、{@code byte[]}、{@code String} のどれかで、
     * NULL は {@code null}。日付と時刻は Db2 の ISO 形式の文字列である。
     */
    default void row(List<Object> values) {
    }
}
