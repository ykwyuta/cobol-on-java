package dev.cobolonjava.compiler.semantic;

import dev.cobolonjava.db2.SqlOperation;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * EXEC SQL の中身を、実行計画に渡せる形へ分ける小さな SQL コプロセッサ (要件 FR-150, FR-153)。
 *
 * <p>SQL の文法全体は解析しない。先頭の語で文の種類を決め、host variable ({@code :名前}) を
 * {@code ?} に置き換え、SELECT / FETCH の INTO 句を出力へ分けるだけである。SQL の中身の
 * 正しさは実行時にデータベースが判断する。対応しない文は名前をつけて断る (暫定判断 P-121)。
 */
final class SqlBlockParser {

    private SqlBlockParser() {
    }

    sealed interface Parsed permits TableDeclaration, CursorDeclaration, Executable, Transaction, Dynamic, Whenever {
    }

    /** {@code DECLARE 表 TABLE}。precompiler が SQL を照合するための宣言で、実行時の効果は無い。 */
    record TableDeclaration(String table) implements Parsed {
    }

    /**
     * 動的SQLの文 (暫定判断 P-202)。
     *
     * @param sql  実行時へ渡す {@code PREPARE 名前 FROM ?} などの形。{@code ?} は文の源か USING の値
     * @param text SQL 文を持つ host variable。定数で書けば null
     */
    record Dynamic(String sql, HostRef text, List<HostRef> inputs) implements Parsed {
        Dynamic {
            inputs = List.copyOf(inputs);
        }
    }

    /** {@code sql} が {@code STATEMENT 名前} なら、OPEN のときに準備してある文を使う。 */
    record CursorDeclaration(String cursor, boolean withHold, String sql, List<HostRef> inputs)
            implements Parsed {
        CursorDeclaration {
            inputs = List.copyOf(inputs);
        }
    }

    /**
     * {@code WHENEVER}。ここから後ろに書いた SQL に効く。
     *
     * @param target 行き先の段落。{@code CONTINUE} なら null
     */
    record Whenever(String condition, String target) implements Parsed {
    }

    /** データベースへ送る文。cursor の文では {@code cursor} を持つ。 */
    record Executable(SqlOperation operation, String sql, String cursor,
                      List<HostRef> inputs, List<HostRef> outputs) implements Parsed {
        Executable {
            inputs = List.copyOf(inputs);
            outputs = List.copyOf(outputs);
        }
    }

    record Transaction(boolean commit) implements Parsed {
    }

    /** host variable と、あれば null 標識の名前。 */
    record HostRef(String name, String indicator, boolean descriptor) {
        HostRef(String name, String indicator) {
            this(name, indicator, false);
        }
    }

    private enum Kind {
        WORD, HOST, QUOTED, SYMBOL, SPACE
    }

    private record Token(Kind kind, String text, HostRef host, int depth) {
        boolean isWord(String word) {
            return kind == Kind.WORD && text.equalsIgnoreCase(word);
        }
    }

    static Parsed parse(String block) {
        Objects.requireNonNull(block, "block");
        String body = bodyOf(block);
        List<Token> tokens = tokenize(body);
        List<Token> words = tokens.stream().filter(t -> t.kind() != Kind.SPACE).toList();
        if (words.isEmpty()) {
            throw new IllegalArgumentException("EXEC SQL block is empty");
        }
        String first = words.get(0).text().toUpperCase(Locale.ROOT);
        return switch (first) {
            case "DECLARE" -> declaration(tokens, words);
            case "SELECT", "WITH", "VALUES" -> selectInto(tokens);
            case "WHENEVER" -> whenever(words);
            case "BEGIN", "END" -> {
                if (words.size() != 3 || !words.get(1).isWord("DECLARE") || !words.get(2).isWord("SECTION")) {
                    throw new IllegalArgumentException("unsupported EXEC SQL statement: " + first);
                }
                yield new TableDeclaration(first + " DECLARE SECTION");
            }
            case "INSERT", "UPDATE", "DELETE" -> new Executable(SqlOperation.valueOf(first),
                    positioned(tokens), null, hosts(tokens), List.of());
            case "SET" -> words.size() > 1 && words.get(1).kind() == Kind.HOST
                    ? assignment(tokens, words) : passed(tokens);
            // 行を返さない文は、そのままデータベースへ送る
            case "MERGE", "LOCK", "SAVEPOINT", "RELEASE", "CREATE", "ALTER", "DROP", "TRUNCATE", "GRANT",
                    "REVOKE", "COMMENT", "LABEL", "RENAME", "EXPLAIN", "REFRESH", "CALL" -> passed(tokens);
            case "PREPARE", "EXECUTE" -> dynamic(first, words);
            case "DESCRIBE" -> describe(words);
            case "OPEN", "CLOSE" -> {
                if (first.equals("OPEN") && words.size() > 3 && words.get(1).kind() == Kind.WORD
                        && words.get(2).isWord("USING")) {
                    String cursor = words.get(1).text().toUpperCase(Locale.ROOT);
                    yield new Executable(SqlOperation.OPEN_CURSOR, "OPEN " + cursor, cursor,
                            usingList(words.subList(3, words.size())), List.of());
                }
                if (words.size() != 2 || words.get(1).kind() != Kind.WORD) {
                    throw new IllegalArgumentException(first + " requires only a cursor name");
                }
                String cursor = words.get(1).text().toUpperCase(Locale.ROOT);
                yield new Executable(first.equals("OPEN") ? SqlOperation.OPEN_CURSOR
                        : SqlOperation.CLOSE_CURSOR, first + " " + cursor, cursor, List.of(), List.of());
            }
            case "FETCH" -> fetch(words);
            case "COMMIT", "ROLLBACK" -> {
                if (first.equals("ROLLBACK") && words.stream().anyMatch(t -> t.isWord("SAVEPOINT"))) {
                    yield passed(tokens);
                }
                if (words.size() > 2 || (words.size() == 2 && !words.get(1).isWord("WORK"))) {
                    throw new IllegalArgumentException(first + " accepts only WORK");
                }
                yield new Transaction(first.equals("COMMIT"));
            }
            default -> throw new IllegalArgumentException("unsupported EXEC SQL statement: " + first);
        };
    }

    private static Executable passed(List<Token> tokens) {
        return new Executable(SqlOperation.UPDATE, text(tokens), null, hosts(tokens), List.of());
    }

    /** WHERE CURRENT OF の cursor の名前を、データベースへ告げる名前に直した文。 */
    private static String positioned(List<Token> tokens) {
        List<Token> out = new ArrayList<>(tokens);
        List<Integer> at = new ArrayList<>();
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i).kind() != Kind.SPACE) {
                at.add(i);
            }
        }
        for (int i = 0; i + 2 < at.size(); i++) {
            Token name = out.get(at.get(i + 2));
            if (out.get(at.get(i)).isWord("CURRENT") && out.get(at.get(i + 1)).isWord("OF")
                    && name.kind() == Kind.WORD) {
                out.set(at.get(i + 2), new Token(Kind.WORD,
                        dev.cobolonjava.db2.CursorOptions.databaseName(name.text()), null, name.depth()));
            }
        }
        return text(out);
    }

    /** SET :a = 式。式の値を 1 行 1 列の結果として受け取る。 */
    private static Parsed assignment(List<Token> tokens, List<Token> words) {
        if (words.size() < 4 || !words.get(2).text().equals("=")
                || words.stream().anyMatch(t -> t.depth() == 0 && t.text().equals(","))) {
            throw new IllegalArgumentException("SET accepts one host variable = expression");
        }
        List<Token> value = tokens.subList(tokens.indexOf(words.get(2)) + 1, tokens.size());
        return new Executable(SqlOperation.SELECT_ONE, "VALUES (" + text(value) + ")", null,
                hosts(value), List.of(words.get(1).host()));
    }

    private static Parsed whenever(List<Token> words) {
        int index = 2;
        String condition = words.size() < 2 ? "" : words.get(1).text().toUpperCase(Locale.ROOT);
        if (condition.equals("NOT") && words.size() > 2 && words.get(2).isWord("FOUND")) {
            condition = "NOT FOUND";
            index = 3;
        } else if (!condition.equals("SQLERROR") && !condition.equals("SQLWARNING")) {
            throw new IllegalArgumentException("WHENEVER requires NOT FOUND, SQLERROR or SQLWARNING");
        }
        if (words.size() == index + 1 && words.get(index).isWord("CONTINUE")) {
            return new Whenever(condition, null);
        }
        if (words.size() > index + 1 && words.get(index).isWord("GO") && words.get(index + 1).isWord("TO")) {
            index++;
        } else if (index >= words.size() || !words.get(index).isWord("GOTO")) {
            throw new IllegalArgumentException("WHENEVER requires CONTINUE or GO TO");
        }
        if (words.size() != index + 2) {
            throw new IllegalArgumentException("WHENEVER requires an unqualified procedure name");
        }
        // 段落の名前は、前に : を付けても付けなくてもよい
        Token target = words.get(index + 1);
        return new Whenever(condition, target.kind() == Kind.HOST
                ? target.host().name() : target.text().toUpperCase(Locale.ROOT));
    }

    private static String bodyOf(String block) {
        String trimmed = block.strip();
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if (!upper.startsWith("EXEC") || !upper.endsWith("END-EXEC")) {
            throw new IllegalArgumentException("malformed EXEC SQL block");
        }
        String inner = trimmed.substring(4, trimmed.length() - "END-EXEC".length()).strip();
        if (!inner.regionMatches(true, 0, "SQL", 0, 3)
                || (inner.length() > 3 && !Character.isWhitespace(inner.charAt(3)))) {
            throw new IllegalArgumentException("malformed EXEC SQL block");
        }
        return inner.substring(3).strip();
    }

    private static Parsed declaration(List<Token> tokens, List<Token> words) {
        if (words.size() < 3 || words.get(1).kind() != Kind.WORD) {
            throw new IllegalArgumentException("DECLARE requires a name");
        }
        String name = words.get(1).text().toUpperCase(Locale.ROOT);
        // 表の名前は schema で修飾できる (STTESTER.CONTROL)。カーソルの名前は修飾しない
        StringBuilder qualified = new StringBuilder(name);
        int after = 2;
        while (after + 1 < words.size() && words.get(after).text().equals(".")
                && words.get(after + 1).kind() == Kind.WORD) {
            qualified.append('.').append(words.get(after + 1).text().toUpperCase(Locale.ROOT));
            after += 2;
        }
        if (after < words.size() && words.get(after).isWord("TABLE")) {
            return new TableDeclaration(qualified.toString());
        }
        if (words.get(2).isWord("STATEMENT") || words.get(2).isWord("VARIABLE")) {
            return new TableDeclaration(name);
        }
        if (!words.get(2).isWord("CURSOR")) {
            throw new IllegalArgumentException("unsupported DECLARE: " + words.get(2).text());
        }
        int index = 3;
        boolean withHold = false;
        if (index + 1 < words.size() && words.get(index).isWord("WITH")) {
            if (!words.get(index + 1).isWord("HOLD")) {
                throw new IllegalArgumentException(
                        "unsupported DECLARE CURSOR WITH " + words.get(index + 1).text());
            }
            withHold = true;
            index += 2;
        }
        if (index + 2 == words.size() && words.get(index).isWord("FOR")
                && words.get(index + 1).kind() == Kind.WORD) {
            // DECLARE C CURSOR FOR S: 準備してある文 S の結果を読む
            return new CursorDeclaration(name, withHold,
                    "STATEMENT " + words.get(index + 1).text().toUpperCase(Locale.ROOT), List.of());
        }
        if (index >= words.size() || !words.get(index).isWord("FOR")
                || index + 1 >= words.size() || !(words.get(index + 1).isWord("SELECT")
                        || words.get(index + 1).isWord("WITH"))) {
            throw new IllegalArgumentException("DECLARE CURSOR requires FOR SELECT");
        }
        Token select = words.get(index + 1);
        List<Token> rest = tokens.subList(tokens.indexOf(select), tokens.size());
        return new CursorDeclaration(name, withHold, text(rest), hosts(rest));
    }

    /** PREPARE 名前 [INTO :sqlda] FROM 文、EXECUTE IMMEDIATE 文、EXECUTE 名前 [USING ...]。 */
    private static Parsed dynamic(String verb, List<Token> words) {
        List<HostRef> described = List.of();
        List<Token> rest = words;
        if (verb.equals("PREPARE") && words.size() > 4 && words.get(2).isWord("INTO")) {
            described = List.of(descriptor(words.get(3), "PREPARE INTO"));
            rest = new ArrayList<>(words.subList(0, 2));
            rest.addAll(usingNames(words.subList(4, words.size())));
        }
        boolean immediate = verb.equals("EXECUTE") && rest.size() == 3 && rest.get(1).isWord("IMMEDIATE");
        boolean prepare = verb.equals("PREPARE") && rest.size() == 4 && rest.get(2).isWord("FROM");
        if (immediate || prepare) {
            Token source = rest.get(rest.size() - 1);
            String head = immediate ? "EXECUTE IMMEDIATE "
                    : "PREPARE " + rest.get(1).text().toUpperCase(Locale.ROOT) + " FROM ";
            if (source.kind() == Kind.HOST) {
                return new Dynamic(head + "?", source.host(), described);
            }
            if (source.kind() == Kind.QUOTED) {
                String quote = source.text().substring(0, 1);
                return new Dynamic(head + source.text().substring(1, source.text().length() - 1)
                        .replace(quote + quote, quote), null, described);
            }
        }
        if (verb.equals("EXECUTE") && words.size() >= 2 && words.get(1).kind() == Kind.WORD
                && !words.get(1).isWord("IMMEDIATE")) {
            String sql = "EXECUTE " + words.get(1).text().toUpperCase(Locale.ROOT);
            if (words.size() == 2) {
                return new Dynamic(sql, null, List.of());
            }
            if (words.get(2).isWord("USING") && words.size() > 3) {
                return new Dynamic(sql, null, usingList(words.subList(3, words.size())));
            }
        }
        throw new IllegalArgumentException("unsupported " + verb + ": only PREPARE name [INTO :sqlda] FROM,"
                + " EXECUTE IMMEDIATE and EXECUTE name [USING :a, :b | USING DESCRIPTOR :sqlda] are supported");
    }

    /** DESCRIBE [OUTPUT] 文の名前 INTO :sqlda [USING NAMES]。 */
    private static Parsed describe(List<Token> words) {
        int index = words.size() > 1 && words.get(1).isWord("OUTPUT") ? 2 : 1;
        // DESCRIBE TABLE :名前 や DESCRIBE INPUT は、文の名前のあとに INTO が続かない
        if (words.size() < index + 3 || words.get(index).kind() != Kind.WORD
                || !words.get(index + 1).isWord("INTO")
                || !usingNames(words.subList(index + 3, words.size())).isEmpty()) {
            throw new IllegalArgumentException(
                    "unsupported DESCRIBE: only DESCRIBE [OUTPUT] name INTO :sqlda [USING NAMES] is supported");
        }
        return new Dynamic("DESCRIBE " + words.get(index).text().toUpperCase(Locale.ROOT), null,
                List.of(descriptor(words.get(index + 2), "DESCRIBE INTO")));
    }

    /** 列の名前の選び方。LABELS と BOTH は SQLVAR の数が変わるので断る。 */
    private static List<Token> usingNames(List<Token> tokens) {
        if (tokens.isEmpty() || !tokens.get(0).isWord("USING")) {
            return tokens;
        }
        if (tokens.size() < 2 || !(tokens.get(1).isWord("NAMES") || tokens.get(1).isWord("ANY"))) {
            throw new IllegalArgumentException("only USING NAMES is supported for the SQLDA");
        }
        return tokens.subList(2, tokens.size());
    }

    private static HostRef descriptor(Token token, String clause) {
        if (token.kind() != Kind.HOST || token.host().indicator() != null) {
            throw new IllegalArgumentException(clause + " requires an SQLDA");
        }
        return new HostRef(token.host().name(), null, true);
    }

    private static List<HostRef> usingList(List<Token> tokens) {
        return hostsOrDescriptor(tokens, "USING");
    }

    /** host variable の並びか、{@code DESCRIPTOR :sqlda}。 */
    private static List<HostRef> hostsOrDescriptor(List<Token> tokens, String clause) {
        if (!tokens.isEmpty() && tokens.get(0).isWord("DESCRIPTOR")) {
            if (tokens.size() != 2) {
                throw new IllegalArgumentException(clause + " DESCRIPTOR requires one SQLDA");
            }
            return List.of(descriptor(tokens.get(1), clause + " DESCRIPTOR"));
        }
        return hostList(tokens, clause);
    }

    /** SELECT ... INTO :a, :b FROM ... の INTO 句を出力へ分ける。 */
    private static Parsed selectInto(List<Token> tokens) {
        int into = -1;
        int from = -1;
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.depth() != 0) {
                continue;
            }
            if (into < 0 && token.isWord("INTO")) {
                into = i;
            } else if (into >= 0 && token.isWord("FROM")) {
                from = i;
                break;
            }
        }
        if (into >= 0 && from < 0 && tokens.get(0).isWord("VALUES")) {
            from = tokens.size();
        }
        if (into < 0 || from < 0) {
            throw new IllegalArgumentException("SELECT outside a cursor requires INTO ... FROM");
        }
        List<HostRef> outputs = intoList(tokens.subList(into + 1, from));
        List<Token> sql = new ArrayList<>(tokens.subList(0, into));
        sql.addAll(tokens.subList(from, tokens.size()));
        return new Executable(SqlOperation.SELECT_ONE, text(sql), null, hosts(sql), outputs);
    }

    /** FETCH [NEXT] [FROM] cursor INTO :a, :b か、cursor {INTO | USING} DESCRIPTOR :sqlda。 */
    private static Parsed fetch(List<Token> words) {
        int index = 1;
        if (index < words.size() && words.get(index).isWord("NEXT")) {
            index++;
        }
        if (index < words.size() && words.get(index).isWord("FROM")) {
            index++;
        }
        if (index + 1 >= words.size() || words.get(index).kind() != Kind.WORD
                || !(words.get(index + 1).isWord("INTO") || (words.get(index + 1).isWord("USING")
                        && index + 2 < words.size() && words.get(index + 2).isWord("DESCRIPTOR")))) {
            throw new IllegalArgumentException("FETCH requires [NEXT] [FROM] cursor INTO host variables");
        }
        String cursor = words.get(index).text().toUpperCase(Locale.ROOT);
        List<HostRef> outputs = hostsOrDescriptor(words.subList(index + 2, words.size()), "INTO");
        return new Executable(SqlOperation.FETCH_CURSOR, "FETCH " + cursor, cursor, List.of(), outputs);
    }

    private static List<HostRef> intoList(List<Token> tokens) {
        return hostList(tokens, "INTO");
    }

    private static List<HostRef> hostList(List<Token> tokens, String clause) {
        List<HostRef> out = new ArrayList<>();
        boolean expectHost = true;
        for (Token token : tokens) {
            if (token.kind() == Kind.SPACE) {
                continue;
            }
            if (expectHost && token.kind() == Kind.HOST) {
                out.add(token.host());
                expectHost = false;
            } else if (!expectHost && token.kind() == Kind.SYMBOL && token.text().equals(",")) {
                expectHost = true;
            } else {
                throw new IllegalArgumentException(clause + " accepts only host variables: " + token.text());
            }
        }
        if (out.isEmpty() || expectHost) {
            throw new IllegalArgumentException(clause + " requires host variables");
        }
        return out;
    }

    private static List<HostRef> hosts(List<Token> tokens) {
        return tokens.stream().filter(t -> t.kind() == Kind.HOST).map(Token::host).toList();
    }

    /** 語を並べ直した SQL。host variable は {@code ?}、空白の並びは 1 つにする。 */
    private static String text(List<Token> tokens) {
        StringBuilder out = new StringBuilder();
        for (Token token : tokens) {
            if (token.kind() == Kind.SPACE) {
                if (!out.isEmpty() && out.charAt(out.length() - 1) != ' ') {
                    out.append(' ');
                }
            } else {
                out.append(token.kind() == Kind.HOST ? "?" : token.text());
            }
        }
        return out.toString().strip();
    }

    private static List<Token> tokenize(String body) {
        List<Token> out = new ArrayList<>();
        int depth = 0;
        int i = 0;
        int n = body.length();
        while (i < n) {
            char c = body.charAt(i);
            if (Character.isWhitespace(c)) {
                int start = i;
                while (i < n && Character.isWhitespace(body.charAt(i))) {
                    i++;
                }
                out.add(new Token(Kind.SPACE, body.substring(start, i), null, depth));
            } else if (c == '\'' || c == '"') {
                int start = i++;
                while (i < n) {
                    if (body.charAt(i) == c) {
                        if (i + 1 < n && body.charAt(i + 1) == c) {
                            i += 2;
                            continue;
                        }
                        break;
                    }
                    i++;
                }
                if (i >= n) {
                    throw new IllegalArgumentException("unterminated literal in EXEC SQL");
                }
                i++;
                out.add(new Token(Kind.QUOTED, body.substring(start, i), null, depth));
            } else if (c == ':' && i + 1 < n && isNameStart(body.charAt(i + 1))) {
                int start = ++i;
                i = hostEnd(body, i);
                String name = hostName(body.substring(start, i));
                String indicator = null;
                if (i + 1 < n && body.charAt(i) == ':' && isNameStart(body.charAt(i + 1))) {
                    int indicatorStart = ++i;
                    i = hostEnd(body, i);
                    indicator = hostName(body.substring(indicatorStart, i));
                } else {
                    int j = i;
                    while (j < n && Character.isWhitespace(body.charAt(j))) {
                        j++;
                    }
                    if (body.regionMatches(true, j, "INDICATOR", 0, 9)) {
                        int k = j + 9;
                        while (k < n && Character.isWhitespace(body.charAt(k))) {
                            k++;
                        }
                        if (k + 1 < n && body.charAt(k) == ':' && isNameStart(body.charAt(k + 1))) {
                            int indicatorStart = k + 1;
                            i = hostEnd(body, indicatorStart);
                            indicator = hostName(body.substring(indicatorStart, i));
                        }
                    }
                }
                out.add(new Token(Kind.HOST, ":" + name, new HostRef(name, indicator), depth));
            } else if (isNameStart(c)) {
                int start = i;
                i = nameEnd(body, i);
                out.add(new Token(Kind.WORD, body.substring(start, i), null, depth));
            } else {
                if (c == ')') {
                    depth--;
                }
                out.add(new Token(Kind.SYMBOL, String.valueOf(c), null, depth));
                if (c == '(') {
                    depth++;
                }
                i++;
            }
        }
        return out;
    }

    private static boolean isNameStart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '#' || c == '@' || c == '$';
    }

    /** host variable の終わり。{@code :群.項目} の点を含む。 */
    private static int hostEnd(String body, int start) {
        int i = nameEnd(body, start);
        while (i + 1 < body.length() && body.charAt(i) == '.' && isNameStart(body.charAt(i + 1))) {
            i = nameEnd(body, i + 1);
        }
        return i;
    }

    /** {@code 群.項目} を COBOL の修飾 {@code 項目 OF 群} に直した名前。 */
    private static String hostName(String written) {
        List<String> parts = new ArrayList<>(List.of(written.toUpperCase(Locale.ROOT).split("\\.")));
        java.util.Collections.reverse(parts);
        return String.join(" OF ", parts);
    }

    /** 名前の終わり。COBOL の名前は途中に - を含む。語の終わりの - は名前に含めない。 */
    private static int nameEnd(String body, int start) {
        int i = start;
        while (i < body.length()) {
            char c = body.charAt(i);
            if (isNameStart(c)) {
                i++;
            } else if (c == '-' && i + 1 < body.length() && isNameStart(body.charAt(i + 1))) {
                i++;
            } else {
                break;
            }
        }
        return i;
    }
}
