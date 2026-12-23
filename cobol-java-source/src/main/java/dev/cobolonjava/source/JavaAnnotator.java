package dev.cobolonjava.source;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 逆コンパイルした Java へ {@link SourceNotes} の原文と名前を書き戻す。 */
final class JavaAnnotator {

    private static final String INDENT = "    ";
    private static final Pattern MARK = Pattern.compile(
            Pattern.quote(SourceNotes.MARKER_CLASS + "." + SourceNotes.MARKER_METHOD) + "\\((\\d+)\\);");
    private static final Pattern INT_CONSTANT = Pattern.compile(
            "\\s*private static final int ([\\w$]+) = -?\\d+;");
    private static final Pattern METHOD = Pattern.compile(
            "    (?:private|public) [\\w$.\\[\\]]+ ([\\w$]+)\\(.*");
    private static final Pattern CASE = Pattern.compile("(\\s+)case \\d+:");
    private static final Pattern CATCH = Pattern.compile(
            "(\\s*)\\} catch \\([\\w$.]+ (var\\d+)\\) \\{");
    private static final Pattern PARAGRAPH_CALL = Pattern.compile(
            "\\s+return this\\.paragraph\\$([\\w$]+)\\(.*");

    private JavaAnnotator() {
    }

    static String annotate(String java, SourceNotes notes) {
        Map<String, List<String>> methods = new HashMap<>();
        notes.methods().forEach(member ->
                member.names().forEach(name -> methods.put(name, member.source())));
        Map<String, String> constants = new HashMap<>();
        List<String> lines = nameCaught(java.lines().toList());
        java.util.Set<String> movable = new java.util.HashSet<>();
        notes.blocks().forEach(block -> movable.addAll(block.names()));
        int blockAt = -1;
        List<String> out = new ArrayList<>(lines.size() * 2);
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            Matcher constant = INT_CONSTANT.matcher(line);
            if (constant.matches() && movable.contains(constant.group(1))) {
                constants.put(constant.group(1), line);
                continue;
            }
            if (line.startsWith("public ") && line.contains(" class ")) {
                comment(out, "", notes.header());
                out.add(line);
                blockAt = out.size();
                continue;
            }
            Matcher method = METHOD.matcher(line);
            if (method.matches() && methods.containsKey(method.group(1))) {
                comment(out, INDENT, methods.get(method.group(1)));
            }
            Matcher choice = CASE.matcher(line);
            if (choice.matches() && i + 1 < lines.size()) {
                Matcher call = PARAGRAPH_CALL.matcher(lines.get(i + 1));
                if (call.matches() && movable.contains("PARAGRAPH_" + call.group(1))) {
                    line = choice.group(1) + "case PARAGRAPH_" + call.group(1) + ":";
                }
            }
            if (line.contains(SourceNotes.MARKER_CLASS)) {
                mark(out, line, notes.statements());
            } else {
                out.add(tableByLine(line));
            }
        }
        if (blockAt < 0) {
            throw new IllegalStateException("no class declaration in the decompiled source");
        }
        List<String> block = new ArrayList<>();
        for (SourceNotes.Member member : notes.blocks()) {
            comment(block, INDENT, member.source());
            for (String name : member.names()) {
                if (constants.get(name) != null) {
                    block.add(constants.get(name));
                }
            }
        }
        if (!block.isEmpty()) {
            block.add("");
        }
        out.addAll(blockAt, block);
        return String.join("\n", out) + "\n";
    }

    /** {@code catch} の変数は、名前の表に載せても番号のまま戻る。ブロックの中だけで付け替える。 */
    private static List<String> nameCaught(List<String> lines) {
        List<String> out = new ArrayList<>(lines);
        for (int i = 0; i < out.size(); i++) {
            Matcher caught = CATCH.matcher(out.get(i));
            if (!caught.matches()) {
                continue;
            }
            int end = i + 1;
            while (end < out.size() && !out.get(end).startsWith(caught.group(1) + "}")) {
                end++;
            }
            List<String> body = out.subList(i + 1, end);
            // 入れ子の catch や文字列の中まで書き換えないよう、紛れるときは触らない
            if (body.stream().anyMatch(line -> line.contains("catch (") || line.contains("\""))) {
                continue;
            }
            Pattern variable = Pattern.compile("\\b" + caught.group(2) + "\\b");
            for (int at = i; at < end; at++) {
                out.set(at, variable.matcher(out.get(at)).replaceAll("caught"));
            }
        }
        return out;
    }

    private static void mark(List<String> out, String line, List<List<String>> statements) {
        Matcher mark = MARK.matcher(line);
        String indent = line.substring(0, line.length() - line.stripLeading().length());
        if (mark.matches() || MARK.matcher(line.strip()).matches()) {
            mark.reset();
            mark.find();
            comment(out, indent, statements.get(Integer.parseInt(mark.group(1))));
            return;
        }
        // 同じ行にほかの文が残っているときも、原文は失わずに前へ出す
        StringBuilder rest = new StringBuilder();
        while (mark.find()) {
            comment(out, indent, statements.get(Integer.parseInt(mark.group(1))));
            mark.appendReplacement(rest, "");
        }
        mark.appendTail(rest);
        if (rest.indexOf(SourceNotes.MARKER_CLASS) >= 0) {
            throw new IllegalStateException("cannot place a statement in the Java source: " + line);
        }
        out.add(rest.toString());
    }

    /** 記憶域の表は 1 項目を 1 行に置く。改行ごとに切って足し合わせても、定数は同じである。 */
    private static String tableByLine(String line) {
        String text = line.strip();
        if (!text.startsWith("\"0\\t") || text.contains("\\\\") || !text.contains("\\n")) {
            return line;
        }
        String indent = line.substring(0, line.length() - line.stripLeading().length());
        return line.replaceAll("\\\\n(?!\"$)", Matcher.quoteReplacement("\\n\"\n" + indent + INDENT + "+ \""));
    }

    private static void comment(List<String> out, String indent, List<String> source) {
        for (String line : source) {
            out.add((indent + "// " + safe(line)).stripTrailing());
        }
    }

    /** 注釈の中でも {@code \}{@code u} は文字の指定として読まれる。制御文字も行を切りうる。 */
    private static String safe(String line) {
        StringBuilder out = new StringBuilder();
        line.chars().forEach(c -> out.append(
                Character.isISOControl(c) || c == 0x2028 || c == 0x2029 ? ' ' : (char) c));
        String text = out.toString();
        return text.contains("\\u") ? text.replace("\\", "\\\\") : text;
    }
}
