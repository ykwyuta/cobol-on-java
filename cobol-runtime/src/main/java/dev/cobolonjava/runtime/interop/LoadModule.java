package dev.cobolonjava.runtime.interop;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 翻訳のステップがデータセットへ置く、プログラムの入れ物 (設計 90 §13、暫定判断 P-204)。
 *
 * <p>ホストのオブジェクトデッキとロードモジュールにあたる。中身は翻訳したクラスファイルであり、
 * ホストの形式とは互換性が無い。結合の前と後で同じ形を使う。1 件の長さを 80 の倍数に揃えるので、
 * {@code SYSLIN} のデータセットに続けて足しても、制御文の行と並べても、切れ目が分かる。
 *
 * @param programs 含むプログラム。先頭が入口になる
 */
public record LoadModule(List<Program> programs) {

    private static final byte[] MAGIC = "COBOL-ON-JAVA/1\n".getBytes(StandardCharsets.US_ASCII);
    /** レコードの長さ。オブジェクトデッキと同じである。 */
    public static final int RECORD_LENGTH = 80;

    /** 翻訳したクラス 1 つ。 */
    public record Program(String className, byte[] classFile) {

        public Program {
            classFile = classFile.clone();
        }

        @Override
        public byte[] classFile() {
            return classFile.clone();
        }
    }

    public LoadModule {
        programs = List.copyOf(programs);
        if (programs.isEmpty()) {
            throw new IllegalArgumentException("a module needs at least one program");
        }
    }

    /** 入口のクラス。 */
    public String entryClass() {
        return programs.get(0).className();
    }

    /** 同じ名前のクラスは、先にあるものを残して 1 つにまとめる。連係編集の規則と同じである。 */
    public static LoadModule join(List<LoadModule> modules) {
        java.util.Map<String, Program> out = new java.util.LinkedHashMap<>();
        modules.forEach(module -> module.programs()
                .forEach(program -> out.putIfAbsent(program.className(), program)));
        return new LoadModule(List.copyOf(out.values()));
    }

    /** 指定したクラスを入口にしたもの。含んでいなければ {@code null}。 */
    public LoadModule withEntry(String className) {
        List<Program> ordered = new ArrayList<>(programs);
        for (Program program : programs) {
            if (program.className().equals(className)) {
                ordered.remove(program);
                ordered.add(0, program);
                return new LoadModule(ordered);
            }
        }
        return null;
    }

    public byte[] encode() {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(body)) {
            out.writeInt(programs.size());
            for (Program program : programs) {
                out.writeUTF(program.className());
                out.writeInt(program.classFile.length);
                out.write(program.classFile);
            }
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
        int size = MAGIC.length + Integer.BYTES + body.size();
        int padded = (size + RECORD_LENGTH - 1) / RECORD_LENGTH * RECORD_LENGTH;
        return java.nio.ByteBuffer.allocate(padded).put(MAGIC).putInt(body.size()).put(body.toByteArray()).array();
    }

    /** {@code at} から入れ物が始まるか。 */
    public static boolean startsAt(byte[] bytes, int at) {
        return bytes.length - at >= MAGIC.length + Integer.BYTES
                && Arrays.equals(bytes, at, at + MAGIC.length, MAGIC, 0, MAGIC.length);
    }

    /** {@code at} から始まる 1 件の長さ (詰め物を含む)。 */
    public static int lengthAt(byte[] bytes, int at) {
        int body = java.nio.ByteBuffer.wrap(bytes, at + MAGIC.length, Integer.BYTES).getInt();
        long size = (long) MAGIC.length + Integer.BYTES + body;
        long padded = (size + RECORD_LENGTH - 1) / RECORD_LENGTH * RECORD_LENGTH;
        if (body < 0 || padded > bytes.length - at) {
            throw new IllegalArgumentException("the program module is damaged");
        }
        return (int) padded;
    }

    /** {@code at} から始まる 1 件を読む。 */
    public static LoadModule decode(byte[] bytes, int at) {
        int length = lengthAt(bytes, at);
        int start = at + MAGIC.length + Integer.BYTES;
        try (DataInputStream in = new DataInputStream(
                new ByteArrayInputStream(bytes, start, length - MAGIC.length - Integer.BYTES))) {
            int count = in.readInt();
            List<Program> out = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                String className = in.readUTF();
                int size = in.readInt();
                if (size < 0 || size > in.available()) {
                    throw new IllegalArgumentException("the program module is damaged");
                }
                out.add(new Program(className, in.readNBytes(size)));
            }
            return new LoadModule(out);
        } catch (IOException damaged) {
            throw new IllegalArgumentException("the program module is damaged", damaged);
        }
    }
}
