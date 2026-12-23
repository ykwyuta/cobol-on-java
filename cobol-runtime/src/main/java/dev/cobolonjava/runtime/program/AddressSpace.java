package dev.cobolonjava.runtime.program;

import dev.cobolonjava.runtime.storage.Storage;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.WeakHashMap;

/**
 * POINTER の値と記憶域の位置の対応 (設計 85 §6、暫定判断 P-150)。
 *
 * <p>この処理系は記憶域をホストの番地に置かないので、実行単位の中に 31 bit の番地の空間を 1 つ作り、番地を
 * 尋ねられた記憶域へ、その大きさの<b>連続した範囲</b>を割り当てる。同じ記憶域の中の位置の差は番地の差に
 * なるので、{@code SET ptr UP BY n} や {@code POINTERADD} は番地の足し算で正しい位置を指す。0 は NULL。
 * 割り当てる値そのものはホストの番地と一致せず、別の実行単位へ渡した POINTER は意味を持たない。
 *
 * <p>実行単位は特殊レジスタの置き場 ({@link ProgramContext#registers()}) で見分ける。置き場は文脈の写しの間で
 * 分け合われ、実行単位が終われば対応も一緒に捨てられる。
 */
public final class AddressSpace {

    /** 割り当ての始まりと境界。0 (NULL) や小さな値と重ならないようにする。 */
    private static final int FIRST = 0x0001_0000;
    private static final int STEP = 16;

    private static final Map<Storage, AddressSpace> BY_RUN_UNIT =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** 番地が指す位置。 */
    public record Location(Storage storage, int offset) {
    }

    private final Map<Storage, Integer> bases = new IdentityHashMap<>();
    private final TreeMap<Integer, Storage> ranges = new TreeMap<>();
    private final java.util.Set<Storage> allocations =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<Storage, Boolean> released = new WeakHashMap<>();
    private long next = FIRST;

    private AddressSpace() {
    }

    /** 文脈の実行単位の対応。 */
    public static AddressSpace of(ProgramContext context) {
        return BY_RUN_UNIT.computeIfAbsent(context.registers(), ignored -> new AddressSpace());
    }

    /** 記憶域の位置の番地。同じ位置には同じ番地を返す。 */
    public synchronized int addressOf(Storage storage, int offset) {
        if (isReleased(storage)) {
            throw new dev.cobolonjava.runtime.abend.Abend(
                    dev.cobolonjava.runtime.abend.AbendCode.S0C4, "storage has been freed");
        }
        Integer base = bases.get(storage);
        if (base == null) {
            base = reserve(span(storage));
            bases.put(storage, base);
            ranges.put(base, storage);
        }
        return base + offset;
    }

    /** 端の次の位置も指せるよう、隣の範囲との間を必ず空ける。 */
    private static long span(Storage storage) {
        return ((long) storage.size() + 2 * STEP - 1) / STEP * STEP;
    }

    private int reserve(long span) {
        if (next + span <= FIRST_ENTRY) {
            int base = (int) next;
            next += span;
            return base;
        }
        // 上の端まで使ったら、解放された隙間を頭から探す
        long base = FIRST;
        for (Map.Entry<Integer, Storage> range : ranges.entrySet()) {
            if (range.getKey() - base >= span) {
                return (int) base;
            }
            base = range.getKey() + span(range.getValue());
        }
        if (FIRST_ENTRY - base >= span) {
            return (int) base;
        }
        throw new IllegalStateException("the address space of one run unit is exhausted");
    }

    /** 番地が指す位置。割り当てた範囲 (端の次の位置まで) に入らなければ null。 */
    public synchronized Location locate(int address) {
        Map.Entry<Integer, Storage> range = ranges.floorEntry(address);
        if (range == null || address - range.getKey() > range.getValue().size()) {
            return null;
        }
        return new Location(range.getValue(), address - range.getKey());
    }

    synchronized void allocated(Storage storage) {
        allocations.add(storage);
    }

    synchronized boolean free(int address) {
        Location location = locate(address);
        if (location == null || location.offset() != 0 || !allocations.remove(location.storage())) {
            return false;
        }
        Storage storage = location.storage();
        released.put(storage, Boolean.TRUE);
        ranges.remove(bases.remove(storage));
        return true;
    }

    synchronized boolean isReleased(Storage storage) {
        return released.containsKey(storage);
    }

    /**
     * 入口の番号の始まり。データの番地 ({@link #FIRST} から上へ伸びる) と重ならないよう、
     * 31 bit の番地の上の端に置く。重なると、データを指す POINTER を手続きポインタへ
     * 写して呼んだときに、たまたま当たった入口が動いてしまう。
     */
    private static final int FIRST_ENTRY = 0x7F00_0000;

    private final List<String> entries = new ArrayList<>();

    /** 入口の名前に番号を振る。同じ名前には同じ番号を返す ({@code SET ... TO ENTRY})。 */
    public synchronized int entryOf(String name) {
        String key = name.toUpperCase(java.util.Locale.ROOT);
        int index = entries.indexOf(key);
        if (index < 0) {
            index = entries.size();
            entries.add(key);
        }
        return FIRST_ENTRY + index * STEP;
    }

    /** 番号が指す入口の名前。この実行単位で振った番号でなければ {@code null}。 */
    public synchronized String entryNamed(int number) {
        long index = ((long) number - FIRST_ENTRY) / STEP;
        if (number < FIRST_ENTRY || ((long) number - FIRST_ENTRY) % STEP != 0
                || index >= entries.size()) {
            return null;
        }
        return entries.get((int) index);
    }
}
