package dev.cobolonjava.cics;

import dev.cobolonjava.runtime.interop.ProgramId;
import dev.cobolonjava.runtime.program.ProgramContext;
import dev.cobolonjava.runtime.storage.DataView;
import java.math.BigInteger;
import java.util.Deque;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * optionの名前と値の並びで受ける命令 (設計 82 §9、暫定判断 P-201)。
 *
 * <p>{@code LINK} / {@code XCTL}の{@code CHANNEL}、{@code RETURN}のデータ名のTRANSID / LENGTH、
 * {@code HANDLE ABEND PROGRAM}、{@code SUSPEND}、{@code INQUIRE PROGRAM}、containerの
 * DELETE / MOVE / browse、counter、mapを使わない{@code SEND} / {@code RECEIVE}を扱う。function codeはCICS TS 5.5の
 * 「Function codes of EXEC CICS commands」の表による。
 */
public final class CicsExtendedCommands {

    private static final int INVREQ = CicsResponseCode.INVREQ;
    static final int TOKENERR = 112;
    static final int END = 83;
    private static final BigInteger COUNTER_TOP = BigInteger.valueOf(Integer.MAX_VALUE);
    private static final BigInteger DCOUNTER_TOP = BigInteger.TWO.pow(64).subtract(BigInteger.TWO);

    private CicsExtendedCommands() {
    }

    /** 1つの命令のoption。値はデータ域、定数、または無し。 */
    record Options(ProgramContext context, String[] names, String[] literals, DataView[] areas) {

        private int find(String name) {
            for (int i = 0; i < names.length; i++) {
                if (names[i].equals(name)) {
                    return i;
                }
            }
            return -1;
        }

        boolean has(String name) {
            return find(name) >= 0;
        }

        DataView area(String name) {
            int i = find(name);
            return i < 0 ? null : areas[i];
        }

        String text(String name) {
            int i = find(name);
            if (i < 0) {
                return null;
            }
            return (areas[i] != null ? context.codePage().decode(areas[i].toByteArray()) : literals[i])
                    .stripTrailing();
        }

        /** 定数かデータ域の byte。 */
        byte[] bytes(String name) {
            int i = find(name);
            return areas[i] != null ? areas[i].toByteArray() : context.codePage().encode(literals[i]);
        }

        /** 2進のデータ域か整数の定数。書かれていなければnull。 */
        BigInteger number(String name) {
            int i = find(name);
            if (i < 0) {
                return null;
            }
            return areas[i] != null ? new BigInteger(areas[i].toByteArray()) : new BigInteger(literals[i]);
        }

        /** 符号の無い2進として読む (DCOUNTER)。 */
        BigInteger unsigned(String name) {
            int i = find(name);
            return i >= 0 && areas[i] != null ? new BigInteger(1, areas[i].toByteArray()) : number(name);
        }

        void store(String name, BigInteger value) {
            DataView area = area(name);
            if (area == null) {
                return;
            }
            byte[] bytes = new byte[area.length()];
            byte[] digits = value.toByteArray();
            for (int i = 0; i < bytes.length && i < digits.length; i++) {
                bytes[bytes.length - 1 - i] = digits[digits.length - 1 - i];
            }
            area.setBytes(bytes);
        }

        /** {@code COMMAREA}の域。{@code LENGTH}のデータ名があれば、その長さにする。 */
        DataView commarea(String command) {
            DataView area = area("COMMAREA");
            BigInteger length = number("LENGTH");
            if (area == null || length == null) {
                return area;
            }
            if (length.signum() < 0 || length.compareTo(BigInteger.valueOf(area.length())) > 0) {
                // 域の外を渡すことになる長さは、実機では記憶域の内容しだいになる。推測せず断る
                throw new CicsTaskStateException(command + " LENGTH " + length
                        + " does not fit the COMMAREA of " + area.length() + " bytes");
            }
            return area.subView(0, length.intValue());
        }
    }

    /** 命令を実行し、段落へ移るならその番号を返す。生成コードが呼ぶ。 */
    public static int execute(ProgramContext context, String command, String[] names, String[] literals,
            DataView[] areas, boolean suppressDefaultHandling) {
        Options options = new Options(Objects.requireNonNull(context, "context"), names, literals, areas);
        CicsExecution execution = CicsRuntimeOps.execution(context);
        boolean suppress = suppressDefaultHandling;
        String channel = options.has("CHANNEL")
                ? CicsRuntimeOps.containerName(context, options.text("CHANNEL"), null, "CHANNEL") : null;
        switch (command) {
            case "LINK", "XCTL" -> {
                String program = CicsRuntimeOps.dynamicProgram(context,
                        context.codePage().encode(options.text("PROGRAM")), command);
                execution.nextChannel(channel);
                DataView commarea = options.commarea(command);
                return command.equals("LINK")
                        ? CicsRuntimeOps.linkCondition(context, program, commarea, suppress)
                        : CicsRuntimeOps.xctlCondition(context, program, commarea, suppress);
            }
            case "RETURN" -> {
                return CicsRuntimeOps.returnTaskCondition(context, options.text("TRANSID"),
                        options.commarea(command), options.has("IMMEDIATE"), suppress);
            }
            case "HANDLE ABEND" -> {
                execution.handleAbendProgram(ProgramId.of(options.text("PROGRAM")).value());
                return normal(context, 0x0E0E, command);
            }
            case "SEND" -> {
                return CicsTerminalCommands.send(options, execution, suppress);
            }
            case "RECEIVE" -> {
                return CicsTerminalCommands.receive(options, execution, suppress);
            }
            case "SUSPEND" -> {
                Thread.yield();
                return normal(context, 0x1208, command);
            }
            case "INQUIRE PROGRAM" -> {
                boolean found = execution.programExists(ProgramId.of(options.text("PROGRAM")).value());
                return CicsRuntimeOps.complete(context, 0x4E02,
                        found ? CicsResponseCode.NORMAL : CicsResponseCode.PGMIDERR, 0, suppress, command);
            }
            default -> {
                return command.endsWith("COUNTER") ? counter(options, execution, command, suppress)
                        : container(options, execution, command, channel, suppress);
            }
        }
    }

    private static int normal(ProgramContext context, int function, String command) {
        return CicsRuntimeOps.complete(context, function, CicsResponseCode.NORMAL, 0, true, command);
    }

    private static int container(Options options, CicsExecution execution, String command, String channel,
            boolean suppress) {
        ProgramContext context = options.context();
        int function = switch (command) {
            case "GET CONTAINER" -> 0x3414;
            case "PUT CONTAINER" -> 0x3416;
            case "DELETE CONTAINER" -> 0x3412;
            case "MOVE CONTAINER" -> 0x3440;
            case "STARTBROWSE CONTAINER" -> 0x9626;
            case "GETNEXT CONTAINER" -> 0x9628;
            case "ENDBROWSE CONTAINER" -> 0x962A;
            default -> throw new CicsTaskStateException("unknown CICS command: " + command);
        };
        int response = CicsResponseCode.NORMAL;
        int response2 = 0;
        if (command.equals("GETNEXT CONTAINER") || command.equals("ENDBROWSE CONTAINER")) {
            int token = options.number("BROWSETOKEN").intValue();
            Optional<Deque<String>> browse = execution.containerBrowse(token);
            if (browse.isEmpty()) {
                response = TOKENERR;
                response2 = 3;
            } else if (command.equals("ENDBROWSE CONTAINER")) {
                execution.closeContainerBrowse(token);
            } else if (browse.orElseThrow().isEmpty()) {
                response = END;
                response2 = 2;
            } else {
                DataView area = options.area("CONTAINER");
                String name = browse.orElseThrow().pop();
                area.setBytes(context.codePage().encode(String.format("%-" + area.length() + "s", name)));
            }
            return CicsRuntimeOps.complete(context, function, response, response2, suppress, command);
        }
        if (command.equals("PUT CONTAINER")) {
            return append(options, execution, channel, function, suppress);
        }
        if (command.equals("GET CONTAINER") && options.area("FLENGTH").length() != Integer.BYTES) {
            throw new CicsTaskStateException("GET CONTAINER FLENGTH must be a fullword data area");
        }
        if (channel == null && !execution.hasCurrentChannel() && !command.equals("GET CONTAINER")) {
            return CicsRuntimeOps.complete(context, function, INVREQ, 4, suppress, command);
        }
        Optional<Map<String, byte[]>> found = execution.channel(channel, false);
        if (found.isEmpty()) {
            return CicsRuntimeOps.complete(context, function, CicsResponseCode.CHANNELERR, 2, suppress, command);
        }
        Map<String, byte[]> containers = found.orElseThrow();
        if (command.equals("STARTBROWSE CONTAINER")) {
            options.store("BROWSETOKEN", BigInteger.valueOf(execution.openContainerBrowse(containers.keySet())));
            return CicsRuntimeOps.complete(context, function, response, response2, suppress, command);
        }
        String name = CicsRuntimeOps.containerName(context, options.text("CONTAINER"), null, "CONTAINER");
        if (command.equals("GET CONTAINER")) {
            byte[] held;
            synchronized (execution) {
                held = containers.get(name);
            }
            if (held == null) {
                return CicsRuntimeOps.complete(context, function, CicsResponseCode.CONTAINERERR, 10, suppress,
                        command);
            }
            if (options.has("SET")) {
                CicsRuntimeOps.setPointer(context, options.area("SET"), held, command);
            }
            // NODATA は長さだけを返す
            options.store("FLENGTH", BigInteger.valueOf(held.length));
            return CicsRuntimeOps.complete(context, function, response, response2, suppress, command);
        }
        byte[] data = containers.remove(name);
        if (data == null) {
            response = CicsResponseCode.CONTAINERERR;
            response2 = 10;
        } else if (command.equals("MOVE CONTAINER")) {
            String as = CicsRuntimeOps.containerName(context, options.text("AS"), null, "AS");
            String to = options.has("TOCHANNEL")
                    ? CicsRuntimeOps.containerName(context, options.text("TOCHANNEL"), null, "TOCHANNEL") : channel;
            execution.channel(to, true).orElseThrow().put(as, data);
        }
        return CicsRuntimeOps.complete(context, function, response, response2, suppress, command);
    }

    /** PUT CONTAINER APPEND。containerがあれば後ろに足し、無ければ作る。 */
    private static int append(Options options, CicsExecution execution, String channel, int function,
            boolean suppress) {
        ProgramContext context = options.context();
        String name = CicsRuntimeOps.containerName(context, options.text("CONTAINER"), null, "CONTAINER");
        DataView area = options.area("FROM");
        BigInteger length = options.number("FLENGTH");
        if (length != null
                && (length.signum() < 0 || length.compareTo(BigInteger.valueOf(area.length())) > 0)) {
            throw new CicsTaskStateException("PUT CONTAINER FLENGTH " + length + " does not fit the FROM area of "
                    + area.length() + " bytes");
        }
        byte[] data = (length == null ? area : area.subView(0, length.intValue())).toByteArray();
        Map<String, byte[]> containers = execution.channel(channel, true).orElseThrow();
        synchronized (execution) {
            containers.merge(name, data, (held, added) -> {
                byte[] joined = java.util.Arrays.copyOf(held, held.length + added.length);
                System.arraycopy(added, 0, joined, held.length, added.length);
                return joined;
            });
        }
        return CicsRuntimeOps.complete(context, function, CicsResponseCode.NORMAL, 0, suppress, "PUT CONTAINER");
    }

    private static int counter(Options options, CicsExecution execution, String command, boolean suppress) {
        boolean wide = command.endsWith("DCOUNTER");
        String verb = command.substring(0, command.indexOf(' '));
        String name = options.text(wide ? "DCOUNTER" : "COUNTER");
        String pool = options.has("POOL") ? options.text("POOL") : "";
        CicsCounters counters = execution.environment().counters();
        int function = (wide ? 0x2010 : 0x2000) + switch (verb) {
            case "DEFINE" -> 0x04;
            case "GET" -> 0x06;
            case "UPDATE" -> 0x08;
            case "DELETE" -> 0x0A;
            case "REWIND" -> 0x0C;
            default -> 0x0E;
        };
        int response;
        switch (verb) {
            case "DEFINE" -> {
                BigInteger least = or(value(options, "MINIMUM", wide), BigInteger.ZERO);
                BigInteger most = or(value(options, "MAXIMUM", wide), wide ? DCOUNTER_TOP : COUNTER_TOP);
                response = counters.define(pool, name, new CicsCounters.Counter(
                        or(value(options, "VALUE", wide), least), least, most));
            }
            case "DELETE" -> response = counters.delete(pool, name);
            case "REWIND" -> response = counters.rewind(pool, name);
            case "UPDATE" -> response = counters.update(pool, name, value(options, "VALUE", wide),
                    value(options, "COMPAREMIN", wide), value(options, "COMPAREMAX", wide));
            case "GET" -> {
                BigInteger[] out = new BigInteger[1];
                response = counters.get(pool, name, or(value(options, "INCREMENT", wide), BigInteger.ONE),
                        options.has("WRAP"), out);
                if (out[0] != null) {
                    options.store("VALUE", out[0]);
                }
            }
            default -> {
                Optional<CicsCounters.Counter> found = counters.query(pool, name);
                found.ifPresent(counter -> {
                    options.store("VALUE", counter.value());
                    options.store("MINIMUM", counter.minimum());
                    options.store("MAXIMUM", counter.maximum());
                });
                response = found.isPresent() ? CicsResponseCode.NORMAL : CicsResponseCode.NOTFND;
            }
        }
        return CicsRuntimeOps.complete(options.context(), function, response, 0, suppress, command);
    }

    private static BigInteger value(Options options, String name, boolean wide) {
        return wide ? options.unsigned(name) : options.number(name);
    }

    private static BigInteger or(BigInteger value, BigInteger otherwise) {
        return value == null ? otherwise : value;
    }
}
