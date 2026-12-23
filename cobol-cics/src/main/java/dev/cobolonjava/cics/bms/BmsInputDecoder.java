package dev.cobolonjava.cics.bms;

import dev.cobolonjava.cics.bms.BmsModel.BasicAttribute;
import dev.cobolonjava.cics.bms.BmsModel.Justify;
import dev.cobolonjava.cics.bms.BmsModel.Mapset;
import dev.cobolonjava.cics.bms.BmsScreenSnapshot.FieldState;
import dev.cobolonjava.runtime.codepage.CodePage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * RECEIVE MAP の分解規則 (設計 79 §8.4)。端末入力と直前の画面から入力側の記号マップを作る。
 *
 * <p>入力は直前の画面と照合して再検証する。保護 field への入力や長さ超過をブラウザの判定に
 * 任せると、HTTP 要求の改変で COBOL の記憶域へ届く (ADR-0010)。
 *
 * <p><b>長さは画面位置 (cell) で数える</b> ({@link BmsFieldText})。DBCS の 1 文字は 2 桁、
 * 混在 field のシフトアウト / シフトインは 1 桁ずつを占める。文字数で数えていたときは、
 * 日本語を 1 文字入れるだけで「1 文字が 1 byte にならない」と断っていた (暫定判断 P-179)。
 */
public final class BmsInputDecoder {

    /** 入力を持たない AID。端末は field のデータを送らない。 */
    private static final Set<BmsAid> SHORT_READ = Set.of(
            BmsAid.CLEAR, BmsAid.CLEAR_PARTITION, BmsAid.PA1, BmsAid.PA2, BmsAid.PA3);

    private BmsInputDecoder() {
    }

    public sealed interface Result permits Received, MapFail {
    }

    /** 分解できた。{@code symbolic} は入力側の記号マップ、{@code screen} は入力を反映した画面。 */
    public record Received(byte[] symbolic, BmsScreenSnapshot screen) implements Result {

        public Received {
            symbolic = symbolic.clone();
        }

        @Override
        public byte[] symbolic() {
            return symbolic.clone();
        }
    }

    /** 送られた field が無い (MAPFAIL)。 */
    public record MapFail() implements Result {
    }

    public static Result receive(Mapset mapset, BmsModel.Map map, BmsScreenSnapshot screen,
                                 BmsTerminalInput input, CodePage codePage) {
        Objects.requireNonNull(mapset, "mapset");
        Objects.requireNonNull(map, "map");
        Objects.requireNonNull(screen, "screen");
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(codePage, "codePage");
        if (!screen.mapset().equalsIgnoreCase(mapset.name()) || !screen.map().equalsIgnoreCase(map.name())) {
            throw new IllegalStateException("map " + map.name() + " is not the map on the screen ("
                    + screen.map() + ")");
        }
        int size = screen.rows() * screen.columns();
        if (input.cursorOffset() < -1 || input.cursorOffset() >= size) {
            throw new IllegalArgumentException("cursor is outside the screen: " + input.cursorOffset());
        }
        if (SHORT_READ.contains(input.aid())) {
            return new MapFail();
        }
        List<FieldState> fields = new ArrayList<>(screen.fields());
        Map<String, String> entered = new HashMap<>();
        Set<String> sent = new java.util.HashSet<>();
        for (BmsTerminalInput.FieldInput field : input.fields()) {
            String key = key(field.name(), field.occurrence());
            if (!sent.add(key + (field.offset() < 0 ? "" : "+" + field.offset()))
                    || entered.containsKey(key) && (field.offset() < 0 || sent.contains(key))) {
                throw new IllegalArgumentException("field is sent twice: " + key);
            }
            int index = indexOf(fields, field.name(), field.occurrence());
            FieldState state = fields.get(index);
            int length = segmentLength(screen, state, field);
            validate(state, definitionOf(map, field.name()), field.value(), key, length, codePage);
            if (field.offset() >= 0) {
                // 行ごとに届いた一部を、画面にある値へ入れる
                String part = BmsFieldText.fill(field.value(), length, ' ', codePage);
                if (state.data().length() != state.length() || part.length() != length) {
                    throw new IllegalArgumentException("field " + key
                            + " holds double-byte data and cannot be sent one row at a time");
                }
                String merged = state.data().substring(0, field.offset()) + part
                        + state.data().substring(field.offset() + length);
                entered.put(key, merged.stripTrailing());
                fields.set(index, state.withData(merged).withModified(true));
                continue;
            }
            entered.put(key, field.value());
            fields.set(index, state
                    .withData(BmsFieldText.fill(field.value(), state.length(), ' ', codePage))
                    .withModified(true));
        }
        BmsSymbolicLayout layout = BmsSymbolicLayout.of(mapset, map);
        byte[] out = new byte[layout.length()];
        boolean any = false;
        for (BmsSymbolicLayout.Slot slot : layout.slots()) {
            FieldState state = fields.get(indexOf(fields, slot.name(), slot.occurrence()));
            if (!state.modified()) {
                // 送られなかった field は L=0、F=X'00'、データは X'00' のまま
                continue;
            }
            any = true;
            String key = key(slot.name(), slot.occurrence());
            // 画面に置かれたまま送られる FSET field は、表示のために詰めた空白を送らない
            String value = entered.containsKey(key) ? entered.get(key) : state.data().stripTrailing();
            // L は端末が送った画面位置の数である。DBCS の 1 文字は 2 桁、混在 field のシフト符号は
            // 1 桁を占めるので、文字数ではなくコードページで符号化した byte 数を入れる
            int transmitted = BmsFieldText.cells(value, codePage);
            out[slot.lengthOffset()] = (byte) (transmitted >>> 8);
            out[slot.lengthOffset() + 1] = (byte) transmitted;
            if (entered.containsKey(key) && value.isEmpty()) {
                out[slot.flagOffset()] = (byte) 0x80;
                continue;
            }
            byte[] data = codePage.encode(justify(value, slot.field(), codePage));
            if (data.length != slot.dataLength()) {
                // ここへ来るのは詰め方の誤りである。長さは validate と justify で確かめてある
                throw new IllegalStateException("field " + key + " encodes to " + data.length
                        + " bytes but the map reserves " + slot.dataLength());
            }
            System.arraycopy(data, 0, out, slot.dataOffset(), data.length);
        }
        if (!any) {
            return new MapFail();
        }
        int cursor = input.cursorOffset() >= 0 ? input.cursorOffset() : screen.cursorOffset();
        // 入力を送った端末は、次に送られるまで keyboard を閉じている
        return new Received(out, new BmsScreenSnapshot(screen.mapset(), screen.map(), screen.rows(),
                screen.columns(), fields, cursor, false, false));
    }

    /** 届いた値が入る cell の数。行ごとに送られたなら、その行の終わりまでである。 */
    static int segmentLength(BmsScreenSnapshot screen, FieldState state, BmsTerminalInput.FieldInput input) {
        if (input.offset() < 0) {
            return state.length();
        }
        int column = (state.position().column() + input.offset()) % screen.columns();
        if (input.offset() >= state.length() || input.offset() > 0 && column != 0) {
            throw new IllegalArgumentException("field " + key(input.name(), input.occurrence())
                    + " has no row segment at " + input.offset());
        }
        return Math.min(state.length() - input.offset(), screen.columns() - column);
    }

    static void validate(FieldState state, Optional<BmsModel.Field> definition, String value,
                         String key, int length, CodePage codePage) {
        if (state.attributes().contains(BasicAttribute.PROT)
                || state.attributes().contains(BasicAttribute.ASKIP)) {
            throw new IllegalArgumentException("field " + key + " is protected");
        }
        if (value.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("field " + key + " contains control characters");
        }
        // 表せない文字はここで断る。診断は文字と符号位置とコードページの名前を持つ
        // (UnrepresentableCharacterException)。長さは画面位置で数える: DBCS の 1 文字は 2 桁、
        // 混在 field のシフト符号は 1 桁を占める
        int cells = BmsFieldText.cells(value, codePage);
        if (cells > length) {
            throw new IllegalArgumentException("field " + key + " needs " + cells
                    + " screen positions but the field is " + length);
        }
        if (definition.flatMap(BmsModel.Field::sosi).filter(sosi -> sosi == BmsModel.Sosi.NO).isPresent()
                && cells != value.codePointCount(0, value.length())) {
            // SOSI=NO は SBCS だけの field である。1 文字が 1 桁で収まらない入力は DBCS を含む
            throw new IllegalArgumentException("field " + key + " is declared SOSI=NO"
                    + " and accepts single-byte characters only");
        }
        if (state.attributes().contains(BasicAttribute.NUM)
                && !value.chars().allMatch(c -> (c >= '0' && c <= '9') || c == '.' || c == '-' || c == ' ')) {
            throw new IllegalArgumentException("numeric field " + key + " accepts only digits, '.', '-' and space");
        }
    }

    /**
     * JUSTIFY に従って field の長さへ詰める。既定は左寄せで空白、RIGHT は右寄せで 0 (暫定判断 P-119)。
     *
     * <p>詰める量は画面位置で数える。DBCS を含む値は文字数と桁数が違う。
     */
    private static String justify(String value, BmsModel.Field field, CodePage codePage) {
        Set<Justify> justify = field.justify();
        if (justify.contains(Justify.RIGHT)) {
            char fill = justify.contains(Justify.BLANK) ? ' ' : '0';
            return BmsFieldText.fillLeft(value, field.length(), fill, codePage);
        }
        char fill = justify.contains(Justify.ZERO) ? '0' : ' ';
        return BmsFieldText.fill(value, field.length(), fill, codePage);
    }

    /** map の定義。画面の記録は SOSI を持たないので、断る根拠は定義から引く。 */
    private static Optional<BmsModel.Field> definitionOf(BmsModel.Map map, String name) {
        return map.fields().stream()
                .filter(field -> field.name().filter(name::equalsIgnoreCase).isPresent())
                .findFirst();
    }

    private static int indexOf(List<FieldState> fields, String name, int occurrence) {
        for (int i = 0; i < fields.size(); i++) {
            FieldState field = fields.get(i);
            if (field.name().filter(name::equalsIgnoreCase).isPresent() && field.occurrence() == occurrence) {
                return i;
            }
        }
        throw new IllegalArgumentException("field is not on the screen: " + key(name, occurrence));
    }

    private static String key(String name, int occurrence) {
        return name.toUpperCase(Locale.ROOT) + "(" + occurrence + ")";
    }
}
