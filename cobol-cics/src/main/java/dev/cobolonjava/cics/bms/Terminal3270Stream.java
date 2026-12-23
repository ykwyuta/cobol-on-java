package dev.cobolonjava.cics.bms;

import dev.cobolonjava.cics.bms.BmsModel.BasicAttribute;
import dev.cobolonjava.cics.bms.BmsModel.Color;
import dev.cobolonjava.cics.bms.BmsModel.Highlight;
import dev.cobolonjava.cics.bms.BmsModel.Position;
import dev.cobolonjava.cics.bms.BmsScreenSnapshot.FieldState;
import dev.cobolonjava.runtime.codepage.CodePage;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * map を使わない SEND / RECEIVE が読み書きする 3270 のデータストリーム (設計 79 §8.6、暫定判断 P-207)。
 *
 * <p>端末の表示 buffer を cell の並びとして持ち、{@link BmsScreenSnapshot} と行き来する。会話へ残す形と
 * 描画の形を増やさないためである。map の画面の field は、属性の cell が書き換えられないかぎり名前を保つ。
 * ストリームが作った field は {@code @} と属性の cell の番地 4 桁を名前にする。
 *
 * <p>まだ書かれていない cell は X'00' であり、空白と区別する。端末は X'00' を送らない。
 */
public final class Terminal3270Stream {

    public static final int ROWS = 24;
    public static final int COLUMNS = 80;
    private static final int SIZE = ROWS * COLUMNS;

    /** 属性を持たない画面そのもの。画面全体が 1 つの入力域である。 */
    public static final String UNFORMATTED = "@@";
    /** 最後の field が画面の終わりから先頭へ続いた部分。属性の cell を持たない。 */
    private static final String CONTINUED = "@";

    private static final int SF = 0x1D;
    private static final int SBA = 0x11;
    private static final int BLANK = 0x40;
    private static final int PROTECTED = 0x20;
    private static final int NUMERIC = 0x10;
    private static final int MDT = 0x01;
    private static final int NONE = -1;

    private final CodePage codePage;
    private final byte[] cells = new byte[SIZE];
    /** 属性 byte の下 6 bit。属性でない cell は {@link #NONE}。 */
    private final int[] attributes = new int[SIZE];
    private final Color[] colors = new Color[SIZE];
    private final Highlight[] highlights = new Highlight[SIZE];
    /** 画面にあった field。属性の cell が書き換えられれば消える。 */
    private final FieldState[] origins = new FieldState[SIZE];
    private String mapset = "";
    private String map = "";
    private List<FieldState> mapped = List.of();
    private int cursor;
    private boolean keyboardRestored;
    private boolean alarm;

    private Terminal3270Stream(CodePage codePage) {
        this.codePage = Objects.requireNonNull(codePage, "codePage");
        if ((codePage.encode(" ")[0] & 0xFF) != BLANK) {
            throw new IllegalArgumentException("a 3270 data stream requires an EBCDIC code page: " + codePage.name());
        }
        Arrays.fill(attributes, NONE);
    }

    /** 消えた画面。 */
    public static Terminal3270Stream empty(CodePage codePage) {
        return new Terminal3270Stream(codePage);
    }

    /** いまの画面を cell の並びにする。 */
    public static Terminal3270Stream of(BmsScreenSnapshot screen, CodePage codePage) {
        if (screen.rows() != ROWS || screen.columns() != COLUMNS) {
            throw new IllegalArgumentException("a 3270 data stream is supported only on a 24x80 screen");
        }
        Terminal3270Stream out = new Terminal3270Stream(codePage);
        for (FieldState field : screen.fields()) {
            int start = start(field);
            String name = field.name().orElse("");
            if (!name.equals(UNFORMATTED) && !name.equals(CONTINUED)) {
                int at = Math.floorMod(start - 1, SIZE);
                out.attributes[at] = bits(field);
                out.colors[at] = field.color().orElse(null);
                out.highlights[at] = field.highlight().orElse(null);
                out.origins[at] = field;
            }
            // map の画面は field を空白で埋めて持つ。端末の入力域では、その空白は書かれていない cell である
            String data = streamed(name) || !input(field) ? field.data() : field.data().stripTrailing();
            out.put(start, codePage.encode(data), field.length());
        }
        out.mapset = screen.mapset();
        out.map = screen.map();
        out.mapped = screen.fields();
        out.cursor = Math.max(0, screen.cursorOffset());
        out.keyboardRestored = screen.keyboardRestored();
        out.alarm = screen.alarm();
        return out;
    }

    /**
     * SEND TEXT の画面を会話へ残す形にする。利用者が打てる場所は無い。
     */
    public static BmsScreenSnapshot ofText(String text, boolean keyboardRestored, boolean alarm) {
        if (text.isEmpty()) {
            // SEND CONTROL ERASE のあとである。field も文字も無い
            return new BmsScreenSnapshot("", "", ROWS, COLUMNS, List.of(new FieldState(Optional.of(UNFORMATTED), 1,
                    new Position(ROWS, COLUMNS), SIZE, Set.of(BasicAttribute.UNPROT, BasicAttribute.NORM),
                    Optional.empty(), Optional.empty(), "\0".repeat(SIZE), false)), 0, keyboardRestored, alarm);
        }
        String data = text.length() < SIZE ? text : text.substring(0, SIZE - 1);
        return new BmsScreenSnapshot("", "", ROWS, COLUMNS, List.of(new FieldState(Optional.empty(), 1,
                new Position(ROWS, COLUMNS), SIZE - 1, Set.of(BasicAttribute.PROT, BasicAttribute.NORM),
                Optional.empty(), Optional.empty(), data, false)), 0, keyboardRestored, alarm);
    }

    /** ストリームが作った field か。map の field は、この形の名前を持たない。 */
    private static boolean streamed(String name) {
        return name.equals(UNFORMATTED) || name.equals(CONTINUED) || name.matches("@\\d{4}");
    }

    private static boolean input(FieldState field) {
        return !field.attributes().contains(BasicAttribute.PROT) && !field.attributes().contains(BasicAttribute.ASKIP);
    }

    /** データの先頭の cell。 */
    private static int start(FieldState field) {
        return ((field.position().row() - 1) * COLUMNS + field.position().column()) % SIZE;
    }

    private static int bits(FieldState field) {
        Set<BasicAttribute> set = field.attributes();
        return (set.contains(BasicAttribute.ASKIP) ? PROTECTED | NUMERIC : 0)
                | (set.contains(BasicAttribute.PROT) ? PROTECTED : 0)
                | (set.contains(BasicAttribute.NUM) ? NUMERIC : 0)
                | (set.contains(BasicAttribute.BRT) ? 0x08 : 0)
                | (set.contains(BasicAttribute.DRK) ? 0x0C : 0)
                | (field.modified() ? MDT : 0);
    }

    private void put(int start, byte[] data, int length) {
        for (int i = 0; i < length; i++) {
            cells[(start + i) % SIZE] = i < data.length ? data[i] : 0;
        }
    }

    // ---- 端末からの入力 ----

    /**
     * 利用者の入力を画面へ入れる。直前の画面と照合し、保護された場所や長さの超過は断る。
     */
    public void enter(BmsScreenSnapshot screen, BmsTerminalInput input) {
        if (input.cursorOffset() >= SIZE) {
            throw new IllegalArgumentException("cursor is outside the screen: " + input.cursorOffset());
        }
        if (input.cursorOffset() >= 0) {
            cursor = input.cursorOffset();
        }
        keyboardRestored = false;
        alarm = false;
        Set<String> seen = new java.util.HashSet<>();
        for (BmsTerminalInput.FieldInput entered : input.fields()) {
            FieldState field = screen.field(entered.name(), entered.occurrence()).orElseThrow(() ->
                    new IllegalArgumentException("field is not on the screen: " + entered.name()));
            int length = BmsInputDecoder.segmentLength(screen, field, entered);
            String key = entered.name() + "(" + entered.occurrence() + ")";
            if (!seen.add(key + entered.offset())) {
                throw new IllegalArgumentException("field is sent twice: " + key);
            }
            BmsInputDecoder.validate(field, Optional.empty(), entered.value(), key, length, codePage);
            put(start(field) + Math.max(0, entered.offset()), codePage.encode(entered.value()), length);
            if (!field.name().orElse("").equals(UNFORMATTED)) {
                attributes[Math.floorMod(start(field) - 1, SIZE)] |= MDT;
            }
        }
    }

    /**
     * 端末が送るデータ (Read Modified)。AID と cursor の番地は CICS が EIB へ移すので含めない。
     *
     * <p>field のある画面では、変更された field ごとに SBA とデータの先頭の番地を前に置く。
     */
    public byte[] modified() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int first = nextAttribute(0);
        if (first == NONE) {
            data(out, 0, SIZE);
            return out.toByteArray();
        }
        for (int at = first; at < SIZE; at++) {
            if (attributes[at] == NONE || (attributes[at] & MDT) == 0) {
                continue;
            }
            int address = (at + 1) % SIZE;
            out.write(SBA);
            out.write(graphic(address >>> 6));
            out.write(graphic(address & 0x3F));
            data(out, address, extent(at));
        }
        return out.toByteArray();
    }

    private void data(ByteArrayOutputStream out, int start, int length) {
        for (int i = 0; i < length; i++) {
            byte cell = cells[(start + i) % SIZE];
            if (cell != 0) {
                out.write(cell);
            }
        }
    }

    /** 画面の全部 (Read Buffer)。属性の cell は SF と属性 byte の 2 byte になる。 */
    public byte[] buffer() {
        ByteArrayOutputStream out = new ByteArrayOutputStream(SIZE);
        for (int i = 0; i < SIZE; i++) {
            if (attributes[i] == NONE) {
                out.write(cells[i]);
            } else {
                out.write(SF);
                out.write(graphic(attributes[i]));
            }
        }
        return out.toByteArray();
    }

    /** 6 bit の値を、印字できる EBCDIC の文字で表す。 */
    static int graphic(int value) {
        int six = value & 0x3F;
        if (six == 0) {
            return 0x40;
        }
        int low = six & 0x0F;
        if (six >= 0x30) {
            return low <= 9 ? 0xF0 | low : 0x70 | low;
        }
        if (six == 0x20 || six == 0x21) {
            return 0x60 | low;
        }
        if (six == 0x10) {
            return 0x50;
        }
        int high = six & 0x30;
        return low >= 1 && low <= 9 ? 0xC0 | high | low : 0x40 | high | low;
    }

    // ---- 端末への出力 ----

    /** 画面を消す。cursor は先頭へ戻る。 */
    public void erase() {
        Arrays.fill(cells, (byte) 0);
        Arrays.fill(attributes, NONE);
        Arrays.fill(origins, null);
        mapset = "";
        map = "";
        mapped = List.of();
        cursor = 0;
        keyboardRestored = false;
        alarm = false;
    }

    /**
     * 書き込みの制御文字とストリームを画面へ効かせる。
     *
     * @throws IllegalArgumentException 端末が受けない命令か、この実装が表せない命令があるとき
     */
    public void write(int control, byte[] stream) {
        if ((control & 0x01) != 0) {
            for (int i = 0; i < SIZE; i++) {
                attributes[i] = attributes[i] == NONE ? NONE : attributes[i] & ~MDT;
            }
        }
        keyboardRestored |= (control & 0x02) != 0;
        alarm |= (control & 0x04) != 0;
        int at = cursor;
        boolean afterData = false;
        Reader in = new Reader(stream);
        while (in.more()) {
            int value = in.next();
            boolean wrote = false;
            switch (value) {
                case SBA -> at = in.address();
                case SF -> {
                    attribute(at, in.next() & 0x3F, null, null);
                    at = (at + 1) % SIZE;
                }
                case 0x29, 0x2C -> {
                    extended(at, value == 0x2C, in);
                    at = (at + 1) % SIZE;
                }
                case 0x13 -> cursor = at;
                case 0x3C -> {
                    int stop = in.address();
                    byte fill = character(in.next());
                    do {
                        store(at, fill);
                        at = (at + 1) % SIZE;
                    } while (at != stop);
                }
                case 0x12 -> {
                    int stop = in.address();
                    do {
                        if (attributes[at] == NONE && (governing(at) & PROTECTED) == 0) {
                            cells[at] = 0;
                        }
                        at = (at + 1) % SIZE;
                    } while (at != stop);
                }
                case 0x05 -> at = tab(at, afterData);
                case 0x28 -> {
                    int type = in.next();
                    int setting = in.next();
                    if (type != 0 && setting != 0) {
                        // 文字ごとの色や強調を画面の形が持たない
                        throw new IllegalArgumentException(String.format(
                                "SA with X'%02X%02X' is not supported yet", type, setting));
                    }
                }
                case 0x08 -> throw new IllegalArgumentException("GE is not supported yet");
                default -> {
                    store(at, character(value));
                    at = (at + 1) % SIZE;
                    wrote = true;
                }
            }
            afterData = wrote;
        }
    }

    private void store(int at, byte value) {
        cells[at] = value;
        attributes[at] = NONE;
        origins[at] = null;
    }

    private void attribute(int at, int bits, Color color, Highlight highlight) {
        cells[at] = 0;
        attributes[at] = bits;
        colors[at] = color;
        highlights[at] = highlight;
        origins[at] = null;
    }

    /** SFE と MF。MF は、そこに属性があるときだけ言われたところを変える。 */
    private void extended(int at, boolean modify, Reader in) {
        if (modify && attributes[at] == NONE) {
            throw new IllegalArgumentException("MF addresses a position without a field attribute: " + at);
        }
        int bits = modify ? attributes[at] : 0;
        Color color = modify ? colors[at] : null;
        Highlight highlight = modify ? highlights[at] : null;
        for (int pairs = in.next(); pairs > 0; pairs--) {
            int type = in.next();
            int value = in.next();
            switch (type) {
                case 0xC0 -> bits = value & 0x3F;
                case 0x41 -> highlight = BmsAttributeCodes.highlight(value).orElse(null);
                case 0x42 -> color = BmsAttributeCodes.color(value).orElse(null);
                default -> {
                    if (value != 0) {
                        throw new IllegalArgumentException(String.format(
                                "extended attribute X'%02X%02X' is not supported yet", type, value));
                    }
                }
            }
        }
        attribute(at, bits, color, highlight);
    }

    /** PT。次の保護されていない field の先頭へ移る。データの直後なら、いまの field の残りを消す。 */
    private int tab(int from, boolean afterData) {
        int at = from;
        if (afterData) {
            for (; at < SIZE && attributes[at] == NONE; at++) {
                cells[at] = 0;
            }
        }
        for (; at < SIZE; at++) {
            if (attributes[at] != NONE && (attributes[at] & PROTECTED) == 0) {
                return (at + 1) % SIZE;
            }
        }
        return 0;
    }

    /** その cell を支配する属性。属性の無い画面は保護されていない。 */
    private int governing(int at) {
        for (int i = 0; i < SIZE; i++) {
            int bits = attributes[Math.floorMod(at - i, SIZE)];
            if (bits != NONE) {
                return bits;
            }
        }
        return 0;
    }

    /** 表示する byte。命令でも文字でもない制御の byte は、端末が書き込みごと断る。 */
    private static byte character(int value) {
        if (value >= BLANK || value == 0 || value == 0x0E || value == 0x0F) {
            return (byte) value;
        }
        return switch (value) {
            // FF、CR、NL、EM は印刷のための制御であり、画面では空白になる
            case 0x0C, 0x0D, 0x15, 0x19 -> (byte) BLANK;
            default -> throw new IllegalArgumentException(
                    String.format("X'%02X' is not a supported 3270 order or character", value));
        };
    }

    private final class Reader {

        private final byte[] stream;
        private int position;

        Reader(byte[] stream) {
            this.stream = stream;
        }

        boolean more() {
            return position < stream.length;
        }

        int next() {
            if (!more()) {
                throw new IllegalArgumentException("the 3270 data stream ends inside an order");
            }
            return stream[position++] & 0xFF;
        }

        /** 番地。先頭の 2 bit が 00 なら 14 bit、そうでなければ 6 bit ずつの 12 bit である。 */
        int address() {
            int high = next();
            int low = next();
            int address = (high & 0xC0) == 0 ? high << 8 | low : (high & 0x3F) << 6 | low & 0x3F;
            if (address >= SIZE) {
                throw new IllegalArgumentException("buffer address is outside the screen: " + address);
            }
            return address;
        }
    }

    // ---- 画面の形へ戻す ----

    private int nextAttribute(int from) {
        for (int at = from; at < SIZE; at++) {
            if (attributes[at] != NONE) {
                return at;
            }
        }
        return NONE;
    }

    /** 属性の次から、次の属性の手前までの cell の数。画面の終わりから先頭へ続く。 */
    private int extent(int at) {
        int length = 0;
        while (length < SIZE - 1 && attributes[(at + 1 + length) % SIZE] == NONE) {
            length++;
        }
        return length;
    }

    public BmsScreenSnapshot snapshot() {
        List<FieldState> fields = new ArrayList<>();
        int first = nextAttribute(0);
        if (first == NONE) {
            fields.add(field(Optional.of(UNFORMATTED), 1, SIZE - 1, SIZE,
                    Set.of(BasicAttribute.UNPROT, BasicAttribute.NORM), null, null, false, false));
            return new BmsScreenSnapshot("", "", ROWS, COLUMNS, fields, cursor, keyboardRestored, alarm);
        }
        for (int at = first; at != NONE; at = at + 1 < SIZE ? nextAttribute(at + 1) : NONE) {
            int extent = extent(at);
            FieldState origin = origins[at];
            BmsAttributeCodes.Basic basic = BmsAttributeCodes.basic(graphic(attributes[at]));
            if (origin != null && origin.length() <= extent && blank(at + 1 + origin.length(), extent - origin.length())) {
                // 触られていない field。map の定義の長さを保つ
                fields.add(field(origin.name(), origin.occurrence(), at, origin.length(), origin.attributes(),
                        colors[at], highlights[at], basic.modified(), !streamed(origin.name().orElse(""))));
                continue;
            }
            int tail = Math.min(extent, SIZE - 1 - at);
            boolean split = tail > 0 && extent > tail && !blank(0, extent - tail);
            Optional<String> name = origin != null && origin.name().isPresent() ? origin.name()
                    : Optional.of(String.format("@%04d", at));
            fields.add(field(name, origin == null ? 1 : origin.occurrence(), at,
                    tail > 0 ? tail : extent, basic.attributes(), colors[at], highlights[at], basic.modified(), false));
            if (split) {
                // 画面の先頭に、属性の無い文字がある。最後の field の続きとして見せるが、打つ場所にはしない
                Set<BasicAttribute> shown = EnumSet.copyOf(basic.attributes());
                shown.removeAll(Set.of(BasicAttribute.UNPROT, BasicAttribute.NUM, BasicAttribute.ASKIP));
                shown.add(BasicAttribute.PROT);
                fields.add(field(Optional.of(CONTINUED), 1, SIZE - 1, extent - tail, shown,
                        colors[at], highlights[at], false, false));
            }
        }
        // map の field がすべて元の形で残っていれば、次の RECEIVE MAP が読める
        boolean kept = mapped.stream().filter(field -> field.name().isPresent()).allMatch(field -> fields.stream()
                .anyMatch(now -> now.name().equals(field.name()) && now.occurrence() == field.occurrence()
                        && now.position().equals(field.position()) && now.length() == field.length()));
        return new BmsScreenSnapshot(kept ? mapset : "", kept ? map : "", ROWS, COLUMNS, fields, cursor,
                keyboardRestored, alarm);
    }

    private boolean blank(int start, int length) {
        for (int i = 0; i < length; i++) {
            byte cell = cells[(start + i) % SIZE];
            if (cell != 0 && cell != BLANK) {
                return false;
            }
        }
        return true;
    }

    private FieldState field(Optional<String> name, int occurrence, int attribute, int length,
                             Set<BasicAttribute> set, Color color, Highlight highlight, boolean modified,
                             boolean spaces) {
        byte[] data = new byte[length];
        for (int i = 0; i < length; i++) {
            data[i] = cells[(attribute + 1 + i) % SIZE];
        }
        String text = codePage.decode(data);
        if (!Arrays.equals(codePage.encode(text), data)) {
            throw new IllegalArgumentException("the screen data at " + (attribute + 1) % SIZE
                    + " is not valid " + codePage.name() + " data");
        }
        return new FieldState(name, occurrence, new Position(attribute / COLUMNS + 1, attribute % COLUMNS + 1),
                length, set, Optional.ofNullable(color), Optional.ofNullable(highlight),
                spaces ? text.replace('\0', ' ') : text, modified);
    }
}
