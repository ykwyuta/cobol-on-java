package dev.cobolonjava.db2;

import java.util.Objects;

/**
 * 問合せの結果の 1 列を、Db2 の SQLDA の言葉で表したもの (暫定判断 P-202)。
 *
 * @param sqlType   SQLTYPE の偶数のほう。null を許す列では、SQLDA へ 1 を足して置く
 * @param sqlLength SQLLEN。DECIMAL では上の byte が桁数、下の byte が小数桁
 */
public record SqlColumn(String name, int sqlType, int sqlLength, boolean nullable) {

    public static final int DATE = 384;
    public static final int TIME = 388;
    public static final int TIMESTAMP = 392;
    public static final int VARCHAR = 448;
    public static final int CHAR = 452;
    public static final int VARGRAPHIC = 464;
    public static final int GRAPHIC = 468;
    public static final int FLOAT = 480;
    public static final int DECIMAL = 484;
    public static final int BIGINT = 492;
    public static final int INTEGER = 496;
    public static final int SMALLINT = 500;
    public static final int VARBINARY = 908;
    public static final int BINARY = 912;

    /** VARCHAR が持てる長さの上限。長さの分からない列や LOB もこの長さの VARCHAR として見せる。 */
    private static final int MAX_VARCHAR = 32704;

    public SqlColumn {
        Objects.requireNonNull(name, "name");
    }

    /** JDBC の列の情報から作る。{@code jdbcType} は {@code java.sql.Types} の番号である。 */
    public static SqlColumn ofJdbc(String name, int jdbcType, int precision, int scale, boolean nullable) {
        int length = precision < 1 || precision > MAX_VARCHAR ? MAX_VARCHAR : precision;
        return switch (jdbcType) {
            case 5, -6, 16, -7 -> new SqlColumn(name, SMALLINT, 2, nullable);
            case 4 -> new SqlColumn(name, INTEGER, 4, nullable);
            case -5 -> new SqlColumn(name, BIGINT, 8, nullable);
            case 2, 3 -> {
                int digits = precision < 1 || precision > 31 ? 31 : precision;
                yield new SqlColumn(name, DECIMAL, digits << 8 | Math.max(0, Math.min(scale, digits)), nullable);
            }
            case 7 -> new SqlColumn(name, FLOAT, 4, nullable);
            case 6, 8 -> new SqlColumn(name, FLOAT, 8, nullable);
            case 91 -> new SqlColumn(name, DATE, 10, nullable);
            case 92 -> new SqlColumn(name, TIME, 8, nullable);
            case 93, 2014 -> new SqlColumn(name, TIMESTAMP, 26, nullable);
            case 1 -> new SqlColumn(name, CHAR, Math.min(length, 255), nullable);
            case -15 -> new SqlColumn(name, GRAPHIC, Math.min(length, 127), nullable);
            case -9 -> new SqlColumn(name, VARGRAPHIC, Math.min(length, MAX_VARCHAR / 2), nullable);
            case -2 -> new SqlColumn(name, BINARY, Math.min(length, 255), nullable);
            case -3, -4 -> new SqlColumn(name, VARBINARY, length, nullable);
            default -> new SqlColumn(name, VARCHAR, length, nullable);
        };
    }

    public boolean isInteger() {
        return sqlType == SMALLINT || sqlType == INTEGER || sqlType == BIGINT;
    }

    public boolean isBinary() {
        return sqlType == BINARY || sqlType == VARBINARY;
    }

    /** JDBC の時刻の文字列を、Db2 の ISO 形式 ({@code hh.mm.ss}、{@code yyyy-mm-dd-hh.mm.ss.nnnnnn}) に直す。 */
    public String datetimeText(String jdbcText) {
        if (sqlType == TIME) {
            return jdbcText.substring(0, Math.min(8, jdbcText.length())).replace(':', '.');
        }
        if (sqlType != TIMESTAMP) {
            return jdbcText;
        }
        String text = jdbcText.replace(' ', '-').replace('T', '-').replace(':', '.');
        int dot = text.indexOf('.', Math.min(17, text.length()));
        String fraction = dot < 0 ? "" : text.substring(dot + 1);
        return (dot < 0 ? text : text.substring(0, dot)) + "."
                + (fraction + "000000").substring(0, 6);
    }
}
