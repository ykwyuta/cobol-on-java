package dev.cobolonjava.runtime.le;

import dev.cobolonjava.runtime.abend.Abend;
import dev.cobolonjava.runtime.abend.AbendCode;
import dev.cobolonjava.runtime.interop.JavaCallContext;
import dev.cobolonjava.runtime.storage.DataView;
import dev.cobolonjava.runtime.storage.Storage;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * 利用者の条件処理プログラム ({@code CEEHDLR} / {@code CEEHDLU}) と、条件の知らせ ({@code CEESGL}) の行き先
 * (暫定判断 P-139)。
 *
 * <p>登録は呼んだプログラムの<b>呼出し 1 回ごと</b>に持つ。戻れば消える。知らせた条件は、いちばん新しい
 * 呼出しの、いちばん新しい登録から順に見せる。形は z/OS Language Environment Programming Reference の
 * CEEHDLR / CEEHDLU / CEESGL の頁、振る舞いは Zeus (同じ権利者の処理系) の {@code vm/le/handlers.rs} と
 * 同じにした。実機とは突き合わせていない。
 *
 * <h2>届くのは CEESGL の条件だけである</h2>
 * <p>データ例外 (S0C7) のような異常終了は条件にしない。引き取っても、続けるには resume cursor を動かす
 * {@code CEEMRCR} が要り、それは持たない。
 */
final class ConditionHandlers {

    /** 条件処理プログラムが返す指図 (result_code)。 */
    private static final int RESUME = 10;
    private static final int PERCOLATE = 20;
    private static final int PERCOLATE_FRAME = 21;
    private static final int PROMOTE = 30;
    private static final int PROMOTE_FRAME = 31;
    private static final int PROMOTE_RESTART = 32;
    private static final int PROMOTE_RESTART_ALL = 33;
    private static final int FIX_UP = 60;

    /** 入れ子の知らせと、条件の付け替えを繰り返す回数の上限。終わらない処理をここで断つ。 */
    private static final int MAX_NESTING = 32;
    private static final int MAX_DISPATCHES = 10_000;

    private static final Map<Storage, ConditionHandlers> BY_RUN_UNIT =
            Collections.synchronizedMap(new WeakHashMap<>());

    private record Handler(Object frame, int entry, byte[] token) {
    }

    private record Instance(byte[] condition, byte[] qdata) {
    }

    private final Map<Object, List<Handler>> frames = new IdentityHashMap<>();
    private final Map<Integer, Instance> instances = new HashMap<>();
    private final Deque<Handler> active = new ArrayDeque<>();
    private int nextInstance;

    static ConditionHandlers of(JavaCallContext context) {
        return BY_RUN_UNIT.computeIfAbsent(context.runUnit(), ignored -> new ConditionHandlers());
    }

    /** 登録する。同じ入口が登録済みなら置き換えて {@code false} を返す。 */
    boolean register(JavaCallContext context, int entry, byte[] token) {
        List<Handler> own = own(context);
        boolean replaced = own.removeIf(handler -> handler.entry() == entry);
        own.add(new Handler(context.callers().get(0), entry, token));
        return !replaced;
    }

    /** 登録を外す。登録が無ければ {@code false}。 */
    boolean unregister(JavaCallContext context, int entry) {
        return own(context).removeIf(handler -> handler.entry() == entry);
    }

    private List<Handler> own(JavaCallContext context) {
        List<Object> callers = context.callers();
        if (callers.isEmpty()) {
            throw new IllegalStateException("a condition handler needs an active calling program");
        }
        prune(callers);
        return frames.computeIfAbsent(callers.get(0), ignored -> new ArrayList<>());
    }

    /** 戻った呼出しの登録を捨てる。 */
    private void prune(List<Object> callers) {
        java.util.Set<Object> live = Collections.newSetFromMap(new IdentityHashMap<>());
        live.addAll(callers);
        frames.keySet().removeIf(frame -> !live.contains(frame));
    }

    /**
     * 条件に q_data を付け、i_s_info を振ったトークンを返す。
     *
     * @return i_s_info がこの実行単位で振ったものでなければ {@code null}
     */
    byte[] instance(byte[] token, byte[] qdata) {
        int isi = isi(token);
        if (isi != 0 && !known(token)) {
            return null;
        }
        byte[] out = token.clone();
        if (qdata != null) {
            int number = isi != 0 ? isi : ++nextInstance;
            instances.put(number, new Instance(Arrays.copyOf(token, 8), qdata));
            ByteBuffer.wrap(out).putInt(8, number);
        }
        return out;
    }

    /** 条件に付けた q_data。無ければ {@code null}。 */
    byte[] qdata(byte[] token) {
        return known(token) ? instances.get(isi(token)).qdata() : null;
    }

    private boolean known(byte[] token) {
        Instance instance = instances.get(isi(token));
        return instance != null && Arrays.equals(instance.condition(), Arrays.copyOf(token, 8));
    }

    private static int isi(byte[] token) {
        return ByteBuffer.wrap(token).getInt(8);
    }

    /**
     * 条件を登録した順の新しいほうから見せる。
     *
     * @param feedback 渡されていれば、引き取られなかった条件をここへ返す。{@code null} なら
     *                 severity 2 以上を U4038 で打ち切る
     */
    void signal(JavaCallContext context, byte[] signaled, DataView feedback) {
        if (active.size() >= MAX_NESTING) {
            throw new IllegalStateException("LE condition nesting limit exceeded");
        }
        byte[] token = signaled;
        List<Object> callers = context.callers();
        prune(callers);
        Deque<Handler> waiting = handlers(callers);
        Object skipped = null;
        int returnCode = context.returnCode();
        try {
            for (int dispatches = 1; !waiting.isEmpty(); dispatches++) {
                if (dispatches > MAX_DISPATCHES) {
                    throw new IllegalStateException("LE condition promotion limit exceeded");
                }
                Handler handler = waiting.poll();
                if (handler.frame() == skipped || running(handler) || !registered(handler)) {
                    continue;
                }
                DataView condition = Storage.copyOf(token).whole();
                DataView result = Storage.copyOf(
                        ByteBuffer.allocate(4).putInt(PERCOLATE).array()).whole();
                DataView replacement = Storage.allocate(12).whole();
                active.push(handler);
                try {
                    context.callEntry(handler.entry(), condition,
                            Storage.copyOf(handler.token()).whole(), result, replacement);
                } finally {
                    active.pop();
                }
                int action = ByteBuffer.wrap(result.toByteArray()).getInt();
                byte[] next = replacement.toByteArray();
                switch (action) {
                    case RESUME -> {
                        requireFeedback(feedback, action);
                        feedback.setBytes(new byte[12]);
                        return;
                    }
                    case PERCOLATE -> { }
                    case PERCOLATE_FRAME -> skipped = handler.frame();
                    case PROMOTE, PROMOTE_FRAME, PROMOTE_RESTART, PROMOTE_RESTART_ALL -> {
                        requireValid(next, "promoted");
                        if (Arrays.equals(next, 0, 8, token, 0, 8)) {
                            // 同じ条件を返したら、付け替えではなく素通しである
                            continue;
                        }
                        token = next;
                        if (action == PROMOTE_FRAME) {
                            skipped = handler.frame();
                        } else if (action != PROMOTE) {
                            waiting = handlers(action == PROMOTE_RESTART
                                    ? callers.subList(position(callers, handler.frame()), callers.size())
                                    : callers);
                            skipped = null;
                        }
                    }
                    case FIX_UP -> {
                        requireFeedback(feedback, action);
                        requireValid(next, "fix-up");
                        feedback.setBytes(next);
                        return;
                    }
                    default -> throw unsupported(action);
                }
            }
        } finally {
            context.setReturnCode(returnCode);
        }
        if (feedback != null) {
            feedback.setBytes(token);
        } else if (((token[4] >> 3) & 7) >= 2) {
            throw new Abend(AbendCode.U4038, "a signaled condition was not handled");
        }
    }

    private Deque<Handler> handlers(List<Object> callers) {
        Deque<Handler> out = new ArrayDeque<>();
        for (Object frame : callers) {
            List<Handler> own = frames.getOrDefault(frame, List.of());
            for (int i = own.size() - 1; i >= 0; i--) {
                out.add(own.get(i));
            }
        }
        return out;
    }

    private static int position(List<Object> callers, Object frame) {
        for (int i = 0; i < callers.size(); i++) {
            if (callers.get(i) == frame) {
                return i;
            }
        }
        throw new IllegalStateException("the owner of the condition handler is no longer active");
    }

    private boolean running(Handler handler) {
        return active.stream().anyMatch(each -> each == handler);
    }

    private boolean registered(Handler handler) {
        return frames.getOrDefault(handler.frame(), List.of()).stream().anyMatch(each -> each == handler);
    }

    private static void requireFeedback(DataView feedback, int action) {
        if (feedback == null) {
            throw unsupported(action);
        }
    }

    private static void requireValid(byte[] token, String kind) {
        if (!LanguageEnvironmentServices.validToken(token)) {
            throw new IllegalStateException("the LE handler returned an invalid " + kind + " condition");
        }
    }

    private static IllegalStateException unsupported(int action) {
        return new IllegalStateException("LE handler result code " + action
                + " needs a resume cursor or fix-up that is not supported");
    }
}
