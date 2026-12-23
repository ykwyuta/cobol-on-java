package dev.cobolonjava.cics;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 名前つきの counter ({@code COUNTER} / {@code DCOUNTER})。region の task どうしで分け合う (暫定判断 P-201)。
 *
 * <p>1つのJVMの中だけで持つ。実機のcounter server のように、regionをまたいでは分け合わない。
 */
public final class CicsCounters {

    static final int SUPPRESSED = 72;

    record Counter(BigInteger value, BigInteger minimum, BigInteger maximum) {
    }

    private final Map<String, Counter> counters = new HashMap<>();

    private static String key(String pool, String name) {
        return pool + '/' + name;
    }

    synchronized int define(String pool, String name, Counter counter) {
        return counters.putIfAbsent(key(pool, name), counter) == null
                ? CicsResponseCode.NORMAL : CicsResponseCode.DUPREC;
    }

    synchronized int delete(String pool, String name) {
        return counters.remove(key(pool, name)) == null ? CicsResponseCode.NOTFND : CicsResponseCode.NORMAL;
    }

    synchronized Optional<Counter> query(String pool, String name) {
        return Optional.ofNullable(counters.get(key(pool, name)));
    }

    synchronized int rewind(String pool, String name) {
        Counter found = counters.get(key(pool, name));
        if (found == null) {
            return CicsResponseCode.NOTFND;
        }
        counters.put(key(pool, name), new Counter(found.minimum(), found.minimum(), found.maximum()));
        return CicsResponseCode.NORMAL;
    }

    /** 今の値が範囲の中なら替える。{@code null} の限りは無い。 */
    synchronized int update(String pool, String name, BigInteger value, BigInteger least, BigInteger most) {
        Counter found = counters.get(key(pool, name));
        if (found == null) {
            return CicsResponseCode.NOTFND;
        }
        if (least != null && found.value().compareTo(least) < 0
                || most != null && found.value().compareTo(most) > 0) {
            return SUPPRESSED;
        }
        counters.put(key(pool, name), new Counter(value, found.minimum(), found.maximum()));
        return CicsResponseCode.NORMAL;
    }

    /** 今の値を取り、{@code increment} だけ進める。最大を越えるなら WRAP で最小へ戻り、無ければ進めない。 */
    synchronized int get(String pool, String name, BigInteger increment, boolean wrap, BigInteger[] out) {
        Counter found = counters.get(key(pool, name));
        if (found == null) {
            return CicsResponseCode.NOTFND;
        }
        BigInteger value = found.value();
        BigInteger last = increment.subtract(BigInteger.ONE);
        if (wrap && value.add(last).compareTo(found.maximum()) > 0) {
            value = found.minimum();
        }
        if (value.add(last).compareTo(found.maximum()) > 0) {
            return SUPPRESSED;
        }
        out[0] = value;
        counters.put(key(pool, name), new Counter(value.add(increment), found.minimum(), found.maximum()));
        return CicsResponseCode.NORMAL;
    }
}
