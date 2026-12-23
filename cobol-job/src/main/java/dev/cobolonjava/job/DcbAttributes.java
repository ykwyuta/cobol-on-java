package dev.cobolonjava.job;

import dev.cobolonjava.runtime.file.RecordFormat;

/**
 * {@code DD} が言ったレコードの記述 ({@code RECFM} / {@code LRECL} / {@code DCB}、暫定判断 P-206)。
 *
 * @param format 書いていなければ {@code null}
 * @param length {@code LRECL}。書いていなければ {@code 0}。可変長では RDW の 4 バイトを含む
 * @param model  {@code DCB=データセット名} の名前。書いていなければ {@code null}。{@code format} と
 *               {@code length} を書いていないところだけを、ジョブを動かすときにここから写す
 */
public record DcbAttributes(RecordFormat format, int length, String model) {

    /** 何も言わない記述。 */
    public static final DcbAttributes NONE = new DcbAttributes(null, 0, null);

    public boolean isEmpty() {
        return format == null && length == 0 && model == null;
    }

    /** 自分が言っていないところを、ほかの記述で埋める。 */
    public DcbAttributes orElse(DcbAttributes other) {
        return new DcbAttributes(format == null ? other.format : format,
                length == 0 ? other.length : length, model == null ? other.model : model);
    }

    /** 覚え書きに書く長さ。可変長の {@code LRECL} は RDW を含み、覚え書きは含まない。 */
    int dataLength(RecordFormat actual) {
        return length > 0 && actual == RecordFormat.VARIABLE ? length - 4 : length;
    }
}
