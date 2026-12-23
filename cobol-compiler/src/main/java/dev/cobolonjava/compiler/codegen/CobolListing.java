package dev.cobolonjava.compiler.codegen;

import dev.cobolonjava.compiler.source.Origin;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * 原文の行を、文・段落・データ項目へ振り分ける。Java の出力に添える注釈を作る。
 *
 * <p>意味解析が持つ出自は<b>始まりの位置だけ</b>である。終わりは次に始まるものの手前とし、
 * あいだの行のうち {@code ELSE} や {@code WHEN}、見出し、直前の注釈は次のほうへ付ける。
 * 正規化した字面ではなく書かれた行を使うのは、注釈と字下げも読むための情報だからである。
 */
final class CobolListing {

    /** 次に始まるものへ付ける行。{@code AT END} などは、次の文の条件である。 */
    private static final Pattern LEADING = Pattern.compile("(?:ELSE|WHEN|THEN|FD|SD|RD|CD"
            + "|(?:NOT\\s+)?(?:ON\\s+)?(?:SIZE\\s+ERROR|OVERFLOW|EXCEPTION)"
            + "|(?:NOT\\s+)?(?:AT\\s+)?(?:END|END-OF-PAGE|EOP)"
            + "|(?:NOT\\s+)?INVALID"
            + "|[A-Z0-9-]+\\s+(?:DIVISION|SECTION))(?![A-Z0-9-]).*");
    /** 範囲の終わりだけを書いた行。Java では中括弧が示す。 */
    private static final Pattern SCOPE_END = Pattern.compile("(?:END-(?!EXEC)[A-Z]+)?\\s*\\.?");
    private static final Pattern PROGRAM_START = Pattern.compile("(?:ID|IDENTIFICATION)\\s+DIVISION.*");
    private static final Pattern PROGRAM_END = Pattern.compile("END\\s+PROGRAM\\s.*");
    private static final Pattern BODY = Pattern.compile("(?:DATA|PROCEDURE)\\s+DIVISION.*");
    private static final Pattern LEVEL = Pattern.compile("\\d{1,2}\\s.*");

    private record Line(String text, boolean comment) {

        String code() {
            return comment ? "" : text.strip().toUpperCase(Locale.ROOT);
        }

        boolean blank() {
            return text.isBlank() || comment && text.strip().equals("*");
        }
    }

    private static final class File {
        private final List<Line> lines;
        private final TreeSet<Integer> starts = new TreeSet<>();
        private final TreeSet<Integer> items = new TreeSet<>();

        private File(List<Line> lines) {
            this.lines = lines;
        }

        private int itemMargin() {
            return items.stream().mapToInt(number -> indentOf(line(number))).min().orElse(0);
        }

        /** 1 起点の行。範囲の外は空行とみなす。 */
        private Line line(int number) {
            return number < 1 || number > lines.size() ? new Line("", false) : lines.get(number - 1);
        }
    }

    private final Map<String, File> files = new HashMap<>();

    /** @param texts 主ソースとコピー句の原文。キーは診断に使うファイル名 */
    CobolListing(Map<String, String> texts, boolean fixedFormat) {
        texts.forEach((name, text) -> files.put(name, new File(text.lines()
                .map(line -> fixedFormat ? fixed(line) : free(line)).toList())));
    }

    private static Line fixed(String line) {
        if (line.length() < 7) {
            return new Line("", false);
        }
        char indicator = line.charAt(6);
        String text = line.substring(7, Math.max(7, Math.min(line.length(), 72))).stripTrailing();
        return switch (indicator) {
            case '*', '/' -> new Line("*" + text, true);
            case ' ' -> new Line(text, text.stripLeading().startsWith("*>"));
            default -> new Line(indicator + text, false);
        };
    }

    private static Line free(String line) {
        return new Line(line.stripTrailing(), line.stripLeading().startsWith("*"));
    }

    /** 文か段落の始まりを控える。すべて控えてから {@link #textAt} を呼ぶ。 */
    void start(Origin origin) {
        File file = fileOf(origin);
        if (file != null) {
            file.starts.add(origin.line());
        }
    }

    void item(Origin origin) {
        File file = fileOf(origin);
        if (file != null) {
            file.starts.add(origin.line());
            file.items.add(origin.line());
        }
    }

    private File fileOf(Origin origin) {
        return origin == null || origin.line() <= 0 ? null : files.get(origin.fileName());
    }

    /** そこから始まるものの原文。前に付く注釈と見出しを含む。 */
    List<String> textAt(Origin origin) {
        File file = fileOf(origin);
        if (file == null) {
            return List.of();
        }
        int line = origin.line();
        int previous = previousStart(file, line);
        int from = split(file, previous + 1, line);
        if (programBoundary(file, previous)) {
            // 見出し部と環境部はクラスの前へ出す
            from = bodyStart(file, previous + 1, line);
        }
        int next = line + 1;
        while (next <= file.lines.size() && !startsAt(file, next, file.items.contains(line))) {
            next++;
        }
        // 項目の字下げは段の深さを表す。文は書かれた場所の深さを Java が示す
        return render(file, from, split(file, line + 1, next),
                file.items.contains(line) ? file.itemMargin() : -1);
    }

    /** このプログラムの見出し部と環境部。 */
    List<String> header(Origin first) {
        File file = fileOf(first);
        if (file == null) {
            return List.of();
        }
        int previous = previousStart(file, first.line());
        if (!programBoundary(file, previous)) {
            return List.of();
        }
        int from = previous;
        if (from < 1 || PROGRAM_END.matcher(file.line(from).code()).matches()) {
            from++;
        }
        while (from > 1 && file.line(from - 1).comment()) {
            from--;
        }
        return render(file, from, bodyStart(file, previous + 1, first.line()), -1);
    }

    private static boolean programBoundary(File file, int line) {
        String code = file.line(line).code();
        return line < 1 || PROGRAM_START.matcher(code).matches() || PROGRAM_END.matcher(code).matches();
    }

    private static int bodyStart(File file, int from, int to) {
        for (int i = from; i < to; i++) {
            if (BODY.matcher(file.line(i).code()).matches()) {
                return i;
            }
        }
        return split(file, from, to);
    }

    private static int previousStart(File file, int line) {
        int previous = line - 1;
        while (previous >= 1 && !startsAt(file, previous, file.items.contains(line))) {
            previous--;
        }
        return previous;
    }

    private static boolean startsAt(File file, int line, boolean amongItems) {
        String code = file.line(line).code();
        return file.starts.contains(line) || PROGRAM_START.matcher(code).matches()
                || PROGRAM_END.matcher(code).matches()
                // 割り付けに載らない項目を、手前の項目の続きと読まない
                || amongItems && LEVEL.matcher(code).matches();
    }

    /** {@code [from, to)} のうち、うしろのものに付く最初の行。 */
    private static int split(File file, int from, int to) {
        int comments = to;
        while (comments > from
                && (file.line(comments - 1).comment() || file.line(comments - 1).blank())) {
            comments--;
        }
        boolean exec = opensExec(file.line(from - 1).code(), false);
        for (int i = from; i < comments; i++) {
            String code = file.line(i).code();
            if (!exec && LEADING.matcher(code).matches()) {
                return i;
            }
            exec = opensExec(code, exec);
        }
        return comments;
    }

    /** {@code EXEC} の中の {@code ON} や {@code WHEN} は COBOL の語ではない。 */
    private static boolean opensExec(String code, boolean open) {
        int begin = Math.max(code.lastIndexOf("EXEC SQL"),
                Math.max(code.lastIndexOf("EXEC CICS"), code.lastIndexOf("EXEC DLI")));
        int end = code.lastIndexOf("END-EXEC");
        return begin > end || open && end < 0;
    }

    /** @param common ほかの範囲と揃える字下げの基点。負ならこの範囲だけで決める */
    private static List<String> render(File file, int from, int to, int common) {
        List<Line> shown = new ArrayList<>();
        for (int i = Math.max(from, 1); i < to; i++) {
            Line line = file.line(i);
            if (!line.blank() && (line.comment() || !SCOPE_END.matcher(line.code()).matches())) {
                shown.add(line);
            }
        }
        int own = shown.stream().filter(line -> !line.comment())
                .mapToInt(CobolListing::indentOf).min().orElse(0);
        int margin = common < 0 ? own : Math.min(own, common);
        return shown.stream().map(line -> line.comment()
                ? line.text().strip() : line.text().substring(margin)).toList();
    }

    private static int indentOf(Line line) {
        return line.text().length() - line.text().stripLeading().length();
    }
}
