package dev.cobolonjava.job.utility;

import dev.cobolonjava.job.jcl.JclOperands;
import dev.cobolonjava.runtime.codepage.CodePage;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 数を別の形に書き直す指定 (要件 FR-137)。
 *
 * <p>{@code p,m,f} のあとに続く {@code TO=} / {@code Mn} / {@code EDIT=} / {@code SIGNS=} /
 * {@code LENGTH=} を持つ。規則は z/OS DFSORT Application Programming Guide (SC23-6878) の
 * 「OUTFIL control statements」の表 50〜54 のとおりである。Zeus の {@code sortfield.rs} と
 * 同じ答えを出す。
 *
 * <h2>幅は「要る桁数」で決まる</h2>
 * <p>{@code LENGTH=} を書かなければ、読んだ場所の形と長さから要る桁数が決まり、出す幅は
 * そこから決まる。{@code LENGTH=} は<b>型を変えず</b>、できあがりを左で切るか左へ詰め物を足す。
 *
 * @param to {@code TO=} の行き先の形。型で出すなら {@code null}
 * @param mask 前もって決まった型 ({@code M0}〜{@code M26}) の番号。{@code -1} なら使わない
 * @param pattern {@code EDIT=} の型。使わないなら {@code null}
 * @param signs 頭の正・頭の負・末尾の正・末尾の負の 4 文字。書かれていなければ {@code null}
 * @param length {@code LENGTH=}。書かれていなければ 0
 */
record SortEdit(SortField.Format to, int mask, String pattern, String signs, int length) {

    /** 形だけを書いて直し方を書かなかった数は {@code M0} で出る。 */
    static final SortEdit DEFAULT = new SortEdit(null, 0, null, null, 0);

    private static final String DIGITS = "IT";
    private static final String MINUS = " -  ";
    private static final String TRAILING = "   -";
    private static final String PARENS = " ( )";
    private static final String NONE = "    ";
    private static final BigInteger BI_MAX = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    private static final BigInteger FI_MAX = BigInteger.valueOf(Long.MAX_VALUE);
    private static final BigInteger FI_MIN = BigInteger.valueOf(Long.MIN_VALUE);

    /** 決まった型。{@code S} は符号の場所である。 */
    private record Mask(String pattern, String signs) {
    }

    /** 2 桁の小数を持つ型。 */
    private static String groups(char separator, String tail) {
        return "II" + (separator + "III").repeat(8) + separator + tail;
    }

    /** 整数の型。 */
    private static String whole(char separator) {
        return "I" + (separator + "III").repeat(9) + separator + "IIT";
    }

    private static Mask maskOf(int number) {
        return switch (number) {
            case 0 -> new Mask("I".repeat(30) + "TS", TRAILING);
            case 1 -> new Mask("T".repeat(31) + "S", TRAILING);
            case 2 -> new Mask(groups(',', "IIT.TT") + "S", TRAILING);
            case 3 -> new Mask(groups(',', "IIT.TT") + "CR", NONE);
            case 4 -> new Mask("S" + groups(',', "IIT.TT"), "+-  ");
            case 5 -> new Mask("S" + groups(',', "IIT.TT") + "S", PARENS);
            case 6 -> new Mask("III-TTT-TTTT", NONE);
            case 7 -> new Mask("TTT-TT-TTTT", NONE);
            case 8 -> new Mask("IT:TT:TT", NONE);
            case 9 -> new Mask("IT/TT/TT", NONE);
            case 10 -> new Mask("I".repeat(30) + "T", NONE);
            case 11 -> new Mask("T".repeat(31), NONE);
            case 12 -> new Mask("S" + whole(','), MINUS);
            case 13 -> new Mask("S" + whole('.'), MINUS);
            case 14 -> new Mask("S" + whole(' ') + "S", PARENS);
            case 15 -> new Mask(whole(' ') + "S", TRAILING);
            case 16 -> new Mask("S" + whole(' '), MINUS);
            case 17 -> new Mask("S" + whole('\''), MINUS);
            case 18 -> new Mask("S" + groups(',', "IIT.TT"), MINUS);
            case 19 -> new Mask("S" + groups('.', "IIT,TT"), MINUS);
            case 20 -> new Mask("S" + groups(' ', "IIT,TT") + "S", PARENS);
            case 21 -> new Mask(groups(' ', "IIT,TT") + "S", TRAILING);
            case 22 -> new Mask("S" + groups(' ', "IIT,TT"), MINUS);
            case 23 -> new Mask("S" + groups('\'', "IIT.TT"), MINUS);
            case 24 -> new Mask("S" + groups('\'', "IIT,TT"), MINUS);
            case 25 -> new Mask("S" + "I".repeat(30) + "T", MINUS);
            case 26 -> new Mask("S" + "T".repeat(31), "+-  ");
            default -> throw new IllegalArgumentException("mask M" + number);
        };
    }

    /**
     * 続けて書かれた直し方を読む。
     *
     * @return 書かれていないか、読めなければ {@code null}
     */
    static SortEdit read(List<String> items) {
        SortField.Format to = null;
        int length = 0;
        String pattern = null;
        String signs = null;
        int mask = -1;
        for (String item : items) {
            String key = JclOperands.key(item).trim().toUpperCase(Locale.ROOT);
            String value = JclOperands.value(item).trim();
            switch (key) {
                case "TO" -> {
                    to = target(JclOperands.unwrap(value));
                    if (to == null) {
                        return null;
                    }
                }
                case "LENGTH" -> {
                    length = digits(JclOperands.unwrap(value));
                    if (length < 1 || length > 44) {
                        return null;
                    }
                }
                case "EDIT" -> pattern = JclOperands.unquote(JclOperands.unwrap(value));
                case "SIGNS" -> signs = signsOf(value);
                default -> {
                    if (value.isEmpty() && maskNumber(key) >= 0) {
                        mask = maskNumber(key);
                    } else if (value.isEmpty() && target(key) != null) {
                        to = target(key);
                    } else {
                        return null;
                    }
                }
            }
        }
        int ways = (to != null ? 1 : 0) + (pattern != null ? 1 : 0) + (mask >= 0 ? 1 : 0);
        if (ways > 1 || (ways == 0 && length == 0 && signs == null)) {
            return null;
        }
        if (ways == 0) {
            mask = 0;
        }
        if (pattern != null && (slots(pattern) == 0 || slots(pattern) > 31)) {
            return null;
        }
        return new SortEdit(to, mask, pattern, signs, length);
    }

    /** 書き直す先にできる形。文字で書いた数のうち {@code UFF} と {@code SFF} は読む形である。 */
    private static SortField.Format target(String text) {
        SortField.Format format = SortField.formatOf(text.trim());
        return format == null || format == SortField.Format.CH || format == SortField.Format.UFF
                || format == SortField.Format.SFF ? null : format;
    }

    private static int maskNumber(String key) {
        if (!key.matches("M[0-9]{1,2}")) {
            return -1;
        }
        int number = Integer.parseInt(key.substring(1));
        return number <= 26 ? number : -1;
    }

    private static String signsOf(String value) {
        char[] out = NONE.toCharArray();
        List<String> parts = JclOperands.split(JclOperands.unwrap(value));
        for (int i = 0; i < Math.min(4, parts.size()); i++) {
            String each = JclOperands.unquote(parts.get(i).trim());
            if (!each.isEmpty()) {
                out[i] = each.charAt(0);
            }
        }
        return new String(out);
    }

    /** 続けて書ける直し方の綴りか。ここに無いものは場所の書き方として読む。 */
    static boolean names(String item) {
        String key = JclOperands.key(item).trim().toUpperCase(Locale.ROOT);
        return switch (key) {
            case "TO", "LENGTH", "EDIT", "SIGNS" -> true;
            default -> JclOperands.value(item).trim().isEmpty()
                    && (maskNumber(key) >= 0 || target(key) != null);
        };
    }

    /**
     * 値を書き出す。
     *
     * @param digits 要る桁数。{@link SortField#digits()} が元の場所から決める
     */
    byte[] write(BigInteger value, int digits, CodePage codePage) {
        if (to != null) {
            int implied = switch (to) {
                case BI, FI -> digits <= 9 ? 4 : 8;
                case PD -> digits / 2 + 1;
                case FS -> digits + 1;
                default -> digits;
            };
            return convert(value, to, length > 0 ? length : implied, codePage);
        }
        String text;
        if (pattern != null) {
            text = edited(value, pattern, signs);
        } else {
            Mask chosen = maskOf(mask);
            text = edited(value, specific(chosen.pattern(), digits),
                    signs == null ? chosen.signs() : signs);
        }
        byte[] out = codePage.encode(text);
        return length > 0 ? fitLeft(out, length, codePage.space()) : out;
    }

    /** 決まった型から、要る桁数の分だけを右から取る。{@code M6}〜{@code M9} は型のままである。 */
    private String specific(String general, int digits) {
        if (mask >= 6 && mask <= 9) {
            return general;
        }
        boolean lead = general.startsWith("S");
        String body = lead ? general.substring(1) : general;
        int from = body.length();
        int left = digits;
        while (from > 0 && left > 0) {
            from--;
            if (DIGITS.indexOf(body.charAt(from)) >= 0) {
                left--;
            }
        }
        return (lead ? "S" : "") + body.substring(from);
    }

    private static int slots(String text) {
        return (int) text.chars().filter(c -> DIGITS.indexOf(c) >= 0).count();
    }

    /**
     * 型に当てはめる。
     *
     * <p>桁は右から詰める。{@code I} は意味のある数字が出るまで空白で、{@code T} は必ず出る。
     * 最初の桁より前の文字は<b>最初に出る数字の左隣へ寄り</b>、最後の桁より後ろの文字
     * ({@code CR} など) は負のときだけ出る。端の {@code S} が符号になるのは、決まった型か
     * {@code SIGNS=} を書いたときだけである。
     */
    private static String edited(BigInteger value, String pattern, String signs) {
        boolean negative = value.signum() < 0;
        String rest = pattern;
        String lead = "";
        String tail = "";
        if (signs != null) {
            if (rest.length() > 1 && rest.endsWith("S")) {
                rest = rest.substring(0, rest.length() - 1);
                tail = String.valueOf(signs.charAt(negative ? 3 : 2));
            }
            if (rest.startsWith("S")) {
                rest = rest.substring(1);
                lead = String.valueOf(signs.charAt(negative ? 1 : 0));
            }
        }
        int first = 0;
        while (DIGITS.indexOf(rest.charAt(first)) < 0) {
            first++;
        }
        int last = rest.length() - 1;
        while (DIGITS.indexOf(rest.charAt(last)) < 0) {
            last--;
        }
        lead += rest.substring(0, first);
        String after = rest.substring(last + 1);
        if (!negative) {
            after = " ".repeat(after.length());
        }
        String digits = padded(value.abs().toString(), slots(rest));
        StringBuilder body = new StringBuilder();
        int at = 0;
        for (int i = first; i <= last; i++) {
            char shape = rest.charAt(i);
            if (DIGITS.indexOf(shape) < 0) {
                if (!body.isEmpty()) {
                    body.append(shape);
                }
                continue;
            }
            char digit = digits.charAt(at++);
            if (!body.isEmpty() || digit != '0' || shape == 'T') {
                body.append(digit);
            }
        }
        int width = lead.length() + last + 1 - first;
        String shown = lead + body;
        return " ".repeat(Math.max(0, width - shown.length())) + shown + after + tail;
    }

    /** 右から {@code count} 桁。足りなければ頭を 0 で埋める。 */
    private static String padded(String digits, int count) {
        return digits.length() >= count
                ? digits.substring(digits.length() - count)
                : "0".repeat(count - digits.length()) + digits;
    }

    /**
     * 形を移し替える。入らない桁やバイトは左から落ちる。
     *
     * <p>正の符号は {@code ZD} が {@code F}、{@code PD} が {@code C} である。
     */
    static byte[] convert(BigInteger value, SortField.Format to, int length, CodePage codePage) {
        boolean negative = value.signum() < 0;
        BigInteger magnitude = value.abs();
        switch (to) {
            case ZD -> {
                byte[] out = new byte[length];
                String digits = padded(magnitude.toString(), length);
                for (int i = 0; i < length; i++) {
                    out[i] = (byte) (0xF0 | (digits.charAt(i) - '0'));
                }
                if (negative) {
                    out[length - 1] = (byte) (0xD0 | (out[length - 1] & 0x0F));
                }
                return out;
            }
            case PD -> {
                byte[] out = new byte[length];
                String digits = padded(magnitude.toString(), 2 * length - 1);
                for (int i = 0; i < length; i++) {
                    int high = digits.charAt(2 * i) - '0';
                    int low = i == length - 1 ? (negative ? 0xD : 0xC) : digits.charAt(2 * i + 1) - '0';
                    out[i] = (byte) (high << 4 | low);
                }
                return out;
            }
            case BI -> {
                return fitLeft(bytes(magnitude.min(BI_MAX)), length, (byte) 0);
            }
            case FI -> {
                BigInteger held = value.max(FI_MIN).min(FI_MAX);
                return fitLeft(bytes(held), length, negative ? (byte) 0xFF : (byte) 0);
            }
            default -> {
                return fitLeft(codePage.encode((negative ? "-" : "") + magnitude), length,
                        codePage.space());
            }
        }
    }

    /** 8 バイトの 2 の補数。 */
    private static byte[] bytes(BigInteger value) {
        return java.nio.ByteBuffer.allocate(8).putLong(value.longValue()).array();
    }

    /** 左で切るか、左へ詰め物を足す。 */
    private static byte[] fitLeft(byte[] bytes, int length, byte filler) {
        if (bytes.length >= length) {
            return Arrays.copyOfRange(bytes, bytes.length - length, bytes.length);
        }
        byte[] out = new byte[length];
        Arrays.fill(out, filler);
        System.arraycopy(bytes, 0, out, length - bytes.length, bytes.length);
        return out;
    }

    private static int digits(String text) {
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
