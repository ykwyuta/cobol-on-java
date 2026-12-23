package dev.cobolonjava.runtime.program;

import dev.cobolonjava.runtime.abend.Abend;
import dev.cobolonjava.runtime.abend.AbendCode;
import dev.cobolonjava.runtime.codepage.CodePage;
import dev.cobolonjava.runtime.codepage.CollatingSequence;
import dev.cobolonjava.runtime.data.NumProcMode;
import dev.cobolonjava.runtime.data.SignPosition;
import dev.cobolonjava.runtime.data.ZonedDecimal;
import dev.cobolonjava.runtime.decimal.CobolRounding;
import dev.cobolonjava.runtime.decimal.Decimal;
import dev.cobolonjava.runtime.file.DataSet;
import dev.cobolonjava.runtime.function.Intrinsics;
import dev.cobolonjava.runtime.file.FileStatus;
import dev.cobolonjava.runtime.file.IndexedDataSet;
import dev.cobolonjava.runtime.file.KeyRelation;
import dev.cobolonjava.runtime.file.KeyedDataSet;
import dev.cobolonjava.runtime.file.OpenMode;
import dev.cobolonjava.runtime.file.Organization;
import dev.cobolonjava.runtime.file.RecordFormat;
import dev.cobolonjava.runtime.file.RelativeDataSet;
import dev.cobolonjava.runtime.hfp.HexFloat;
import dev.cobolonjava.runtime.hfp.HexFloatArithmetic;
import dev.cobolonjava.runtime.item.NumericItem;
import dev.cobolonjava.runtime.picture.Picture;
import dev.cobolonjava.runtime.procedure.ProcedureBoundary;
import dev.cobolonjava.runtime.procedure.ProcedureDecision;
import dev.cobolonjava.runtime.procedure.ProcedureId;
import dev.cobolonjava.runtime.procedure.ProcedureOutcome;
import dev.cobolonjava.runtime.sort.SortKey;
import dev.cobolonjava.runtime.sort.SortWork;
import dev.cobolonjava.runtime.storage.DataView;
import dev.cobolonjava.runtime.storage.Storage;
import dev.cobolonjava.runtime.verb.Arithmetic;
import dev.cobolonjava.runtime.verb.Compare;
import dev.cobolonjava.runtime.verb.Inspect;
import dev.cobolonjava.runtime.verb.InspectScan;
import dev.cobolonjava.runtime.verb.Region;
import dev.cobolonjava.runtime.verb.StringVerb;
import dev.cobolonjava.runtime.verb.UnstringVerb;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import dev.cobolonjava.runtime.verb.Move;

/**
 * 生成コードが呼ぶ入口 (方針 ARC-7)。
 *
 * <p>意味論そのものは {@link Move} などランタイムの動詞が持つ。ここにあるのは
 * <b>記憶域の位置と動詞をつなぐだけ</b>の薄い層である。生成コードを短く保ち、
 * バイトコードの誤りが入り込む余地を減らすために置いている。
 */
public final class Ops {

    private Ops() {
    }

    /** デバッグの節を動かすか (要件 FR-193)。実行時の切り替えである。 */
    public static boolean debuggingProcedures(ProgramContext context) {
        return context.debuggingProcedures();
    }

    /** 記憶域の一部を取り出す。 */
    public static byte[] read(Storage storage, int offset, int length) {
        return storage.view(offset, length).toByteArray();
    }

    /** 英数字転記。 */
    public static void moveAlphanumeric(byte[] source, Storage storage, int offset, int length,
                                        boolean justifiedRight, CodePage codePage) {
        storage.view(offset, length)
                .setBytes(Move.alphanumeric(source, length, justifiedRight, codePage));
    }

    /** 数値転記。 */
    public static void moveNumeric(Decimal value, NumericItem target, Storage storage, int offset) {
        Move.numeric(value, target, storage.view(offset, target.byteLength()));
    }

    /** 数字編集項目への転記。 */
    public static void moveNumericEdited(Decimal value, Picture target, Storage storage, int offset,
                                         CodePage codePage) {
        if (target.isNationalEdited()) {
            // USAGE NATIONAL の数字編集。編集した字を UTF-16 にして置く
            Storage scratch = Storage.allocate(target.size());
            Move.toNumericEdited(value, target, scratch.whole(), codePage);
            byte[] national = dev.cobolonjava.runtime.data.National.fromAlphanumeric(
                    scratch.array(), codePage);
            System.arraycopy(national, 0, storage.array(), offset, national.length);
            return;
        }
        Move.toNumericEdited(value, target, storage.view(offset, target.size()), codePage);
    }

    /** UTF-16 の字を、実行時のコードページの字にする。表せない字は数字でない字になる。 */
    private static byte[] nationalToDisplay(byte[] national, CodePage codePage) {
        return dev.cobolonjava.runtime.data.National.toDisplay(national, codePage);
    }

    /** USAGE NATIONAL の数字編集項目から編集を解いて値を取り出す。 */
    public static Decimal deEditNational(Storage storage, int offset, int length, int scale,
                                         CodePage codePage) {
        byte[] display = nationalToDisplay(read(storage, offset, length), codePage);
        return deEdit(Storage.wrap(display), 0, display.length, scale, codePage);
    }

    /** USAGE NATIONAL の外部浮動小数点から値を取り出す。 */
    public static Decimal deEditFloatingNational(Storage storage, int offset, int length,
                                                 int implied, CodePage codePage) {
        byte[] display = nationalToDisplay(read(storage, offset, length), codePage);
        return deEditFloating(Storage.wrap(display), 0, display.length, implied, codePage);
    }

    /** 英数字編集項目への転記。 */
    public static void moveAlphanumericEdited(byte[] source, Picture target, Storage storage,
                                              int offset, CodePage codePage) {
        int length = target.isNationalEdited() ? target.size() * 2 : target.size();
        Move.toAlphanumericEdited(source, target, storage.view(offset, length), codePage);
    }

    /**
     * 符号を落とした数字の並びを読む (要件 FR-060)。
     *
     * <p>符号付きの表示形式の項目を英数字項目へ転記するとき、規格は<b>絶対値</b>を
     * 送るものと決めている。ゾーンに埋め込んだ符号も、別に持つ 1 バイトの符号も、
     * 送出データには入らない。そのまま読むと最後の桁が英字に見える。
     */
    public static byte[] readUnsignedDigits(NumericItem source, Storage storage, int offset,
                                            CodePage codePage) {
        byte[] raw = storage.view(offset, source.byteLength()).toByteArray();
        SignPosition sign = source.signPosition();
        if (source.usage() != dev.cobolonjava.runtime.item.Usage.DISPLAY) {
            return computationalDigits(source, raw, codePage);
        }
        if (!sign.isSigned()) {
            return raw;
        }
        if (sign.isSeparate()) {
            // 符号だけの 1 バイトを落とす
            return sign.isLeading()
                    ? Arrays.copyOfRange(raw, 1, raw.length)
                    : Arrays.copyOfRange(raw, 0, raw.length - 1);
        }
        // ゾーンに埋め込んだ符号は、数字のゾーンへ戻す。
        // <b>値としては読まない。</b>読むと、数字が入っていない項目で止まってしまう。
        // 参照実装も 1 命令でゾーンを塗り替えるだけであり、中身を確かめはしない
        int at = sign.isLeading() ? 0 : raw.length - 1;
        byte[] out = raw.clone();
        out[at] = (byte) ((codePage.zoneNibble() << 4) | (out[at] & 0x0F));
        return out;
    }

    /**
     * 2 進と詰め 10 進の項目を、同じ桁数の符号なし {@code DISPLAY} 項目へ移した像。
     *
     * <p>詰め 10 進は {@code UNPK} と同じくニブルにゾーンを付けるだけで、数字かどうかは確かめない。
     */
    private static byte[] computationalDigits(NumericItem source, byte[] raw, CodePage codePage) {
        int digits = source.picture().digits();
        byte[] out = new byte[digits];
        int zone = codePage.zoneNibble() << 4;
        switch (source.usage()) {
            case COMP_3 -> {
                // 右端のニブルは符号である
                int first = raw.length * 2 - 1 - digits;
                for (int i = 0; i < digits; i++) {
                    int b = raw[(first + i) / 2];
                    out[i] = (byte) (zone | ((first + i) % 2 == 0 ? (b >> 4) & 0x0F : b & 0x0F));
                }
            }
            case NATIONAL -> {
                String text = source.decode(raw).toBigDecimal()
                        .setScale(source.picture().scale()).unscaledValue().abs().toString();
                return codePage.encode("0".repeat(Math.max(0, digits - text.length())) + text);
            }
            default -> {
                java.math.BigInteger value = source.signPosition().isSigned()
                        ? new java.math.BigInteger(raw).abs() : new java.math.BigInteger(1, raw);
                for (int i = digits - 1; i >= 0; i--) {
                    java.math.BigInteger[] split = value.divideAndRemainder(java.math.BigInteger.TEN);
                    out[i] = (byte) (zone | split[1].intValue());
                    value = split[0];
                }
            }
        }
        return out;
    }

    /**
     * 詰め 10 進の項目を表示する形。数字でないデータは止まらずに、入っているニブルのまま出す。
     *
     * @param separate {@code DISPSIGN(SEP)} の符号つきの項目か
     */
    public static byte[] displayPacked(NumericItem source, Storage storage, int offset, NumericItem shape,
                                       boolean separate) {
        Decimal value;
        try {
            value = readNumeric(source, storage, offset);
        } catch (dev.cobolonjava.runtime.decimal.DataException notDecimal) {
            return computationalDigits(source, storage.view(offset, source.byteLength()).toByteArray(),
                    source.codePage());
        }
        return separate ? displaySeparate(value, shape) : displayForm(value, shape);
    }

    /** 数値項目の読み出し。 */
    public static Decimal readNumeric(NumericItem source, Storage storage, int offset) {
        DataView view = storage.view(offset, source.byteLength());
        return source.load(view);
    }

    /**
     * 繰り返しの回数として読む。
     *
     * <p>小数部は切り捨てる。{@code PERFORM n TIMES} の {@code n} は整数項目であることを
     * 規格が求めているため、切り捨てが起きるのは規格外のソースだけである。
     */
    public static int toInt(Decimal value) {
        return value.toBigDecimal().intValue();
    }

    /**
     * {@code STOP RUN} と {@code GOBACK}。実行を終える。
     *
     * <p>段落は別々のメソッドとして生成されるため、単に戻るだけでは呼び出し元へ
     * 制御が返ってしまう。<b>例外で一気に抜ける</b>ことで、どこから呼ばれていても
     * プログラムの実行そのものが終わる。
     */
    public static void stopRun() {
        throw new ProgramStop();
    }

    /** NUMVAL の不正な引数は Zeus と同じ RC 16 で実行単位を終える。 */
    public static Decimal checkedNumval(byte[] value, CodePage codePage, ProgramContext context,
                                        boolean comma) {
        if (!dev.cobolonjava.runtime.function.Intrinsics.testNumval(
                codePage.decode(value), "", false, comma).isZero()) {
            context.setReturnCode(16);
            stopRun();
        }
        return comma ? dev.cobolonjava.runtime.function.Intrinsics.numvalComma(value, codePage)
                : dev.cobolonjava.runtime.function.Intrinsics.numval(value, codePage);
    }

    /**
     * {@code GOBACK} と手続き部の終わり。<b>呼んだ側へ戻る</b> (要件 FR-067)。
     *
     * <p>{@link #stopRun()} との違いはどこまで抜けるかである。副プログラムから投げれば
     * 呼んだ側が受け止めて続きを実行し、主プログラムなら実行の終わりになる。
     */
    public static void programReturn() {
        throw new ProgramReturn();
    }

    /**
     * {@code EXIT PROGRAM} (要件 FR-067)。
     *
     * <p>呼ばれていれば呼んだ側へ戻る。<b>主プログラムなら何もしない</b>。COBOL の
     * 決まりがそうなっており、次の文へ進む。
     *
     * <p>{@code GOBACK} との違いはここだけである。{@code GOBACK} は主プログラムなら
     * 実行を終える。同じプログラムが呼ばれることも主として動くこともあるので、
     * <b>どちらの意味になるかは実行時にしか分からない</b>。
     *
     * <p>積まれているプログラムが 1 つなら主である。{@code CALL} は積むので、
     * 呼ばれていれば 2 つ以上になる。
     */
    public static void exitProgram(ProgramContext context) {
        if (context.currentInvocationIsCall()) {
            throw new ProgramReturn();
        }
    }

    // ---- 表示 ----

    /**
     * {@code DISPLAY} の 1 項目。
     *
     * @param advancing 行を改めるかどうか
     */
    public static void display(byte[] bytes, ProgramContext context, boolean advancing,
                               boolean toError) {
        context.display(bytes, advancing, toError);
    }

    public static void display(byte[] bytes, ProgramContext context, boolean advancing) {
        context.display(bytes, advancing);
    }

    /**
     * 数値を表示の形へ直す。
     *
     * <p>{@code COMP} や {@code COMP-3} の項目をそのまま出しても読めない。
     * 同じ桁数・同じ小数部の {@code DISPLAY} 項目として符号化し直す。
     */
    public static byte[] displayForm(Decimal value, NumericItem shape) {
        // 2 進と詰め 10 進は、負のときだけ下の桁に重ね符号が付く (Language Reference
        // "DISPLAY statement"、Programming Guide "DISPSIGN")。正の値に C のゾーンは出ない
        return value.signum() < 0 ? shape.encode(value)
                : shape.withSignPosition(dev.cobolonjava.runtime.data.SignPosition.UNSIGNED).encode(value);
    }

    /** {@code DISPSIGN(SEP)} の表示。符号つきの項目は、必ず先頭に {@code +} か {@code -} を置く。 */
    public static byte[] displaySeparate(Decimal value, NumericItem shape) {
        return shape.withSignPosition(dev.cobolonjava.runtime.data.SignPosition.LEADING_SEPARATE)
                .encode(value);
    }

    /**
     * 浮動小数点の項目を表示する形。{@code COMP-1} は {@code PIC -.9(8)E-99}、{@code COMP-2} は
     * {@code PIC -.9(17)E-99} の外部浮動小数点である (Language Reference "DISPLAY statement")。
     */
    public static byte[] displayFloat(Decimal value, int length, CodePage codePage) {
        String template = "-." + "9".repeat(length == 4 ? 8 : 17) + "E-99";
        return codePage.encode(dev.cobolonjava.runtime.picture.ExternalFloating.format(
                value.toBigDecimal(), template));
    }

    /** 数値を返す関数の値を表示する形。桁数の決まった関数は頭を 0 で埋め、ほかは余分な 0 を出さない。 */
    public static byte[] displayFunction(Decimal value, int digits, CodePage codePage) {
        java.math.BigDecimal plain = value.toBigDecimal().stripTrailingZeros();
        String text = (plain.signum() == 0 ? java.math.BigDecimal.ZERO : plain).toPlainString();
        return codePage.encode("0".repeat(Math.max(0, digits - text.length())) + text);
    }

    // ---- 浮動小数点の算術 ----

    /**
     * 浮動小数点で評価する文の 2 項演算。被演算子を長形式へ直し、命令の手順で計算する
     * (Programming Guide "Fixed-point contrasted with floating-point arithmetic")。
     *
     * @param operator {@code + - * / ^} のどれか
     */
    public static Decimal floatOperate(Decimal left, Decimal right, int operator) {
        try {
            byte[] a = HexFloat.encodeLong(left.toBigDecimal());
            byte[] b = HexFloat.encodeLong(right.toBigDecimal());
            byte[] result = switch (operator) {
                case '+' -> HexFloatArithmetic.addLong(a, b);
                case '-' -> HexFloatArithmetic.subtractLong(a, b);
                case '*' -> HexFloatArithmetic.multiplyLong(a, b);
                case '/' -> HexFloatArithmetic.divideLong(a, b);
                case '^' -> HexFloat.encodeLong(floatPower(left, right));
                default -> throw new IllegalArgumentException("operator " + (char) operator);
            };
            return Decimal.parse(HexFloat.decodeLong(result).stripTrailingZeros().toPlainString());
        } catch (ArithmeticException overflow) {
            if (operator == '/' && right.isZero()) {
                throw new dev.cobolonjava.runtime.decimal.DecimalDivideException("floating-point division by zero");
            }
            throw overflow;
        }
    }

    /** 整数乗は正確に、ほかは倍精度で求める。長形式の桁を残すため、15 桁へは丸めない。 */
    private static java.math.BigDecimal floatPower(Decimal base, Decimal exponent) {
        java.math.BigDecimal times = exponent.toBigDecimal().stripTrailingZeros();
        if (times.scale() <= 0 || base.toBigDecimal().signum() <= 0) {
            return power(base, exponent).toBigDecimal();
        }
        double result = Math.pow(base.toBigDecimal().doubleValue(), times.doubleValue());
        if (!Double.isFinite(result)) {
            throw new ArithmeticException("the result of exponentiation is not a number");
        }
        return new java.math.BigDecimal(result);
    }

    /** 浮動小数点の受取項目が持てる値へ寄せる。比べるときに、両辺を長形式でそろえるために使う。 */
    public static int compareFloat(Decimal left, Decimal right) {
        return floatLong(left).compareTo(floatLong(right));
    }

    private static java.math.BigDecimal floatLong(Decimal value) {
        return HexFloat.decodeLong(HexFloat.encodeLong(value.toBigDecimal()));
    }

    /** {@code ON SIZE ERROR} つきの浮動小数点の格納。指数があふれれば項目を変えずに真を返す。 */
    public static boolean storeFloatChecked(Decimal value, Storage storage, int offset, int length) {
        byte[] encoded;
        try {
            encoded = floating(length).encode(value.toBigDecimal());
        } catch (ArithmeticException overflow) {
            return true;
        }
        storage.view(offset, length).setBytes(encoded);
        return false;
    }

    // ---- STRING / UNSTRING ----

    /**
     * {@code STRING}。つないだ結果を受取項目へ書き、実行結果を返す。
     *
     * <p><b>受取項目の残りは埋めない</b>。書いた分だけが変わる。
     */
    public static StringVerb.Result string(Storage storage, int offset, int length, int pointer,
                                           StringVerb.Source... sources) {
        StringVerb.Result result = StringVerb.string(read(storage, offset, length), pointer,
                List.of(sources));
        storage.view(offset, length).setBytes(result.target());
        return result;
    }

    /** {@code UNSTRING}。転記は結果から取り出して行う。 */
    public static UnstringVerb.Result unstring(Storage storage, int offset, int length,
                                               int pointer, UnstringVerb.Delimiter[] delimiters,
                                               UnstringVerb.Field[] fields, CodePage codePage) {
        return UnstringVerb.unstring(read(storage, offset, length), pointer,
                List.of(delimiters), List.of(fields), codePage);
    }

    /** {@code UNSTRING} の受取項目 1 個。転記が行われなかった項目は変えない。 */
    public static void storeUnstringField(UnstringVerb.Result result, int index, Storage storage,
                                          int offset, int length, boolean justifiedRight,
                                          CodePage codePage) {
        if (index < result.fields().size()) {
            moveAlphanumeric(result.fields().get(index), storage, offset, length,
                    justifiedRight, codePage);
        }
    }

    /**
     * {@code UNSTRING} の受取項目が数字項目のとき (要件 FR-060)。
     *
     * <p>切り出したものを<b>符号なし整数</b>として読み、小数点で位置を合わせて入れる。
     * 英数字として左から詰めると、桁があふれたときに<b>上の桁</b>が残ってしまう。
     * "12" を {@code PIC 9} へ入れると 2 である (NC218A の UST-TEST-GF-5)。
     */
    /**
     * 数を<b>足し込む</b> (要件 FR-060)。
     *
     * <p>{@code UNSTRING ... TALLYING} は、受取項目のいまの値に「入れた項目の数」を
     * 足す。入れ替えるのではない。規格がそう決めている (NC218A の UST-TEST-GF-20)。
     */
    public static void addInteger(int value, NumericItem target, Storage storage, int offset) {
        DataView view = storage.view(offset, target.byteLength());
        target.store(view, target.load(view).add(Decimal.of(
                java.math.BigInteger.valueOf(Math.abs(value)), 0, value < 0 ? -1 : 1)));
    }

    public static void storeUnstringNumeric(UnstringVerb.Result result, int index,
                                            NumericItem target, Storage storage, int offset,
                                            CodePage codePage) {
        if (index < result.fields().size()) {
            moveNumeric(asInteger(result.fields().get(index), codePage), target, storage, offset);
        }
    }

    /** {@code DELIMITER IN} の受取項目。 */
    public static void storeUnstringDelimiter(UnstringVerb.Result result, int index,
                                              Storage storage, int offset, int length,
                                              boolean justifiedRight, CodePage codePage) {
        if (index < result.delimiters().size()) {
            moveAlphanumeric(result.delimiters().get(index), storage, offset, length,
                    justifiedRight, codePage);
        }
    }

    /** {@code COUNT IN} の受取項目。 */
    public static void storeUnstringCount(UnstringVerb.Result result, int index,
                                          NumericItem counter, Storage storage, int offset) {
        if (index < result.counts().size()) {
            storeInteger(result.counts().get(index), counter, storage, offset);
        }
    }

    /** 数値項目を {@code int} として読む。長さそのものが値である場面で使う。 */
    public static int readInteger(NumericItem source, Storage storage, int offset) {
        return readNumeric(source, storage, offset).toBigDecimal().intValue();
    }

    /** 整数を数値項目へ入れる。{@code POINTER} や {@code TALLYING} が使う。 */
    public static void storeInteger(int value, NumericItem target, Storage storage, int offset) {
        store(Decimal.of(value, 0), target, storage, offset, CobolRounding.TRUNCATION);
    }

    // ---- INSPECT ----

    /** 検査する範囲。指定のない側は {@code null} を渡す。 */
    public static Region region(byte[] after, byte[] before) {
        if (after == null && before == null) {
            return Region.whole();
        }
        if (before == null) {
            return Region.after(after);
        }
        return after == null ? Region.before(before) : Region.between(after, before);
    }

    /** 数える走査。返るのは句ごとの計数である。 */
    public static int[] tally(Storage storage, int offset, int length,
                              InspectScan.Clause... clauses) {
        return InspectScan.tally(read(storage, offset, length), clauses);
    }

    /** 関数の値など、項目でない値を数える走査。 */
    public static int[] tallyValue(byte[] value, InspectScan.Clause... clauses) {
        return InspectScan.tally(value, clauses);
    }

    /** 置き換える走査。 */
    public static void replace(Storage storage, int offset, int length,
                               InspectScan.Clause... clauses) {
        storage.view(offset, length)
                .setBytes(InspectScan.replace(read(storage, offset, length), clauses));
    }

    /**
     * 符号つきの数字項目を数える走査 (85 規格 6.19.4 一般規則 2c)。
     *
     * <p>規格は「同じ長さの符号なし項目へ移し、英数字として見直したもの」を検査すると
     * 決めている。{@code PIC S9(5)} に {@code -12345} を入れると末尾は {@code 0xD5} で
     * あり、{@code '5'} として照合しても当たらない。符号を落とした像を作ってから数える。
     */
    public static int[] tallyUnsigned(NumericItem item, Storage storage, int offset,
                                      CodePage codePage, InspectScan.Clause... clauses) {
        return InspectScan.tally(readUnsignedDigits(item, storage, offset, codePage), clauses);
    }

    /**
     * 符号つきの数字項目を置き換える走査 (85 規格 6.19.4 一般規則 2c)。
     *
     * <p>検査するのは符号を落とした像である。ゾーンに符号を埋めた書き方では像の長さが
     * 項目と同じなので、そのまま書き戻す。<b>符号は消える。</b>規格が「符号なし項目へ
     * 移したもの」を検査すると決めている以上、書き戻る像にも符号はない。
     *
     * <p>符号を別のバイトに持つ書き方 ({@code SIGN IS SEPARATE}) では、像は符号の
     * 1 バイトぶん短い。検査していない符号のバイトには触れない。
     */
    public static void replaceUnsigned(NumericItem item, Storage storage, int offset,
                                       CodePage codePage, InspectScan.Clause... clauses) {
        byte[] replaced = InspectScan.replace(
                readUnsignedDigits(item, storage, offset, codePage), clauses);
        storage.view(digitsOffset(item, offset), replaced.length).setBytes(replaced);
    }

    /** 符号つきの数字項目の {@code CONVERTING}。数える走査と同じ理由で符号を落とす。 */
    public static void convertUnsigned(NumericItem item, Storage storage, int offset,
                                       CodePage codePage, byte[] from, byte[] to, Region region) {
        byte[] converted = Inspect.convert(
                readUnsignedDigits(item, storage, offset, codePage), from, to, region);
        storage.view(digitsOffset(item, offset), converted.length).setBytes(converted);
    }

    /** 符号を落とした像が始まる位置。前置きの符号を別に持つときだけ 1 バイトずれる。 */
    private static int digitsOffset(NumericItem item, int offset) {
        SignPosition sign = item.signPosition();
        return sign.isSigned() && sign.isSeparate() && sign.isLeading() ? offset + 1 : offset;
    }

    /** {@code CONVERTING}。1 バイトずつの読み替えである。 */
    public static void convert(Storage storage, int offset, int length, byte[] from, byte[] to,
                               Region region) {
        storage.view(offset, length)
                .setBytes(Inspect.convert(read(storage, offset, length), from, to, region));
    }

    /** 数えた結果を計数の項目へ足し込む。 */
    public static void addTally(int count, NumericItem counter, Storage storage, int offset) {
        Decimal current = readNumeric(counter, storage, offset);
        store(current.add(Decimal.of(count, 0)), counter, storage, offset,
                CobolRounding.TRUNCATION);
    }

    // ---- 比較 ----

    /** 数値比較。内部表現と桁数の違いに影響されない。 */
    public static int compareNumeric(Decimal left, Decimal right) {
        return Compare.numeric(left, right);
    }

    /**
     * {@code FUNCTION CURRENT-DATE} (要件 FR-070、テスト時の固定は FR-204)。
     *
     * <p>時計は {@link ProgramContext} が持っている。実行のたびに変わる値を試験に
     * 書けるようにするためである。
     */
    /**
     * {@code FILE STATUS} の 2 つ目の項目 (VSAM の戻りコード) を入れる。
     *
     * <p>halfword 3 つである。戻りコード (レジスタ 15)、機能コード、フィードバックコード。
     * VSAM まで届いて断られた要求だけが値を持ち、うまくいった要求と、VSAM へ届く前に
     * COBOL のランタイムが断った要求 (開いていないファイルなど) は 0 である。
     *
     * <p>値は VSAM のマクロ命令の戻りコードの表 (DFSMS Macro Instructions for Data Sets の
     * 「論理エラーのフィードバックコード」) から、入出力状態に対応するものを置く。
     * この処理系は VSAM そのものを持たないので、<b>状態から逆に引いている</b>。
     */
    public static void vsamStatus(ProgramContext context, String name, String ddName,
                                  byte[] status, Storage target, int offset) {
        String code = context.codePage().decode(status);
        int feedback = switch (code) {
            case "10" -> 4;
            case "21" -> 12;
            case "22" -> 8;
            case "23" -> 16;
            case "24" -> 28;
            default -> 0;
        };
        int returnCode = switch (code) {
            case "10", "21", "22", "23", "24" -> 8;
            default -> 0;
        };
        // 機能コードは、断られた要求が副索引を通っていたときだけ 2 になる
        int function = returnCode != 0 && !context.neverOpened(name)
                && context.file(name, ddName) instanceof IndexedDataSet indexed
                ? indexed.vsamFunction() : 0;
        target.view(offset, 6).setBytes(new byte[] {
            0, (byte) returnCode, 0, (byte) function, 0, (byte) feedback});
    }

    /** 今年。2 桁の年を 4 桁にする関数の窓がこれを基準にする。 */
    public static int currentYear(ProgramContext context) {
        return java.time.ZonedDateTime.now(context.clock()).getYear();
    }

    public static byte[] currentDate(ProgramContext context) {
        return Intrinsics.timestamp(java.time.ZonedDateTime.now(context.clock()),
                context.codePage());
    }

    public static Decimal secondsPastMidnight(ProgramContext context) {
        long nanos = java.time.LocalTime.now(context.clock().withZone(java.time.ZoneOffset.UTC)).toNanoOfDay();
        return Decimal.of(nanos / 10_000_000, 2);
    }

    /**
     * {@code FUNCTION RANDOM} (要件 FR-070)。
     *
     * <p>0 以上 1 未満を返す。並びは {@link ProgramContext} が持っている。
     */
    public static Decimal random(ProgramContext context) {
        return Intrinsics.randomValue(context.nextRandom());
    }

    /** {@code FUNCTION RANDOM(種)}。種を決めてから最初の 1 つを返す。 */
    public static Decimal random(Decimal seed, ProgramContext context) {
        context.seedRandom(seed.toBigDecimal().longValue());
        return Intrinsics.randomValue(context.nextRandom());
    }

    private static final java.math.BigInteger ZEUS_RANDOM_SCALE_FACTOR =
            java.math.BigInteger.valueOf(5).pow(56);

    public static Decimal zeusRandom(ProgramContext context) {
        // Zeus produces a fraction with denominator 2^56.
        return Decimal.of(java.math.BigInteger.valueOf(context.nextZeusRandomBits())
                .multiply(ZEUS_RANDOM_SCALE_FACTOR), 56);
    }

    public static Decimal zeusRandom(Decimal seed, ProgramContext context) {
        var value = seed.toBigDecimal();
        if (value.signum() < 0 || value.stripTrailingZeros().scale() > 0) {
            throw new IllegalArgumentException("RANDOM seed must be a nonnegative integer");
        }
        context.seedZeusRandom(value.toBigIntegerExact().longValue());
        return zeusRandom(context);
    }

    /**
     * 段落へ入るところで、段分けの独立段を初期状態へ戻す (要件 FR-061)。
     *
     * <p>段番号 50 以上は<b>独立段</b>である。別の段から制御が移るたびに初期状態へ戻る。
     * 「初期状態」とは <b>{@code ALTER} で書き換えた飛び先が元へ戻る</b>ことであり、
     * 記憶域の中身は戻らない。したがって {@code ALTER} を実装してはじめて意味を持つ。
     *
     * @param altered  いまの飛び先。書き換えられる段落だけが 0 以上を持つ
     * @param initial  書かれたままの飛び先
     * @param segment  段落ごとの段番号
     * @param entering これから動かす段落の番号
     * @param current  いままで動いていた段の番号。まだ動いていなければ {@code -1}
     * @return これから動く段の番号
     */
    public static int enterParagraph(int[] altered, int[] initial, int[] segment, int entering,
                                     int current) {
        int next = segment[entering];
        if (next >= INDEPENDENT_SEGMENT && next != current) {
            for (int i = 0; i < altered.length; i++) {
                if (segment[i] == next && initial[i] >= 0) {
                    altered[i] = initial[i];
                }
            }
        }
        return next;
    }

    /** ここから上が独立段である。 */
    private static final int INDEPENDENT_SEGMENT = 50;

    /** 英数字比較。短いほうは空白で埋めて比べる。 */
    public static int compareAlphanumeric(byte[] left, byte[] right, CodePage codePage) {
        return Compare.alphanumeric(left, right, codePage);
    }

    /**
     * 照合順序を差し替えた英数字比較 (要件 FR-054)。
     *
     * <p>{@code PROGRAM COLLATING SEQUENCE} が書かれているときだけこちらを通る。
     * 書かれていなければコードページのバイト値がそのまま並びなので、上の形でよい。
     */
    public static int compareAlphanumeric(byte[] left, byte[] right, CollatingSequence order,
                                          CodePage codePage) {
        return order.compare(left, right, codePage.space());
    }

    // ---- ファイル入出力 ----

    /**
     * {@code OPEN} (要件 FR-102)。
     *
     * @return ファイル状態コードのバイト列。2 バイトである
     */
    /** そのファイルの外のレコードは ASCII である ({@code CODE-SET})。開く前に呼ぶ。 */
    /** そのファイルを印刷ファイルにする (1: ASA 制御文字、2: 機械制御文字)。 */
    public static void carriage(ProgramContext context, String name, int mode) {
        context.carriage(name, mode);
    }

    public static void codeSetAscii(ProgramContext context, String name) {
        context.codeSetAscii(name);
    }

    public static byte[] open(ProgramContext context, String name, String ddName, int mode,
                              int organization, int format, int recordLength, boolean optional) {
        if (context.isFileLocked(name)) {
            return status(context, FileStatus.CLOSED_WITH_LOCK);
        }
        Organization kind = Organization.values()[organization];
        return status(context, context.file(name, ddName, kind,
                RecordFormat.values()[format], recordLength)
                .open(requested(context, ddName, OpenMode.values()[mode], kind), optional));
    }

    /**
     * 巻の操作が行われなかったことを状態コードに映す (要件 FR-102, FR-103)。
     *
     * <p>{@code OPEN ... WITH NO REWIND} である。開くこと自体は変わらないので、
     * <b>成功したときだけ</b> {@code 00} を {@code 07} に置き換える。誤ったなら
     * 誤りのほうが伝えるべきことである (85 規格 VII-38, 4.2.4(3)F)。
     */
    public static byte[] nonReel(byte[] status, ProgramContext context) {
        return nonReel(status, context, null);
    }

    /** 磁気テープなら巻き戻さずに開けるので、状態はそのままである。 */
    public static byte[] nonReel(byte[] status, ProgramContext context, String ddName) {
        if (ddName != null && context.catalog().isTape(ddName)) {
            return status;
        }
        return FileStatus.OK.equals(context.codePage().decode(status))
                ? status(context, FileStatus.NON_REEL)
                : status;
    }

    /**
     * 実際に開く向き (要件 FR-133)。
     *
     * <p>ふつうはプログラムが書いたとおりである。ジョブが {@code DISP=MOD} と言っている
     * ときだけ、{@code OUTPUT} が<b>末尾への書き足し</b>になる。ジョブの指定がプログラムの
     * 書いたことを覆す数少ない場所であり、順編成にしか意味がない。
     */
    private static OpenMode requested(ProgramContext context, String ddName, OpenMode mode,
                                      Organization organization) {
        boolean sequential = organization == Organization.SEQUENTIAL
                || organization == Organization.LINE_SEQUENTIAL;
        return mode == OpenMode.OUTPUT && sequential && context.catalog().appends(ddName)
                ? OpenMode.EXTEND
                : mode;
    }

    /**
     * {@code READ} (要件 FR-102)。読んだレコードは記憶域へ直に書き込む。
     *
     * @return ファイル状態コード
     */
    public static byte[] read(ProgramContext context, String name, String ddName,
                              Storage storage, int offset, int length) {
        DataSet file = context.file(name, ddName);
        byte[] record = new byte[length];
        String status = file.read(record);
        if (FileStatus.succeeded(status)) {
            // 読めなかったときにレコード領域を触らないのは、前の内容が残る規則のためである。
            // 可変長では読めた分だけを入れる。その先の中身は規格上決まっていない (要件 FR-106)
            int copied = file.attributes().format() == RecordFormat.VARIABLE
                    ? file.lastLength()
                    : length;
            storage.view(offset, copied).setBytes(Arrays.copyOf(record, copied));
        }
        return status(context, status);
    }

    /**
     * {@code WRITE} (要件 FR-102, FR-106)。
     *
     * @param length  書き出す長さ。可変長では {@code DEPENDING ON} の項目の値である
     * @param minimum 宣言された下限
     * @param maximum 宣言された上限。レコード領域より長くはならない
     */
    public static byte[] write(ProgramContext context, String name, String ddName,
                               Storage storage, int offset, int length, int minimum,
                               int maximum) {
        byte[] refused = lengthOutOfRange(context, length, minimum, maximum);
        if (refused != null) {
            return refused;
        }
        int actual = clamp(length, minimum, maximum);
        DataSet file = context.file(name, ddName);
        int carriage = context.carriageOf(name, file);
        if (carriage != 0) {
            // 印刷ファイルの ADVANCING を書かない WRITE は AFTER ADVANCING 1 LINE と同じである
            return status(context, lengthChecked(Carriage.write(file, carriage,
                    read(storage, offset, actual), 1, false, actual), actual, length));
        }
        return status(context, lengthChecked(
                file.write(read(storage, offset, actual)), actual, length));
    }

    /** 頁の先頭へ送ることを表す行数。行数と同じ引数に載せるための負の値である。 */
    public static final int PAGE = -1;

    /**
     * 行送りを伴う {@code WRITE} (要件 FR-102)。
     *
     * <p>印字するファイルは<b>行を送ってから書く</b>か、<b>書いてから送る</b>。
     * {@code AFTER ADVANCING 2 LINES} なら 1 行空けてから書く。2 行送って印字するとき、
     * 実際に文字が乗るのは<b>最後の 1 行だけ</b>だからである。
     *
     * <h2>行送りは空のレコードで表す</h2>
     * <p>ホストの印字ファイルはレコードの先頭に紙送りの制御文字を持つ。その形を真似れば
     * バイト列まで合うが、桁の取り方を実機で確かめていない。確かめないまま 1 バイト
     * 増やすと<b>レコードの長さが全部ずれる</b>ので、いまは空のレコードを足すほうを
     * 採った (暫定判断 P-063)。
     *
     * @param lines 送る行数。{@link #PAGE} なら頁の先頭へ送る
     * @param before 書いてから送るか。{@code false} なら送ってから書く
     * @return ファイル状態コード
     */
    public static byte[] writeLine(ProgramContext context, String name, String ddName,
                                   Storage storage, int offset, int length, int minimum,
                                   int maximum, int lines, boolean before) {
        byte[] refused = lengthOutOfRange(context, length, minimum, maximum);
        if (refused != null) {
            return refused;
        }
        int actual = clamp(length, minimum, maximum);
        DataSet file = context.file(name, ddName);
        byte[] record = read(storage, offset, actual);
        int carriage = context.carriageOf(name, file);
        if (carriage != 0) {
            return status(context, lengthChecked(Carriage.write(file, carriage, record, lines,
                    before, actual), actual, length));
        }
        String status = before ? FileStatus.OK : advance(file, lines, actual);
        if (status.equals(FileStatus.OK)) {
            status = file.write(record);
        }
        if (before && status.equals(FileStatus.OK)) {
            status = advance(file, lines, actual);
        }
        return status(context, lengthChecked(status, actual, length));
    }

    /**
     * 論理頁を数えながら書く (要件 FR-113)。
     *
     * <p>{@code LINAGE} を書いたファイルは、紙 1 枚を「上の余白・本文・下の余白」に
     * 分けて扱う。{@code LINAGE-COUNTER} が数えるのは<b>本文の何行目か</b>だけである。
     *
     * <h2>数え方は検査スイートが決めている</h2>
     * <p>NIST CCVS85 の SQ201M が、規格の要求を実行できる形で書いている。そこから
     * 読み取れる規則は 3 つである。
     *
     * <ul>
     *   <li>1 回の {@code WRITE} が使う行数は、{@code ADVANCING n} なら {@code n}、
     *       行送りを書かなければ 1 である。<b>{@code BEFORE} でも {@code AFTER} でも
     *       同じだけ進む</b> (WRT-TEST-004 / 005 / 006)</li>
     *   <li>{@code ADVANCING PAGE} のあと {@code LINAGE-COUNTER} は 1 である
     *       (WRT-TEST-002)。<b>開いた直後も 1 である</b> (WRT-TEST-001)</li>
     *   <li>本文をはみ出す書き込みは<b>次の頁の 1 行目</b>へ回り、
     *       {@code LINAGE-COUNTER} は 1 になる (WRT-TEST-003)</li>
     * </ul>
     *
     * <p>頁の終わり ({@code AT END-OF-PAGE}) は、書いたあとの {@code LINAGE-COUNTER} が
     * <b>脚注の行に達したとき</b>に起きる。脚注を書いていなければ、本文をはみ出したとき
     * である。規格がそう分けている。
     *
     * <p>行送りそのものは空のレコードで表す (暫定判断 P-063)。紙送りの制御文字を
     * 実機で確かめていないためである。
     *
     * <p>頁の形は<b>置き場から読む</b>。項目で書けるので、開くたびに読み直された値が
     * そこに入っている。翻訳時に決まるのは置き場だけである。
     *
     * @param counterAt {@code LINAGE-COUNTER} の記憶域上の位置 (2 進 4 バイト)
     * @param pageAt    本文の行数の置き場
     * @param footingAt 脚注が始まる行の置き場。書かれていなければ 0 が入っている
     * @param topAt     上の余白の行数の置き場
     * @param bottomAt  下の余白の行数の置き場
     * @param startedAt この頁にもう何か置いたかどうかの置き場。開いた直後は 0 である
     */
    public static byte[] writeLinage(ProgramContext context, String name, String ddName,
                                     Storage storage, int offset, int length, int minimum,
                                     int maximum, int lines, boolean before,
                                     int counterAt, int pageAt, int footingAt, int topAt,
                                     int bottomAt, int startedAt) {
        int page = Math.max(1, readCounter(storage, pageAt));
        int footing = readCounter(storage, footingAt);
        int top = readCounter(storage, topAt);
        int bottom = readCounter(storage, bottomAt);
        byte[] refused = lengthOutOfRange(context, length, minimum, maximum);
        if (refused != null) {
            return refused;
        }
        int actual = clamp(length, minimum, maximum);
        DataSet file = context.file(name, ddName);
        int carriage = context.carriageOf(name, file);
        byte[] record = read(storage, offset, actual);
        // 開いた直後の LINAGE-COUNTER は 1 だが、まだ 1 行も置いていない。
        // 数だけでは頁を送った直後と見分けられないので、別の置き場で覚えてある
        boolean started = readCounter(storage, startedAt) != 0;
        int placed = started ? readCounter(storage, counterAt) : 0;
        String status = FileStatus.OK;
        if (!started) {
            // まだ 1 行も置いていない頁である。上の余白を先に送る
            status = blanks(file, top, actual, carriage);
        }
        int used = lines == PAGE ? 1 : lines;
        // 頁送りは書かれたとおりの送りであって、はみ出しではない。
        // まだ 1 行も置いていない頁にいるなら、送る先はいまの頁である
        boolean turning = lines == PAGE ? started : placed + used > page;
        boolean overflow = lines != PAGE && turning;
        if (turning && status.equals(FileStatus.OK)) {
            status = endPage(file, placed, page, bottom, top, actual, carriage);
            placed = 0;
            used = 1;
        }
        if (status.equals(FileStatus.OK)) {
            status = before
                    ? placeBefore(file, record, used, actual, carriage)
                    : placeAfter(file, record, used, actual, carriage);
        }
        int counter = placed + used;
        writeCounter(storage, counterAt, counter);
        writeCounter(storage, startedAt, 1);
        context.setEndOfPage(footing > 0 ? counter >= footing : overflow);
        return status(context, lengthChecked(status, actual, length));
    }

    /** 書いてから送る。レコードはいまの行に乗り、残りは空行である。 */
    private static String placeBefore(DataSet file, byte[] record, int used, int width,
                                      int carriage) {
        String status = Carriage.line(file, carriage, record);
        return status.equals(FileStatus.OK) ? blanks(file, used - 1, width, carriage) : status;
    }

    /** 送ってから書く。レコードは送った先の行に乗る。 */
    private static String placeAfter(DataSet file, byte[] record, int used, int width,
                                     int carriage) {
        String status = blanks(file, used - 1, width, carriage);
        return status.equals(FileStatus.OK) ? Carriage.line(file, carriage, record) : status;
    }

    /** 本文の残りと下の余白を送り、次の頁の上の余白まで進める。 */
    private static String endPage(DataSet file, int counter, int page, int bottom, int top,
                                  int width, int carriage) {
        String status = blanks(file, page - counter, width, carriage);
        if (status.equals(FileStatus.OK)) {
            status = blanks(file, bottom, width, carriage);
        }
        return status.equals(FileStatus.OK) ? blanks(file, top, width, carriage) : status;
    }

    /** 空行を {@code count} 行送る。 */
    private static String blanks(DataSet file, int count, int width, int carriage) {
        String status = FileStatus.OK;
        for (int i = 0; i < count && status.equals(FileStatus.OK); i++) {
            status = Carriage.line(file, carriage, blankLine(file, width));
        }
        return status;
    }

    /** {@code LINAGE-COUNTER} を読む。2 進 4 バイトである。 */
    private static int readCounter(Storage storage, int at) {
        byte[] bytes = storage.array();
        return ((bytes[at] & 0xFF) << 24) | ((bytes[at + 1] & 0xFF) << 16)
                | ((bytes[at + 2] & 0xFF) << 8) | (bytes[at + 3] & 0xFF);
    }

    /** {@code LINAGE-COUNTER} を書く。 */
    public static void writeCounter(Storage storage, int at, int value) {
        byte[] bytes = storage.array();
        bytes[at] = (byte) (value >>> 24);
        bytes[at + 1] = (byte) (value >>> 16);
        bytes[at + 2] = (byte) (value >>> 8);
        bytes[at + 3] = (byte) value;
    }

    /** 直前の {@code WRITE} が頁の終わりに達したか ({@code AT END-OF-PAGE} の分岐に使う)。 */
    public static boolean atEndOfPage(ProgramContext context) {
        return context.endOfPage();
    }

    /**
     * 行を送る。
     *
     * <p>{@code n} 行送って印字するなら、間に空くのは {@code n-1} 行である。
     * 送らない ({@code 0} 行) は重ね印字であり、紙の上でしか起こらない。ここでは
     * 空行を足さないだけになる (暫定判断 P-063)。
     *
     * <h2>負の行数は「改頁してから送る」である</h2>
     * <p>{@link #PAGE} は {@code -1} であり、「改頁して 1 行目へ」を表す。これを
     * <b>一般化して</b>、{@code -k} を「改頁して k 行目へ」とする。報告書作成機能
     * (要件 FR-214) が使う。改頁と行送りを 1 回の書き込みで表せるので、頁の先頭に
     * 余計な空行が出ない。
     */
    private static String advance(DataSet file, int lines, int width) {
        if (lines < 0) {
            String status = file.write(pageBreak(file, width));
            for (int i = 1; i < -lines && status.equals(FileStatus.OK); i++) {
                status = file.write(blankLine(file, width));
            }
            return status;
        }
        String status = FileStatus.OK;
        for (int i = 1; i < lines && status.equals(FileStatus.OK); i++) {
            status = file.write(blankLine(file, width));
        }
        return status;
    }

    /**
     * 空行のバイト列。
     *
     * <p>行の並びなら<b>長さ 0</b> が空行である。決まった長さのレコードなら空白で埋める。
     * 行の切れ目を決めているのはデータセットの様式であり、そこに合わせる。
     */
    private static byte[] blankLine(DataSet file, int width) {
        if (file.attributes().format() == RecordFormat.LINE) {
            return new byte[0];
        }
        byte[] blank = new byte[Math.max(width, 0)];
        Arrays.fill(blank, file.attributes().codePage().space());
        return blank;
    }

    /**
     * 改頁のバイト列。
     *
     * <p>紙送りの制御文字を持たないので、<b>改頁の文字だけの行</b>を置く。読み返した
     * ときに頁の切れ目がどこにあったか分かる形である (暫定判断 P-063)。
     */
    private static byte[] pageBreak(DataSet file, int width) {
        byte[] line = blankLine(file, width);
        byte[] out = line.length > 0 ? line : new byte[1];
        out[0] = file.attributes().codePage().encode("\f")[0];
        return out;
    }

    /**
     * {@code REWRITE} (要件 FR-102)。直前に読んだレコードを書き換える。
     *
     * @return ファイル状態コード
     */
    public static byte[] rewrite(ProgramContext context, String name, String ddName,
                                 Storage storage, int offset, int length, int minimum,
                                 int maximum) {
        byte[] refused = lengthOutOfRange(context, length, minimum, maximum);
        if (refused != null) {
            return refused;
        }
        int actual = clamp(length, minimum, maximum);
        return status(context, lengthChecked(
                context.file(name, ddName).rewrite(read(storage, offset, actual)), actual, length));
    }

    /**
     * 書き出す長さが宣言の範囲に収まっているか (要件 FR-103, FR-106)。
     *
     * <p>{@code RECORD IS VARYING IN SIZE FROM n TO m DEPENDING ON 項目} と書いたとき、
     * その項目に範囲の外の値が入っていることはありうる。規格はそのとき<b>書かない</b>と
     * 決めている。レコード領域は変わらず、状態コード {@code 44} が立つ。
     *
     * <p>以前は範囲へ収めて<b>書いていた</b>。そうすると、宣言より短いレコードが
     * ファイルに残る。CCVS85 の SQ212A は 18〜2048 のファイルへ 15〜17 バイトを
     * 書こうとし、<b>入っていないこと</b>を後から読んで確かめている。
     *
     * <p>範囲を持つのは可変長のファイルだけである。固定長では下限と上限が同じ値で
     * あり、書く長さもその値なので、ここは通らない。
     *
     * @return 範囲の外なら状態コードのバイト列。収まっていれば {@code null}
     */
    private static byte[] lengthOutOfRange(ProgramContext context, int length,
                                           int minimum, int maximum) {
        return length < minimum || length > maximum
                ? status(context, FileStatus.RECORD_LENGTH_RANGE)
                : null;
    }

    /**
     * 宣言された範囲へ収める (要件 FR-106)。
     *
     * <p>{@code DEPENDING ON} の項目に範囲外の値が入っていることはありうる。そのまま使えば
     * <b>レコード領域の外を読み書きする</b>。収めたうえで、食い違ったことを状態コードで知らせる。
     */
    private static int clamp(int length, int minimum, int maximum) {
        return Math.max(minimum, Math.min(length, maximum));
    }

    /** 長さを収めたなら {@code 04} を立てる。成功しているときだけである。 */
    private static String lengthChecked(String status, int actual, int requested) {
        return actual != requested && FileStatus.succeeded(status)
                ? FileStatus.LENGTH_MISMATCH
                : status;
    }

    /**
     * 索引編成のファイルを開く (要件 FR-100, FR-101)。
     *
     * <p>鍵の場所を渡す。{@code keys} は 3 つずつの組であり、位置・長さ・重複を許すかの順に
     * 並ぶ。先頭の組が主鍵である。
     */
    public static byte[] openIndexed(ProgramContext context, String name, String ddName, int mode,
                                     int format, int recordLength, boolean optional, int[] keys) {
        if (context.isFileLocked(name)) {
            return status(context, FileStatus.CLOSED_WITH_LOCK);
        }
        List<IndexedDataSet.Key> described = new java.util.ArrayList<>();
        for (int at = 0; at + 2 < keys.length; at += 3) {
            described.add(new IndexedDataSet.Key(keys[at], keys[at + 1], keys[at + 2] != 0));
        }
        return status(context, context.file(name, ddName, RecordFormat.values()[format],
                recordLength, described).open(OpenMode.values()[mode], optional));
    }

    /**
     * 鍵で読む (要件 FR-101)。索引編成だけである。
     *
     * <p>鍵の値は<b>レコード領域の中にある</b>。プログラムが鍵の項目へ入れてから読む。
     *
     * @param keyIndex {@code 0} が主鍵、{@code 1} 以降が副鍵の並び順
     */
    public static byte[] readKey(ProgramContext context, String name, String ddName, int keyIndex,
                                 Storage storage, int keyOffset, int keyLength, int offset,
                                 int length) {
        IndexedDataSet file = indexed(context, name, ddName);
        byte[] record = new byte[length];
        String status = file.readKey(keyIndex, read(storage, keyOffset, keyLength), record);
        if (FileStatus.succeeded(status)) {
            int copied = file.attributes().format() == RecordFormat.VARIABLE
                    ? file.lastLength()
                    : length;
            storage.view(offset, copied).setBytes(Arrays.copyOf(record, copied));
        }
        return status(context, status);
    }

    /** 鍵で引いて書く (要件 FR-101)。鍵はレコードの中にある。 */
    public static byte[] writeKey(ProgramContext context, String name, String ddName,
                                  Storage storage, int offset, int length, int minimum,
                                  int maximum) {
        byte[] refused = lengthOutOfRange(context, length, minimum, maximum);
        if (refused != null) {
            return refused;
        }
        int actual = clamp(length, minimum, maximum);
        return status(context, lengthChecked(
                indexed(context, name, ddName).writeKey(read(storage, offset, actual)),
                actual, length));
    }

    /** 鍵で引いて書き換える (要件 FR-101)。 */
    public static byte[] rewriteKey(ProgramContext context, String name, String ddName,
                                    Storage storage, int offset, int length, int minimum,
                                    int maximum) {
        byte[] refused = lengthOutOfRange(context, length, minimum, maximum);
        if (refused != null) {
            return refused;
        }
        int actual = clamp(length, minimum, maximum);
        return status(context, lengthChecked(
                indexed(context, name, ddName).rewriteKey(read(storage, offset, actual)),
                actual, length));
    }

    /** 鍵で引いて消す (要件 FR-101)。 */
    public static byte[] deleteKey(ProgramContext context, String name, String ddName,
                                   Storage storage, int keyOffset, int keyLength) {
        return status(context, indexed(context, name, ddName)
                .deleteKey(read(storage, keyOffset, keyLength)));
    }

    /** 鍵で位置だけを決める (要件 FR-101)。 */
    public static byte[] startKey(ProgramContext context, String name, String ddName,
                                  int keyIndex, Storage storage, int keyOffset, int keyLength,
                                  int relation) {
        return status(context, indexed(context, name, ddName).start(keyIndex,
                read(storage, keyOffset, keyLength), KeyRelation.values()[relation]));
    }

    private static IndexedDataSet indexed(ProgramContext context, String name, String ddName) {
        if (context.neverOpened(name)) {
            // 開く前の要求。閉じたままの仮のファイルが、文ごとの状態 (47 / 48 / 49) を返す
            return IndexedDataSet.at(context.catalog().resolve(ddName),
                    dev.cobolonjava.runtime.file.DataSetAttributes.standard(),
                    new IndexedDataSet.Key(0, 1, false), java.util.List.of());
        }
        return (IndexedDataSet) context.file(name, ddName);
    }

    /**
     * 番号で読む (要件 FR-101)。相対編成だけである。
     *
     * @param number 相対レコード番号 (1 起点)
     */
    public static byte[] readAt(ProgramContext context, String name, String ddName, int number,
                                Storage storage, int offset, int length) {
        RelativeDataSet file = relative(context, name, ddName);
        byte[] record = new byte[length];
        String status = file.readAt(number, record);
        if (FileStatus.succeeded(status)) {
            storage.view(offset, length).setBytes(record);
        }
        return status(context, status);
    }

    /** 番号を指定して書く (要件 FR-101)。 */
    public static byte[] writeAt(ProgramContext context, String name, String ddName, int number,
                                 Storage storage, int offset, int length, int minimum,
                                 int maximum) {
        byte[] refused = lengthOutOfRange(context, length, minimum, maximum);
        if (refused != null) {
            return refused;
        }
        int actual = clamp(length, minimum, maximum);
        return status(context, lengthChecked(
                relative(context, name, ddName).writeAt(number, read(storage, offset, actual)),
                actual, length));
    }

    /** 番号を指定して書き換える (要件 FR-101)。 */
    public static byte[] rewriteAt(ProgramContext context, String name, String ddName, int number,
                                   Storage storage, int offset, int length, int minimum,
                                   int maximum) {
        byte[] refused = lengthOutOfRange(context, length, minimum, maximum);
        if (refused != null) {
            return refused;
        }
        int actual = clamp(length, minimum, maximum);
        return status(context, lengthChecked(
                relative(context, name, ddName).rewriteAt(number, read(storage, offset, actual)),
                actual, length));
    }

    /** 直前に読んだレコードを消す (要件 FR-102)。鍵で引く編成だけである。 */
    public static byte[] delete(ProgramContext context, String name, String ddName) {
        if (context.neverOpened(name)) {
            return status(context, FileStatus.REWRITE_NOT_ALLOWED);
        }
        return status(context, ((KeyedDataSet) context.file(name, ddName)).delete());
    }

    /** 番号を指定して消す (要件 FR-101)。 */
    public static byte[] deleteAt(ProgramContext context, String name, String ddName, int number) {
        return status(context, relative(context, name, ddName).deleteAt(number));
    }

    /**
     * 位置だけを決める (要件 FR-101)。
     *
     * @param relation {@link KeyRelation} の並び順
     */
    public static byte[] start(ProgramContext context, String name, String ddName, int number,
                               int relation) {
        return status(context, relative(context, name, ddName)
                .start(number, KeyRelation.values()[relation]));
    }

    /**
     * 直前に読んだレコードの相対レコード番号 (要件 FR-101)。
     *
     * <p>順次読みでは<b>読んでみるまで番号が決まらない</b>。空きスロットを飛ばすためである。
     * {@code RELATIVE KEY} の項目へ返す値がこれである。
     */
    public static int relativeNumber(ProgramContext context, String name, String ddName) {
        return relative(context, name, ddName).currentNumber();
    }

    /**
     * 順次読みで読めたレコードの相対レコード番号を、{@code RELATIVE KEY} の項目へ入れる
     * (要件 FR-101)。
     *
     * <p>桁が足りなければ番号を返せない。規格はそのとき<b>読めなかったことにして</b>
     * {@code 14} を立てると決めている (85 規格 VII-3 1.3.4 2B)。黙って切り詰めると、
     * {@code PIC 99} の鍵で 100 本目を読んだプログラムが<b>0 本目を読んだ</b>と
     * 思い込む (RL117A REL-TEST-3)。
     *
     * @param status 読み出しが返した状態。成功していなければそのまま返す
     * @return 入れたあとの状態
     */
    public static byte[] relativeNumberInto(byte[] status, ProgramContext context, String name,
                                            String ddName, NumericItem key, Storage storage,
                                            int offset) {
        if (!fileSucceeded(status, context.codePage())) {
            return status;
        }
        int number = relative(context, name, ddName).currentNumber();
        if (!key.fits(Decimal.of(number, 0))) {
            return status(context, FileStatus.KEY_TOO_LARGE);
        }
        storeInteger(number, key, storage, offset);
        return status;
    }

    /** 相対編成として引く。編成は翻訳時に決まっているので、ここは必ず当たる。 */
    private static RelativeDataSet relative(ProgramContext context, String name, String ddName) {
        if (context.neverOpened(name)) {
            return RelativeDataSet.at(context.catalog().resolve(ddName),
                    dev.cobolonjava.runtime.file.DataSetAttributes.standard());
        }
        return (RelativeDataSet) context.file(name, ddName);
    }

    /**
     * 直前に読み書きしたレコードの長さ (要件 FR-106)。
     *
     * <p>可変長では<b>長さそのものがデータである</b>。{@code RECORD IS VARYING ... DEPENDING ON}
     * の項目へ入れる値がこれである。
     */
    public static int recordLength(ProgramContext context, String name, String ddName) {
        return context.file(name, ddName).lastLength();
    }

    /** {@code CLOSE} (要件 FR-102)。 */
    public static byte[] close(ProgramContext context, String name, String ddName) {
        return close(context, name, ddName, false);
    }

    /**
     * 閉じる (要件 FR-102)。
     *
     * @param lock {@code WITH LOCK} と書かれたか。書かれていれば、この実行単位では
     *             <b>二度と開けない</b>。次に開こうとすると状態コード 38 が立つ
     */
    public static byte[] close(ProgramContext context, String name, String ddName,
                               boolean lock) {
        String status = context.file(name, ddName).close();
        if (lock) {
            context.lockFile(name);
        }
        return status(context, status);
    }

    /**
     * 巻を送って閉じる — {@code CLOSE ... REEL} / {@code UNIT} (要件 FR-102)。
     *
     * <p>これは<b>ファイルを閉じない</b>。磁気テープなら、いまの巻を外して次の巻へ
     * 移る指示であり、ファイルそのものは開いたままである。ディスク上のデータセットには
     * 巻がないので、位置も内容も動かさず、巻の操作は行われなかったことを表す
     * {@code 07} を返す (85 規格 VII-38, 4.2.4(3)F)。
     *
     * <p>閉じないので、続けて {@code WRITE} も {@code READ} もできる。CCVS85 の
     * SQ123A / SQ124A はまさにそれを見ている — {@code CLOSE ... UNIT} のあとに
     * 書き足し、開き直さずに読み進める。
     */
    public static byte[] closeReel(ProgramContext context, String name, String ddName) {
        DataSet file = context.file(name, ddName);
        if (!file.isOpen()) {
            return status(context, FileStatus.NOT_OPEN);
        }
        return status(context, file.nextVolume());
    }

    /**
     * 逆から読む — {@code OPEN INPUT ... REVERSED}。開けたときだけ呼ぶ。逆から読めるのは
     * 磁気テープだけである (QSAM の RDBACK)。ほかの媒体では 37 を返す。
     */
    public static byte[] reverse(byte[] opened, ProgramContext context, String name,
                                 String ddName) {
        if (!FileStatus.succeeded(context.codePage().decode(opened))) {
            return opened;
        }
        return status(context, context.file(name, ddName).reverse());
    }

    /**
     * 巻を戻さずに閉じる — {@code CLOSE ... WITH NO REWIND} (要件 FR-102)。
     *
     * <p>こちらは<b>閉じる</b>。違うのは、閉じたあとテープを巻き戻さないという点だけで
     * ある。ディスクには巻き戻しがないので閉じ方は変わらないが、巻の操作が行われな
     * かったことは {@code 07} で伝える (85 規格 VII-38, 4.2.4(3)F)。
     */
    public static byte[] closeNoRewind(ProgramContext context, String name, String ddName) {
        String status = context.file(name, ddName).close();
        if (context.catalog().isTape(ddName)) {
            // 磁気テープは巻き戻さずに閉じられる
            return status(context, status);
        }
        return status(context, FileStatus.OK.equals(status) ? FileStatus.NON_REEL : status);
    }

    /**
     * 小数点の右側にある {@code P} のぶんだけ 0 を足す (要件 FR-031, FR-060)。
     *
     * <p>{@code PICTURE} の {@code P} は<b>桁を数えるが記憶域は取らない</b>。
     * {@code S9PP} は 1 桁しか持たないが、表す値はその 100 倍である。転記の送り出し
     * 側になったときは「格納した数字の代わりに 0 を置いた代数値」を使う、と規格が
     * 決めている (85 規格 5.9.4)。200 を入れた {@code S9PP} を英数字へ移せば
     * {@code "200"} になる。
     *
     * @param zeros 足す 0 の数
     */
    public static byte[] withScalingZeros(byte[] digits, int zeros, CodePage codePage) {
        byte[] out = Arrays.copyOf(digits, digits.length + zeros);
        Arrays.fill(out, digits.length, out.length, codePage.digit(0));
        return out;
    }

    /**
     * 数字編集項目の中身から値を取り出す (要件 FR-060、de-editing)。
     *
     * <p>編集は「値 → 見せ方」の変換である。それを<b>逆にたどる</b>。通貨記号も
     * コンマも空白も値には関わらない。符号は {@code CR} / {@code DB} / {@code -} が
     * 表しており、そこだけを見る。
     *
     * <p>小数の桁数は<b>編集した項目の記述から翻訳時に決まる</b>。書かれた小数点の
     * 位置を数えないのは、浮動する記号や抑制で小数点が消えていることがあるためである。
     *
     * @param scale 編集した項目の小数の桁数
     */
    /** 外部浮動小数点の項目から値を取り出す。形が崩れていればデータ例外である。 */
    public static Decimal deEditFloating(Storage storage, int offset, int length, int implied,
                                         CodePage codePage) {
        String text = codePage.decode(read(storage, offset, length));
        java.math.BigDecimal value =
                dev.cobolonjava.runtime.picture.ExternalFloating.parse(text, implied);
        if (value == null) {
            throw new IllegalStateException(
                    "S0C7: not an external floating-point value: " + text);
        }
        return Decimal.parse(value.toPlainString());
    }

    public static Decimal deEdit(Storage storage, int offset, int length, int scale,
                                 CodePage codePage) {
        String text = codePage.decode(read(storage, offset, length));
        boolean negative = text.contains("CR") || text.contains("DB") || text.indexOf('-') >= 0;
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            }
        }
        if (digits.isEmpty()) {
            // 空白だけなら 0 である。BLANK WHEN ZERO がそう書く
            return Decimal.zero(scale);
        }
        Decimal value = Decimal.parse(
                new java.math.BigDecimal(new java.math.BigInteger(digits.toString()), scale)
                        .toPlainString());
        return negative ? negate(value) : value;
    }

    /** 外から立てる切り替えを動かす (要件 FR-135)。 */
    public static void setSwitch(ProgramContext context, int index, boolean on) {
        context.switchState(index, on);
    }

    /** 外から立てる切り替えが立っているか (要件 FR-135)。 */
    public static boolean switchState(ProgramContext context, int index) {
        return context.switchState(index);
    }

    /**
     * 行き先を書かない {@code GO TO} を通った (要件 FR-063)。
     *
     * <p>投げる例外を<b>返す</b>のは、呼ぶ側が {@code athrow} で投げるためである。
     * こちらで投げると、生成した命令列のあとが到達不能だと検証器に伝わらない。
     */
    public static RuntimeException unalteredGoTo(String paragraph) {
        return new UnalteredGoToException(paragraph);
    }

    /**
     * べき乗 (要件 FR-047)。
     *
     * <p>指数が<b>整数</b>なら、答えは正確に出る。掛け算を重ねるだけだからである。
     * 負のべきは逆数になるので、そこで割り切れなければ近似が入る。
     *
     * <p>指数が整数でなければ、答えは<b>近似である</b>。対数を通るほかない。
     * 底が負ならその答えは実数にならないので、そこは誤りとして止める。
     */
    public static Decimal power(Decimal base, Decimal exponent) {
        java.math.BigDecimal value = base.toBigDecimal();
        java.math.BigDecimal times = exponent.toBigDecimal();
        if (times.stripTrailingZeros().scale() <= 0) {
            int whole = times.stripTrailingZeros().intValueExact();
            if (whole >= 0) {
                return decimalOf(value.pow(whole));
            }
            if (value.signum() == 0) {
                throw new ArithmeticException("zero cannot be raised to a negative power");
            }
            return decimalOf(java.math.BigDecimal.ONE.divide(value.pow(-whole), APPROXIMATE));
        }
        if (value.signum() < 0) {
            throw new ArithmeticException(
                    "a negative number cannot be raised to a fractional power: " + value);
        }
        if (value.signum() == 0) {
            return Decimal.zero(0);
        }
        double result = Math.pow(value.doubleValue(), times.doubleValue());
        if (!Double.isFinite(result)) {
            throw new ArithmeticException("the result of exponentiation is not a number");
        }
        return decimalOf(new java.math.BigDecimal(result).round(APPROXIMATE));
    }

    /** {@link java.math.BigDecimal} から {@link Decimal} を作る。 */
    private static Decimal decimalOf(java.math.BigDecimal value) {
        java.math.BigDecimal trimmed = value.stripTrailingZeros();
        return Decimal.parse((trimmed.scale() < 0 ? trimmed.setScale(0) : trimmed)
                .toPlainString());
    }

    /**
     * 近似が入る計算の桁数。
     *
     * <p>組み込み関数と同じ 15 桁である。同じ根から出る値が場所によって違う桁数に
     * なると、突き合わせられなくなる。
     */
    private static final java.math.MathContext APPROXIMATE =
            new java.math.MathContext(15, java.math.RoundingMode.HALF_UP);

    /**
     * ファイル状態コードをバイト列にする。
     *
     * <p>{@code FILE STATUS} の項目は<b>2 文字の英数字</b>である。数値ではない。
     * 拡張コードに数字でないものがあるためである。
     */
    private static byte[] status(ProgramContext context, String status) {
        return context.codePage().encode(status);
    }

    /**
     * ファイル状態コードが成功を表すか (要件 FR-103)。
     *
     * <p>先頭が {@code 0} なら成功か軽微な注意である。{@code 1} で始まれば
     * ファイルの終わりであり、それ以外は誤りである。
     */
    public static boolean fileSucceeded(byte[] status, CodePage codePage) {
        return FileStatus.succeeded(codePage.decode(status));
    }

    /** ファイルの終わりかどうか。{@code AT END} の分岐に使う。 */
    public static boolean fileAtEnd(byte[] status, CodePage codePage) {
        return FileStatus.AT_END.equals(codePage.decode(status));
    }

    /**
     * 鍵に関する誤りかどうか (要件 FR-103)。{@code INVALID KEY} の分岐に使う。
     *
     * <p>順編成の {@code AT END} にあたるものが、鍵で引く編成ではこれである。
     */
    public static boolean fileInvalidKey(byte[] status, CodePage codePage) {
        return FileStatus.invalidKey(codePage.decode(status));
    }

    /**
     * {@code FILE STATUS} を書いていないファイルで異常が起きたときの扱い (要件 FR-104)。
     *
     * <p>黙って続けると、<b>読めていないデータで処理が進む</b>。異常終了させる。
     *
     * <p>ただし文に受け止める句が書いてあれば、そちらへ分岐するのが正しい。
     * {@code AT END} を書いた {@code READ} でファイルの終わりに来るのは誤りではない。
     *
     * @param atEndHandled      文に {@code AT END} が書かれているか
     * @param invalidKeyHandled 文に {@code INVALID KEY} が書かれているか
     */
    public static void checkFile(byte[] status, CodePage codePage, String name,
                                 boolean atEndHandled, boolean invalidKeyHandled) {
        if (fileFailed(status, codePage, atEndHandled, invalidKeyHandled)) {
            throw new FileOperationException(name, codePage.decode(status));
        }
    }

    /**
     * {@link #checkFile(byte[], CodePage, String, boolean, boolean)} と同じだが、領域を使い切った
     * ときの異常終了コードを割当てから決める (二次割当と区分かどうかで SD37 / SB37 / SE37、
     * 暫定判断 P-052)。
     */
    public static void checkFile(byte[] status, CodePage codePage, String name,
                                 boolean atEndHandled, boolean invalidKeyHandled,
                                 ProgramContext context) {
        if (fileFailed(status, codePage, atEndHandled, invalidKeyHandled)) {
            String decoded = codePage.decode(status);
            throw new FileOperationException(name, decoded,
                    FileStatus.NO_SPACE.equals(decoded) ? context.spaceAbendOf(name) : null);
        }
    }

    /**
     * 受け止め手のない異常かどうか (要件 FR-104, FR-105)。
     *
     * <p>{@code USE AFTER STANDARD ERROR PROCEDURE} を呼ぶかどうかの判定であり、
     * {@code FILE STATUS} を書いていないときに異常終了させるかどうかの判定でもある。
     * 文に受け止める句があれば、そちらへ分岐するのが正しい。
     */
    public static boolean fileFailed(byte[] status, CodePage codePage, boolean atEndHandled,
                                     boolean invalidKeyHandled) {
        String text = codePage.decode(status);
        if (FileStatus.succeeded(text)) {
            return false;
        }
        if (atEndHandled && FileStatus.AT_END.equals(text)) {
            return false;
        }
        return !(invalidKeyHandled && FileStatus.invalidKey(text));
    }

    /**
     * いまの開き方 (要件 FR-105)。
     *
     * <p>{@code USE ... ON INPUT} のように<b>開き方で指定した宣言節</b>が、
     * その入出力に効くかどうかを決めるために要る。
     *
     * @return {@link OpenMode} の並び順。開いていなければ {@code -1}
     */
    public static int fileMode(ProgramContext context, String name, String ddName) {
        OpenMode mode = context.file(name, ddName).mode();
        return mode == null ? -1 : mode.ordinal();
    }

    // ---- 整列と合併 ----

    /**
     * 整列作業ファイルを用意する (要件 FR-120)。
     *
     * <p>{@code SORT} のたびに作り直す。前の整列の中身が残っていてはならない。
     */
    public static void sortOpen(ProgramContext context, String work, SortKey[] keys) {
        context.sortWork(work, List.of(keys));
    }

    /** 照合順序を決めて用意する (要件 FR-054, FR-120)。 */
    public static void sortOpen(ProgramContext context, String work, SortKey[] keys,
                                CollatingSequence sequence) {
        context.sortWork(work, List.of(keys), sequence);
    }

    /** {@code RELEASE} (要件 FR-120)。レコードを 1 つ渡す。 */
    public static void release(ProgramContext context, String work, Storage storage, int offset,
                               int length) {
        context.sortWork(work).release(read(storage, offset, length));
    }

    /** 並べ替える (要件 FR-120)。安定であり、鍵が等しいレコードは入れた順のまま残る。 */
    public static void sortRecords(ProgramContext context, String work) {
        context.sortWork(work).sort();
    }

    /**
     * {@code RETURN} (要件 FR-120)。
     *
     * @return 返すものがなければ {@code false}。{@code AT END} の分岐に使う
     */
    public static boolean sortReturn(ProgramContext context, String work, Storage storage,
                                     int offset, int length) {
        byte[] record = new byte[length];
        if (!context.sortWork(work).next(record)) {
            return false;
        }
        storage.view(offset, length).setBytes(record);
        return true;
    }

    /**
     * {@code USING} のファイルを読み込む (要件 FR-120, FR-121)。
     *
     * <p>開いて全部読んで閉じるまでを行う。整列の入力にするファイルは、そのために
     * <b>プログラムが開いてはならない</b>ことになっている。開け閉めもこちらの仕事である。
     */
    public static void sortUsing(ProgramContext context, String work, String name, String ddName,
                                 int organization, int format, int recordLength) {
        DataSet file = context.file(name, ddName, Organization.values()[organization],
                RecordFormat.values()[format], recordLength);
        SortWork sort = context.sortWork(work);
        String status = file.open(OpenMode.INPUT, false);
        if (!FileStatus.succeeded(status)) {
            throw new FileOperationException(name, status);
        }
        byte[] record = new byte[recordLength];
        while (FileStatus.succeeded(file.read(record))) {
            sort.release(record);
        }
        file.close();
    }

    /** {@code GIVING} のファイルへ書き出す (要件 FR-120, FR-121)。 */
    public static void sortGiving(ProgramContext context, String work, String name, String ddName,
                                  int organization, int format, int recordLength) {
        DataSet file = context.file(name, ddName, Organization.values()[organization],
                RecordFormat.values()[format], recordLength);
        String status = file.open(OpenMode.OUTPUT, false);
        if (!FileStatus.succeeded(status)) {
            throw new FileOperationException(name, status);
        }
        byte[] record = new byte[recordLength];
        SortWork sort = context.sortWork(work);
        // GIVING に複数のファイルを書けば、どれにも同じレコードが全部入る (要件 FR-120)
        sort.rewind();
        while (sort.next(record)) {
            file.write(record);
        }
        file.close();
    }

    // ---- ACCEPT ----

    /**
     * 日付と時刻の特殊レジスタ (要件 FR-060、テスト時の固定は FR-204)。
     *
     * <p>返すのは<b>符号なし整数の表示形式</b>のバイト列である。受け取る項目が英数字なら
     * 数字がそのまま並び、数値なら {@link #asInteger} で整数として読まれる。
     */
    public static byte[] register(ProgramContext context, String form) {
        return SpecialRegisters.valueOf(SpecialRegisters.Form.valueOf(form), context.clock(),
                context.codePage());
    }

    /**
     * {@code ACCEPT} の送出側の 1 レコードの桁数 (要件 FR-090)。
     *
     * <p>ホストの {@code SYSIN} は 80 桁のレコードの並びである。読んだ 1 行はここまで
     * 空白で埋め、超えた分は切り捨てる。
     *
     * <p>この桁数は<b>検査スイートが証拠を出している</b>。NC204M の ACC-TEST-F1-13 は
     * 200 桁の項目を 1 回の {@code ACCEPT} で埋め、期待する中身の 0 桁目・80 桁目・
     * 160 桁目に {@code D} を置いている。3 本のレコードの<b>先頭</b>である。
     */
    public static final int ACCEPT_RECORD = 80;

    /**
     * {@code ACCEPT} が読む送出データ (要件 FR-060, FR-090)。
     *
     * <p>受取項目が 1 レコードに収まらなければ、<b>収まるまでレコードを読む</b>。
     * 200 桁の項目なら 80 桁を 3 本読む。読んだ文字は実行時のコードページのバイト列へ
     * 直す。受け取る項目への詰め方は普通の転記と同じである。
     *
     * <p>入力が尽きたらそこで止める。1 本も読めなければ長さ 0 のバイト列になり、
     * 英数字なら空白で埋まり、数字なら {@code 0} になる (暫定判断 P-083)。
     *
     * @param length 受取項目のバイト長
     */
    public static byte[] acceptLine(ProgramContext context, int length) {
        if (length <= ACCEPT_RECORD) {
            return context.codePage().encode(context.readLine());
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (int taken = 0; taken < length; taken += ACCEPT_RECORD) {
            String line = context.readLine();
            if (line.isEmpty()) {
                break;
            }
            byte[] record = new byte[ACCEPT_RECORD];
            // 短い札は<b>コードページの空白</b>で埋める。0x00 で埋めると、次の札が
            // 81 桁目から始まるところまでは合っていても中身が別物になる
            Arrays.fill(record, context.codePage().space());
            byte[] typed = context.codePage().encode(line);
            System.arraycopy(typed, 0, record, 0,
                    Math.min(typed.length, ACCEPT_RECORD));
            out.write(record, 0, ACCEPT_RECORD);
        }
        return out.toByteArray();
    }

    /**
     * バイト列を符号なし整数として読む。
     *
     * <p>{@code ACCEPT} の送出側は<b>符号なし整数の表示形式</b>と決まっている。
     * 数値項目が受け取るときはこれを通す。
     *
     * <p>入力が尽きていれば<b>長さ 0 のバイト列</b>が来る。桁が 1 つも無いということ
     * なので {@code 0} とする。英数字の受取項目はすでに同じ扱いになっていて、
     * 長さ 0 の入力は転記の規則どおり空白で埋まる。数値だけ例外を投げると、
     * <b>そのプログラムの残りの検査がまとめて消える</b> (暫定判断 P-083)。
     */
    public static Decimal asInteger(byte[] bytes, CodePage codePage) {
        if (bytes.length == 0) {
            return Decimal.zero(0);
        }
        return ZonedDecimal.decode(bytes, 0, SignPosition.UNSIGNED, codePage, NumProcMode.NOPFD);
    }

    // ---- 副プログラムの呼び出し ----

    /** 明示的な外部形式 {@code PERFORM SECTION} のhookへ入る。 */
    public static ProcedureBoundary beforeProcedure(
            ProgramContext context, String program, String section, String caller,
            String sourceFile, int sourceLine, Storage storage, DataView[] arguments) {
        return context.beforeProcedure(ProcedureId.section(program, section), caller,
                sourceFile, sourceLine, storage, arguments);
    }

    /** hookが実物のSECTIONを動かすよう要求したか。 */
    public static boolean proceedProcedure(ProcedureBoundary boundary) {
        return boundary.decision() == ProcedureDecision.PROCEED;
    }

    /** SECTIONまたはMockが正常に戻ったことをhookへ通知する。 */
    public static void afterProcedure(ProcedureBoundary boundary, boolean real) {
        boundary.hook().after(boundary.invocation(),
                real ? ProcedureOutcome.REAL_RETURN : ProcedureOutcome.MOCK_RETURN);
    }

    /** 実物のSECTIONが制御例外または障害で抜けたとき、元の例外を保って通知する。 */
    public static Throwable afterProcedureFailure(ProcedureBoundary boundary, Throwable primary) {
        try {
            ProcedureOutcome outcome;
            if (primary instanceof ProgramReturn) {
                outcome = ProcedureOutcome.GOBACK;
            } else if (primary instanceof ProgramStop) {
                outcome = ProcedureOutcome.STOP_RUN;
            } else if (primary instanceof Abend) {
                outcome = ProcedureOutcome.ABEND;
            } else {
                outcome = ProcedureOutcome.THREW;
            }
            boundary.hook().after(boundary.invocation(), outcome);
        } catch (Throwable hookFailure) {
            primary.addSuppressed(hookFailure);
        }
        return primary;
    }

    /**
     * {@code CALL} (要件 FR-080, FR-081)。
     *
     * <p>呼び先は名前ごとに 1 つだけ作って持ち続ける。COBOL では<b>副プログラムの
     * 作業場所は呼び出しをまたいで残る</b>ためである。
     *
     * <p>{@code GOBACK} と手続き部の終わりはここで受け止める。{@code STOP RUN} は
     * 受け止めない。<b>どこまで抜けるかが違う</b>のがこの 2 つの違いである。
     *
     * @param loader 呼ぶ側のクラスを読み込んだもの。生成クラスは同じところにある
     * @throws ProgramNotFoundException 呼び先が見つからない場合
     */
    public static void call(ProgramContext context, String name, ClassLoader loader,
                            DataView[] arguments) {
        invoke(context, name, context.resolve(name, loader), arguments);
    }

    /** 静的な CALL の作業域は CANCEL では解放しない。 */
    public static void callStatic(ProgramContext context, String name, ClassLoader loader,
                                  DataView[] arguments) {
        ProgramContext.Loaded target = context.resolve(name, loader);
        context.retainStatic(name);
        invoke(context, name, target, arguments);
    }

    private static void invoke(ProgramContext context, String name, ProgramContext.Loaded target,
                               DataView[] arguments) {
        target.validateArguments(arguments);
        context.enterCall(name, target.storage(), target.program().storageMap(), target.program());
        try {
            target.program().run(target.storage(), context, arguments);
        } catch (ProgramReturn returned) {
            // 呼ばれた側が戻っただけである
        } catch (ProgramControlTransfer transfer) {
            // subsystemの正常な非局所移送。呼ばれた側の入口だけを抜いて呼出元へ伝える
            context.leave();
            throw transfer;
        }
        // 異常終了で抜けたときは積まれたまま残す (要件 FR-142)
        context.leave();
        if (target.program().initialProgram()) {
            // 初期プログラムは次に呼ばれたとき初期状態から始まる。戻るたびに忘れればそうなる。
            // 再帰の途中 (同じ名前がまだ積まれている) で忘れると外側の作業場所を失うが、
            // 初期プログラムは再帰できない決まりである
            context.forget(name);
        }
    }

    /** 動的な {@code CALL}。呼び先の名前をデータ項目から読む。 */
    public static void call(ProgramContext context, byte[] name, ClassLoader loader,
                            DataView[] arguments) {
        call(context, context.codePage().decode(name).trim(), loader, arguments);
    }

    /**
     * CALL先から戻った非局所transferが現在のprogram宛てなら段落番号へ戻す。
     * さらに外側のprogram宛てなら、そのCALL境界までsignalを伝播する。
     */
    public static int resumeTransfer(ProgramContext context, ProgramTargetTransfer transfer) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(transfer, "transfer");
        if (!transfer.ownedBy(context.currentInvocationToken())) {
            throw transfer;
        }
        return transfer.target();
    }

    /**
     * 囲む側の {@code USE GLOBAL} 宣言節を動かす (要件 FR-091, FR-105)。
     *
     * <p>受け止め手のない入出力の異常が起きたときだけ通る。判定は呼ぶ側が
     * {@code fileFailed} で済ませてある。
     *
     * @param owner 宣言節を書いたプログラムの名前
     */
    public static void globalDeclarative(ProgramContext context, String owner,
                                         int from, int through) {
        context.performGlobal(owner, from, through);
    }

    /**
     * {@code CANCEL} (要件 FR-083)。
     *
     * <p>読み込んだ副プログラムを忘れる。次に呼ばれたときは<b>作業場所が初期状態から</b>
     * 始まる。呼んでいないプログラムを取り消しても誤りではない。
     */
    public static void cancel(ProgramContext context, String name) {
        context.cancel(name);
    }

    /** 動的な {@code CANCEL}。取り消す名前をデータ項目から読む。 */
    public static void cancel(ProgramContext context, byte[] name) {
        cancel(context, context.codePage().decode(name).trim());
    }

    /**
     * {@code BY CONTENT} の引数。
     *
     * <p>写しを渡す。呼ばれた側が書き換えても<b>呼ぶ側には届かない</b>。
     * これが {@code BY REFERENCE} との違いである。
     */
    public static DataView byContent(Storage storage, int offset, int length) {
        return Storage.copyOf(read(storage, offset, length)).whole();
    }

    /** 翻訳時に決まったバイト列を {@code BY CONTENT} で渡す。 */
    public static DataView byContent(byte[] bytes) {
        return Storage.copyOf(bytes).whole();
    }

    /** {@code BY REFERENCE} の引数。呼ぶ側の領域をそのまま渡す。 */
    public static DataView byReference(Storage storage, int offset, int length) {
        return storage.view(offset, length);
    }

    /** 引数の並びを作る。 */
    public static DataView[] arguments(DataView... views) {
        return views;
    }

    /**
     * {@code USING} の {@code index} 番目に渡された領域 (要件 FR-141)。
     *
     * <p>呼ぶ側が渡していなければ<b>そこで打ち切る</b>。ホストでは連絡節の項目は呼ぶ側の
     * 領域を指す仕掛け (BLL) だけを持ち、渡されていなければその仕掛けの中身が定まらない。
     * 運が悪ければ自分の持ち場の外を指し、{@code S0C4} で終わる。運がよければ何かが読めて
     * <b>誤った値のまま処理が進む</b>。
     *
     * <p>ここでは必ず {@code S0C4} で終わることにした。定まらない挙動を再現するより、
     * 誤りを誤りとして見せるほうがよいという判断である (要件 FR-205 の安全側)。
     *
     * @param item 診断に出す項目の名前
     */
    public static DataView linkage(DataView[] arguments, int index, String item) {
        if (arguments == null || index >= arguments.length || arguments[index] == null) {
            throw new Abend(AbendCode.S0C4,
                    "the caller did not pass an argument, and no address was set, for " + item);
        }
        return arguments[index];
    }

    public static DataView linkage(ProgramContext context, DataView[] arguments, int index, String item) {
        DataView view = linkage(arguments, index, item);
        if (AddressSpace.of(context).isReleased(view.storage())) {
            throw new Abend(AbendCode.S0C4, "storage has been freed for " + item);
        }
        return view;
    }

    /**
     * 連絡節の番地を置く枠 (設計 85 §6、暫定判断 P-150)。
     *
     * <p>USING に並べた引数を写し、USING に並ばない連絡節の 01 のために空の枠を足す。{@code SET ADDRESS OF} は
     * 枠を書き換えるので、呼ぶ側の配列を変えないよう写す。枠に入る view は呼ぶ側と同じなので、書き込みは届く。
     */
    public static DataView[] linkageSlots(DataView[] arguments, int size) {
        int passed = arguments == null ? 0 : arguments.length;
        DataView[] slots = new DataView[Math.max(size, passed)];
        if (passed > 0) {
            System.arraycopy(arguments, 0, slots, 0, passed);
        }
        return slots;
    }

    /**
     * {@code SET ptr TO ADDRESS OF 連絡節の 01}。渡されていなければ NULL を置く。
     *
     * <p>{@code OMITTED} で呼ばれた側は、こうして番地を NULL と比べて「渡されたか」を調べる。
     * 項目の中身を読むのと違い、番地を取るだけなら打ち切る理由が無い。
     */
    public static void setAddressOfLinkage(Storage target, int targetOffset, ProgramContext context,
                                           DataView[] arguments, int index) {
        DataView passed = arguments == null || index >= arguments.length ? null : arguments[index];
        if (passed == null) {
            target.view(targetOffset, 4).setBytes(new byte[4]);
            return;
        }
        setAddressOf(target, targetOffset, context, passed.storage(), passed.offset());
    }

    /**
     * {@code SET 手続きポインタ TO ENTRY 名前}。
     *
     * <p>入口の名前に振った番号を頭の 4 byte に置く。手続きポインタの残りの 4 byte は 0 である。
     * 番号はこの実行単位の中でだけ意味を持つ。ホストの番地ではない (暫定判断 P-150 と同じ扱い)。
     * 入口を探すのは呼ぶときである。
     */
    public static void setEntry(Storage target, int offset, int length, ProgramContext context,
                                String name) {
        int number = AddressSpace.of(context).entryOf(name.trim());
        byte[] value = new byte[length];
        value[0] = (byte) (number >>> 24);
        value[1] = (byte) (number >>> 16);
        value[2] = (byte) (number >>> 8);
        value[3] = (byte) number;
        target.view(offset, length).setBytes(value);
    }

    /** 入口の名前をデータ項目から読む {@code SET ... TO ENTRY}。 */
    public static void setEntry(Storage target, int offset, int length, ProgramContext context,
                                byte[] name) {
        setEntry(target, offset, length, context, context.codePage().decode(name));
    }

    /**
     * 手続きポインタ・関数ポインタ越しの {@code CALL}。
     *
     * <p>NULL のポインタや、{@code SET ... TO ENTRY} で置いたのでない値で呼べば、ホストでは
     * 番地 0 や壊れた番地へ分岐して {@code S0C1} / {@code S0C4} で終わる。ここでは S0C4 にする。
     *
     * @param pointer ポインタの中身。頭の 4 byte が入口の番号である
     */
    public static void callEntry(ProgramContext context, byte[] pointer, ClassLoader loader,
                                 DataView[] arguments) {
        int number = ((pointer[0] & 0xFF) << 24) | ((pointer[1] & 0xFF) << 16)
                | ((pointer[2] & 0xFF) << 8) | (pointer[3] & 0xFF);
        String name = AddressSpace.of(context).entryNamed(number);
        if (name == null) {
            throw new Abend(AbendCode.S0C4, "CALL through a procedure pointer that holds X'"
                    + String.format("%08X", number) + "', which is not an entry set by SET ... TO ENTRY");
        }
        call(context, name, loader, arguments);
    }

    /**
     * 呼び出し 1 回ぶんの LOCAL-STORAGE を作り、枠に置く。
     *
     * <p>初期イメージのうち LOCAL-STORAGE の範囲だけを写す。写しは呼び出しごとに別なので、
     * 前の呼び出しの値は残らず、再帰した呼び出しどうしも互いを壊さない。
     *
     * @param slot    置く枠の番号
     * @param initial プログラムの初期イメージ
     * @param from    LOCAL-STORAGE の始まり
     * @param length  LOCAL-STORAGE の長さ
     * @return 枠を足した配列。渡された配列は書き換えない
     */
    public static DataView[] withLocalStorage(DataView[] slots, int slot, byte[] initial,
                                              int from, int length) {
        int passed = slots == null ? 0 : slots.length;
        DataView[] out = new DataView[Math.max(passed, slot + 1)];
        if (passed > 0) {
            System.arraycopy(slots, 0, out, 0, passed);
        }
        out[slot] = Storage.copyOf(java.util.Arrays.copyOfRange(initial, from, from + length))
                .whole();
        return out;
    }

    /** この呼び出しの LOCAL-STORAGE。 */
    public static Storage localStorage(DataView[] slots, int slot) {
        return slots[slot].storage();
    }

    /**
     * 副入口の引数を、連絡節の項目の枠へ並べ替える。
     *
     * @param slots {@code slots[i]} は、i 番目の引数を受ける項目の枠の番号
     * @param size  枠の数
     */
    public static DataView[] entrySlots(DataView[] arguments, int[] slots, int size) {
        DataView[] out = new DataView[size];
        int passed = arguments == null ? 0 : arguments.length;
        for (int i = 0; i < slots.length && i < passed; i++) {
            out[slots[i]] = arguments[i];
        }
        return out;
    }

    /** {@code SET ptr TO ADDRESS OF 項目}。項目の記憶域と位置に振った番号を POINTER の 4 byte に置く。 */
    public static void setAddressOf(Storage target, int targetOffset, ProgramContext context, Storage storage,
                                    int offset) {
        int address = AddressSpace.of(context).addressOf(storage, offset);
        target.view(targetOffset, 4).setBytes(new byte[] {
            (byte) (address >>> 24), (byte) (address >>> 16), (byte) (address >>> 8), (byte) address});
    }

    public static void allocate(ProgramContext context, DataView[] slots, int index, Decimal size,
                                byte[] initial, Storage returning, int returningOffset) {
        int length;
        try {
            length = size.toBigDecimal().max(java.math.BigDecimal.ZERO)
                    .setScale(0, java.math.RoundingMode.CEILING).intValueExact();
        } catch (ArithmeticException invalid) {
            throw new Abend(AbendCode.S0C4, "ALLOCATE size exceeds supported storage");
        }
        DataView destination = returning == null ? null : returning.view(returningOffset, 4);
        DataView allocated = null;
        int address = 0;
        if (length > 0) {
            Storage storage = Storage.allocate(length);
            if (initial != null) {
                System.arraycopy(initial, 0, storage.array(), 0, length);
            }
            AddressSpace space = AddressSpace.of(context);
            address = space.addressOf(storage, 0);
            space.allocated(storage);
            allocated = storage.whole();
        }
        if (index >= 0) {
            slots[index] = allocated;
        }
        if (destination != null) {
            destination.setBytes(java.nio.ByteBuffer.allocate(4).putInt(address).array());
        }
    }

    public static void free(ProgramContext context, Storage pointer, int offset) {
        DataView field = pointer.view(offset, 4);
        if (AddressSpace.of(context).free(dataPointer(pointer, offset))) {
            field.fill((byte) 0);
        }
    }

    /** {@code SET ptr UP BY / DOWN BY n}。 */
    public static void stepPointer(Storage storage, int offset, Decimal amount, int down) {
        int bytes = toInt(amount);
        int address = dataPointer(storage, offset);
        storage.view(offset, 4).setBytes(java.nio.ByteBuffer.allocate(4)
                .putInt(down != 0 ? address - bytes : address + bytes).array());
    }

    public static int dataPointer(Storage storage, int offset) {
        return java.nio.ByteBuffer.wrap(storage.array(), offset, 4).getInt();
    }

    public static int storageAddress(ProgramContext context, Storage storage, int offset) {
        return AddressSpace.of(context).addressOf(storage, offset);
    }

    public static int linkageAddress(ProgramContext context, DataView[] arguments, int index) {
        DataView view = index >= 0 && index < arguments.length ? arguments[index] : null;
        return view == null ? 0 : storageAddress(context, view.storage(), view.offset());
    }

    /**
     * {@code SET ADDRESS OF 連絡節 TO ptr}。POINTER が NULL なら null (番地を外す) を返す。
     * この実行単位で振った番号でなければ、ホストで壊れた番地を使うのと同じに S0C4 で止める。
     */
    public static DataView addressed(ProgramContext context, Storage pointer, int pointerOffset, int length,
                                     String item) {
        int address = dataPointer(pointer, pointerOffset);
        if (address == 0) {
            return null;
        }
        AddressSpace.Location location = AddressSpace.of(context).locate(address);
        if (location == null) {
            throw new Abend(AbendCode.S0C4, "POINTER value X'" + String.format("%08X", address)
                    + "' does not address storage of this run unit for " + item);
        }
        return addressView(location.storage(), location.offset(), length, item);
    }

    /** {@code SET ADDRESS OF 連絡節 TO ADDRESS OF 項目}。記憶域の端を越える長さなら S0C4。 */
    public static DataView addressView(Storage storage, int offset, int length, String item) {
        if (offset < 0 || length < 0 || (long) offset + length > storage.size()) {
            throw new Abend(AbendCode.S0C4, "the address set for " + item + " does not cover " + length + " bytes");
        }
        return storage.view(offset, length);
    }

    // ---- SSRANGE の検査 ----

    /**
     * 添字が {@code 1..occurs} に収まっているか検査する (要件 FR-024)。
     *
     * <p>値をそのまま返すのは、位置の計算の<b>途中に挟める</b>ようにするためである。
     * 検査のために計算を組み替えると、指定がないときの命令列まで変わってしまう。
     *
     * @param name 診断に出す項目の名前
     * @return 渡された添字
     */
    public static int checkSubscript(int value, int occurs, String name) {
        if (value < 1 || value > occurs) {
            throw new RangeCheckException("subscript " + value + " is outside 1.." + occurs
                    + " for " + name);
        }
        return value;
    }

    /**
     * 部分参照が項目の中に収まっているか検査する (要件 FR-026)。
     *
     * @param leftmost 開始位置 (1 起点)
     * @param length   長さ
     * @param size     項目の長さ
     * @param name     診断に出す項目の名前
     * @return 渡された開始位置
     */
    public static int checkRefMod(int leftmost, int length, int size, String name) {
        if (leftmost < 1 || leftmost > size) {
            throw new RangeCheckException("reference modification starts at " + leftmost
                    + " which is outside 1.." + size + " for " + name);
        }
        if (length < 1 || length > size - leftmost + 1) {
            throw new RangeCheckException("reference modification of length " + length
                    + " at " + leftmost + " runs past the end of " + name
                    + " (" + size + " bytes)");
        }
        return leftmost;
    }

    /** 関数を一度評価して得たバイト列から、1 起点の文字位置で部分参照する。 */
    public static byte[] sliceFunctionResult(byte[] value, int start, int length,
                                             boolean toEnd, int width, String name) {
        int size = value.length / width;
        if (toEnd && start >= 1 && start <= size) {
            length = size - start + 1;
        }
        checkRefMod(start, length, size, name);
        int from = (start - 1) * width;
        return Arrays.copyOfRange(value, from, from + length * width);
    }

    // ---- 算術 ----

    public static Decimal add(Decimal left, Decimal right) {
        return left.add(right);
    }

    public static Decimal subtract(Decimal left, Decimal right) {
        return left.subtract(right);
    }

    public static Decimal multiply(Decimal left, Decimal right) {
        return left.multiply(right);
    }

    /**
     * 除算。
     *
     * <p>商の桁数は<b>受取項目の小数部に合わせる</b>。除算だけは結果の桁数が
     * 被演算子から決まらないため、受取側を見て決めるほかない。
     */
    public static Decimal divide(Decimal dividend, Decimal divisor, int scale,
                                 CobolRounding rounding) {
        return Arithmetic.divide(dividend, divisor, scale, rounding);
    }

    public static Decimal negate(Decimal value) {
        return value.negate();
    }

    /**
     * 中間結果を指定の小数桁へ切り捨てる (要件 FR-047)。
     *
     * <p>中間結果の総桁数が上限を超えたときにだけ呼ばれる。丸めるのは受取項目へ
     * 格納する最後の 1 回だけであり、途中は切り捨てる。
     */
    public static Decimal truncate(Decimal value, int scale) {
        return value.rescale(scale, CobolRounding.TRUNCATION);
    }

    /**
     * {@code DIVIDE ... REMAINDER} の剰余 (要件 FR-044)。
     *
     * <p>剰余は<b>切り捨てた商</b>から求める。{@code ROUNDED} を書いても、剰余の計算に
     * 使う商は丸めない。丸めた商から求めると、商と剰余を足し戻したときに元の値にならない。
     *
     * @param quotientScale 商を受け取る項目の小数桁。ここで商を切り捨てる
     */
    public static Decimal remainder(Decimal dividend, Decimal divisor, int quotientScale) {
        return dividend.remainder(divisor, quotientScale);
    }

    /** 除数が 0 かどうか。{@code ON SIZE ERROR} つきの除算で、割る前に見る。 */
    public static boolean isZero(Decimal value) {
        return value.isZero();
    }

    /**
     * {@code ON SIZE ERROR} つきの格納。
     *
     * <p>桁に収まらなければ<b>受取項目を変えず</b>に {@code true} を返す。
     * 指定がないときとの違いは、あふれたときに受取項目へ何が残るかである。
     */
    public static boolean storeChecked(Decimal value, NumericItem target, Storage storage,
                                       int offset, CobolRounding rounding) {
        return Arithmetic.storeChecked(target, storage.view(offset, target.byteLength()),
                value, rounding);
    }

    /**
     * 浮動小数点項目 ({@code COMP-1} は 4 バイト、{@code COMP-2} は 8 バイト) を読む (要件 FR-032)。
     *
     * <p>HFP の値は有限の 2 進小数なので、10 進へ<b>厳密に</b>直せる。近似は入れない。
     */
    public static Decimal readFloat(Storage storage, int offset, int length) {
        java.math.BigDecimal value = floating(length).decode(read(storage, offset, length));
        return Decimal.parse(value.stripTrailingZeros().toPlainString());
    }

    /** 浮動小数点項目へ格納する。表せない桁は切り捨てる (暫定判断 P-018)。 */
    public static void storeFloat(Decimal value, Storage storage, int offset, int length) {
        storage.view(offset, length).setBytes(floating(length).encode(value.toBigDecimal()));
    }

    public static void storeFloatNearest(Decimal value, Storage storage, int offset, int length) {
        storage.view(offset, length).setBytes(
                floating(length).encodeNearest(value.toBigDecimal()));
    }

    private static dev.cobolonjava.runtime.item.FloatingItem floating(int length) {
        return switch (length) {
            case 4 -> dev.cobolonjava.runtime.item.FloatingItem.comp1();
            case 8 -> dev.cobolonjava.runtime.item.FloatingItem.comp2();
            default -> throw new IllegalArgumentException("floating-point item must be 4 or 8 bytes: " + length);
        };
    }

    /** 算術文の結果を受取項目へ格納する。上位桁は黙って切り捨てられる。 */
    public static void store(Decimal value, NumericItem target, Storage storage, int offset,
                             CobolRounding rounding) {
        Arithmetic.store(target, storage.view(offset, target.byteLength()), value, rounding);
    }

    /**
     * 算術文の結果を数字編集項目へ格納する (要件 FR-041)。
     *
     * <p>{@code GIVING} と {@code COMPUTE} の受取側は数字編集項目でもよい。
     * 丸めるのは<b>編集の前</b>である。編集は桁を絵に当てはめるだけの処理であり、
     * どちら向きに丸めるかを知らないからである。
     */
    public static void storeEdited(Decimal value, Picture target, Storage storage, int offset,
                                   CobolRounding rounding, CodePage codePage) {
        Move.toNumericEdited(value.rescale(target.scale(), rounding), target,
                storage.view(offset, target.size()), codePage);
    }

    /**
     * {@code ON SIZE ERROR} つきの、数字編集項目への格納。
     *
     * <p>桁に収まらなければ<b>受取項目を変えず</b>に {@code true} を返す。
     * 収まるかどうかを見るのは絵の桁数であり、編集用の文字は数えない。
     */
    public static boolean storeEditedChecked(Decimal value, Picture target, Storage storage,
                                             int offset, CobolRounding rounding,
                                             CodePage codePage) {
        Decimal rounded = value.rescale(target.scale(), rounding);
        if (!rounded.fitsInDigits(target.digits(), target.scale())) {
            return true;
        }
        Move.toNumericEdited(rounded, target, storage.view(offset, target.size()), codePage);
        return false;
    }

    /**
     * 英数字項目を数値として読む。
     *
     * <p>参照実装は英数字項目から数値項目への転記で、送出側を<b>符号なしの整数</b>として
     * 扱う。ゾーン 10 進の復号をそのまま使う。
     */
    public static Decimal readAsInteger(Storage storage, int offset, int length,
                                        CodePage codePage) {
        return ZonedDecimal.decode(read(storage, offset, length), 0,
                SignPosition.UNSIGNED, codePage, NumProcMode.NOPFD);
    }
}
