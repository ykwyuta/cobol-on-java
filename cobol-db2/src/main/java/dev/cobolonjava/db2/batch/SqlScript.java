package dev.cobolonjava.db2.batch;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** {@code ;} で終わる SQL の並びを切り分ける。文字列と引用符付きの名前の中の終わりの字は数えない。 */
final class SqlScript {

    /**
     * 文 1 つ。
     *
     * @param settings この文の前に書いた {@code --#SET 名前 値}
     */
    record Statement(String text, Map<String, String> settings) {
    }

    private SqlScript() {
    }

    static List<Statement> split(String script, char initialTerminator) {
        List<Statement> out = new ArrayList<>();
        Map<String, String> settings = new TreeMap<>();
        StringBuilder current = new StringBuilder();
        char terminator = initialTerminator;
        char quote = 0;
        for (int i = 0; i < script.length(); i++) {
            char c = script.charAt(i);
            if (quote != 0) {
                current.append(c);
                quote = c == quote ? 0 : quote;
            } else if (script.startsWith("--", i)) {
                int end = script.indexOf('\n', i);
                String comment = script.substring(i, end < 0 ? script.length() : end);
                String[] words = comment.trim().split("\\s+");
                if (words.length >= 3 && words[0].equals("--#SET")) {
                    settings.put(words[1].toUpperCase(Locale.ROOT), words[2]);
                    if (words[1].equalsIgnoreCase("TERMINATOR")) {
                        terminator = words[2].charAt(0);
                    }
                }
                i += comment.length() - 1;
            } else if (script.startsWith("/*", i)) {
                int end = script.indexOf("*/", i + 2);
                i = end < 0 ? script.length() : end + 1;
                current.append(' ');
            } else if (c == terminator) {
                add(out, current, settings);
            } else {
                quote = c == '\'' || c == '"' ? c : 0;
                current.append(c == '\n' ? ' ' : c);
            }
        }
        add(out, current, settings);
        return out;
    }

    private static void add(List<Statement> out, StringBuilder current, Map<String, String> settings) {
        String text = current.toString().strip();
        current.setLength(0);
        if (!text.isEmpty()) {
            out.add(new Statement(text, Map.copyOf(settings)));
            settings.clear();
        }
    }
}
