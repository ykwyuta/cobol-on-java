package dev.cobolonjava.cics;

import dev.cobolonjava.runtime.codepage.CodePage;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** 生成programがtaskのCicsGatewayへ到達するためのsession service。 */
public final class CicsExecution {

    private final CicsTaskContext task;
    private int commareaLength;
    private final CicsEnvironment environment;
    private CicsGateway gateway;
    private CicsEib eib;
    private CodePage eibCodePage;
    /** HANDLE ABEND exitからASSIGN ABCODEで参照する現在のabend code。 */
    private CicsAbendCode currentAbendCode;
    /** taskのrootから現在のEXEC CICS LINK levelまでのHANDLE処置。 */
    private final Deque<HandleLevel> handleLevels = new ArrayDeque<>();

    /** conditionを無視して次の文へ進むことを表す内部値。段落番号は0以上である。 */
    static final int IGNORE_CONDITION = -1;
    /** 明示的にCICS既定処置を選び、generalized ERRORへfallbackしない内部値。 */
    static final int DEFAULT_CONDITION = -2;

    /** handler段落を登録したprogram入口と、そのprogram内の段落番号。 */
    record ConditionHandler(Object owner, int target) {
    }

    /** 選んだabend exit。{@code program} があれば {@code level} でそのprogramへ、無ければ段落へ移る。 */
    record AbendExit(Object owner, int target, String program, Object level) {
    }

    /** HANDLE ABEND LABELの所有program、段落番号、有効状態。 */
    private record AbendHandler(Object owner, int target, String program, boolean active) {
        private AbendHandler deactivate() {
            return new AbendHandler(owner, target, program, false);
        }

        private AbendHandler activate() {
            return new AbendHandler(owner, target, program, true);
        }
    }

    /** PUSH HANDLEで一括退避する、現時点で対応済みのHANDLE状態。 */
    private record HandleSnapshot(
            Map<Integer, ConditionHandler> conditions, AbendHandler abend) {
    }

    /** 一つのCICS LINK levelに属する現在値とPUSH HANDLEの退避値。 */
    private static final class HandleLevel {
        /**
         * このlevelでCICSが起動したprogramの名前 (ASSIGN PROGRAM)。
         *
         * <p>COBOLのCALLで呼んだ副programはCICSから見えないので、ここを変えない。
         */
        private String programName;
        private final Map<Integer, ConditionHandler> handlers = new HashMap<>();
        private AbendHandler abendHandler;
        private final Deque<HandleSnapshot> savedHandlers = new ArrayDeque<>();
    }

    public CicsExecution(CicsTaskContext task, int commareaLength) {
        this(task, commareaLength, CicsEnvironment.unconfigured());
    }

    public CicsExecution(CicsTaskContext task, int commareaLength, CicsEnvironment environment) {
        this.task = Objects.requireNonNull(task, "task");
        if (commareaLength < 0 || commareaLength > Short.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "commareaLength must fit EIBCALEN: " + commareaLength);
        }
        this.commareaLength = commareaLength;
        this.environment = Objects.requireNonNull(environment, "environment");
        handleLevels.push(new HandleLevel());
    }

    /** regionの構成。 */
    public CicsEnvironment environment() {
        return environment;
    }

    /** このexecutionが属するtask。 */
    public CicsTaskContext task() {
        return task;
    }

    /** taskが終わっていなければならない時刻。構成されていなければ期限なし。 */
    private java.time.Instant deadline;

    /** task programがtransaction定義の期限を渡す。DELAYはこれを越える待ちを始めない。 */
    public synchronized void limitTo(java.time.Instant value) {
        deadline = Objects.requireNonNull(value, "deadline");
    }

    public synchronized Optional<java.time.Instant> deadline() {
        return Optional.ofNullable(deadline);
    }

    /** taskが端末へ最後に送った画面。LINK levelをまたいで1つである。 */
    private CicsTerminalScreen terminalScreen;

    public synchronized Optional<CicsTerminalScreen> terminalScreen() {
        return Optional.ofNullable(terminalScreen);
    }

    /** NOTRUNCATE の RECEIVE が渡しきれなかった残り。 */
    private byte[] terminalData;
    private boolean terminalInputRead;

    synchronized Optional<byte[]> takeTerminalData() {
        Optional<byte[]> held = Optional.ofNullable(terminalData);
        terminalData = null;
        return held;
    }

    synchronized void holdTerminalData(byte[] rest) {
        terminalData = rest;
    }

    /** 要求が運んだ入力を、map を使わない RECEIVE が初めて読むなら true。 */
    synchronized boolean claimTerminalInput() {
        boolean first = !terminalInputRead;
        terminalInputRead = true;
        return first;
    }

    synchronized void showScreen(CicsTerminalScreen screen) {
        terminalScreen = Objects.requireNonNull(screen, "screen");
    }

    /**
     * taskが持つchannel (設計 79 §9)。名前ごとにcontainerの名前と値を持つ。
     *
     * <p>現在のchannelは起動時に渡されたもので、名前が分からないこと (null) がある。
     */
    private final Map<String, Map<String, byte[]>> channels = new java.util.LinkedHashMap<>();
    private Map<String, byte[]> currentChannel;
    private String currentChannelName;

    /** 現在のchannelを置く。名前が分からなければ null を渡す。 */
    public synchronized void openCurrentChannel(String name, Map<String, byte[]> containers) {
        Objects.requireNonNull(containers, "containers");
        if (currentChannel != null) {
            throw new CicsTaskStateException("current channel is already open");
        }
        Map<String, byte[]> copied = new java.util.LinkedHashMap<>();
        containers.forEach((key, value) -> copied.put(key, value.clone()));
        currentChannel = copied;
        currentChannelName = name;
        taskChannel = copied;
        if (name != null) {
            channels.put(name, copied);
        }
    }

    /** taskを起こしたchannel。XCTLで現在のchannelが替わっても、応答にはこれを返す。 */
    private Map<String, byte[]> taskChannel;

    /** taskを起こしたchannelのcontainer。channelが無ければ空。 */
    public synchronized Optional<Map<String, byte[]>> currentChannelContainers() {
        if (taskChannel == null) {
            return Optional.empty();
        }
        Map<String, byte[]> copy = new java.util.LinkedHashMap<>();
        taskChannel.forEach((key, value) -> copy.put(key, value.clone()));
        return Optional.of(copy);
    }

    /**
     * 名前のchannelを返す。名前が null なら現在のchannel。
     *
     * <p>名前の分からない現在のchannelがあるのに別の名前を指されたとき、それが同じchannelかは
     * 決まらない。CHANNELERR と推測せず失敗させる。
     */
    synchronized Optional<Map<String, byte[]>> channel(String name, boolean create) {
        if (name == null) {
            if (currentChannel == null) {
                throw new CicsTaskStateException("the task has no current channel");
            }
            return Optional.of(currentChannel);
        }
        Map<String, byte[]> found = channels.get(name);
        if (found != null) {
            return Optional.of(found);
        }
        if (currentChannel != null && currentChannelName == null) {
            throw new CicsTaskStateException(
                    "channel " + name + " cannot be matched with the unnamed current channel");
        }
        if (!create) {
            return Optional.empty();
        }
        Map<String, byte[]> created = new java.util.LinkedHashMap<>();
        channels.put(name, created);
        return Optional.of(created);
    }

    /** task の業務の UOW の上の connection (STRICT の task 境界が置く。設計 85 §7.2)。 */
    private volatile java.util.Optional<CicsTaskConnection> taskConnection = java.util.Optional.empty();

    void useTaskConnection(CicsTaskConnection value) {
        taskConnection = java.util.Optional.of(Objects.requireNonNull(value, "value"));
    }

    java.util.Optional<CicsTaskConnection> taskConnection() {
        return taskConnection;
    }

    /** 同期点を待つ PROTECT の START (暫定判断 P-141)。REQID ごとに満了の時刻と渡すもの。 */
    private final Map<String, Map.Entry<java.time.Instant, CicsStartData>> protectedStarts =
            new java.util.LinkedHashMap<>();

    synchronized boolean hasProtectedStart(String requestId) {
        return protectedStarts.containsKey(requestId);
    }

    synchronized void addProtectedStart(java.time.Instant expiration, CicsStartData data) {
        protectedStarts.put(data.requestId(), Map.entry(expiration, data));
    }

    /** 同期点を待つ START を取り消す。あれば true。 */
    synchronized boolean cancelProtectedStart(String requestId) {
        return protectedStarts.remove(requestId) != null;
    }

    /** ROLLBACK で、同期点を待つ START をすべて取り消す。 */
    synchronized void discardProtectedStarts() {
        protectedStarts.clear();
    }

    /**
     * 同期点で始める START を取り出す。取り出したものは待ちから外れる。
     *
     * <p>命令の時点で登録できることは確かめてある。同期点までに状況が変わって登録できなければ失敗させる。
     */
    synchronized java.util.List<Runnable> takeProtectedStarts() {
        CicsStartPort port = environment.starts();
        java.util.List<Runnable> actions = new java.util.ArrayList<>();
        protectedStarts.values().forEach(entry -> actions.add(() -> {
            CicsStartPort.Result result = port.start(entry.getKey(), entry.getValue());
            if (result.response() != CicsResponseCode.NORMAL) {
                throw new CicsTaskStateException("protected START REQID(" + entry.getValue().requestId()
                        + ") could not be registered at the syncpoint: RESP=" + result.response());
            }
        }));
        protectedStarts.clear();
        return actions;
    }

    private int replyChannels;

    /**
     * FETCH が親に見せる子の reply channel の名前 (暫定判断 P-140)。
     *
     * <p>文書は「CICS が作り、LINK level の中で重ならない」とだけ書く。形は実機と合わせていない。task の中で重ならない。
     */
    synchronized String nextReplyChannelName() {
        String name;
        do {
            name = String.format("JVREPLY%09d", ++replyChannels);
        } while (channels.containsKey(name));
        return name;
    }

    /** 名前の channel を置く。同じ名前があれば失敗させる。 */
    synchronized void putChannel(String name, Map<String, byte[]> containers) {
        if (channels.containsKey(Objects.requireNonNull(name, "name"))) {
            throw new CicsTaskStateException("channel " + name + " already exists");
        }
        Map<String, byte[]> copied = new java.util.LinkedHashMap<>();
        containers.forEach((key, value) -> copied.put(key, value.clone()));
        channels.put(name, copied);
    }

    /**
     * 初期program、XCTL先、abend exitのprogramが、現在のLINK levelのprogramになる。
     *
     * <p>前のprogramが登録した処置は、そのprogramとともに終わる。
     */
    public synchronized void startProgram(String programName) {
        HandleLevel current = currentHandleLevel();
        current.programName = Objects.requireNonNull(programName, "programName");
        current.handlers.clear();
        current.abendHandler = null;
        current.savedHandlers.clear();
    }

    /** 現在のLINK levelを表す目印。 */
    synchronized Object currentLevel() {
        return currentHandleLevel();
    }

    /** いちばん上のLINK levelにいるか。{@code RETURN TRANSID}はそこでだけ書ける。 */
    synchronized boolean atHighestLevel() {
        return handleLevels.size() == 1;
    }

    /** EIBCALENを今動くprogramのCOMMAREAの長さにし、前の長さを返す。 */
    synchronized int enterCommarea(int length) {
        int previous = commareaLength;
        commareaLength = length;
        if (eib != null) {
            eib.setCommareaLength(length);
        }
        return previous;
    }

    synchronized boolean hasCurrentChannel() {
        return currentChannel != null;
    }

    /** programがtaskの中にあるか。 */
    boolean programExists(String program) {
        if (!(gateway instanceof DefaultCicsGateway standard)) {
            throw new CicsTaskStateException("INQUIRE PROGRAM needs the standard CICS gateway");
        }
        return standard.programExists(program);
    }

    /** 次のLINKかXCTLに書かれたCHANNELの名前。 */
    private String nextChannel;

    synchronized void nextChannel(String name) {
        nextChannel = name;
    }

    /** LINK / XCTLしたprogramの現在のchannel。CHANNELを書かなければ持たない。 */
    private void switchChannel(String name) {
        currentChannel = name == null ? null
                : channels.computeIfAbsent(name, ignored -> new java.util.LinkedHashMap<>());
        currentChannelName = name;
    }

    /** STARTBROWSE CONTAINERごとの、container の名前の残り。ENDBROWSEしたものはnull。 */
    private final java.util.List<Deque<String>> containerBrowses = new java.util.ArrayList<>();

    synchronized int openContainerBrowse(java.util.Collection<String> names) {
        containerBrowses.add(new ArrayDeque<>(new java.util.TreeSet<>(names)));
        return containerBrowses.size();
    }

    synchronized Optional<Deque<String>> containerBrowse(int token) {
        return token < 1 || token > containerBrowses.size()
                ? Optional.empty() : Optional.ofNullable(containerBrowses.get(token - 1));
    }

    synchronized void closeContainerBrowse(int token) {
        if (token >= 1 && token <= containerBrowses.size()) {
            containerBrowses.set(token - 1, null);
        }
    }

    /** 現在のLINK levelでCICSが起動したprogramの名前。起動記録が無ければ失敗する。 */
    public synchronized String currentProgram() {
        String name = currentHandleLevel().programName;
        if (name == null) {
            throw new CicsTaskStateException("no CICS program is recorded for the current LINK level");
        }
        return name;
    }

    public synchronized void bind(CicsGateway gateway) {
        Objects.requireNonNull(gateway, "gateway");
        if (this.gateway != null) {
            throw new CicsTaskStateException("CICS execution is already bound");
        }
        this.gateway = gateway;
        if (gateway instanceof DefaultCicsGateway standard) {
            standard.attach(this);
        }
    }

    public CicsCommandOutcome execute(CicsCommand command) {
        Objects.requireNonNull(command, "command");
        CicsGateway current;
        synchronized (this) {
            current = gateway;
        }
        if (current == null) {
            throw new CicsTaskStateException("CICS execution is not bound to a gateway");
        }
        boolean link = command instanceof LinkCommand;
        String channel;
        Map<String, byte[]> callerChannel;
        String callerChannelName;
        synchronized (this) {
            channel = nextChannel;
            nextChannel = null;
            callerChannel = currentChannel;
            callerChannelName = currentChannelName;
        }
        if (link) {
            synchronized (this) {
                switchChannel(channel);
                HandleLevel level = new HandleLevel();
                level.programName = ((LinkCommand) command).target().value();
                handleLevels.push(level);
            }
        }
        try {
            CicsCommandOutcome outcome =
                    Objects.requireNonNull(current.execute(command, task), "CICS command outcome");
            if (command instanceof XctlCommand && outcome.responseCode() == CicsResponseCode.NORMAL) {
                synchronized (this) {
                    switchChannel(channel);
                }
            }
            return outcome;
        } finally {
            if (link) {
                synchronized (this) {
                    handleLevels.pop();
                    currentChannel = callerChannel;
                    currentChannelName = callerChannelName;
                }
            }
        }
    }

    /** 実行時code pageで初期化した、task内で一つのEIBを返す。 */
    public synchronized CicsEib eib(CodePage codePage) {
        Objects.requireNonNull(codePage, "codePage");
        if (eib == null) {
            eib = new CicsEib(task, commareaLength, codePage);
            eibCodePage = codePage;
        } else if (!eibCodePage.name().equals(codePage.name())) {
            throw new CicsTaskStateException("CICS EIB code page changed within a task");
        }
        return eib;
    }

    /** HANDLE AIDのkeyは、condition codeと重ならない番号で同じ表に置く。PUSH / POP HANDLEで一緒に動く。 */
    private static final int AID_BASE = 0x10000;

    /** HANDLE AIDのoption 1つを登録する。targetが負なら、そのkeyでは移らない。 */
    public synchronized void handleAid(Object owner, int aid, int target) {
        currentHandleLevel().handlers.put(AID_BASE + aid,
                target < 0 ? new ConditionHandler(null, IGNORE_CONDITION) : new ConditionHandler(owner, target));
    }

    /** 端末が送ったAIDの移り先。無ければ空。 */
    synchronized Optional<ConditionHandler> aidHandler(dev.cobolonjava.cics.bms.BmsAid aid) {
        Map<Integer, ConditionHandler> handlers = currentHandleLevel().handlers;
        ConditionHandler selected = handlers.get(AID_BASE + aid.value());
        boolean any = aid == dev.cobolonjava.cics.bms.BmsAid.CLEAR || aid.name().startsWith("PA")
                || aid.name().startsWith("PF");
        if (selected == null && any) {
            selected = handlers.get(AID_BASE + CicsRuntimeOps.AID_ANYKEY);
        }
        return Optional.ofNullable(selected).filter(handler -> handler.target() != IGNORE_CONDITION);
    }

    /** 現在のCICS LINK levelへcondition handler段落を登録する。 */
    public synchronized void handleCondition(Object owner, int responseCode, int target) {
        Objects.requireNonNull(owner, "owner");
        if (responseCode == CicsResponseCode.NORMAL) {
            throw new IllegalArgumentException("NORMAL cannot have a condition handler");
        }
        if (target < 0) {
            throw new IllegalArgumentException("condition handler target must be non-negative");
        }
        currentHandleLevel().handlers.put(
                responseCode, new ConditionHandler(owner, target));
    }

    /** 指定conditionをIGNOREへ変更する。 */
    public synchronized void ignoreCondition(int responseCode) {
        if (responseCode == CicsResponseCode.NORMAL) {
            throw new IllegalArgumentException("NORMAL cannot be ignored");
        }
        currentHandleLevel().handlers.put(responseCode,
                new ConditionHandler(null, IGNORE_CONDITION));
    }

    /** 指定conditionをCICS既定処置へ戻す。 */
    public synchronized void resetCondition(int responseCode) {
        if (responseCode == CicsResponseCode.NORMAL) {
            throw new IllegalArgumentException("NORMAL cannot select default handling");
        }
        currentHandleLevel().handlers.put(responseCode,
                new ConditionHandler(null, DEFAULT_CONDITION));
    }

    /** 現在のLINK levelへCOBOL LABEL形式のabend exitを登録する。 */
    public synchronized void handleAbend(Object owner, int target) {
        Objects.requireNonNull(owner, "owner");
        if (target < 0) {
            throw new IllegalArgumentException("abend handler target must be non-negative");
        }
        currentHandleLevel().abendHandler = new AbendHandler(owner, target, null, true);
    }

    /** 現在のLINK levelへPROGRAM形式のabend exitを登録する。 */
    synchronized void handleAbendProgram(String program) {
        currentHandleLevel().abendHandler = new AbendHandler(null, -1,
                Objects.requireNonNull(program, "program"), true);
    }

    /** 現在のLINK levelで直前に登録したabend exitを無効化する。 */
    public synchronized void cancelAbendHandler() {
        HandleLevel current = currentHandleLevel();
        if (current.abendHandler != null) {
            current.abendHandler = current.abendHandler.deactivate();
        }
    }

    /** 現在のLINK levelで直前に登録したabend exitを再有効化する。 */
    public synchronized void resetAbendHandler() {
        HandleLevel current = currentHandleLevel();
        if (current.abendHandler != null) {
            current.abendHandler = current.abendHandler.activate();
        }
    }

    /** ABEND CANCEL用にtask内の全levelでabend exitを無効化する。 */
    public synchronized void cancelAllAbendHandlers() {
        for (HandleLevel level : handleLevels) {
            if (level.abendHandler != null) {
                level.abendHandler = level.abendHandler.deactivate();
            }
        }
    }

    /**
     * 現levelから上位levelへ最初の有効なabend exitを探し、再入防止のため選択時に無効化する。
     */
    synchronized Optional<AbendExit> takeAbendHandler() {
        for (HandleLevel level : handleLevels) {
            AbendHandler handler = level.abendHandler;
            if (handler != null && handler.active()) {
                level.abendHandler = handler.deactivate();
                return Optional.of(new AbendExit(handler.owner(), handler.target(), handler.program(), level));
            }
        }
        return Optional.empty();
    }

    /** abend exitへ制御を渡す前に、原因codeをtask-local状態へ記録する。 */
    synchronized void recordAbend(CicsAbendCode code) {
        currentAbendCode = Objects.requireNonNull(code, "code");
    }

    /** 現在のabend code。abendがまだ発生していなければ空である。 */
    synchronized Optional<CicsAbendCode> currentAbendCode() {
        return Optional.ofNullable(currentAbendCode);
    }

    /** 現在のLINK levelのcondition処置一式をLIFO stackへ退避し、その効果を一時停止する。 */
    public synchronized void pushHandle() {
        HandleLevel current = currentHandleLevel();
        current.savedHandlers.push(new HandleSnapshot(
                new HashMap<>(current.handlers), current.abendHandler));
        current.handlers.clear();
        current.abendHandler = null;
    }

    /** 最後のPUSH HANDLE時点のcondition処置一式を復元する。 */
    public synchronized void popHandle() {
        HandleLevel current = currentHandleLevel();
        if (current.savedHandlers.isEmpty()) {
            throw new CicsTaskStateException(
                    "POP HANDLE has no matching PUSH HANDLE in the current LINK level");
        }
        current.handlers.clear();
        HandleSnapshot restored = current.savedHandlers.pop();
        current.handlers.putAll(restored.conditions());
        current.abendHandler = restored.abend();
    }

    /**
     * 指定conditionの処置を返す。明示処置がなければgeneralized ERRORを探し、
     * どちらもなければ空（CICS既定処置）を返す。
     */
    public synchronized Optional<ConditionHandler> conditionHandler(int responseCode) {
        Map<Integer, ConditionHandler> handlers = currentHandleLevel().handlers;
        ConditionHandler exact = handlers.get(responseCode);
        return Optional.ofNullable(exact != null
                ? exact : handlers.get(CicsResponseCode.ERROR_HANDLER_KEY));
    }

    private HandleLevel currentHandleLevel() {
        HandleLevel current = handleLevels.peek();
        if (current == null) {
            throw new CicsTaskStateException("CICS condition level stack is empty");
        }
        return current;
    }
}
