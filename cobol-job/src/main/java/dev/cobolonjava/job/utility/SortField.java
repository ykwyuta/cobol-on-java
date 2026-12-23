package dev.cobolonjava.job.utility;

import dev.cobolonjava.runtime.codepage.CodePage;
import dev.cobolonjava.runtime.decimal.DataException;
import dev.cobolonjava.runtime.decimal.Decimal;
import dev.cobolonjava.runtime.item.NumericItem;
import dev.cobolonjava.runtime.item.Usage;
import dev.cobolonjava.runtime.sort.SortKey;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Locale;

/**
 * 整列の道具が指す「レコードの中の 1 か所」(要件 FR-137)。
 *
 * <p>{@code SORT} も {@code ICETOOL} も、位置と長さと形で場所を言う。<b>読み方が 2 か所に
 * あれば必ず食い違う</b>ので、形の解釈と値の取り出しはここ 1 つに置く。
 *
 * <h2>位置は 0 から数える</h2>
 * <p>制御文では 1 から数えるが、ここへ来るときには引き算が済んでいる。可変長では先頭の
 * 4 バイト (RDW) もレコードの一部なので、制御文の {@code 5} がデータの先頭にあたる。
 *
 * @param ascending 鍵として使うときの向き。鍵でなければ意味を持たない
 */
record SortField(int offset, int length, Format format, boolean ascending) {

    /** 鍵とふるい分けで使えるデータの形。 */
    enum Format {
        /** 文字。バイトの並びで比べる。 */
        CH,
        /** 符号なし 2 進数。バイトの並びで比べれば値の順になる。 */
        BI,
        /** ゾーン 10 進数。 */
        ZD,
        /** パック 10 進数。 */
        PD,
        /** 符号付き固定 2 進数。 */
        FI,
        /** 文字で書いた数。前に符号が付いてもよく、空白で埋めてあってもよい ({@code CSF})。 */
        FS,
        /** 文字で書いた数。数字だけを拾い、符号は持たない。 */
        UFF,
        /** 文字で書いた数。数字だけを拾い、前後の {@code -} を符号として読む。 */
        SFF;

        /** 文字として書かれた数か。項目では言い表せないので、読み方が別に要る。 */
        boolean free() {
            return this == FS || this == UFF || this == SFF;
        }
    }

    /** 昇順の場所。鍵以外では順は使われない。 */
    static SortField at(int offset, int length, Format format) {
        return new SortField(offset, length, format, true);
    }

    /**
     * 整列の鍵にする。
     *
     * <p>文字で書いた数は {@code PICTURE} に当たらないので、読み方そのものを渡す。
     * 比べ方は {@link dev.cobolonjava.runtime.sort.SortWork} の側に置いたままである。
     */
    SortKey key(CodePage codePage) {
        if (format.free()) {
            return new SortKey(offset, length, ascending, null,
                    bytes -> free(bytes, codePage));
        }
        return new SortKey(offset, length, ascending, item());
    }

    /**
     * この形を数として比べるときの記述子。
     *
     * <p>{@code CH} と {@code BI} は {@code null} である。<b>バイトの並びで比べれば値の順に
     * なる</b>からで、符号なし 2 進数についてはこれが厳密に正しい。
     */
    NumericItem item() {
        return switch (format) {
            case CH, BI, FS, UFF, SFF -> null;
            case ZD -> NumericItem.of("S9(" + length + ")", Usage.DISPLAY);
            case PD -> NumericItem.of("S9(" + (2 * length - 1) + ")", Usage.COMP_3);
            case FI -> switch (length) {
                case 2 -> NumericItem.of("S9(4)", Usage.COMP);
                case 4 -> NumericItem.of("S9(9)", Usage.COMP);
                case 8 -> NumericItem.of("S9(18)", Usage.COMP);
                default -> null;
            };
        };
    }

    /** この場所を扱えるか。{@code FI} は 2 / 4 / 8 バイトだけである。 */
    boolean supported() {
        return format != Format.FI || item() != null;
    }

    /** レコードから切り出す。足りなければ埋める。 */
    byte[] slice(byte[] record, CodePage codePage) {
        boolean text = format == Format.CH || format.free();
        return slice(record, offset, length, text ? codePage.space() : (byte) 0);
    }

    /** 値として読む。数として読めないバイトは 0 とみなす。 */
    Decimal number(byte[] record, CodePage codePage) {
        byte[] bytes = slice(record, codePage);
        if (format.free()) {
            return free(bytes, codePage);
        }
        if (format == Format.BI || format == Format.CH) {
            return Decimal.of(new BigInteger(1, bytes.length == 0 ? new byte[] {0} : bytes), 0);
        }
        try {
            return item().decode(bytes);
        } catch (RuntimeException e) {
            // ふるい分けを止めない。読めないこと自体は呼ぶ側が扱う
            return Decimal.zero(0);
        }
    }

    /**
     * 数として読めるバイト列か (要件 FR-137)。
     *
     * <p>{@link #number} は読めないものを 0 として返す。ふるい分けを途中で止めないためで
     * ある。{@code ICETOOL} の {@code VERIFY} は<b>読めないこと自体を報せる</b>のが仕事な
     * ので、握り潰さない道がここに要る。
     *
     * <p>文字と 2 進数はどんなバイトでも読めるので、いつでも真である。文字で書いた数も
     * 同じで、数字だけを拾う形には読めないバイトというものが無い。
     *
     * @param checkSign 符号まで見るか。{@code VERIFY} の {@code NOSIGN} は見ない
     */
    boolean valid(byte[] record, boolean checkSign, CodePage codePage) {
        if (format != Format.ZD && format != Format.PD) {
            return true;
        }
        byte[] bytes = slice(record, codePage);
        for (int i = 0; i < bytes.length; i++) {
            boolean last = i == bytes.length - 1;
            int high = (bytes[i] >> 4) & 0x0F;
            int low = bytes[i] & 0x0F;
            int digit = format == Format.ZD ? low : last ? high : Math.max(high, low);
            int sign = format == Format.ZD ? high : low;
            if (digit > 9 || (last && checkSign && sign <= 9)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 計算に使う値。{@link #number} と違い、読めない 10 進数は {@code S0C7} になる。
     *
     * <p>{@code SUM} も数の書き直しも、ホストでは不正な数字と符号で 0C7 になる。ふるい分けと
     * 鍵の比べだけが調べない。
     */
    BigInteger exact(byte[] record, CodePage codePage) {
        if (format == Format.ZD || format == Format.PD) {
            byte[] bytes = slice(record, codePage);
            int sign = format == Format.PD ? bytes[length - 1] & 0x0F : (bytes[length - 1] >> 4) & 0x0F;
            if (sign < 0x0A) {
                throw new DataException("invalid sign nibble " + Integer.toHexString(sign));
            }
            return item().decode(bytes).toBigDecimal().toBigInteger();
        }
        return number(record, codePage).toBigDecimal().toBigInteger();
    }

    /** 書き直すのに要る桁数 (DFSORT の手引きの表 52)。 */
    int digits() {
        return switch (format) {
            case PD -> Math.min(31, Math.max(1, 2 * length - 1));
            case BI, FI -> new int[] {3, 5, 8, 10, 13, 15, 17, 20}[Math.min(length, 8) - 1];
            default -> Math.min(31, length);
        };
    }

    /** 合計を書くのに要る桁数 (同じ手引きの表 63)。 */
    int totalDigits() {
        return switch (format) {
            case PD -> length <= 8 ? 15 : 31;
            case BI, FI -> length <= 4 ? 10 : 20;
            default -> length <= 15 ? 15 : 31;
        };
    }

    /**
     * {@code SUM} の結果を書き戻すバイト列。正のゾーン 10 進数の符号は {@code F} である
     * ({@code ZDPRINT} が既定)。
     *
     * @return 入りきらないか、足せない形なら {@code null}
     */
    byte[] encode(BigInteger value, CodePage codePage) {
        boolean fits = switch (format) {
            case ZD -> value.abs().toString().length() <= length;
            case PD -> value.abs().toString().length() < 2 * length;
            case BI -> value.signum() >= 0 && value.bitLength() <= 8 * length;
            case FI -> value.bitLength() < 8 * length;
            default -> false;
        };
        return fits ? SortEdit.convert(value, format, length, codePage) : null;
    }

    /** 鍵としての比べ方。符号の書き方が違っても値が同じなら等しい。 */
    int compare(byte[] left, byte[] right, CodePage codePage) {
        return format == Format.CH || format == Format.BI
                ? compareBytes(slice(left, codePage), slice(right, codePage))
                : number(left, codePage).compareTo(number(right, codePage));
    }

    // ---- バイト列の扱い ----

    /** レコードの一部を切り出す。範囲の外は埋める。 */
    static byte[] slice(byte[] record, int offset, int length, byte filler) {
        byte[] out = new byte[Math.max(length, 0)];
        Arrays.fill(out, filler);
        for (int i = 0; i < out.length && offset + i < record.length; i++) {
            if (offset + i >= 0) {
                out[i] = record[offset + i];
            }
        }
        return out;
    }

    /** 決まった長さへ揃える。足りなければ埋め、あふれれば切り捨てる。 */
    static byte[] padded(byte[] bytes, int length, byte filler) {
        if (bytes.length == length) {
            return bytes;
        }
        byte[] out = new byte[length];
        Arrays.fill(out, filler);
        System.arraycopy(bytes, 0, out, 0, Math.min(bytes.length, length));
        return out;
    }

    /** バイトの並びで比べる。EBCDIC の照合順序はバイトの値そのものである。 */
    static int compareBytes(byte[] left, byte[] right) {
        int length = Math.min(left.length, right.length);
        for (int i = 0; i < length; i++) {
            int order = Integer.compare(left[i] & 0xFF, right[i] & 0xFF);
            if (order != 0) {
                return order;
            }
        }
        return Integer.compare(left.length, right.length);
    }

    // ---- 文字で書いた数 (要件 FR-137、暫定判断 P-047 の解消) ----

    /**
     * 文字で書かれた数を読む。
     *
     * <p>ホストの帳票や外から来たファイルには、<b>10 進数の欄ではなく文字として</b>数が
     * 書かれていることがある。空白で右へ寄せてあったり、符号が前に付いていたり、
     * {@code 1,234} のようにコンマが入っていたりする。{@code ZD} として読めばどれも
     * 壊れた数になるので、形を分けてある。
     *
     * <ul>
     *   <li>{@code FS} は<b>右端から</b>数字を読み、最初に出た数字でない文字を符号とみなす。
     *       それより左は見ない ({@code -} なら負、ほかは正)
     *   <li>{@code UFF} は<b>数字だけを拾う</b>。符号は持たないので、いつでも 0 以上である
     *   <li>{@code SFF} は数字だけを拾い、どこかに {@code -} か {@code )} があれば負とする
     * </ul>
     */
    private Decimal free(byte[] bytes, CodePage codePage) {
        String text = codePage.decode(bytes);
        boolean negative = false;
        if (format == Format.FS) {
            int from = text.length();
            while (from > 0 && isDigit(text.charAt(from - 1))) {
                from--;
            }
            negative = from > 0 && text.charAt(from - 1) == '-';
            text = text.substring(from);
        } else if (format == Format.SFF) {
            negative = text.indexOf('-') >= 0 || text.indexOf(')') >= 0;
        }
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            if (isDigit(text.charAt(i))) {
                digits.append(text.charAt(i));
            }
        }
        if (digits.isEmpty()) {
            return Decimal.zero(0);
        }
        Decimal value = Decimal.of(new BigInteger(digits.toString()), 0);
        return negative ? value.negate() : value;
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    /**
     * 綴りから形を読む。
     *
     * @return 知らない綴りは {@code null}
     */
    static Format formatOf(String text) {
        return switch (text.toUpperCase(Locale.ROOT)) {
            case "CH" -> Format.CH;
            case "BI" -> Format.BI;
            case "ZD" -> Format.ZD;
            case "PD" -> Format.PD;
            case "FI" -> Format.FI;
            // CSF と FS は同じ形の 2 通りの綴りである
            case "FS", "CSF" -> Format.FS;
            case "UFF" -> Format.UFF;
            case "SFF" -> Format.SFF;
            default -> null;
        };
    }
}
