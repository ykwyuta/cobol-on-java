package dev.cobolonjava.cics;

import dev.cobolonjava.cics.bms.BmsAid;
import dev.cobolonjava.cics.bms.BmsScreenSnapshot;
import dev.cobolonjava.cics.bms.BmsTerminalInput;
import dev.cobolonjava.cics.bms.Terminal3270Stream;
import dev.cobolonjava.runtime.codepage.CodePage;
import dev.cobolonjava.runtime.program.ProgramContext;
import dev.cobolonjava.runtime.storage.DataView;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Optional;
import java.util.Set;

/**
 * map を使わない SEND / RECEIVE (設計 79 §8.6、暫定判断 P-207)。
 *
 * <p>3270 の論理装置の形だけを持つ。データはプログラムが書いた 3270 のデータストリームである。
 */
final class CicsTerminalCommands {

    private static final int RECEIVE_FUNCTION = 0x0402;
    private static final int SEND_FUNCTION = 0x0404;
    /** 書かなかった CTLCHAR は X'C3': MDT を落とし、keyboard を戻す。 */
    private static final int DEFAULT_CONTROL = 0xC3;
    /** データを送らない key。 */
    private static final Set<BmsAid> SHORT_READ = Set.of(
            BmsAid.CLEAR, BmsAid.CLEAR_PARTITION, BmsAid.PA1, BmsAid.PA2, BmsAid.PA3);

    private CicsTerminalCommands() {
    }

    static int send(CicsExtendedCommands.Options options, CicsExecution execution, boolean suppress) {
        ProgramContext context = options.context();
        DataView from = options.area("FROM");
        BigInteger length = length(options, "LENGTH", "FLENGTH");
        if (length != null && length.compareTo(BigInteger.valueOf(from.length())) > 0) {
            // 域の外を送ることになる長さは、実機では記憶域の内容しだいになる。推測せず断る
            throw new CicsTaskStateException("SEND LENGTH " + length + " does not fit the FROM area of "
                    + from.length() + " bytes");
        }
        byte[] data = (length == null ? from : from.subView(0, Math.max(0, length.intValue()))).toByteArray();
        int control = DEFAULT_CONTROL;
        if (options.has("CTLCHAR")) {
            byte[] value = options.bytes("CTLCHAR");
            if (value.length != 1) {
                throw new CicsTaskStateException("SEND CTLCHAR must be 1 byte");
            }
            control = value[0] & 0xFF;
        }
        try {
            Terminal3270Stream screen = options.has("ERASE") ? Terminal3270Stream.empty(context.codePage())
                    : current(execution, context.codePage());
            screen.write(control, data);
            execution.showScreen(new CicsTerminalScreen.MapScreen(screen.snapshot()));
        } catch (IllegalArgumentException invalid) {
            throw new CicsTaskStateException("SEND: " + invalid.getMessage());
        }
        return CicsRuntimeOps.complete(context, SEND_FUNCTION, CicsResponseCode.NORMAL, 0, suppress, "SEND");
    }

    /** いま端末に出ている画面。この task が何も送っていなければ、前の task の画面に利用者の入力を入れたもの。 */
    private static Terminal3270Stream current(CicsExecution execution, CodePage codePage) {
        Optional<CicsTerminalScreen> shown = execution.terminalScreen();
        if (shown.isPresent()) {
            return Terminal3270Stream.of(shown.orElseThrow().conversational(), codePage);
        }
        Optional<BmsTerminalInput> input = execution.task().terminalInput();
        Optional<BmsScreenSnapshot> previous = execution.task().screen();
        if (previous.isEmpty() || input.filter(sent -> sent.aid() == BmsAid.CLEAR).isPresent()) {
            return Terminal3270Stream.empty(codePage);
        }
        Terminal3270Stream screen = Terminal3270Stream.of(previous.orElseThrow(), codePage);
        input.ifPresent(sent -> screen.enter(previous.orElseThrow(), sent));
        return screen;
    }

    static int receive(CicsExtendedCommands.Options options, CicsExecution execution, boolean suppress) {
        ProgramContext context = options.context();
        CodePage codePage = context.codePage();
        Optional<BmsTerminalInput> carried = execution.task().terminalInput();
        byte[] data;
        try {
            data = options.has("BUFFER") ? current(execution, codePage).buffer()
                    : execution.takeTerminalData().orElseGet(() -> read(options, execution, carried, codePage));
        } catch (IllegalArgumentException invalid) {
            throw new CicsTaskStateException("RECEIVE: " + invalid.getMessage());
        }
        DataView into = options.area("INTO");
        BigInteger limit = length(options, "MAXLENGTH", "MAXFLENGTH");
        if (limit == null && into != null) {
            BigInteger written = length(options, "LENGTH", "FLENGTH");
            limit = written == null ? BigInteger.valueOf(into.length()) : written;
        }
        int max = limit == null ? data.length : Math.max(0, limit.min(BigInteger.valueOf(Integer.MAX_VALUE)).intValue());
        if (into != null && Math.min(max, data.length) > into.length()) {
            throw new CicsTaskStateException("RECEIVE of " + Math.min(max, data.length)
                    + " bytes does not fit the INTO area of " + into.length() + " bytes");
        }
        byte[] moved = data.length > max ? Arrays.copyOf(data, max) : data;
        int response = CicsResponseCode.NORMAL;
        int reported = data.length;
        if (moved.length < data.length) {
            if (options.has("NOTRUNCATE")) {
                execution.holdTerminalData(Arrays.copyOfRange(data, max, data.length));
                reported = moved.length;
            } else {
                response = CicsResponseCode.LENGERR;
            }
        }
        if (into != null) {
            into.subView(0, moved.length).setBytes(moved);
        } else if (options.has("SET")) {
            CicsRuntimeOps.setPointer(context, options.area("SET"), moved, "RECEIVE");
        }
        options.store("LENGTH", BigInteger.valueOf(reported));
        options.store("FLENGTH", BigInteger.valueOf(reported));
        return CicsRuntimeOps.completeInput(context, RECEIVE_FUNCTION, response,
                carried.map(BmsTerminalInput::aid), suppress, "RECEIVE");
    }

    /** 要求が運んだ入力を 1 度だけ読む。 */
    private static byte[] read(CicsExtendedCommands.Options options, CicsExecution execution,
            Optional<BmsTerminalInput> carried, CodePage codePage) {
        if (execution.terminalScreen().isPresent() || !execution.claimTerminalInput()) {
            // 画面を送ったあとの RECEIVE と 2 度目の RECEIVE は、利用者がもう一度打つのを待つ
            throw new CicsTaskStateException("RECEIVE after the terminal input was read or a screen was sent;"
                    + " a conversational RECEIVE cannot wait within one task");
        }
        if (carried.filter(input -> SHORT_READ.contains(input.aid())).isPresent()) {
            return new byte[0];
        }
        Optional<BmsScreenSnapshot> previous = execution.task().screen();
        if (previous.isEmpty()) {
            if (carried.filter(input -> !input.fields().isEmpty()).isPresent()) {
                throw new CicsTaskStateException("RECEIVE requires the screen sent by the previous task");
            }
            // 会話の始まりでは、利用者が打った transaction ID が入力である
            return codePage.encode(execution.task().transactionId().value());
        }
        BmsScreenSnapshot screen = previous.orElseThrow();
        Terminal3270Stream stream = Terminal3270Stream.of(screen, codePage);
        carried.ifPresent(input -> {
            boolean uppercase = !options.has("ASIS") && execution.task().terminalId().map(terminal -> execution
                    .environment().terminals().uppercaseTranslation(terminal) == CicsCvda.UCTRAN).orElse(false);
            stream.enter(screen, uppercase ? input.uppercased() : input);
        });
        byte[] data = stream.modified();
        execution.showScreen(new CicsTerminalScreen.MapScreen(stream.snapshot()));
        return data;
    }

    private static BigInteger length(CicsExtendedCommands.Options options, String half, String full) {
        BigInteger value = options.number(half);
        return value != null ? value : options.number(full);
    }
}
