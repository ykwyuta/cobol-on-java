package dev.cobolonjava.compiler.semantic;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * optionの名前と値の並びで実行時へ渡すEXEC CICS命令を読む (設計 82 §9、暫定判断 P-201)。
 *
 * <p>{@link CicsBlockParser}が受ける形はそちらに任せ、ここは自分の命令だけを読む。知らないoptionは
 * 名前をつけて断る。
 */
final class CicsExtendedParser {

    private static final Pattern BLOCK = Pattern.compile("(?is)^\\s*EXEC\\s+CICS\\s+(.*?)\\s*END-EXEC\\s*$");
    private static final String NAME = "[A-Z][A-Z0-9-]*(?:\\s+(?:OF|IN)\\s+[A-Z][A-Z0-9-]*)*";
    private static final Pattern OPTION = Pattern.compile("(?is)\\s*([A-Z][A-Z0-9]*)"
            + "(?:\\s*\\(\\s*(?:'([^']*)'|\"([^\"]*)\"|([+-]?\\d{1,18})|(" + NAME + "))\\s*\\))?");

    /** optionの種類。 */
    enum Kind {
        /** 名前の定数か、英数字のデータ域。 */
        TEXT,
        /** 名前を受け取る英数字のデータ域。 */
        TEXT_AREA,
        /** 整数の定数か、2進のデータ域。 */
        NUMBER,
        /** 2進の受取域。 */
        NUMBER_AREA,
        /** 1文字の定数か、1 byteの域。 */
        CHARACTER,
        /** 種類を問わないデータ域。 */
        AREA,
        /** 番地を受け取るPOINTER。 */
        POINTER,
        /** 値を持たない。 */
        FLAG
    }

    /** 命令ごとに受けるoption。 */
    private static final Map<String, Map<String, Kind>> COMMANDS = Map.ofEntries(
            Map.entry("LINK", Map.of("PROGRAM", Kind.TEXT, "COMMAREA", Kind.AREA, "LENGTH", Kind.NUMBER,
                    "CHANNEL", Kind.TEXT, "SYNCONRETURN", Kind.FLAG)),
            Map.entry("XCTL", Map.of("PROGRAM", Kind.TEXT, "COMMAREA", Kind.AREA, "LENGTH", Kind.NUMBER,
                    "CHANNEL", Kind.TEXT)),
            Map.entry("RETURN", Map.of("TRANSID", Kind.TEXT, "COMMAREA", Kind.AREA, "LENGTH", Kind.NUMBER,
                    "IMMEDIATE", Kind.FLAG)),
            Map.entry("HANDLE ABEND", Map.of("PROGRAM", Kind.TEXT)),
            Map.entry("SUSPEND", Map.of()),
            // mapを使わない形 (暫定判断 P-207)。出力先が端末1台で、送った画面はすぐ見えるので、
            // WAIT、INVITE、LAST、DEFRESP、TERMINALは何も変えない
            Map.entry("SEND", Map.ofEntries(Map.entry("FROM", Kind.AREA), Map.entry("LENGTH", Kind.NUMBER),
                    Map.entry("FLENGTH", Kind.NUMBER), Map.entry("CTLCHAR", Kind.CHARACTER),
                    Map.entry("ERASE", Kind.FLAG), Map.entry("DEFAULT", Kind.FLAG), Map.entry("WAIT", Kind.FLAG),
                    Map.entry("INVITE", Kind.FLAG), Map.entry("LAST", Kind.FLAG), Map.entry("DEFRESP", Kind.FLAG),
                    Map.entry("TERMINAL", Kind.FLAG))),
            Map.entry("RECEIVE", Map.ofEntries(Map.entry("INTO", Kind.AREA), Map.entry("SET", Kind.POINTER),
                    Map.entry("LENGTH", Kind.NUMBER_AREA), Map.entry("FLENGTH", Kind.NUMBER_AREA),
                    Map.entry("MAXLENGTH", Kind.NUMBER), Map.entry("MAXFLENGTH", Kind.NUMBER),
                    Map.entry("NOTRUNCATE", Kind.FLAG), Map.entry("ASIS", Kind.FLAG),
                    Map.entry("BUFFER", Kind.FLAG), Map.entry("TERMINAL", Kind.FLAG))),
            Map.entry("INQUIRE PROGRAM", Map.of("PROGRAM", Kind.TEXT)),
            // INTOとFROMだけの形はCicsBlockParserが読む
            Map.entry("GET CONTAINER", Map.of("CONTAINER", Kind.TEXT, "CHANNEL", Kind.TEXT, "SET", Kind.POINTER,
                    "FLENGTH", Kind.NUMBER_AREA, "NODATA", Kind.FLAG)),
            Map.entry("PUT CONTAINER", Map.of("CONTAINER", Kind.TEXT, "CHANNEL", Kind.TEXT, "FROM", Kind.AREA,
                    "FLENGTH", Kind.NUMBER, "APPEND", Kind.FLAG)),
            Map.entry("DELETE CONTAINER", Map.of("CONTAINER", Kind.TEXT, "CHANNEL", Kind.TEXT)),
            Map.entry("MOVE CONTAINER", Map.of("CONTAINER", Kind.TEXT, "AS", Kind.TEXT, "CHANNEL", Kind.TEXT,
                    "TOCHANNEL", Kind.TEXT)),
            Map.entry("STARTBROWSE CONTAINER", Map.of("CONTAINER", Kind.FLAG, "CHANNEL", Kind.TEXT,
                    "BROWSETOKEN", Kind.NUMBER_AREA)),
            Map.entry("GETNEXT CONTAINER", Map.of("CONTAINER", Kind.TEXT_AREA, "BROWSETOKEN", Kind.NUMBER)),
            Map.entry("ENDBROWSE CONTAINER", Map.of("CONTAINER", Kind.FLAG, "BROWSETOKEN", Kind.NUMBER)),
            Map.entry("DEFINE COUNTER", Map.of("COUNTER", Kind.TEXT, "POOL", Kind.TEXT, "VALUE", Kind.NUMBER,
                    "MINIMUM", Kind.NUMBER, "MAXIMUM", Kind.NUMBER)),
            Map.entry("DELETE COUNTER", Map.of("COUNTER", Kind.TEXT, "POOL", Kind.TEXT)),
            Map.entry("REWIND COUNTER", Map.of("COUNTER", Kind.TEXT, "POOL", Kind.TEXT)),
            Map.entry("UPDATE COUNTER", Map.of("COUNTER", Kind.TEXT, "POOL", Kind.TEXT, "VALUE", Kind.NUMBER,
                    "COMPAREMIN", Kind.NUMBER, "COMPAREMAX", Kind.NUMBER)),
            Map.entry("QUERY COUNTER", Map.of("COUNTER", Kind.TEXT, "POOL", Kind.TEXT, "VALUE", Kind.NUMBER_AREA,
                    "MINIMUM", Kind.NUMBER_AREA, "MAXIMUM", Kind.NUMBER_AREA)),
            Map.entry("GET COUNTER", Map.of("COUNTER", Kind.TEXT, "POOL", Kind.TEXT, "VALUE", Kind.NUMBER_AREA,
                    "INCREMENT", Kind.NUMBER, "WRAP", Kind.FLAG)));

    /** 命令ごとに、書かなければならないoption。 */
    private static final Map<String, Set<String>> REQUIRED = Map.ofEntries(
            Map.entry("LINK", Set.of("PROGRAM")), Map.entry("SEND", Set.of("FROM")),
            Map.entry("XCTL", Set.of("PROGRAM")), Map.entry("HANDLE ABEND", Set.of("PROGRAM")),
            Map.entry("GET CONTAINER", Set.of("FLENGTH")), Map.entry("PUT CONTAINER", Set.of("FROM")),
            Map.entry("MOVE CONTAINER", Set.of("AS")), Map.entry("STARTBROWSE CONTAINER", Set.of("BROWSETOKEN")),
            Map.entry("GETNEXT CONTAINER", Set.of("BROWSETOKEN")), Map.entry("ENDBROWSE CONTAINER", Set.of("BROWSETOKEN")),
            Map.entry("UPDATE COUNTER", Set.of("VALUE")), Map.entry("GET COUNTER", Set.of("VALUE")));

    /** データ名を解決する前のoption。{@code literal}と{@code data}は高々1つ。 */
    record Option(String name, Kind kind, String literal, String data) {
    }

    record Parsed(String command, java.util.List<Option> options, String response, String response2,
                  boolean noHandle) {
    }

    private CicsExtendedParser() {
    }

    /** ここで扱う命令なら読む。ほかの命令はnull。 */
    static Parsed parse(String source) {
        Matcher block = BLOCK.matcher(source);
        if (!block.matches()) {
            return null;
        }
        String text = block.group(1);
        Map<String, String[]> written = options(text);
        if (written == null) {
            return null;
        }
        String verb = written.keySet().iterator().next();
        String[] first = written.get(verb);
        String command = switch (verb) {
            // CICSBlockParserが読まない、CHANNELとデータ名の形だけを受ける
            case "LINK", "XCTL", "RETURN" -> written.containsKey("CHANNEL") && !verb.equals("RETURN")
                    || isData(written.get("LENGTH")) || verb.equals("RETURN") && isData(written.get("TRANSID"))
                    ? verb : null;
            case "HANDLE" -> written.containsKey("ABEND") && written.containsKey("PROGRAM") ? "HANDLE ABEND" : null;
            case "SUSPEND" -> verb;
            // MAP、TEXT、CONTROLはCicsBlockParserが読む。ほかの宛先とSTRFIELDはoptionの名前で断る
            case "SEND" -> written.containsKey("MAP") || written.containsKey("TEXT")
                    || written.containsKey("CONTROL") ? null : verb;
            case "RECEIVE" -> written.containsKey("MAP") ? null : verb;
            case "INQUIRE" -> written.containsKey("PROGRAM") ? "INQUIRE PROGRAM" : null;
            case "DELETE", "MOVE", "STARTBROWSE", "GETNEXT", "ENDBROWSE", "DEFINE", "REWIND", "UPDATE", "QUERY",
                 "GET" -> written.containsKey("DCOUNTER") ? verb + " DCOUNTER"
                    : written.containsKey("COUNTER") ? verb + " COUNTER"
                    : written.containsKey("CONTAINER") && (!verb.equals("GET") || written.containsKey("SET")
                            || written.containsKey("NODATA")) ? verb + " CONTAINER" : null;
            case "PUT" -> written.containsKey("CONTAINER") && written.containsKey("APPEND")
                    ? "PUT CONTAINER" : null;
            default -> null;
        };
        if (command == null || first[0] != null || first[1] != null || first[2] != null) {
            return null;
        }
        boolean wide = command.endsWith("DCOUNTER");
        String known = wide ? command.replace("DCOUNTER", "COUNTER") : command;
        Map<String, Kind> allowed = COMMANDS.get(known);
        if (allowed == null) {
            throw new IllegalArgumentException("unsupported EXEC CICS command: " + command);
        }
        written.remove(verb);
        written.remove("ABEND");
        String response = receiver(written.remove("RESP"), "RESP");
        String response2 = receiver(written.remove("RESP2"), "RESP2");
        if (response2 != null && response == null) {
            throw new IllegalArgumentException("RESP2 requires RESP");
        }
        boolean noHandle = written.remove("NOHANDLE") != null;
        java.util.List<Option> options = new java.util.ArrayList<>();
        written.forEach((name, value) -> options.add(option(command,
                allowed.get(wide && name.equals("DCOUNTER") ? "COUNTER" : name), name, value)));
        for (String required : REQUIRED.getOrDefault(known, Set.of())) {
            if (!written.containsKey(required)) {
                throw new IllegalArgumentException(command + " requires " + required);
            }
        }
        if (command.equals("GET CONTAINER") && written.containsKey("SET") && written.containsKey("NODATA")) {
            throw new IllegalArgumentException("GET CONTAINER accepts one of INTO, SET and NODATA");
        }
        if (written.containsKey("CHANNEL") && written.containsKey("COMMAREA")) {
            throw new IllegalArgumentException(command + " accepts either COMMAREA or CHANNEL");
        }
        boolean terminal = command.equals("SEND") || command.equals("RECEIVE");
        if (terminal) {
            exclusive(command, written, "LENGTH", "FLENGTH");
            exclusive(command, written, "MAXLENGTH", "MAXFLENGTH");
            exclusive(command, written, "INTO", "SET");
            if (written.containsKey("DEFAULT") && !written.containsKey("ERASE")) {
                throw new IllegalArgumentException("DEFAULT requires ERASE");
            }
            if (written.containsKey("BUFFER") && !written.containsKey("INTO") && !written.containsKey("SET")) {
                throw new IllegalArgumentException("RECEIVE BUFFER requires INTO or SET");
            }
        }
        if (!terminal && written.containsKey("LENGTH") && !written.containsKey("COMMAREA")) {
            throw new IllegalArgumentException("LENGTH requires COMMAREA");
        }
        if (command.equals("RETURN") && !written.containsKey("TRANSID")) {
            throw new IllegalArgumentException("RETURN COMMAREA requires TRANSID");
        }
        return new Parsed(command, java.util.List.copyOf(options), response, response2, noHandle);
    }

    private static void exclusive(String command, Map<String, String[]> written, String one, String other) {
        if (written.containsKey(one) && written.containsKey(other)) {
            throw new IllegalArgumentException(command + " accepts either " + one + " or " + other);
        }
    }

    private static boolean isData(String[] value) {
        return value != null && value[2] != null && !value[2].startsWith("LENGTH ");
    }

    private static Option option(String command, Kind kind, String name, String[] value) {
        if (kind == null) {
            throw new IllegalArgumentException("unsupported " + command + " option: " + name);
        }
        boolean quoted = value[0] != null;
        boolean number = value[1] != null;
        boolean data = value[2] != null;
        boolean valid = switch (kind) {
            case TEXT -> quoted && !value[0].isBlank() || data;
            case CHARACTER -> quoted && value[0].length() == 1 || data;
            case NUMBER -> number || data;
            case TEXT_AREA, NUMBER_AREA, AREA, POINTER -> data;
            case FLAG -> !quoted && !number && !data;
        };
        if (!valid) {
            throw new IllegalArgumentException(command + " " + name + (switch (kind) {
                case TEXT -> " requires a name or a data name";
                case NUMBER -> " requires a number or a data name";
                case CHARACTER -> " requires one character or a data name";
                case FLAG -> " does not take a value";
                default -> " requires a data name";
            }));
        }
        return new Option(name, kind, quoted ? value[0] : value[1], value[2]);
    }

    private static String receiver(String[] value, String name) {
        if (value == null) {
            return null;
        }
        if (value[2] == null) {
            throw new IllegalArgumentException(name + " requires a data name");
        }
        return value[2];
    }

    /** optionの並び。値は{引用符つき、数、データ名}。形が合わなければnull。 */
    private static Map<String, String[]> options(String text) {
        Map<String, String[]> out = new LinkedHashMap<>();
        Matcher option = OPTION.matcher(text);
        int position = 0;
        while (!text.substring(position).isBlank()) {
            option.region(position, text.length());
            if (!option.lookingAt()) {
                return null;
            }
            String quoted = option.group(2) != null ? option.group(2) : option.group(3);
            String data = option.group(5);
            if (out.put(option.group(1).toUpperCase(Locale.ROOT), new String[] {quoted, option.group(4),
                    data == null ? null : data.toUpperCase(Locale.ROOT)}) != null) {
                return null;
            }
            position = option.end();
        }
        return out.isEmpty() ? null : out;
    }
}
