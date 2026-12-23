package dev.cobolonjava.runtime.interop;

import dev.cobolonjava.runtime.codepage.CodePage;
import dev.cobolonjava.runtime.file.DataSetAllocation;
import dev.cobolonjava.runtime.file.DataSetAttributes;
import dev.cobolonjava.runtime.file.DataSetIoException;
import dev.cobolonjava.runtime.file.FileStatus;
import dev.cobolonjava.runtime.file.RecordFormat;
import dev.cobolonjava.runtime.file.RecordFraming;
import dev.cobolonjava.runtime.program.FileOperationException;
import dev.cobolonjava.runtime.program.ProgramContext;
import dev.cobolonjava.runtime.storage.DataView;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** JCL のステップとして動くシステムのプログラムが、DD を読み書きする下支え。 */
public final class StepFiles {

    private StepFiles() {
    }

    /** {@code PARM=} の中身。無ければ空。 */
    public static String parm(ProgramContext context, DataView[] arguments) {
        if (arguments.length == 0 || arguments[0] == null) {
            return "";
        }
        byte[] bytes = arguments[0].toByteArray();
        int length = Math.min((bytes[0] & 0xFF) << 8 | bytes[1] & 0xFF, bytes.length - 2);
        return context.codePage().decode(java.util.Arrays.copyOfRange(bytes, 2, 2 + length));
    }

    /**
     * データセットの原文を行にする。
     *
     * <p>覚え書き (サイドカー) が無ければ、UTF-8 の行として読めるファイルはそのまま読み、ほかは
     * 80 byte の固定長として読む。手元の原文をそのままライブラリに置けるようにするためである。
     */
    public static String text(ProgramContext context, Path path) {
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(path);
        } catch (IOException e) {
            throw new DataSetIoException("read", path, e);
        }
        CodePage codePage = context.codePage();
        Path described = Files.exists(DataSetAttributes.sidecarOf(path)) || path.getParent() == null
                ? path : path.getParent();
        DataSetAttributes attributes = new DataSetAttributes(RecordFormat.FIXED, LoadModule.RECORD_LENGTH, codePage);
        if (Files.exists(DataSetAttributes.sidecarOf(described))) {
            attributes = DataSetAttributes.read(described, attributes);
        } else {
            String plain = utf8Lines(bytes);
            if (plain != null) {
                return plain;
            }
        }
        StringBuilder out = new StringBuilder();
        for (byte[] record : RecordFraming.split(bytes, attributes, false).records()) {
            out.append(attributes.codePage().decode(record).stripTrailing()).append('\n');
        }
        return out.toString();
    }

    private static String utf8Lines(byte[] bytes) {
        boolean lines = false;
        for (byte value : bytes) {
            lines |= value == '\n';
        }
        if (!lines) {
            return null;
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException binary) {
            return null;
        }
    }

    /** {@code SYSPRINT} へ 1 行書く。結び付けがなければ実行時の出力へ回す。 */
    public static void print(ProgramContext context, String line) {
        if (!context.catalog().isAssigned("SYSPRINT")) {
            context.display(context.codePage().encode(line), true, false);
            return;
        }
        Path path = context.catalog().resolve("SYSPRINT");
        try {
            Files.write(path, printable(context.codePage(), line + "\n"), StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new DataSetIoException("write", path, e);
        }
        new DataSetAttributes(RecordFormat.LINE, 132, context.codePage()).write(path);
    }

    /** 診断には原文の文字がそのまま入る。code page に無い文字で、翻訳のステップを落とさない。 */
    private static byte[] printable(CodePage codePage, String line) {
        try {
            return codePage.encode(line);
        } catch (RuntimeException unrepresentable) {
            return codePage.encode(line.replaceAll("[^\\x20-\\x7E\\n]", "?"));
        }
    }

    /**
     * データセットへ書く。{@code DISP=MOD} なら後ろに足す。割り当てた領域を越えれば、{@code SD37} などで止まる。
     */
    public static void store(ProgramContext context, String ddName, byte[] bytes, DataSetAttributes attributes) {
        Path path = context.catalog().resolve(ddName);
        boolean appends = context.catalog().appends(ddName);
        long limit = context.catalog().limitOf(ddName);
        try {
            long before = appends && Files.exists(path) ? Files.size(path) : 0;
            if (limit > 0 && before + bytes.length > limit) {
                throw new FileOperationException(ddName, FileStatus.NO_SPACE, DataSetAllocation.spaceAbend(
                        context.catalog().hasSecondary(ddName), context.catalog().isMemberOfLibrary(ddName)));
            }
            if (appends) {
                Files.write(path, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } else {
                Files.write(path, bytes);
            }
        } catch (IOException e) {
            throw new DataSetIoException("write", path, e);
        }
        attributes.write(path);
    }
}
