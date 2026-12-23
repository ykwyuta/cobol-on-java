package dev.cobolonjava.db2.batch;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** {@code LOAD DATA ... INTO TABLE ...} を読んだもの (暫定判断 P-205)。知らない指定は、読み飛ばさずに断る。 */
final class LoadStatement {

    /** 入力のレコードでの値の形。 */
    enum Type { CHAR, VARCHAR, GRAPHIC, VARGRAPHIC, BINARY, VARBINARY, SMALLINT, INTEGER, BIGINT, PACKED, ZONED,
        FLOAT, EXTERNAL }

    /**
     * 項目 1 つ。
     *
     * @param type   書いていなければ {@code null}。列の型に従う
     * @param start  0 から数えた始まり。書いていなければ -1 で、前の項目の続きになる
     * @param gap    {@code POSITION(*+n)} の {@code n}
     * @param end    終わりの次。書いていなければ -1
     * @param length 長さか桁数。書いていなければ -1
     */
    record Field(String name, Type type, int start, int gap, int end, int length, int scale, NullIf nullIf) {
    }

    /** {@code NULLIF(位置)='値'} か {@code NULLIF 項目='値'}。{@code value} は文字か byte 列。 */
    record NullIf(String field, int start, int end, Object value) {
    }

    /** 読めない文。 */
    static final class SyntaxError extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        SyntaxError(String message) {
            super(message);
        }
    }

    String input = "SYSREC";
    String discards;
    int maxDiscards;
    boolean replace;
    boolean resume;
    boolean delimited;
    /** {@code ASCII} か {@code UNICODE}。どちらでもなければ空。 */
    String encoding = "";
    char columnDelimiter = ',';
    char stringDelimiter = '"';
    char decimalPoint = '.';
    String table;
    final List<Field> fields = new ArrayList<>();

    /** 効くところの無い指定で、続く語を取らないもの。 */
    private static final Set<String> FLAGS = Set.of("DATA", "NOCOPYPEND", "REUSE", "KEEPDICTIONARY", "PRESORTED",
            "EBCDIC", "NOSUBS");
    /** 効くところの無い指定で、続く語か括弧を 1 つ取るもの。 */
    private static final Set<String> WITH_VALUE = Set.of("LOG", "WORKDDN", "SORTDEVT", "SORTNUM", "SORTKEYS", "ERRDDN",
            "MAPDDN", "CCSID", "SHRLEVEL", "ENFORCE", "FLOAT", "PARALLEL");

    /** 字句。{@code kind} は語 {@code W}、文字列 {@code S}、引用符付きの名前 {@code Q}、16 進 {@code X}、記号 {@code P}。 */
    private record Token(char kind, String text) {
    }

    private static final class Cursor {
        private final List<Token> tokens;
        private int at;

        Cursor(List<Token> tokens) {
            this.tokens = tokens;
        }

        Token peek() {
            return at < tokens.size() ? tokens.get(at) : new Token('E', "END OF INPUT");
        }

        Token next() {
            Token token = peek();
            at++;
            return token;
        }

        boolean take(String word) {
            Token token = peek();
            if ((token.kind() == 'W' || token.kind() == 'P') && token.text().equalsIgnoreCase(word)) {
                at++;
                return true;
            }
            return false;
        }

        void expect(String word) {
            if (!take(word)) {
                throw new SyntaxError(word + " EXPECTED, FOUND " + peek().text());
            }
        }

        int number() {
            Token token = next();
            if (token.kind() != 'W' || !token.text().matches("\\d{1,9}")) {
                throw new SyntaxError("A NUMBER EXPECTED, FOUND " + token.text());
            }
            return Integer.parseInt(token.text());
        }

        String name() {
            Token token = next();
            if (token.kind() == 'Q') {
                return token.text();
            }
            if (token.kind() != 'W') {
                throw new SyntaxError("A NAME EXPECTED, FOUND " + token.text());
            }
            return token.text().toUpperCase(Locale.ROOT);
        }

        /** 語 1 つか、括弧の組を読み飛ばす。 */
        void skipValue() {
            if (!take("(")) {
                next();
                return;
            }
            for (int depth = 1; depth > 0;) {
                Token token = next();
                if (token.kind() == 'E') {
                    throw new SyntaxError(") EXPECTED");
                }
                depth += token.kind() != 'P' ? 0 : token.text().equals("(") ? 1 : token.text().equals(")") ? -1 : 0;
            }
        }
    }

    static List<LoadStatement> parse(String text, java.util.function.Function<byte[], String> decoder) {
        Cursor in = new Cursor(tokens(text));
        List<LoadStatement> out = new ArrayList<>();
        while (in.peek().kind() != 'E') {
            if (!in.take("LOAD")) {
                throw new SyntaxError("THE UTILITY STATEMENT IS NOT SUPPORTED: " + in.peek().text());
            }
            LoadStatement statement = new LoadStatement();
            statement.read(in, decoder);
            out.add(statement);
        }
        if (out.isEmpty()) {
            throw new SyntaxError("NO UTILITY STATEMENT IN SYSIN");
        }
        return out;
    }

    private void read(Cursor in, java.util.function.Function<byte[], String> decoder) {
        while (!in.take("INTO")) {
            String word = in.next().text().toUpperCase(Locale.ROOT);
            switch (word) {
                case "INDDN" -> input = in.name();
                case "DISCARDDN" -> discards = in.name();
                case "DISCARDS" -> maxDiscards = in.number();
                case "REPLACE" -> replace = true;
                case "RESUME" -> resume = yes(in);
                case "ASCII", "UNICODE" -> encoding = word;
                case "FORMAT" -> {
                    in.expect("DELIMITED");
                    delimited = true;
                }
                case "COLDEL" -> columnDelimiter = delimiter(in.next(), decoder);
                case "CHARDEL" -> stringDelimiter = delimiter(in.next(), decoder);
                case "DECPT" -> decimalPoint = delimiter(in.next(), decoder);
                default -> {
                    if (WITH_VALUE.contains(word)) {
                        in.skipValue();
                    } else if (!FLAGS.contains(word)) {
                        throw new SyntaxError("NOT SUPPORTED IN LOAD: " + word);
                    }
                }
            }
        }
        in.expect("TABLE");
        StringBuilder name = new StringBuilder();
        do {
            Token part = in.next();
            if (part.kind() != 'W' && part.kind() != 'Q') {
                throw new SyntaxError("A TABLE NAME EXPECTED, FOUND " + part.text());
            }
            name.append(name.isEmpty() ? "" : ".").append(part.kind() == 'W' ? part.text()
                    : '"' + part.text().replace("\"", "\"\"") + '"');
        } while (in.take("."));
        table = name.toString();
        if (in.take("RESUME")) {
            resume = yes(in);
        }
        if (in.take("REPLACE")) {
            replace = true;
        }
        if (in.take("(")) {
            do {
                fields.add(field(in, decoder));
            } while (in.take(","));
            in.expect(")");
        }
        in.take(";");
        if (in.peek().kind() != 'E' && !(in.peek().kind() == 'W' && in.peek().text().equalsIgnoreCase("LOAD"))) {
            throw new SyntaxError("NOT SUPPORTED IN LOAD: " + in.peek().text());
        }
    }

    private static boolean yes(Cursor in) {
        if (in.take("YES")) {
            return true;
        }
        in.expect("NO");
        return false;
    }

    private static char delimiter(Token token, java.util.function.Function<byte[], String> decoder) {
        String text = token.kind() == 'X' ? decoder.apply(HexFormat.of().parseHex(token.text())) : token.text();
        if (token.kind() != 'S' && token.kind() != 'X' || text.length() != 1) {
            throw new SyntaxError("A ONE-CHARACTER DELIMITER EXPECTED, FOUND " + token.text());
        }
        return text.charAt(0);
    }

    private Field field(Cursor in, java.util.function.Function<byte[], String> decoder) {
        String name = in.name();
        Type type = null;
        int start = -1;
        int gap = 0;
        int end = -1;
        int length = -1;
        int scale = 0;
        NullIf nullIf = null;
        while (in.peek().kind() == 'W') {
            String word = in.next().text().toUpperCase(Locale.ROOT);
            switch (word) {
                case "POSITION" -> {
                    in.expect("(");
                    if (in.take("*")) {
                        gap = in.take("+") ? in.number() : 0;
                    } else {
                        start = in.number() - 1;
                        end = in.take(":") ? in.number() : -1;
                    }
                    in.expect(")");
                }
                case "CHAR", "CHARACTER" -> type = Type.CHAR;
                case "VARCHAR" -> type = Type.VARCHAR;
                case "GRAPHIC" -> type = Type.GRAPHIC;
                case "VARGRAPHIC" -> type = Type.VARGRAPHIC;
                case "BINARY" -> type = in.take("VARYING") ? Type.VARBINARY : Type.BINARY;
                case "VARBINARY" -> type = Type.VARBINARY;
                case "SMALLINT" -> type = Type.SMALLINT;
                case "INTEGER", "INT" -> type = Type.INTEGER;
                case "BIGINT" -> type = Type.BIGINT;
                case "DECIMAL", "DEC" -> type = Type.PACKED;
                case "PACKED" -> type = Type.PACKED;
                case "ZONED" -> type = Type.ZONED;
                case "FLOAT" -> type = Type.FLOAT;
                case "DATE", "TIME", "TIMESTAMP" -> {
                    type = Type.EXTERNAL;
                    length = word.equals("DATE") ? 10 : word.equals("TIME") ? 8 : 26;
                }
                case "EXTERNAL" -> type = Type.EXTERNAL;
                case "MIXED" -> {
                    // 混在の文字も、code page で読むのは同じである
                }
                case "NULLIF" -> {
                    if (delimited) {
                        throw new SyntaxError("NULLIF IS NOT SUPPORTED WITH FORMAT DELIMITED");
                    }
                    nullIf = nullIf(in);
                }
                default -> throw new SyntaxError("NOT SUPPORTED IN A FIELD OF LOAD: " + word);
            }
            if (!word.equals("POSITION") && !word.equals("NULLIF") && in.take("(")) {
                length = in.number();
                scale = in.take(",") ? in.number() : 0;
                in.expect(")");
            }
        }
        return new Field(name, type, start, gap, end, length, scale, nullIf);
    }

    private static NullIf nullIf(Cursor in) {
        String field = null;
        int start = -1;
        int end = -1;
        if (in.take("(")) {
            start = in.number() - 1;
            end = in.take(":") ? in.number() : -1;
            in.expect(")");
        } else {
            field = in.name();
        }
        in.expect("=");
        Token value = in.next();
        return switch (value.kind()) {
            case 'S' -> new NullIf(field, start, end, value.text());
            case 'X' -> new NullIf(field, start, end, HexFormat.of().parseHex(value.text()));
            default -> throw new SyntaxError("A CONSTANT EXPECTED IN NULLIF, FOUND " + value.text());
        };
    }

    private static List<Token> tokens(String text) {
        List<Token> out = new ArrayList<>();
        for (int i = 0; i < text.length();) {
            char c = text.charAt(i);
            boolean hex = (c == 'X' || c == 'x') && i + 1 < text.length() && text.charAt(i + 1) == '\'';
            if (Character.isWhitespace(c)) {
                i++;
            } else if (text.startsWith("--", i)) {
                int end = text.indexOf('\n', i);
                i = end < 0 ? text.length() : end;
            } else if (c == '\'' || c == '"' || hex) {
                char quote = hex ? '\'' : c;
                StringBuilder value = new StringBuilder();
                i += hex ? 2 : 1;
                while (true) {
                    if (i >= text.length()) {
                        throw new SyntaxError("A CLOSING QUOTE IS MISSING");
                    }
                    char next = text.charAt(i++);
                    if (next == quote) {
                        if (i >= text.length() || text.charAt(i) != quote) {
                            break;
                        }
                        i++;
                    }
                    value.append(next);
                }
                if (hex && (value.length() % 2 != 0 || !value.toString().matches("[0-9A-Fa-f]*"))) {
                    throw new SyntaxError("INVALID HEXADECIMAL CONSTANT X'" + value + "'");
                }
                out.add(new Token(hex ? 'X' : c == '"' ? 'Q' : 'S', value.toString()));
            } else if (Character.isLetterOrDigit(c) || "_#@$".indexOf(c) >= 0) {
                int start = i;
                while (i < text.length() && (Character.isLetterOrDigit(text.charAt(i))
                        || "_#@$".indexOf(text.charAt(i)) >= 0)) {
                    i++;
                }
                out.add(new Token('W', text.substring(start, i)));
            } else {
                out.add(new Token('P', String.valueOf(c)));
                i++;
            }
        }
        return out;
    }
}
