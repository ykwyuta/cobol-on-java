package dev.cobolonjava.compiler.codegen;

import dev.cobolonjava.compiler.parser.Diagnostic;
import dev.cobolonjava.compiler.semantic.Condition;
import dev.cobolonjava.compiler.semantic.DataCategory;
import dev.cobolonjava.compiler.semantic.DataDivisionBuilder;
import dev.cobolonjava.compiler.semantic.Intrinsic;
import dev.cobolonjava.compiler.semantic.DataItem;
import dev.cobolonjava.compiler.semantic.DataReference;
import dev.cobolonjava.compiler.semantic.DataLayout;
import dev.cobolonjava.compiler.semantic.DataSection;
import dev.cobolonjava.compiler.semantic.Expression;
import dev.cobolonjava.compiler.semantic.FileDescription;
import dev.cobolonjava.compiler.semantic.IntermediateDigits;
import dev.cobolonjava.compiler.semantic.InitialImage;
import dev.cobolonjava.compiler.semantic.Utf8Literals;
import dev.cobolonjava.runtime.data.Utf8;
import dev.cobolonjava.runtime.function.ConversionFunctions;
import dev.cobolonjava.runtime.function.FormattedDateTime;
import dev.cobolonjava.compiler.semantic.InitializeImage;
import dev.cobolonjava.compiler.semantic.LiteralValue;
import dev.cobolonjava.compiler.semantic.MoveRules;
import dev.cobolonjava.compiler.semantic.Operand;
import dev.cobolonjava.compiler.semantic.ProcedureBuilder;
import dev.cobolonjava.compiler.semantic.SpecialNames;
import dev.cobolonjava.compiler.semantic.Statement;
import dev.cobolonjava.compiler.source.CompilerOptions;
import dev.cobolonjava.compiler.source.Origin;
import dev.cobolonjava.runtime.codepage.CodePage;
import dev.cobolonjava.runtime.function.Intrinsics;
import dev.cobolonjava.runtime.data.SignPosition;
import dev.cobolonjava.runtime.decimal.CobolRounding;
import dev.cobolonjava.runtime.codepage.CodePages;
import dev.cobolonjava.runtime.codepage.CollatingSequence;
import dev.cobolonjava.runtime.decimal.Decimal;
import dev.cobolonjava.runtime.decimal.DecimalDivideException;
import dev.cobolonjava.runtime.file.OpenMode;
import dev.cobolonjava.runtime.file.Organization;
import dev.cobolonjava.runtime.item.NumericItem;
import dev.cobolonjava.runtime.item.Usage;
import dev.cobolonjava.runtime.interop.ProgramId;
import dev.cobolonjava.runtime.interop.ProgramParameter;
import dev.cobolonjava.runtime.interop.ProgramSignature;
import dev.cobolonjava.runtime.abend.StorageMap;
import dev.cobolonjava.runtime.picture.Picture;
import dev.cobolonjava.runtime.picture.PictureParser;
import dev.cobolonjava.runtime.sort.SortKey;
import dev.cobolonjava.runtime.program.CobolProgram;
import dev.cobolonjava.runtime.program.Ops;
import dev.cobolonjava.runtime.program.ProgramContext;
import dev.cobolonjava.runtime.program.ProgramNotFoundException;
import dev.cobolonjava.runtime.program.ProgramSupport;
import dev.cobolonjava.runtime.program.ProgramTargetTransfer;
import dev.cobolonjava.runtime.procedure.ProcedureBoundary;
import dev.cobolonjava.runtime.procedure.ProcedureDescriptor;
import dev.cobolonjava.runtime.procedure.ProcedureId;
import dev.cobolonjava.runtime.procedure.ProcedureKind;
import dev.cobolonjava.runtime.procedure.ProcedureManifest;
import dev.cobolonjava.runtime.storage.DataView;
import dev.cobolonjava.runtime.storage.Storage;
import dev.cobolonjava.cics.CicsRuntimeOps;
import dev.cobolonjava.runtime.verb.InspectScan;
import dev.cobolonjava.runtime.verb.Region;
import dev.cobolonjava.runtime.verb.StringVerb;
import dev.cobolonjava.runtime.verb.UnstringVerb;
import dev.cobolonjava.source.SourceNotes;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * 文の並びから JVM バイトコードを生成する (方針 ARC-3, ARC-7)。
 *
 * <p>生成するクラスは {@link CobolProgram} を実装し、記憶域の位置を決めて
 * {@link Ops} を呼ぶだけである。<b>意味論はランタイムが持つ</b>ため、
 * 生成コードの誤りと意味論の誤りを切り分けられる。V2 で裏付けを取ったのは
 * ランタイムであり、その経路をそのまま通す。
 *
 * <h2>翻訳時に決まるものは定数フィールドに置く</h2>
 * <p>PICTURE の解析、{@code NumericItem} の組み立て、文字定数の符号化は
 * <b>いずれも翻訳時に決まる</b>。静的初期化子で 1 度だけ作り、
 * 手続きの中では参照するだけにする。バイト列はクラスファイルの文字列定数から
 * {@link ProgramSupport#bytes} で復元する — ISO-8859-1 が 0〜255 をそのまま
 * 写すので、任意のバイト列を文字列 1 個で運べる。
 *
 * <h2>位置が実行時に決まる参照はまだ生成しない</h2>
 * <p>データ項目で書いた添字は実行時に位置が決まる。いまは誤りとして報告する
 * (暫定判断 P-027)。
 */
public final class ProgramGenerator {

    private static final String DATA_VIEW = Type.getInternalName(DataView.class);
    private static final String OPS = Type.getInternalName(Ops.class);
    private static final String UTF8 = Type.getInternalName(Utf8.class);
    private static final String NATIONAL =
            Type.getInternalName(dev.cobolonjava.runtime.data.National.class);
    private static final String CICS_OPS = Type.getInternalName(CicsRuntimeOps.class);
    private static final String PROGRAM_TARGET_TRANSFER =
            Type.getInternalName(ProgramTargetTransfer.class);
    private static final String STORAGE_MAP = "L" + Type.getInternalName(StorageMap.class) + ";";
    private static final String EXTERNAL_REGION_INTERNAL =
            Type.getInternalName(CobolProgram.ExternalRegion.class);
    private static final String EXTERNAL_REGION = "L" + EXTERNAL_REGION_INTERNAL + ";";
    private static final String SUPPORT = Type.getInternalName(ProgramSupport.class);
    private static final String STORAGE = Type.getInternalName(Storage.class);
    private static final String CODE_PAGE = Type.getDescriptor(CodePage.class);
    private static final String NUMERIC_ITEM = Type.getDescriptor(NumericItem.class);
    private static final String CLASS_TEST =
            Type.getInternalName(dev.cobolonjava.runtime.verb.ClassTest.class);
    private static final String PICTURE = Type.getDescriptor(Picture.class);
    private static final String DECIMAL = Type.getDescriptor(Decimal.class);
    private static final String DYNAMIC_FIELD =
            Type.getInternalName(dev.cobolonjava.runtime.storage.DynamicField.class);
    private static final String INTRINSICS = Type.getInternalName(Intrinsics.class);
    private static final String COLLATING = Type.getDescriptor(CollatingSequence.class);
    private static final String CLAUSE = Type.getDescriptor(InspectScan.Clause.class);
    private static final String REGION = Type.getDescriptor(Region.class);
    private static final String PROCEDURE_BOUNDARY = Type.getInternalName(ProcedureBoundary.class);
    private static final String PROCEDURE_BOUNDARY_DESCRIPTOR =
            Type.getDescriptor(ProcedureBoundary.class);

    private final String programId;
    private final String className;
    private final CodePage codePage;
    /** {@code SSRANGE} が効いているか。効いていれば添字と部分参照の位置を実行時に検査する。 */
    private final boolean rangeChecks;
    private final boolean staticCallsByDefault;
    private final int numCheck;
    private final boolean lilianDates;
    private final boolean noZwb;

    /** 中間結果の総桁数の上限。{@code ARITH(COMPAT)} は 30、{@code ARITH(EXTEND)} は 31。 */
    private final int arithmeticDigits;
    private final SpecialNames specialNames;
    /** PICTURE の通貨記号。{@code CURRENCY SIGN IS} で差し替えられる。 */
    private char currency = SpecialNames.DEFAULT_CURRENCY;
    /** PICTURE の小数点。{@code DECIMAL-POINT IS COMMA} で差し替えられる。 */
    private char decimalPoint = '.';

    /**
     * {@code TRUNC} の値 (STD / BIN / OPT)。翻訳単位で 1 つであり、{@code COMP} の項目への
     * 格納のしかたを決める。{@code COMP-5} はどの値でも BIN と同じである。
     */
    private final String trunc;
    private final boolean zeusCompatibility;
    /** {@code DISPSIGN(SEP)}。符号つきの項目を、先頭に離した符号を付けて表示する。 */
    private final boolean displaySeparate;
    /** 組み立て中の算術が、浮動小数点で評価するものか (暫定判断 P-127)。 */
    private boolean floatingArithmetic;

    /**
     * このプログラムの照合順序 (要件 FR-054)。
     *
     * <p>{@code PROGRAM COLLATING SEQUENCE} が書かれ、それがコードページのバイト値の
     * 並びと違うときだけ表が入る。{@code null} なら既定の比較を出す。
     */
    private byte[] collating;

    /**
     * 翻訳を始めた時刻 (要件 FR-070)。{@code FUNCTION WHEN-COMPILED} が返す。
     *
     * <p>翻訳時に決まる値なので、生成したクラスの定数として持たせる。
     */
    private final java.time.ZonedDateTime compiledAt = java.time.ZonedDateTime.now();
    /** {@code PROCEDURE DIVISION USING} に並べた 01 レベル。連絡節の位置決めに使う。 */
    private List<DataItem> parameters = List.of();
    private final List<Diagnostic> diagnostics = new ArrayList<>();

    /** 静的初期化子で作る定数。綴りから field 名を引く。 */
    private final Map<String, Constant> constants = new LinkedHashMap<>();

    /**
     * 局所変数の 0 番は {@code this}、1 番は記憶域、2 番は実行時の入口、3 番は引数の並びである。
     */
    private static final int FIRST_FREE_LOCAL = 4;
    /** {@code FILE STATUS} の項目の長さ。2 文字の英数字である。 */
    private static final int FILE_STATUS_LENGTH = 2;
    private static final String CONTEXT = Type.getDescriptor(ProgramContext.class);

    /** 記憶域・文脈・引数。手続き部を実行するメソッドはどれもこの 3 つを持ち回る。 */
    private static final String FRAME =
            "L" + Type.getInternalName(Storage.class) + ";"
                    + Type.getDescriptor(ProgramContext.class)
                    + "[" + Type.getDescriptor(DataView.class);
    /** 段落のメソッド。次にどこへ行くかを返す。 */
    private static final String PARAGRAPH_DESCRIPTOR = "(" + FRAME + ")I";
    private static final String SHARED_DESCRIPTOR = "(" + FRAME + ")V";
    /** {@code dispatch(段落の番号, 記憶域, 文脈, 引数)}。 */
    private static final String DISPATCH_DESCRIPTOR = "(I" + FRAME + ")I";
    /** {@code performRange(最初, 最後, 記憶域, 文脈, 引数)}。 */
    private static final String PERFORM_DESCRIPTOR = "(II" + FRAME + ")V";
    /** 引数の並びが入る局所変数。0 が this、1 が記憶域、2 が文脈である。 */
    private static final int ARGUMENTS_LOCAL = 3;
    private static final String RUN_DESCRIPTOR = "(" + FRAME + ")V";

    private ClassWriter writer;
    private String internal;
    private CobolJavaNames javaNames;
    /**
     * 原文のファイル名。クラスファイルの {@code SourceFile} になる。
     *
     * <p>行番号表へ入れるのは<b>このファイルから来た文だけ</b>である。{@code COPY} で
     * 取り込んだ文の行番号は写本の中の行であり、ここへ混ぜると別のファイルの行を
     * このファイルの行として指してしまう (暫定判断 P-050)。
     */
    private final String sourceName;
    /** 作業場所の割り付け。異常終了の覚え書きが項目名で書けるようにする (要件 FR-142)。 */
    private DataLayout layout;
    private List<String> paragraphNames = new ArrayList<>();
    /** 囲む側が書いた {@code USE GLOBAL} 宣言節 (要件 FR-091)。 */
    private List<ProcedureBuilder.GlobalDeclarative> inheritedDeclaratives = List.of();
    /** NUMERIC の級条件が使う符号の表 (NUMPROC と NUMCLS が決める)。 */
    private final int classSigns;

    /** いま組み立てている段落の名前。行き先の無い {@code GO TO} の文面に使う。 */
    private String currentParagraphName = "";

    /**
     * 行き先の無い {@code GO TO} を通ったときに止める命令を出す。
     *
     * <p>例外を<b>返して</b>もらってから投げるのは、投げたあとが到達不能だと
     * 検証器に伝わるようにするためである。
     */
    private void emitUnalteredGoTo(String paragraph) {
        run.visitLdcInsn(paragraph == null ? "" : paragraph);
        run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "unalteredGoTo",
                "(Ljava/lang/String;)Ljava/lang/RuntimeException;", false);
        run.visitInsn(Opcodes.ATHROW);
    }
    private List<ProcedureBuilder.Section> sections = List.of();
    private List<ProcedureBuilder.Declarative> declaratives = List.of();
    /** 通常の流れが始まる段落の番号。宣言部分はそれより前にある。 */
    private int firstNormal;
    private int nextLocal = FIRST_FREE_LOCAL;
    private MethodVisitor run;
    private MethodVisitor clinit;
    private byte[] initialStorageBytes;
    private Map<DataItem, byte[]> linkageInitialImages;
    private ProgramSignature programSignature;
    private ProcedureManifest procedureManifest;

    private ProgramGenerator(String programId, String className, String sourceName,
                             CodePage codePage,
                             CompilerOptions options, SpecialNames specialNames) {
        this.programId = programId;
        this.className = className;
        this.sourceName = sourceName;
        this.codePage = codePage;
        this.rangeChecks = options.subscriptRangeChecks();
        this.staticCallsByDefault = options.has("NODYNAM") && !options.toggle("DYNAM");
        this.numCheck = options.toggle("NUMCHECK") ? dev.cobolonjava.runtime.program.NumCheck
                .options(options.value("NUMCHECK").orElse("")) : 0;
        this.lilianDates = options.value("INTDATE").orElse("").equalsIgnoreCase("LILIAN");
        this.noZwb = options.has("NOZWB") && !options.toggle("ZWB");
        this.trunc = truncMode(options);
        this.zeusCompatibility = options.zeusCompatibility();
        this.displaySeparate = displaySeparate(options);
        this.arithmeticDigits = options.intermediateDigits();
        this.classSigns = classSigns(options);
        this.specialNames = specialNames;
    }

    static int classSigns(CompilerOptions options) {
        // NUMPROC(PFD) は NUMCLS より先に効く。PFD でなければ NUMCLS が表を選ぶ
        boolean preferred = options.value("NUMPROC").map(v -> v.equalsIgnoreCase("PFD"))
                .orElse(false);
        boolean alternate = options.value("NUMCLS").map(v -> v.equalsIgnoreCase("ALT"))
                .orElse(false);
        return preferred ? dev.cobolonjava.runtime.verb.ClassTest.SIGNS_PREFERRED
                : alternate ? dev.cobolonjava.runtime.verb.ClassTest.SIGNS_ALTERNATE
                : dev.cobolonjava.runtime.verb.ClassTest.SIGNS_PRIMARY;
    }

    /** PICTURE に {@code S} があるか。SIGN 句は持ち方を変えるだけで、符号の有無は決めない。 */
    static boolean hasSign(DataItem item) {
        return item.picture() != null && item.picture().signPosition().isSigned();
    }

    static boolean displaySeparate(CompilerOptions options) {
        return options.value("DISPSIGN")
                .map(v -> v.strip().toUpperCase(java.util.Locale.ROOT).startsWith("S")).orElse(false);
    }

    static String truncMode(CompilerOptions options) {
        return options.value("TRUNC").map(v -> v.toUpperCase(java.util.Locale.ROOT))
                .orElse("STD");
    }

    private record Constant(String name, String descriptor, Runnable emit) {
    }

    /**
     * 生成の結果。
     *
     * @param className   生成したクラスの名前
     * @param classFile   クラスファイルの中身
     * @param diagnostics 見つかった誤り。空なら成功
     * @param sourceNotes Java へ戻すときに添える原文。クラスの出力では {@code null}
     */
    public record Result(String className, byte[] classFile, List<Diagnostic> diagnostics,
                         SourceNotes sourceNotes) {


        public boolean succeeded() {
            return !Diagnostic.blocking(diagnostics);
        }
    }

    /** プログラムを生成する。 */
    public static Result generate(String programName, ProcedureBuilder.Result procedure,
                                  InitialImage.Result image) {
        return generate(programName, procedure, image, CompilerOptions.NONE,
                SpecialNames.standard());
    }

    /** 原文のファイル名と割り付けまで指定してプログラムを生成する (要件 FR-142)。 */
    public static Result generate(String programName, String sourceName,
                                  ProcedureBuilder.Result procedure, InitialImage.Result image,
                                  DataLayout layout, CompilerOptions options,
                                  SpecialNames specialNames) {
        return generate(programName, sourceName, procedure, image, layout, options,
                specialNames, List.of());
    }

    /**
     * 囲む側の {@code USE GLOBAL} 宣言節も添えて生成する (要件 FR-091)。
     *
     * @param globals 囲む側が書いた宣言節。自分に受け持ちがなければこちらを見る
     */
    public static Result generate(String programName, String sourceName,
                                  ProcedureBuilder.Result procedure, InitialImage.Result image,
                                  DataLayout layout, CompilerOptions options,
                                  SpecialNames specialNames,
                                  List<ProcedureBuilder.GlobalDeclarative> globals) {
        return generate(programName, sourceName, procedure, image, layout, options, specialNames,
                globals, null, null);
    }

    /** ABI署名と手続きmanifestを生成class自身へ埋め込む。 */
    public static Result generate(String programName, String sourceName,
                                  ProcedureBuilder.Result procedure, InitialImage.Result image,
                                  DataLayout layout, CompilerOptions options,
                                  SpecialNames specialNames,
                                  List<ProcedureBuilder.GlobalDeclarative> globals,
                                  ProgramSignature signature,
                                  ProcedureManifest manifest) {
        return generate(programName, sourceName, procedure, image, layout, options, specialNames,
                globals, signature, manifest, null);
    }

    /**
     * Java ソース用の中間クラスでは、名前と文の印をバイトコードに残す (設計 92)。
     *
     * @param sources 翻訳した原文。{@code null} ならふつうのクラスを作る
     */
    public static Result generate(String programName, String sourceName,
                                  ProcedureBuilder.Result procedure, InitialImage.Result image,
                                  DataLayout layout, CompilerOptions options,
                                  SpecialNames specialNames,
                                  List<ProcedureBuilder.GlobalDeclarative> globals,
                                  ProgramSignature signature, ProcedureManifest manifest,
                                  CobolJavaNames.Sources sources) {
        ProgramGenerator generator = new ProgramGenerator(programName, classNameOf(programName),
                sourceName, dev.cobolonjava.compiler.semantic.CompileCodePage.current(), options,
                specialNames);
        generator.layout = layout;
        generator.inheritedDeclaratives = List.copyOf(globals);
        generator.programSignature = signature;
        generator.procedureManifest = manifest;
        if (sources != null) {
            generator.javaNames = new CobolJavaNames(procedure.paragraphs(), layout, sources);
        }
        return generator.emit(procedure, image);
    }

    /** 翻訳時オプションを指定してプログラムを生成する。 */
    public static Result generate(String programName, ProcedureBuilder.Result procedure,
                                  InitialImage.Result image, CompilerOptions options) {
        return generate(programName, procedure, image, options, SpecialNames.standard());
    }

    /** 翻訳時オプションと環境部の指定を与えてプログラムを生成する。 */
    public static Result generate(String programName, ProcedureBuilder.Result procedure,
                                  InitialImage.Result image, CompilerOptions options,
                                  SpecialNames specialNames) {
        return generate(programName, procedure, image,
                dev.cobolonjava.compiler.semantic.CompileCodePage.current(), options,
                specialNames);
    }

    /** コードページまで指定してプログラムを生成する。 */
    public static Result generate(String programName, ProcedureBuilder.Result procedure,
                                  InitialImage.Result image, CodePage codePage,
                                  CompilerOptions options, SpecialNames specialNames) {
        return new ProgramGenerator(programName, classNameOf(programName), null, codePage, options,
                specialNames).emit(procedure, image);
    }

    /** COBOL のプログラム名を Java のクラス名にする。ハイフンは下線に読み替える。 */
    public static String classNameOf(String programName) {
        // 規則はランタイムに置いてある。CALL で名前から探すのはそちらであり、
        // 両者がずれれば呼び先が見つからない
        return ProgramSupport.classNameOf(programName);
    }

    private Result emit(ProcedureBuilder.Result procedure, InitialImage.Result image) {
        parameters = procedure.parameters();
        currency = specialNames.currency();
        decimalPoint = specialNames.decimalPoint();
        collating = specialNames.collatingSequence();
        writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        internal = className.replace('.', '/');
        writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                internal, null, "java/lang/Object",
                new String[] {Type.getInternalName(CobolProgram.class)});
        // 原文のファイル名を埋める。異常終了の覚え書きが原文の行を指せるようになる
        // (要件 FR-142)。行番号は文ごとに planStatements が入れる
        if (sourceName != null) {
            writer.visitSource(sourceName, null);
        }

        emitInitialStorage(image.storage());
        linkageInitialImages = new java.util.IdentityHashMap<>();
        for (InitialImage.RecordImage record : image.records()) {
            if (record.item().section() == DataSection.LINKAGE) {
                linkageInitialImages.put(record.item(), record.bytes());
            }
        }
        if (javaNames == null) {
            emitStorageMap();
            emitExternalRegions();
        }
        List<List<Runnable>> paragraphs = planParagraphs(procedure);
        if (!diagnostics.isEmpty()) {
            return new Result(className, null, List.copyOf(diagnostics), null);
        }
        // 飛び先の表があるかどうかは、段落を読んでからでないと決まらない
        emitConstructor(writer, internal);
        if (javaNames == null) {
            emitProgramName();
            emitEmbeddedMetadata();
        }
        declareAlterTables();
        emitRun(firstNormal, paragraphs.size());
        emitRunEntry(procedure.entries(), paragraphs.size());
        if (procedure.initialProgram()) {
            MethodVisitor initial = writer.visitMethod(Opcodes.ACC_PUBLIC, "initialProgram",
                    "()Z", null, null);
            initial.visitCode();
            initial.visitInsn(Opcodes.ICONST_1);
            initial.visitInsn(Opcodes.IRETURN);
            initial.visitMaxs(0, 0);
            initial.visitEnd();
        }
        emitMain();
        if (javaNames == null) {
            emitControl(paragraphs.size());
        }
        for (int i = 0; i < paragraphs.size(); i++) {
            emitParagraph(i, paragraphs.get(i));
        }
        for (int i = 0; i < sharedBodies.size(); i++) {
            emitShared(i);
        }
        if (javaNames != null) {
            // 読む人は手続きを先に見たい。逆コンパイラはメソッドをクラスファイルの順に出す
            emitControl(paragraphs.size());
            emitProgramName();
            emitEmbeddedMetadata();
            emitStorageMap();
            emitExternalRegions();
        }
        emitStaticInitializer();
        writer.visitEnd();
        return new Result(className, writer.toByteArray(), List.of(),
                javaNames == null ? null : javaNames.notes());
    }

    private void emitControl(int paragraphCount) {
        if (paragraphCount > 0) {
            emitPerformSectionMethod();
            emitDispatch(paragraphCount);
            emitPerformMethod(paragraphCount);
        }
    }

    private void emitConstructor(ClassWriter writer, String internal) {
        MethodVisitor init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        if (hasAlterable) {
            // 飛び先の表は実行のたびに書き換えられるので、複製して持つ
            init.visitVarInsn(Opcodes.ALOAD, 0);
            init.visitFieldInsn(Opcodes.GETSTATIC, internal, ALTER_INITIAL, "[I");
            init.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "[I", "clone", "()Ljava/lang/Object;",
                    false);
            init.visitTypeInsn(Opcodes.CHECKCAST, "[I");
            init.visitFieldInsn(Opcodes.PUTFIELD, internal, ALTERED, "[I");
        }
        if (hasIndependentSegment && hasAlterable) {
            init.visitVarInsn(Opcodes.ALOAD, 0);
            init.visitInsn(Opcodes.ICONST_M1);
            init.visitFieldInsn(Opcodes.PUTFIELD, internal, CURRENT_SEGMENT, "I");
        }
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
    }

    /** Javaクラス名へ読み替える前のPROGRAM-IDを実行時へ残す。 */
    private void emitProgramName() {
        MethodVisitor name = writer.visitMethod(Opcodes.ACC_PUBLIC, "name",
                "()Ljava/lang/String;", null, null);
        name.visitCode();
        name.visitLdcInsn(programId);
        name.visitInsn(Opcodes.ARETURN);
        name.visitMaxs(0, 0);
        name.visitEnd();
        MethodVisitor batch = writer.visitMethod(Opcodes.ACC_PUBLIC, "acceptsCobolBatchOptions",
                "()Z", null, null);
        batch.visitCode();
        batch.visitInsn(Opcodes.ICONST_1);
        batch.visitInsn(Opcodes.IRETURN);
        batch.visitMaxs(0, 0);
        batch.visitEnd();
    }

    /** コンパイル結果を伴わない配備でも同じABI・手続き情報を復元できる入口。 */
    private void emitEmbeddedMetadata() {
        if (programSignature != null) {
            emitProgramSignature();
        }
        if (procedureManifest != null) {
            emitProcedureManifest();
        }
    }

    private void emitProgramSignature() {
        String parameterInternal = Type.getInternalName(ProgramParameter.class);
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC, "programSignature",
                "()L" + Type.getInternalName(ProgramSignature.class) + ";", null, null);
        method.visitCode();
        method.visitLdcInsn(programSignature.programId().value());
        emitInt(method, programSignature.parameters().size());
        method.visitTypeInsn(Opcodes.ANEWARRAY, parameterInternal);
        for (int i = 0; i < programSignature.parameters().size(); i++) {
            ProgramParameter parameter = programSignature.parameters().get(i);
            method.visitInsn(Opcodes.DUP);
            emitInt(method, i);
            method.visitTypeInsn(Opcodes.NEW, parameterInternal);
            method.visitInsn(Opcodes.DUP);
            method.visitLdcInsn(parameter.name());
            emitInt(method, parameter.minimumBytes());
            emitInt(method, parameter.maximumBytes());
            emitEnum(method, ProgramParameter.Presence.class, parameter.presence().name());
            emitEnum(method, ProgramParameter.PassingMode.class, parameter.passingMode().name());
            emitEnum(method, ProgramParameter.Direction.class, parameter.direction().name());
            method.visitLdcInsn(parameter.layoutHash());
            method.visitMethodInsn(Opcodes.INVOKESPECIAL, parameterInternal, "<init>",
                    "(Ljava/lang/String;IIL"
                            + Type.getInternalName(ProgramParameter.Presence.class)
                            + ";L" + Type.getInternalName(ProgramParameter.PassingMode.class)
                            + ";L" + Type.getInternalName(ProgramParameter.Direction.class)
                            + ";Ljava/lang/String;)V", false);
            method.visitInsn(Opcodes.AASTORE);
        }
        method.visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/List", "of",
                "([Ljava/lang/Object;)Ljava/util/List;", true);
        method.visitMethodInsn(Opcodes.INVOKESTATIC,
                Type.getInternalName(ProgramSignature.class), "of",
                "(Ljava/lang/String;Ljava/util/List;)L"
                        + Type.getInternalName(ProgramSignature.class) + ";", false);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
    }

    private void emitProcedureManifest() {
        String descriptorInternal = Type.getInternalName(ProcedureDescriptor.class);
        String procedureIdInternal = Type.getInternalName(ProcedureId.class);
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC, "procedureManifest",
                "()L" + Type.getInternalName(ProcedureManifest.class) + ";", null, null);
        method.visitCode();
        method.visitLdcInsn(procedureManifest.programId().value());
        emitInt(method, procedureManifest.procedures().size());
        method.visitTypeInsn(Opcodes.ANEWARRAY, descriptorInternal);
        for (int i = 0; i < procedureManifest.procedures().size(); i++) {
            ProcedureDescriptor descriptor = procedureManifest.procedures().get(i);
            method.visitInsn(Opcodes.DUP);
            emitInt(method, i);
            method.visitTypeInsn(Opcodes.NEW, descriptorInternal);
            method.visitInsn(Opcodes.DUP);
            method.visitTypeInsn(Opcodes.NEW, procedureIdInternal);
            method.visitInsn(Opcodes.DUP);
            method.visitLdcInsn(descriptor.id().programId().value());
            method.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(ProgramId.class),
                    "of", "(Ljava/lang/String;)L" + Type.getInternalName(ProgramId.class) + ";",
                    false);
            emitEnum(method, ProcedureKind.class, descriptor.id().kind().name());
            method.visitLdcInsn(descriptor.id().name());
            method.visitMethodInsn(Opcodes.INVOKESPECIAL, procedureIdInternal, "<init>",
                    "(L" + Type.getInternalName(ProgramId.class) + ";L"
                            + Type.getInternalName(ProcedureKind.class)
                            + ";Ljava/lang/String;)V", false);
            emitInt(method, descriptor.firstParagraph());
            emitInt(method, descriptor.lastParagraph());
            emitBoolean(method, descriptor.declarative());
            emitNullableString(method, descriptor.sourceFile());
            emitInt(method, descriptor.sourceLine());
            emitBoolean(method, descriptor.directInvocationEligible());
            emitNullableString(method, descriptor.ineligibilityReason());
            method.visitMethodInsn(Opcodes.INVOKESPECIAL, descriptorInternal, "<init>",
                    "(L" + procedureIdInternal
                            + ";IIZLjava/lang/String;IZLjava/lang/String;)V", false);
            method.visitInsn(Opcodes.AASTORE);
        }
        method.visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/List", "of",
                "([Ljava/lang/Object;)Ljava/util/List;", true);
        method.visitMethodInsn(Opcodes.INVOKESTATIC,
                Type.getInternalName(ProcedureManifest.class), "of",
                "(Ljava/lang/String;Ljava/util/List;)L"
                        + Type.getInternalName(ProcedureManifest.class) + ";", false);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
    }

    private static void emitEnum(MethodVisitor method, Class<?> type, String constant) {
        method.visitFieldInsn(Opcodes.GETSTATIC, Type.getInternalName(type), constant,
                Type.getDescriptor(type));
    }

    private static void emitBoolean(MethodVisitor method, boolean value) {
        method.visitInsn(value ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
    }

    private static void emitNullableString(MethodVisitor method, String value) {
        if (value == null) {
            method.visitInsn(Opcodes.ACONST_NULL);
        } else {
            method.visitLdcInsn(value);
        }
    }

    /** 書き換えられたあとの飛び先を持つ表。 */
    private static final String ALTERED = "altered$";
    /** 書かれたままの飛び先。 */
    private static final String ALTER_INITIAL = "ALTER_INITIAL$";
    /** 段落ごとの段番号。 */
    private static final String SEGMENTS = "SEGMENTS$";
    /** いま動いている段の番号。 */
    private static final String CURRENT_SEGMENT = "segment$";

    /**
     * {@code ALTER} のための表を出す (要件 FR-063)。
     *
     * <p>書き換えられる段落が 1 つも無ければ何も出さない。ふつうのプログラムの
     * 生成結果は<b>今までと同じ</b>である。
     */
    private void declareAlterTables() {
        if (!hasAlterable) {
            return;
        }
        writer.visitField(Opcodes.ACC_PRIVATE, ALTERED, "[I", null, null).visitEnd();
        writer.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                ALTER_INITIAL, "[I", null, null).visitEnd();
        if (hasIndependentSegment) {
            writer.visitField(Opcodes.ACC_PRIVATE, CURRENT_SEGMENT, "I", null, null).visitEnd();
            writer.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                    SEGMENTS, "[I", null, null).visitEnd();
        }
    }

    /** 飛び先の表をクラスの初期化で組み立てる。 */
    private void initAlterTables() {
        if (!hasAlterable) {
            return;
        }
        emitIntArray(ALTER_INITIAL, alterInitial);
        if (hasIndependentSegment) {
            emitIntArray(SEGMENTS, segments);
        }
    }

    /** クラスの初期化で {@code int} の配列を組み立てる。 */
    private void emitIntArray(String field, int[] values) {
        push(clinit, values.length);
        clinit.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_INT);
        for (int i = 0; i < values.length; i++) {
            clinit.visitInsn(Opcodes.DUP);
            push(clinit, i);
            push(clinit, values[i]);
            clinit.visitInsn(Opcodes.IASTORE);
        }
        clinit.visitFieldInsn(Opcodes.PUTSTATIC, internal, field, "[I");
    }

    /** 初期イメージは複製して返す。実行のたびに書き換えられるためである。 */
    private void emitInitialStorage(byte[] storage) {
        writer.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                "INITIAL", "[B", null, null).visitEnd();
        constants.put("\0initial", new Constant("INITIAL", "[B", null));

        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC, "initialStorage", "()[B",
                null, null);
        method.visitCode();
        method.visitFieldInsn(Opcodes.GETSTATIC, internal, "INITIAL", "[B");
        method.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "[B", "clone", "()Ljava/lang/Object;", false);
        method.visitTypeInsn(Opcodes.CHECKCAST, "[B");
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        initialStorageBytes = storage;
    }

    // ---- 手続き ----

    /**
     * 文の並びを、あとで書き出す命令の並びへ変えつつ、必要な定数を登録する。
     * 誤りが見つかったらクラスファイルは作らない。
     */
    /**
     * 段落ごとに命令の並びを作る。
     *
     * <p>段落を別のメソッドにするのは {@code PERFORM} のためである。素直に流れるときは
     * 上から順に呼び、{@code PERFORM P} は P のメソッドだけを呼ぶ。
     * <b>{@code PERFORM} は次の段落へ流れ込まない</b>という規則が、これで自然に出る。
     */
    private List<List<Runnable>> planParagraphs(ProcedureBuilder.Result procedure) {
        paragraphNames = new ArrayList<>();
        for (ProcedureBuilder.Paragraph paragraph : procedure.paragraphs()) {
            paragraphNames.add(paragraph.name());
        }
        planAlterable(procedure.paragraphs());
        debugLineSlot = debugLineSlotOf();
        debugReasonAt = debugReasonAtOf();
        sections = procedure.sections();
        declaratives = procedure.declaratives();
        firstNormal = procedure.firstNormalParagraph();
        List<List<Runnable>> planned = new ArrayList<>();
        debugEntries = new ArrayList<>();
        alterableTransfers = new ArrayList<>();
        for (ProcedureBuilder.Paragraph paragraph : procedure.paragraphs()) {
            nextLocal = FIRST_FREE_LOCAL;
            locals = new ArrayList<>();
            paragraphLocals.add(locals);
            if (javaNames != null) {
                javaNames.enterParagraph(paragraph.origin());
            }
            currentParagraphName = paragraph.name();
            // デバッグの節を動かす文は、書かれた文と<b>別に持つ</b> (要件 FR-193)。
            // 一緒にすると ALTER で書き換えられる段落かどうかの判定が狂うし、
            // 書き換えられる段落は本体を出さずに飛び先を返すので、そこでも落ちてしまう
            planningDebugEntry = true;
            debugEntries.add(planStatements(paragraph.debugEntry()));
            planningDebugEntry = false;
            // 書き換えられる段落は本体を出さない。その中の GO TO も出ないので、
            // 行番号と理由をここで控えておく (要件 FR-193)
            List<Runnable> transfer = new ArrayList<>();
            if (paragraph.alterableGoTo() != null) {
                if (javaNames != null) {
                    planLine(paragraph.alterableGoTo().origin(), transfer);
                }
                planDebugLine(paragraph.alterableGoTo().origin(), "", transfer);
            }
            alterableTransfers.add(transfer);
            planned.add(planStatements(paragraph.statements()));
        }
        if (javaNames != null && !altersGoTo
                && Arrays.stream(alterInitial).noneMatch(target -> target == ALTER_UNSET)) {
            // GO TO だけの段落はどれも表を引くが、ALTER の無いプログラムなら行き先は変わらない。
            // Java では飛び先の名前をそのまま返す
            hasAlterable = false;
        }
        return planned;
    }

    /**
     * この文が原文のどの行から来たかを、クラスファイルの行番号表へ入れる (要件 FR-142)。
     *
     * <p>異常終了したとき「どの文で止まったか」を言えなければ、診断は役に立たない。
     * 対応表を自分で持つのではなく<b>クラスファイルの行番号表を使う</b>。JVM の呼び出し
     * 履歴がそのまま原文の行を指すようになり、対応表が本体とずれる余地が無い。
     *
     * <p>{@code COPY} で取り込んだ行は取り込み元の行を指す。{@link Origin} が
     * 1 文字ごとに出自を持っているので、写した先ではなく<b>書いてある場所</b>になる。
     */
    private void planLine(Origin origin, List<Runnable> body) {
        if (javaNames != null) {
            int mark = javaNames.mark(origin);
            if (mark >= 0) {
                body.add(() -> {
                    push(mark);
                    run.visitMethodInsn(Opcodes.INVOKESTATIC,
                            internal.substring(0, internal.lastIndexOf('/') + 1)
                                    + SourceNotes.MARKER_CLASS,
                            SourceNotes.MARKER_METHOD, "(I)V", false);
                });
            }
            return;
        }
        if (origin == null || origin.line() <= 0 || sourceName == null
                || !sourceName.equals(origin.fileName())) {
            return;
        }
        int line = origin.line();
        body.add(() -> {
            Label here = new Label();
            run.visitLabel(here);
            run.visitLineNumber(line, here);
        });
    }

    private static final String PERFORM_SECTION_DESCRIPTOR =
            "(Ljava/lang/String;IILjava/lang/String;Ljava/lang/String;IL" + STORAGE + ";" + CONTEXT
                    + "[" + Type.getDescriptor(DataView.class) + ")V";

    /** {@code performSection} を呼んだか。呼ばないプログラムには出さない。 */
    private boolean performsSection;

    /** Java へ戻すときに名前を付ける局所変数。 */
    private record Local(int slot, String name, String descriptor) {
    }

    private List<Local> locals = new ArrayList<>();
    private final List<List<Local>> paragraphLocals = new ArrayList<>();
    private final List<List<Local>> sharedLocals = new ArrayList<>();

    private int local(String name, String descriptor) {
        locals.add(new Local(nextLocal, name, descriptor));
        return nextLocal++;
    }

    /** 局所変数の番号はメソッドの中で使い回さない。名前の有効範囲はメソッドの全体でよい。 */
    private void nameLocals(List<Local> named, Label start) {
        nameLocals(run, named, start);
    }

    private void nameLocals(MethodVisitor method, List<Local> named, Label start) {
        if (javaNames == null) {
            return;
        }
        Label end = new Label();
        method.visitLabel(end);
        Map<String, Integer> used = new HashMap<>();
        for (Local local : named) {
            int number = used.merge(local.name(), 1, Integer::sum);
            method.visitLocalVariable(number == 1 ? local.name() : local.name() + number,
                    local.descriptor(), null, start, end, local.slot());
        }
    }

    /** 別のメソッドに出す並び。名前から、メソッドの番号と中身を引く。 */
    private final Map<String, Integer> sharedMethods = new LinkedHashMap<>();
    private final List<List<Runnable>> sharedBodies = new ArrayList<>();

    private void planShared(Statement.Shared statement, List<Runnable> body) {
        Integer known = sharedMethods.get(statement.key());
        int index = known == null ? sharedMethods.size() : known;
        if (known == null) {
            sharedMethods.put(statement.key(), index);
            sharedBodies.add(List.of());
            // 局所変数の番号はメソッドごとに振る
            int enclosing = nextLocal;
            List<Local> enclosingLocals = locals;
            nextLocal = FIRST_FREE_LOCAL;
            locals = new ArrayList<>();
            sharedLocals.add(locals);
            sharedBodies.set(index, planStatements(statement.statements()));
            nextLocal = enclosing;
            locals = enclosingLocals;
        }
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 0);
            run.visitVarInsn(Opcodes.ALOAD, 1);
            run.visitVarInsn(Opcodes.ALOAD, 2);
            run.visitVarInsn(Opcodes.ALOAD, ARGUMENTS_LOCAL);
            run.visitMethodInsn(Opcodes.INVOKESPECIAL, internal, "shared$" + index,
                    SHARED_DESCRIPTOR, false);
        });
    }

    private void emitShared(int index) {
        run = writer.visitMethod(Opcodes.ACC_PRIVATE, "shared$" + index, SHARED_DESCRIPTOR, null, null);
        nameParameters(run, "storage", "context", "arguments");
        run.visitCode();
        Label start = new Label();
        run.visitLabel(start);
        sharedBodies.get(index).forEach(Runnable::run);
        run.visitInsn(Opcodes.RETURN);
        nameLocals(sharedLocals.get(index), start);
        run.visitMaxs(0, 0);
        run.visitEnd();
    }

    private List<Runnable> planStatements(List<Statement> statements) {
        List<Runnable> body = new ArrayList<>();
        for (Statement statement : statements) {
            planLine(statement.origin(), body);
            planStatement(statement, body);
        }
        return body;
    }

    private void planStatement(Statement statement, List<Runnable> body) {
        if (javaNames != null) {
            javaNames.enter(statement.origin());
        }
        if (statement instanceof Statement.Sequence sequence) {
            // 意味解析で展開された文の並び。そのまま並べて出す
            body.addAll(planStatements(sequence.statements()));
        } else if (statement instanceof Statement.Shared shared) {
            planShared(shared, body);
        } else if (statement instanceof Statement.Sentence sentence) {
            planSentence(sentence, body);
        } else if (statement instanceof Statement.NextSentence) {
            planNextSentence(statement.origin(), body);
        } else if (statement instanceof Statement.Move move) {
            planMove(move, body);
        } else if (statement instanceof Statement.Arithmetic arithmetic) {
            planArithmetic(arithmetic, body);
        } else if (statement instanceof Statement.ArithmeticGroup group) {
            planArithmeticGroup(group, body);
        } else if (statement instanceof Statement.DivideRemainder divide) {
            planDivideRemainder(divide, body);
        } else if (statement instanceof Statement.Compute compute) {
            planCompute(compute, body);
        } else if (statement instanceof Statement.If branch) {
            planIf(branch, body);
        } else if (statement instanceof Statement.Perform perform) {
            planPerform(perform, body);
        } else if (statement instanceof Statement.Display display) {
            planDisplay(display, body);
        } else if (statement instanceof Statement.StringStatement text) {
            planString(text, body);
        } else if (statement instanceof Statement.Unstring unstring) {
            planUnstring(unstring, body);
        } else if (statement instanceof Statement.Inspect inspect) {
            planInspect(inspect, body);
        } else if (statement instanceof Statement.Stop stop) {
            // STOP RUN は実行そのものを終え、GOBACK は呼んだ側へ戻る
            String name = stop.wholeRun() ? "stopRun" : "programReturn";
            body.add(() -> run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, name, "()V", false));
        } else if (statement instanceof Statement.ExitProgram) {
            // 呼ばれていれば戻り、主プログラムなら何もしない。決めるのは実行時である
            body.add(() -> {
                run.visitVarInsn(Opcodes.ALOAD, 2);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "exitProgram",
                        "(" + CONTEXT + ")V", false);
            });
        } else if (statement instanceof Statement.Search search) {
            planSearch(search, body);
        } else if (statement instanceof Statement.SearchAll searchAll) {
            planSearchAll(searchAll, body);
        } else if (statement instanceof Statement.Accept accept) {
            planAccept(accept, body);
        } else if (statement instanceof Statement.Initialize initialize) {
            planInitialize(initialize, body);
        } else if (statement instanceof Statement.Call call) {
            planCall(call, body);
        } else if (statement instanceof Statement.Cancel cancel) {
            planCancel(cancel, body);
        } else if (statement instanceof Statement.Open open) {
            planOpen(open, body);
        } else if (statement instanceof Statement.Close close) {
            planClose(close, body);
        } else if (statement instanceof Statement.Read read) {
            planRead(read, body);
        } else if (statement instanceof Statement.Write write) {
            planWrite(write, body);
        } else if (statement instanceof Statement.Rewrite rewrite) {
            planRewrite(rewrite, body);
        } else if (statement instanceof Statement.Delete delete) {
            planDelete(delete, body);
        } else if (statement instanceof Statement.Start start) {
            planStart(start, body);
        } else if (statement instanceof Statement.Sort sort) {
            planSort(sort, body);
        } else if (statement instanceof Statement.Release release) {
            planRelease(release, body);
        } else if (statement instanceof Statement.Return returned) {
            planReturn(returned, body);
        } else if (statement instanceof Statement.GoTo goTo) {
            planGoTo(goTo, body);
        } else if (statement instanceof Statement.DebugEntry entry) {
            planDebugEntry(entry, body);
        } else if (statement instanceof Statement.GoToDepending depending) {
            planGoToDepending(depending, body);
        } else if (statement instanceof Statement.Alter alter) {
            planAlter(alter, body);
        } else if (statement instanceof Statement.SetSwitch set) {
            body.add(() -> {
                run.visitVarInsn(Opcodes.ALOAD, 2);
                push(set.index());
                run.visitInsn(set.on() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "setSwitch",
                        "(" + CONTEXT + "IZ)V", false);
            });
        } else if (statement instanceof Statement.Exit exit) {
            planExit(exit, body);
        } else if (statement instanceof Statement.EntryPoint) {
            // 流れの中で達した副入口は何もしない
        } else if (statement instanceof Statement.Continue) {
            // 何もしない文である
        } else if (statement instanceof Statement.SetAddress setAddress) {
            planSetAddress(setAddress, body);
        } else if (statement instanceof Statement.SetLength setLength) {
            Runnable field = planDynamicField(setLength.item(), setLength.origin());
            Runnable value = planSourceDecimal(setLength.value(), setLength.origin());
            if (field != null && value != null) body.add(() -> {
                field.run();
                value.run();
                push(setLength.item().item().dynamicLimit());
                run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, DYNAMIC_FIELD, "resize",
                        "(" + DECIMAL + "I)V", false);
            });
        } else if (statement instanceof Statement.Allocate allocate) {
            planAllocate(allocate, body);
        } else if (statement instanceof Statement.Free free) {
            planFree(free, body);
        } else if (statement instanceof Statement.SetPointer setPointer) {
            planSetPointer(setPointer, body);
        } else if (statement instanceof Statement.StepPointer stepPointer) {
            planStepPointer(stepPointer, body);
        } else if (statement instanceof Statement.SetEntry setEntry) {
            planSetEntry(setEntry, body);
        } else if (statement instanceof Statement.Cics cics) {
            planCics(cics, body);
        } else if (statement instanceof Statement.CicsCondition condition) {
            planCicsCondition(condition, body);
        } else if (statement instanceof Statement.CicsExtended extended) {
            planCicsExtended(extended, body);
        } else if (statement instanceof Statement.CicsHandleStack handleStack) {
            planCicsHandleStack(handleStack, body);
        } else if (statement instanceof Statement.CicsAbendHandler abendHandler) {
            planCicsAbendHandler(abendHandler, body);
        } else if (statement instanceof Statement.CicsAssign assign) {
            planCicsAssign(assign, body);
        } else if (statement instanceof Statement.CicsDelay delay) {
            planCicsDelay(delay, body);
        } else if (statement instanceof Statement.CicsSend send) {
            planCicsSend(send, body);
        } else if (statement instanceof Statement.CicsReceiveMap receive) {
            planCicsReceiveMap(receive, body);
        } else if (statement instanceof Statement.CicsContainer container) {
            planCicsContainer(container, body);
        } else if (statement instanceof Statement.CicsEnqueue enqueue) {
            planCicsEnqueue(enqueue, body);
        } else if (statement instanceof Statement.CicsTerminalUctran terminal) {
            planCicsTerminal(terminal, body);
        } else if (statement instanceof Statement.CicsFileCommand fileCommand) {
            planCicsFileCommand(fileCommand, body);
        } else if (statement instanceof Statement.CicsQueueCommand queueCommand) {
            planCicsQueueCommand(queueCommand, body);
        } else if (statement instanceof Statement.CicsIntervalCommand intervalCommand) {
            planCicsIntervalCommand(intervalCommand, body);
        } else if (statement instanceof Statement.CicsAsyncCommand asyncCommand) {
            planCicsAsyncCommand(asyncCommand, body);
        } else if (statement instanceof Statement.CicsInquireAssociation association) {
            planCicsInquireAssociation(association, body);
        } else if (statement instanceof Statement.CicsDeedit deedit) {
            Runnable field = planWholeView(deedit.field(), deedit.origin());
            if (field != null) {
                body.add(() -> {
                    run.visitVarInsn(Opcodes.ALOAD, 2);
                    field.run();
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "deedit",
                            "(" + CONTEXT + "L" + DATA_VIEW + ";)V", false);
                });
            }
        } else if (statement instanceof Statement.Sql sql) {
            planSql(sql, body);
        } else if (statement instanceof Statement.CicsAskTime askTime) {
            planCicsAskTime(askTime, body);
        } else if (statement instanceof Statement.CicsFormatTime formatTime) {
            planCicsFormatTime(formatTime, body);
        } else {
            report(statement.origin(), "statement is not supported by the generator yet");
        }
        if (javaNames != null) {
            javaNames.leave();
        }
    }

    private void planCics(Statement.Cics statement, List<Runnable> body) {
        Runnable commarea = planCicsCommarea(statement);
        if (statement.commarea() != null && commarea == null) {
            return;
        }
        Runnable programName = planCicsProgramData(statement);
        if (statement.programData() != null && programName == null) {
            return;
        }
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            switch (statement.operation()) {
                case LINK, XCTL -> {
                    if (programName == null) {
                        run.visitLdcInsn(statement.target());
                    } else {
                        programName.run();
                    }
                }
                case RETURN -> {
                    if (statement.target() == null) {
                        run.visitInsn(Opcodes.ACONST_NULL);
                    } else {
                        run.visitLdcInsn(statement.target());
                    }
                }
                case SYNCPOINT -> {
                    run.visitInsn(statement.rollback() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                    run.visitInsn(statement.suppressDefaultHandling()
                            ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "syncpointCondition",
                            "(" + CONTEXT + "ZZ)I", false);
                    emitCicsConditionTransfer();
                    return;
                }
                case ABEND -> {
                    if (programName != null) {
                        programName.run();
                    } else if (statement.target() == null) {
                        run.visitInsn(Opcodes.ACONST_NULL);
                    } else {
                        run.visitLdcInsn(statement.target());
                    }
                    run.visitInsn(statement.cancel() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                    run.visitInsn(statement.noDump() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "abendCondition",
                            "(" + CONTEXT + (programName != null ? "[B" : "Ljava/lang/String;")
                                    + "ZZ)I", false);
                    emitCicsConditionTransfer();
                    return;
                }
            }
            if (commarea == null) {
                run.visitInsn(Opcodes.ACONST_NULL);
            } else {
                commarea.run();
            }
            boolean returning = statement.operation() == Statement.CicsOperation.RETURN;
            if (returning) {
                run.visitInsn(statement.immediate() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            }
            run.visitInsn(statement.suppressDefaultHandling()
                    ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            String method = switch (statement.operation()) {
                case LINK -> "linkCondition";
                case XCTL -> "xctlCondition";
                case RETURN -> "returnTaskCondition";
                case SYNCPOINT, ABEND -> throw new IllegalStateException();
            };
            String name = programName == null ? "Ljava/lang/String;" : "[B";
            run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, method,
                    "(" + CONTEXT + name + "L" + DATA_VIEW + ";"
                            + (returning ? "Z" : "") + "Z)I", false);
            emitCicsConditionTransfer();
        });
    }

    /**
     * {@code PROGRAM(データ名)} の byte 列を積む命令 (設計 79 §4)。
     *
     * <p>CICS の program 名は 8 文字の英数字のデータ域である。数字項目や群項目を名前として
     * 読むと、実行時の値の表現に依存した名前ができるので翻訳時に断る。
     */
    private Runnable planCicsProgramData(Statement.Cics statement) {
        DataReference reference = statement.programData();
        if (reference == null) {
            return null;
        }
        if (DataCategory.of(reference) != DataCategory.ALPHANUMERIC) {
            report(statement.origin(), "EXEC CICS PROGRAM data area must be alphanumeric");
            return null;
        }
        OptionalInt length = lengthOf(reference, statement.origin());
        Runnable address = planAddress(reference, statement.origin());
        if (address == null || length.isEmpty()) {
            return null;
        }
        if (statement.operation() == Statement.CicsOperation.ABEND) {
            // ABEND コードは 4 文字の域である
            if (length.getAsInt() != 4) {
                report(statement.origin(), "EXEC CICS ABCODE data area must be exactly 4 bytes");
                return null;
            }
        } else if (length.getAsInt() < 1 || length.getAsInt() > 8) {
            report(statement.origin(), "EXEC CICS PROGRAM data area must be 1 to 8 bytes");
            return null;
        }
        return () -> {
            address.run();
            pushItemLength(reference.item(), length.getAsInt());
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "read",
                    "(L" + STORAGE + ";II)[B", false);
        };
    }

    /** 戻り値が段落番号なら現在の段落methodから返し、-1なら次の文へ進む。 */
    private void emitCicsConditionTransfer() {
        Label continues = new Label();
        run.visitInsn(Opcodes.DUP);
        run.visitJumpInsn(Opcodes.IFLT, continues);
        run.visitInsn(Opcodes.IRETURN);
        run.visitLabel(continues);
        run.visitInsn(Opcodes.POP);
    }

    private void planCicsCondition(Statement.CicsCondition statement, List<Runnable> body) {
        int target = statement.target() == null ? -1 : paragraphNames.indexOf(statement.target());
        if (statement.target() != null && target < 0) {
            report(statement.origin(), "undefined CICS condition handler: " + statement.target());
            return;
        }
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            push(statement.responseCode());
            if (statement.action() == Statement.CicsConditionAction.IGNORE) {
                run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "ignoreCondition",
                        "(" + CONTEXT + "I)V", false);
            } else if (statement.action() == Statement.CicsConditionAction.AID) {
                push(target);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "handleAid",
                        "(" + CONTEXT + "II)V", false);
            } else if (statement.target() == null) {
                run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "resetCondition",
                        "(" + CONTEXT + "I)V", false);
            } else {
                push(target);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "handleCondition",
                        "(" + CONTEXT + "II)V", false);
            }
        });
    }

    /** optionの名前、定数、データ域を3つの配列にして実行時へ渡す。 */
    private void planCicsExtended(Statement.CicsExtended statement, List<Runnable> body) {
        List<Statement.CicsExtendedOption> options = statement.options();
        List<Runnable> areas = new ArrayList<>();
        for (Statement.CicsExtendedOption option : options) {
            Runnable area = option.data() == null
                    ? () -> run.visitInsn(Opcodes.ACONST_NULL) : planWholeView(option.data(), statement.origin());
            if (area == null) {
                return;
            }
            areas.add(area);
        }
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            run.visitLdcInsn(statement.command());
            pushArray("java/lang/String", options.size(), i -> run.visitLdcInsn(options.get(i).name()));
            pushArray("java/lang/String", options.size(), i -> {
                if (options.get(i).literal() == null) {
                    run.visitInsn(Opcodes.ACONST_NULL);
                } else {
                    run.visitLdcInsn(options.get(i).literal());
                }
            });
            pushArray(DATA_VIEW, options.size(), i -> areas.get(i).run());
            run.visitInsn(statement.suppressDefaultHandling() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, "dev/cobolonjava/cics/CicsExtendedCommands", "execute",
                    "(" + CONTEXT + "Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;[L" + DATA_VIEW
                            + ";Z)I", false);
            emitCicsConditionTransfer();
        });
    }

    private void pushArray(String type, int size, java.util.function.IntConsumer element) {
        push(size);
        run.visitTypeInsn(Opcodes.ANEWARRAY, type);
        for (int i = 0; i < size; i++) {
            run.visitInsn(Opcodes.DUP);
            push(i);
            element.accept(i);
            run.visitInsn(Opcodes.AASTORE);
        }
    }

    private void planCicsHandleStack(
            Statement.CicsHandleStack statement, List<Runnable> body) {
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            String method = statement.action() == Statement.CicsHandleStackAction.PUSH
                    ? "pushHandle" : "popHandle";
            run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, method,
                    "(" + CONTEXT + ")V", false);
        });
    }

    private void planCicsAbendHandler(
            Statement.CicsAbendHandler statement, List<Runnable> body) {
        int target = statement.target() == null ? -1 : paragraphNames.indexOf(statement.target());
        if (statement.target() != null && target < 0) {
            report(statement.origin(), "undefined CICS abend handler: " + statement.target());
            return;
        }
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            String method = switch (statement.action()) {
                case LABEL -> {
                    push(target);
                    yield "handleAbend";
                }
                case CANCEL -> "cancelAbendHandler";
                case RESET -> "resetAbendHandler";
            };
            String descriptor = statement.action() == Statement.CicsAbendHandlerAction.LABEL
                    ? "(" + CONTEXT + "I)V" : "(" + CONTEXT + ")V";
            run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, method, descriptor, false);
        });
    }

    private static final String DB2_OPS = "dev/cobolonjava/db2/Db2RuntimeOps";

    /** EXEC SQL を実行する命令 (要件 FR-150)。host variable の形は翻訳時の整数の組で渡す。 */
    /** SQL の文と、そのあとの WHENEVER の行き先への移り。 */
    private void planSql(Statement.Sql statement, List<Runnable> body) {
        planSqlStatement(statement, body);
        Statement.SqlHandlers handlers = statement.handlers();
        if (handlers.isEmpty()) {
            return;
        }
        int[] targets = new int[3];
        List<String> names = java.util.Arrays.asList(handlers.notFound(), handlers.error(), handlers.warning());
        for (int i = 0; i < targets.length; i++) {
            targets[i] = names.get(i) == null ? -1 : paragraphNames.indexOf(names.get(i));
            if (names.get(i) != null && targets[i] < 0) {
                report(statement.origin(), "undefined WHENEVER paragraph: " + names.get(i));
                return;
            }
        }
        Runnable sqlca = planWholeView(statement.sqlca(), statement.origin());
        if (sqlca == null) {
            return;
        }
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            sqlca.run();
            for (int target : targets) {
                push(target);
            }
            run.visitMethodInsn(Opcodes.INVOKESTATIC, DB2_OPS, "whenever",
                    "(" + CONTEXT + "L" + DATA_VIEW + ";III)I", false);
            emitCicsConditionTransfer();
        });
    }

    private void planSqlStatement(Statement.Sql statement, List<Runnable> body) {
        Runnable sqlca = planWholeView(statement.sqlca(), statement.origin());
        if (sqlca == null) {
            return;
        }
        if (statement.kind() != Statement.SqlKind.EXECUTE) {
            String method = statement.kind() == Statement.SqlKind.COMMIT ? "commit" : "rollback";
            body.add(() -> {
                run.visitVarInsn(Opcodes.ALOAD, 2);
                sqlca.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, DB2_OPS, method,
                        "(" + CONTEXT + "L" + DATA_VIEW + ";)V", false);
            });
            return;
        }
        List<Statement.SqlHost> hosts = new ArrayList<>(statement.inputs());
        hosts.addAll(statement.outputs());
        List<Runnable> values = new ArrayList<>();
        List<Runnable> indicators = new ArrayList<>();
        int[] shape = new int[hosts.size() * dev.cobolonjava.db2.Db2RuntimeOps.SHAPE_WIDTH];
        for (int i = 0; i < hosts.size(); i++) {
            Statement.SqlHost host = hosts.get(i);
            Runnable value = planWholeView(host.value(), statement.origin());
            if (value == null) {
                return;
            }
            values.add(value);
            if (host.indicator() == null) {
                indicators.add(() -> run.visitInsn(Opcodes.ACONST_NULL));
            } else {
                Runnable indicator = planWholeView(host.indicator(), statement.origin());
                if (indicator == null) {
                    return;
                }
                indicators.add(indicator);
            }
            int base = i * dev.cobolonjava.db2.Db2RuntimeOps.SHAPE_WIDTH;
            shape[base] = host.kind();
            shape[base + 1] = host.digits();
            shape[base + 2] = host.scale();
            shape[base + 3] = host.extra();
        }
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            run.visitLdcInsn(statement.statementId());
            push(statement.operation().ordinal());
            run.visitLdcInsn(statement.sql());
            pushNullableString(statement.cursor());
            run.visitInsn(statement.withHold() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            emitArray(values, DATA_VIEW);
            emitArray(indicators, DATA_VIEW);
            emitIntArray(shape);
            push(statement.inputs().size());
            sqlca.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, DB2_OPS, "execute",
                    "(" + CONTEXT + "Ljava/lang/String;ILjava/lang/String;Ljava/lang/String;Z[L"
                            + DATA_VIEW + ";[L" + DATA_VIEW + ";[IIL" + DATA_VIEW + ";)V", false);
        });
    }

    private void emitIntArray(int[] values) {
        push(values.length);
        run.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_INT);
        for (int i = 0; i < values.length; i++) {
            run.visitInsn(Opcodes.DUP);
            push(i);
            push(values[i]);
            run.visitInsn(Opcodes.IASTORE);
        }
    }

    private void planCicsContainer(Statement.CicsContainer statement, List<Runnable> body) {
        Runnable nameData = planAreaBytes(statement.nameData(), statement.origin());
        Runnable channelData = planAreaBytes(statement.channelData(), statement.origin());
        Runnable area = planWholeView(statement.area(), statement.origin());
        Runnable length = statement.lengthData() == null
                ? () -> run.visitInsn(Opcodes.ACONST_NULL)
                : planWholeView(statement.lengthData(), statement.origin());
        if (nameData == null || channelData == null || area == null || length == null) {
            return;
        }
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            pushNullableString(statement.nameLiteral());
            nameData.run();
            pushNullableString(statement.channelLiteral());
            channelData.run();
            area.run();
            length.run();
            if (statement.put()) {
                push(statement.lengthLiteral());
            }
            run.visitInsn(statement.suppressDefaultHandling() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            String strings = "Ljava/lang/String;[BLjava/lang/String;[B";
            run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS,
                    statement.put() ? "putContainerCondition" : "getContainerCondition",
                    "(" + CONTEXT + strings + "L" + DATA_VIEW + ";L" + DATA_VIEW + ";"
                            + (statement.put() ? "I" : "") + "Z)I", false);
            emitCicsConditionTransfer();
        });
    }

    private void planCicsInquireAssociation(Statement.CicsInquireAssociation statement, List<Runnable> body) {
        List<Runnable> areas = new ArrayList<>();
        for (DataReference area : java.util.Arrays.asList(statement.applid(), statement.userid(),
                statement.facilityName(), statement.networkId(), statement.facilityType())) {
            Runnable view = area == null ? () -> run.visitInsn(Opcodes.ACONST_NULL)
                    : planWholeView(area, statement.origin());
            if (view == null) {
                return;
            }
            areas.add(view);
        }
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            areas.forEach(Runnable::run);
            run.visitInsn(statement.suppressDefaultHandling() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            String view = "L" + DATA_VIEW + ";";
            run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "inquireAssociationCondition",
                    "(" + CONTEXT + view + view + view + view + view + "Z)I", false);
            emitCicsConditionTransfer();
        });
    }

    private void planCicsAsyncCommand(Statement.CicsAsyncCommand statement, List<Runnable> body) {
        boolean runCommand = statement.kind() == dev.cobolonjava.cics.CicsRuntimeOps.ASYNC_RUN;
        Runnable transaction = planAreaBytes(statement.transactionData(), statement.origin());
        Runnable channel = planAreaBytes(runCommand ? statement.channelData() : null, statement.origin());
        if (transaction == null || channel == null) {
            return;
        }
        // 並びは FETCH の CHANNEL、token、COMPSTATUS、ABCODE、TIMEOUT
        List<Runnable> views = new ArrayList<>();
        for (DataReference area : java.util.Arrays.asList(runCommand ? null : statement.channelData(), statement.token(),
                statement.completionStatus(), statement.abendCode(), statement.timeoutArea())) {
            Runnable planned = area == null ? () -> run.visitInsn(Opcodes.ACONST_NULL)
                    : planWholeView(area, statement.origin());
            if (planned == null) {
                return;
            }
            views.add(planned);
        }
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            push(statement.kind());
            pushNullableString(statement.transactionLiteral());
            transaction.run();
            pushNullableString(runCommand ? statement.channelLiteral() : null);
            channel.run();
            views.get(0).run();
            views.get(1).run();
            views.get(2).run();
            views.get(3).run();
            push(statement.timeoutLiteral());
            views.get(4).run();
            run.visitInsn(statement.noSuspend() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            run.visitInsn(statement.suppressDefaultHandling() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            String view = "L" + DATA_VIEW + ";";
            run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "asyncCommandCondition",
                    "(" + CONTEXT + "ILjava/lang/String;[BLjava/lang/String;[B" + view + view + view + view + "I"
                            + view + "ZZ)I", false);
            emitCicsConditionTransfer();
        });
    }

    private void planCicsIntervalCommand(Statement.CicsIntervalCommand statement, List<Runnable> body) {
        String view = "L" + DATA_VIEW + ";";
        String name = "Ljava/lang/String;[B";
        int suppress = statement.suppressDefaultHandling() ? Opcodes.ICONST_1 : Opcodes.ICONST_0;
        if (statement.kind() == dev.cobolonjava.cics.CicsRuntimeOps.INTERVAL_CANCEL) {
            Runnable request = planAreaBytes(statement.requestData(), statement.origin());
            Runnable cancelled = planAreaBytes(statement.transactionData(), statement.origin());
            Runnable system = planAreaBytes(statement.sysidData(), statement.origin());
            if (request == null || cancelled == null || system == null) {
                return;
            }
            body.add(() -> {
                run.visitVarInsn(Opcodes.ALOAD, 2);
                pushNullableString(statement.requestLiteral());
                request.run();
                pushNullableString(statement.transactionLiteral());
                cancelled.run();
                pushNullableString(statement.sysidLiteral());
                system.run();
                run.visitInsn(suppress);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "cancelCondition",
                        "(" + CONTEXT + name + name + name + "Z)I", false);
                emitCicsConditionTransfer();
            });
            return;
        }
        List<Runnable> views = new ArrayList<>();
        List<DataReference> areas = statement.kind() == dev.cobolonjava.cics.CicsRuntimeOps.INTERVAL_RETRIEVE
                ? java.util.Arrays.asList(statement.data(), statement.lengthArea(), statement.returnTransactionData(),
                        statement.returnTerminalData(), statement.queueData())
                : java.util.Arrays.asList(statement.data(), statement.lengthArea());
        for (DataReference area : areas) {
            Runnable planned = area == null ? () -> run.visitInsn(Opcodes.ACONST_NULL)
                    : planWholeView(area, statement.origin());
            if (planned == null) {
                return;
            }
            views.add(planned);
        }
        if (statement.kind() == dev.cobolonjava.cics.CicsRuntimeOps.INTERVAL_RETRIEVE) {
            body.add(() -> {
                run.visitVarInsn(Opcodes.ALOAD, 2);
                views.forEach(Runnable::run);
                run.visitInsn(statement.waitForData() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                run.visitInsn(statement.setPointer() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                run.visitInsn(suppress);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "retrieveCondition",
                        "(" + CONTEXT + view + view + view + view + view + "ZZZ)I", false);
                emitCicsConditionTransfer();
            });
            return;
        }
        // 並びは TRANSID、REQID、RTRANSID、RTERMID、QUEUE、TERMID、USERID、CHANNEL、SYSID の byte 列
        List<Runnable> names = new ArrayList<>();
        for (DataReference area : java.util.Arrays.asList(statement.transactionData(), statement.requestData(),
                statement.returnTransactionData(), statement.returnTerminalData(), statement.queueData(),
                statement.terminalData(), statement.userData(), statement.channelData(), statement.sysidData())) {
            Runnable bytes = planAreaBytes(area, statement.origin());
            if (bytes == null) {
                return;
            }
            names.add(bytes);
        }
        List<Runnable> times = new ArrayList<>();
        for (Operand operand : java.util.Arrays.asList(statement.hhmmss(), statement.hours(), statement.minutes(),
                statement.seconds())) {
            Runnable value = operand == null ? () -> run.visitInsn(Opcodes.ACONST_NULL)
                    : planSourceDecimal(operand, statement.origin());
            if (value == null) {
                return;
            }
            times.add(value);
        }
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            pushNullableString(statement.transactionLiteral());
            names.get(0).run();
            push(statement.timing());
            times.forEach(Runnable::run);
            views.get(0).run();
            views.get(1).run();
            push(statement.lengthLiteral());
            pushNullableString(statement.requestLiteral());
            names.get(1).run();
            pushNullableString(statement.returnTransactionLiteral());
            names.get(2).run();
            pushNullableString(statement.returnTerminalLiteral());
            names.get(3).run();
            pushNullableString(statement.queueLiteral());
            names.get(4).run();
            pushNullableString(statement.terminalLiteral());
            names.get(5).run();
            pushNullableString(statement.userLiteral());
            names.get(6).run();
            pushNullableString(statement.channelLiteral());
            names.get(7).run();
            pushNullableString(statement.sysidLiteral());
            names.get(8).run();
            push((statement.attach() ? dev.cobolonjava.cics.CicsRuntimeOps.START_ATTACH : 0)
                    | (statement.noCheck() ? dev.cobolonjava.cics.CicsRuntimeOps.START_NOCHECK : 0));
            run.visitInsn(statement.protect() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            run.visitInsn(suppress);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "startCondition",
                    "(" + CONTEXT + name + "I" + DECIMAL + DECIMAL + DECIMAL + DECIMAL + view + view + "I"
                            + name + name + name + name + name + name + name + name + "IZZ)I", false);
            emitCicsConditionTransfer();
        });
    }

    private void planCicsQueueCommand(Statement.CicsQueueCommand statement, List<Runnable> body) {
        Runnable name = planAreaBytes(statement.nameData(), statement.origin());
        Runnable sysid = planAreaBytes(statement.sysidData(), statement.origin());
        if (name == null || sysid == null) {
            return;
        }
        // 並びは data、LENGTH、ITEM、NUMITEMS
        List<Runnable> views = new ArrayList<>();
        for (DataReference area : java.util.Arrays.asList(statement.data(), statement.lengthArea(),
                statement.itemArea(), statement.numItems())) {
            Runnable view = area == null ? () -> run.visitInsn(Opcodes.ACONST_NULL)
                    : planWholeView(area, statement.origin());
            if (view == null) {
                return;
            }
            views.add(view);
        }
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            push(statement.kind());
            pushNullableString(statement.nameLiteral());
            name.run();
            push(statement.nameLength());
            views.get(0).run();
            views.get(1).run();
            push(statement.lengthLiteral());
            views.get(2).run();
            push(statement.itemLiteral());
            views.get(3).run();
            pushNullableString(statement.sysidLiteral());
            sysid.run();
            push(statement.flags());
            run.visitInsn(statement.suppressDefaultHandling() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            String view = "L" + DATA_VIEW + ";";
            run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "queueCommandCondition",
                    "(" + CONTEXT + "ILjava/lang/String;[BI" + view + view + "I" + view + "I" + view
                            + "Ljava/lang/String;[BIZ)I", false);
            emitCicsConditionTransfer();
        });
    }

    private void planCicsFileCommand(Statement.CicsFileCommand statement, List<Runnable> body) {
        Runnable file = planAreaBytes(statement.fileData(), statement.origin());
        if (file == null) {
            return;
        }
        Runnable sysid = planAreaBytes(statement.sysidData(), statement.origin());
        if (sysid == null) {
            return;
        }
        // 並びは data、LENGTH、RIDFLD、KEYLENGTH、REQID、NUMREC、TOKEN
        List<Runnable> views = new ArrayList<>();
        for (DataReference area : java.util.Arrays.asList(statement.data(), statement.lengthArea(), statement.ridfld(),
                statement.keyLengthArea(), statement.reqidArea(), statement.numrec(), statement.tokenArea())) {
            Runnable view = area == null ? () -> run.visitInsn(Opcodes.ACONST_NULL)
                    : planWholeView(area, statement.origin());
            if (view == null) {
                return;
            }
            views.add(view);
        }
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            push(statement.kind());
            pushNullableString(statement.fileLiteral());
            file.run();
            views.get(0).run();
            views.get(1).run();
            push(statement.lengthLiteral());
            views.get(2).run();
            views.get(3).run();
            push(statement.keyLengthLiteral());
            views.get(4).run();
            push(statement.reqidLiteral());
            views.get(5).run();
            views.get(6).run();
            pushNullableString(statement.sysidLiteral());
            sysid.run();
            push(statement.flags());
            run.visitInsn(statement.suppressDefaultHandling() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            String view = "L" + DATA_VIEW + ";";
            run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "fileCommandCondition",
                    "(" + CONTEXT + "ILjava/lang/String;[B" + view + view + "I" + view + view + "I" + view + "I"
                            + view + view + "Ljava/lang/String;[BIZ)I", false);
            emitCicsConditionTransfer();
        });
    }

    private void planCicsTerminal(Statement.CicsTerminalUctran statement, List<Runnable> body) {
        Runnable terminal = planAreaBytes(statement.terminalData(), statement.origin());
        Runnable uctranst = planWholeView(statement.uctranst(), statement.origin());
        if (terminal == null || uctranst == null) {
            return;
        }
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            pushNullableString(statement.terminalLiteral());
            terminal.run();
            uctranst.run();
            run.visitInsn(statement.suppressDefaultHandling() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS,
                    statement.set() ? "setTerminalCondition" : "inquireTerminalCondition",
                    "(" + CONTEXT + "Ljava/lang/String;[BL" + DATA_VIEW + ";Z)I", false);
            emitCicsConditionTransfer();
        });
    }

    private void planCicsEnqueue(Statement.CicsEnqueue statement, List<Runnable> body) {
        Runnable address = planAddress(statement.resource(), statement.origin());
        if (address == null) {
            return;
        }
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            address.run();
            push(statement.length());
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "read", "(L" + STORAGE + ";II)[B", false);
            if (statement.enqueue()) {
                run.visitInsn(statement.noSuspend() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            }
            run.visitInsn(statement.taskScope() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            run.visitInsn(statement.suppressDefaultHandling() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS,
                    statement.enqueue() ? "enqueueCondition" : "dequeueCondition",
                    "(" + CONTEXT + "[B" + (statement.enqueue() ? "ZZZ" : "ZZ") + ")I", false);
            emitCicsConditionTransfer();
        });
    }

    /** 域の byte 列を積む。域が無ければ null を積む。長さが決まらなければ診断して null を返す。 */
    private Runnable planAreaBytes(DataReference reference, Origin origin) {
        if (reference == null) {
            return () -> run.visitInsn(Opcodes.ACONST_NULL);
        }
        OptionalInt length = lengthOf(reference, origin);
        Runnable address = planAddress(reference, origin);
        if (address == null || length.isEmpty()) {
            return null;
        }
        return () -> {
            address.run();
            pushItemLength(reference.item(), length.getAsInt());
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "read", "(L" + STORAGE + ";II)[B", false);
        };
    }

    private void planCicsReceiveMap(Statement.CicsReceiveMap statement, List<Runnable> body) {
        Runnable into = planWholeView(statement.into(), statement.origin());
        Runnable mapset = planBmsName(statement.mapset(), statement.mapsetData(), statement.origin());
        Runnable map = planBmsName(statement.map(), statement.mapData(), statement.origin());
        if (into == null || mapset == null || map == null) {
            return;
        }
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            mapset.run();
            map.run();
            into.run();
            run.visitInsn(statement.asis() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            run.visitInsn(statement.suppressDefaultHandling() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "receiveMapCondition",
                    "(" + CONTEXT + "Ljava/lang/String;Ljava/lang/String;L" + DATA_VIEW + ";ZZ)I", false);
            emitCicsConditionTransfer();
        });
    }

    /** MAP / MAPSET の名前。データ名なら実行時に読む。 */
    private Runnable planBmsName(String literal, DataReference data, Origin origin) {
        if (data == null) {
            return () -> pushNullableString(literal);
        }
        Runnable view = planWholeView(data, origin);
        return view == null ? null : () -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            view.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "bmsName",
                    "(" + CONTEXT + "L" + DATA_VIEW + ";)Ljava/lang/String;", false);
        };
    }

    private void planCicsSend(Statement.CicsSend statement, List<Runnable> body) {
        Runnable mapset = planBmsName(statement.mapset(), statement.mapsetData(), statement.origin());
        Runnable map = planBmsName(statement.map(), statement.mapData(), statement.origin());
        Runnable numberData = statement.cursorData() == null
                ? null : planWholeView(statement.cursorData(), statement.origin());
        if (mapset == null || map == null || statement.cursorData() != null && numberData == null) {
            return;
        }
        Runnable number = numberData == null ? () -> push(statement.cursor()) : () -> {
            numberData.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "sendNumber", "(L" + DATA_VIEW + ";)I", false);
        };
        Runnable from = statement.from() == null
                ? () -> run.visitInsn(Opcodes.ACONST_NULL)
                : planWholeView(statement.from(), statement.origin());
        if (from == null) {
            return;
        }
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            String descriptor;
            String method;
            switch (statement.kind()) {
                case MAP -> {
                    mapset.run();
                    map.run();
                    from.run();
                    push(statement.flags());
                    number.run();
                    method = "sendMapCondition";
                    descriptor = "(" + CONTEXT + "Ljava/lang/String;Ljava/lang/String;L"
                            + DATA_VIEW + ";IIZ)I";
                }
                case TEXT -> {
                    from.run();
                    push(statement.flags());
                    number.run();
                    method = "sendTextCondition";
                    descriptor = "(" + CONTEXT + "L" + DATA_VIEW + ";IIZ)I";
                }
                default -> {
                    push(statement.flags());
                    number.run();
                    method = "sendControlCondition";
                    descriptor = "(" + CONTEXT + "IIZ)I";
                }
            }
            run.visitInsn(statement.suppressDefaultHandling() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, method, descriptor, false);
            emitCicsConditionTransfer();
        });
    }

    private void planCicsDelay(Statement.CicsDelay statement, List<Runnable> body) {
        List<Runnable> values = new ArrayList<>();
        for (Operand operand : java.util.Arrays.asList(statement.hours(), statement.minutes(),
                statement.seconds(), statement.millis(), statement.interval())) {
            if (operand == null) {
                values.add(() -> run.visitInsn(Opcodes.ACONST_NULL));
                continue;
            }
            Runnable value = planSourceDecimal(operand, statement.origin());
            if (value == null) {
                return;
            }
            values.add(value);
        }
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            values.forEach(Runnable::run);
            run.visitInsn(statement.suppressDefaultHandling() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "delayCondition",
                    "(" + CONTEXT + DECIMAL + DECIMAL + DECIMAL + DECIMAL + DECIMAL + "Z)I", false);
            emitCicsConditionTransfer();
        });
    }

    private void planCicsAskTime(Statement.CicsAskTime statement, List<Runnable> body) {
        Runnable abstime = statement.abstime() == null
                ? () -> run.visitInsn(Opcodes.ACONST_NULL)
                : planWholeView(statement.abstime(), statement.origin());
        if (abstime == null) {
            return;
        }
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            abstime.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "askTime",
                    "(" + CONTEXT + "L" + DATA_VIEW + ";)V", false);
        });
    }

    private void planCicsFormatTime(Statement.CicsFormatTime statement, List<Runnable> body) {
        Origin origin = statement.origin();
        Runnable abstime = planSourceDecimal(new Operand.Reference(statement.abstime()), origin);
        Runnable date = statement.date() == null
                ? () -> run.visitInsn(Opcodes.ACONST_NULL)
                : planWholeView(statement.date(), origin);
        Runnable time = statement.time() == null
                ? () -> run.visitInsn(Opcodes.ACONST_NULL)
                : planWholeView(statement.time(), origin);
        if (abstime == null || date == null || time == null) {
            return;
        }
        int order = statement.dateOrder() == null ? -1 : statement.dateOrder().ordinal();
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            abstime.run();
            push(order);
            date.run();
            pushNullableString(statement.dateSeparator());
            time.run();
            pushNullableString(statement.timeSeparator());
            run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "formatTime",
                    "(" + CONTEXT + DECIMAL + "IL" + DATA_VIEW + ";Ljava/lang/String;L"
                            + DATA_VIEW + ";Ljava/lang/String;)V", false);
        });
    }

    private void pushNullableString(String value) {
        if (value == null) {
            run.visitInsn(Opcodes.ACONST_NULL);
        } else {
            run.visitLdcInsn(value);
        }
    }

    /** 項目全体を指す {@code DataView} を積む命令。 */
    private Runnable planWholeView(DataReference reference, Origin origin) {
        Runnable address = planAddress(reference, origin);
        OptionalInt length = lengthOf(reference, origin);
        if (address == null || length.isEmpty()) {
            return null;
        }
        return () -> {
            address.run();
            pushItemLength(reference.item(), length.getAsInt());
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "byReference",
                    "(L" + STORAGE + ";II)L" + DATA_VIEW + ";", false);
        };
    }

    private void planCicsAssign(Statement.CicsAssign statement, List<Runnable> body) {
        int expected = statement.option().length();
        Runnable address = planAddress(statement.target(), statement.origin());
        OptionalInt length = lengthOf(statement.target(), statement.origin());
        if (address == null || length.isEmpty() || length.getAsInt() != expected) {
            return;
        }
        String method = switch (statement.option()) {
            case ABCODE -> "assignAbcode";
            case APPLID -> "assignApplid";
            case PROGRAM -> "assignProgram";
        };
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            address.run();
            push(expected);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "byReference",
                    "(L" + STORAGE + ";II)L" + DATA_VIEW + ";", false);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, method,
                    "(" + CONTEXT + "L" + DATA_VIEW + ";)V", false);
        });
    }

    private Runnable planCicsCommarea(Statement.Cics statement) {
        if (statement.commarea() == null) {
            return null;
        }
        OptionalInt available = lengthOf(statement.commarea(), statement.origin());
        if (available.isEmpty()) {
            report(statement.origin(), "EXEC CICS COMMAREA must have a compile-time length");
            return null;
        }
        // LENGTHを省いたときはtranslatorと同じくデータ項目の長さを使う
        int length = statement.length() < 0 ? available.getAsInt() : statement.length();
        Runnable address = planAddress(statement.commarea(), statement.origin());
        if (address == null) {
            return null;
        }
        if (length > available.getAsInt()) {
            // LENGTH が項目より長い (暫定判断 P-146)。ホストは項目の番地から LENGTH の byte を渡すので、
            // 同じ記憶域に続く byte を含めて渡し、記憶域の端を越える分は binary zero を詰める
            int itemLength = available.getAsInt();
            return () -> {
                address.run();
                push(itemLength);
                push(length);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, CICS_OPS, "longCommarea",
                        "(L" + STORAGE + ";III)L" + DATA_VIEW + ";", false);
            };
        }
        return () -> {
            address.run();
            push(length);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "byReference",
                    "(L" + STORAGE + ";II)L" + DATA_VIEW + ";", false);
        };
    }

    /**
     * {@code DISPLAY} を組み立てる。
     *
     * <p>被演算子は並べて出し、行を改めるのは<b>最後の 1 個だけ</b>である。
     * 途中で改めると、1 つの {@code DISPLAY} が複数行になってしまう。
     */
    private void planDisplay(Statement.Display statement, List<Runnable> body) {
        List<Runnable> parts = new ArrayList<>();
        for (Operand operand : statement.operands()) {
            Runnable bytes = planDisplayBytes(operand, statement.origin());
            if (bytes == null) {
                return;
            }
            parts.add(bytes);
        }
        boolean toError = statement.upon() == SpecialNames.FunctionName.SYSERR;
        body.add(() -> {
            for (int i = 0; i < parts.size(); i++) {
                parts.get(i).run();
                run.visitVarInsn(Opcodes.ALOAD, 2);
                boolean last = i == parts.size() - 1;
                run.visitInsn(last && statement.advancing() ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                run.visitInsn(toError ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "display",
                        "([B" + Type.getDescriptor(ProgramContext.class) + "ZZ)V", false);
            }
        });
    }

    /**
     * {@code DISPLAY} が出すバイト列。
     *
     * <p>{@code COMP} や {@code COMP-3} の項目をそのまま出しても読めないため、
     * 同じ桁数・同じ小数部の {@code DISPLAY} 項目として符号化し直す。
     */
    private Runnable planDisplayBytes(Operand operand, Origin origin) {
        if (operand instanceof Operand.Reference reference
                && reference.reference().item().isDynamic() && isUtf8(operand)) {
            return planUtf8AsDisplay(operand, origin);
        }
        if (categoryOfArgument(operand) == DataCategory.NATIONAL) {
            // 国字はコードページの文字へ直して出す。表せない文字は置換文字になる
            Runnable bytes = planNationalBytes(operand, origin, lengthOf(operand));
            return bytes == null ? null : () -> {
                bytes.run();
                loadCodePage();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, NATIONAL, "toDisplay",
                        "([B" + CODE_PAGE + ")[B", false);
            };
        }
        if (operand instanceof Operand.Reference reference
                && needsDisplayConversion(reference.reference())) {
            Runnable value = planSourceDecimal(operand, origin);
            DataItem item = reference.reference().item();
            if (isFloating(reference.reference())) {
                return value == null ? null : () -> {
                    value.run();
                    push(item.usage() == Usage.COMP_1 ? 4 : 8);
                    loadCodePage();
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "displayFloat",
                            "(" + DECIMAL + "I" + CODE_PAGE + ")[B", false);
                };
            }
            String shape = displayShapeConstant(item, origin);
            if (value == null || shape == null) {
                return null;
            }
            if (item.usage() == Usage.COMP_3) {
                Runnable offset = planAddress(reference.reference(), origin);
                String packed = numericItemConstant(item, origin);
                if (offset == null || packed == null) {
                    return null;
                }
                return () -> {
                    run.visitFieldInsn(Opcodes.GETSTATIC, internal, packed, NUMERIC_ITEM);
                    offset.run();
                    run.visitFieldInsn(Opcodes.GETSTATIC, internal, shape, NUMERIC_ITEM);
                    push(displaySeparate && hasSign(item) ? 1 : 0);
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "displayPacked",
                            "(" + NUMERIC_ITEM + "L" + STORAGE + ";I" + NUMERIC_ITEM + "Z)[B", false);
                };
            }
            return () -> {
                value.run();
                run.visitFieldInsn(Opcodes.GETSTATIC, internal, shape, NUMERIC_ITEM);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS,
                        displaySeparate && hasSign(item) ? "displaySeparate" : "displayForm",
                        "(" + DECIMAL + NUMERIC_ITEM + ")[B", false);
            };
        }
        if (operand instanceof Operand.Function function && function.returns().isNumeric()) {
            Runnable value = planFunctionDecimal(function);
            if (value == null) {
                return null;
            }
            boolean floating = function.intrinsic().returnsFloating();
            // LENGTH と BYTE-LENGTH は 9 桁の整数を返す
            int digits = function.intrinsic() == Intrinsic.LENGTH
                    || function.intrinsic() == Intrinsic.BYTE_LENGTH ? 9 : 0;
            return () -> {
                value.run();
                push(floating ? 8 : digits);
                loadCodePage();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS,
                        floating ? "displayFloat" : "displayFunction",
                        "(" + DECIMAL + "I" + CODE_PAGE + ")[B", false);
            };
        }
        int length = operand instanceof Operand.Reference reference
                ? reference.reference().constantLength().orElse(0)
                : 0;
        return planSourceBytes(operand, origin, length);
    }

    /** 記憶域の形のままでは読めない項目かどうか。 */
    private boolean needsDisplayConversion(DataReference reference) {
        if (reference.refMod() != null || !DataCategory.of(reference).isNumeric()) {
            return false;
        }
        Usage usage = reference.item().usage();
        if (displaySeparate && hasSign(reference.item()) && !reference.item().signPosition().isSeparate()) {
            return true;
        }
        return usage != null && usage != Usage.DISPLAY;
    }

    /**
     * 表示に使う PICTURE。記憶域の幅いっぱいまで値を持てる 2 進項目 ({@code COMP-5} と
     * {@code TRUNC(BIN)}) は、PICTURE の桁数でなく幅の桁数 (5・10・20 桁) で出す。
     */
    static String displayPicture(DataItem item, String trunc) {
        Picture picture = item.picture();
        boolean wide = item.usage() == Usage.COMP_5 || (item.usage() == Usage.COMP && trunc.equals("BIN"));
        int scale = picture.scale();
        int digits = switch (item.length()) {
            case 2 -> 5;
            case 4 -> 10;
            default -> 20;
        };
        if (!wide || scale < 0 || scale > picture.digits()) {
            return picture.source();
        }
        return "S9(" + (digits - scale) + ")" + (scale == 0 ? "" : "V9(" + scale + ")");
    }

    /** 同じ桁数・同じ小数部の {@code DISPLAY} 項目。表示の形へ直すために使う。 */
    private String displayShapeConstant(DataItem item, Origin origin) {
        String picture = displayPicture(item, trunc);
        String key = "S:" + picture;
        return constants.computeIfAbsent(key, k -> {
            String name = constantName("S", "SHOWN", picture);
            return new Constant(name, NUMERIC_ITEM, () -> {
                clinit.visitLdcInsn(picture);
                clinit.visitFieldInsn(Opcodes.GETSTATIC, Type.getInternalName(Usage.class),
                        Usage.DISPLAY.name(), Type.getDescriptor(Usage.class));
                clinit.visitMethodInsn(Opcodes.INVOKESTATIC,
                        Type.getInternalName(NumericItem.class), "of",
                        "(Ljava/lang/String;" + Type.getDescriptor(Usage.class) + ")"
                                + NUMERIC_ITEM, false);
            });
        }).name();
    }

    // ---- STRING / UNSTRING ----

    /**
     * {@code STRING} を組み立てる。
     *
     * <p>結果は<b>あふれたかどうか</b>と<b>次に書く位置</b>を持つ。どちらも実行してみないと
     * 分からないため、結果を局所変数へ取ってから使う。
     */
    private void planString(Statement.StringStatement statement, List<Runnable> body) {
        Runnable offset = planAddress(statement.target(), statement.origin());
        OptionalInt length = lengthOf(statement.target(), statement.origin());
        if (offset == null || length.isEmpty()) {
            return;
        }
        Runnable pointer = planPointerValue(statement.pointer(), statement.origin());
        if (pointer == null) {
            return;
        }

        List<Runnable> sources = new ArrayList<>();
        for (Statement.StringStatement.StringSource source : statement.sources()) {
            for (Operand value : source.values()) {
                Runnable planned = planStringSource(value, source.delimiter(), statement.origin());
                if (planned == null) {
                    return;
                }
                sources.add(planned);
            }
        }

        int result = local("stringResult", Type.getDescriptor(StringVerb.Result.class));
        Runnable storePointer = planStoreResultInt(statement.pointer(), result,
                Type.getInternalName(StringVerb.Result.class), "pointer", false,
                statement.origin());
        if (storePointer == null) {
            return;
        }
        List<Runnable> onOverflow = planStatements(overflowOf(statement.overflow(), true));
        List<Runnable> otherwise = planStatements(overflowOf(statement.overflow(), false));

        body.add(() -> {
            offset.run();
            pushItemLength(statement.target().item(), length.getAsInt());
            pointer.run();
            emitArray(sources, Type.getInternalName(StringVerb.Source.class));
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "string",
                    "(L" + STORAGE + ";III[" + Type.getDescriptor(StringVerb.Source.class) + ")"
                            + Type.getDescriptor(StringVerb.Result.class), false);
            run.visitVarInsn(Opcodes.ASTORE, result);
            storePointer.run();
            emitOverflowBranch(statement.overflow(), result,
                    Type.getInternalName(StringVerb.Result.class), onOverflow, otherwise);
        });
    }

    private Runnable planStringSource(Operand value, Operand delimiter, Origin origin) {
        Runnable bytes = planInspectBytes(value, origin);
        if (bytes == null) {
            return null;
        }
        if (delimiter == null) {
            return () -> {
                bytes.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC,
                        Type.getInternalName(StringVerb.Source.class), "bySize",
                        "([B)" + Type.getDescriptor(StringVerb.Source.class), false);
            };
        }
        Runnable delimiterBytes = planInspectBytes(delimiter, origin);
        if (delimiterBytes == null) {
            return null;
        }
        return () -> {
            bytes.run();
            delimiterBytes.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC,
                    Type.getInternalName(StringVerb.Source.class), "delimitedBy",
                    "([B[B)" + Type.getDescriptor(StringVerb.Source.class), false);
        };
    }

    private void planUnstring(Statement.Unstring statement, List<Runnable> body) {
        Runnable offset = planAddress(statement.source(), statement.origin());
        // 送り出す側なので、可変長の表を含む群なら<b>いま何個あるか</b>までである
        Runnable length = planSendingLength(statement.source(), statement.origin());
        if (offset == null || length == null) {
            return;
        }
        Runnable pointer = planPointerValue(statement.pointer(), statement.origin());
        if (pointer == null) {
            return;
        }

        List<Runnable> delimiters = new ArrayList<>();
        for (Statement.Unstring.UnstringDelimiter delimiter : statement.delimiters()) {
            Runnable bytes = planInspectBytes(delimiter.value(), statement.origin());
            if (bytes == null) {
                return;
            }
            String factory = delimiter.all() ? "all" : "of";
            delimiters.add(() -> {
                bytes.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC,
                        Type.getInternalName(UnstringVerb.Delimiter.class), factory,
                        "([B)" + Type.getDescriptor(UnstringVerb.Delimiter.class), false);
            });
        }

        List<Runnable> fields = new ArrayList<>();
        for (Statement.Unstring.UnstringTarget target : statement.targets()) {
            OptionalInt fieldLength = lengthOf(target.field(), statement.origin());
            if (fieldLength.isEmpty()) {
                return;
            }
            int size = fieldLength.getAsInt();
            fields.add(() -> {
                pushItemLength(target.field().item(), size);
                run.visitMethodInsn(Opcodes.INVOKESTATIC,
                        Type.getInternalName(UnstringVerb.Field.class), "of",
                        "(I)" + Type.getDescriptor(UnstringVerb.Field.class), false);
            });
        }

        int result = local("unstringResult", Type.getDescriptor(UnstringVerb.Result.class));
        List<Runnable> stores = new ArrayList<>();
        for (int i = 0; i < statement.targets().size(); i++) {
            Runnable store = planUnstringTarget(statement.targets().get(i), i, result,
                    statement.origin());
            if (store == null) {
                return;
            }
            stores.add(store);
        }
        String resultType = Type.getInternalName(UnstringVerb.Result.class);
        Runnable storePointer = planStoreResultInt(statement.pointer(), result, resultType,
                "pointer", false, statement.origin());
        // TALLYING は<b>足し込む</b>。入れ替えない (規格 VI-135)
        Runnable storeTallying = planStoreResultInt(statement.tallying(), result, resultType,
                "tallying", true, statement.origin());
        if (storePointer == null || storeTallying == null) {
            return;
        }
        List<Runnable> onOverflow = planStatements(overflowOf(statement.overflow(), true));
        List<Runnable> otherwise = planStatements(overflowOf(statement.overflow(), false));

        body.add(() -> {
            offset.run();
            length.run();
            pointer.run();
            emitArray(delimiters, Type.getInternalName(UnstringVerb.Delimiter.class));
            emitArray(fields, Type.getInternalName(UnstringVerb.Field.class));
            loadCodePage();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "unstring",
                    "(L" + STORAGE + ";III[" + Type.getDescriptor(UnstringVerb.Delimiter.class)
                            + "[" + Type.getDescriptor(UnstringVerb.Field.class) + CODE_PAGE + ")"
                            + Type.getDescriptor(UnstringVerb.Result.class), false);
            run.visitVarInsn(Opcodes.ASTORE, result);
            stores.forEach(Runnable::run);
            storePointer.run();
            storeTallying.run();
            emitOverflowBranch(statement.overflow(), result, resultType, onOverflow, otherwise);
        });
    }

    private Runnable planUnstringTarget(Statement.Unstring.UnstringTarget target, int index,
                                        int result, Origin origin) {
        Runnable fieldOffset = planAddress(target.field(), origin);
        OptionalInt fieldLength = lengthOf(target.field(), origin);
        if (fieldOffset == null || fieldLength.isEmpty()) {
            return null;
        }
        String resultType = Type.getInternalName(UnstringVerb.Result.class);

        Runnable delimiter = null;
        if (target.delimiter() != null) {
            Runnable at = planAddress(target.delimiter(), origin);
            OptionalInt size = lengthOf(target.delimiter(), origin);
            if (at == null || size.isEmpty()) {
                return null;
            }
            boolean justified = target.delimiter().item().justified();
            delimiter = () -> {
                run.visitVarInsn(Opcodes.ALOAD, result);
                push(index);
                at.run();
                push(size.getAsInt());
                run.visitInsn(justified ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                loadCodePage();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "storeUnstringDelimiter",
                        "(L" + resultType + ";IL" + STORAGE + ";IIZ" + CODE_PAGE + ")V", false);
            };
        }

        Runnable count = null;
        if (target.count() != null) {
            Runnable at = planAddress(target.count(), origin);
            String field = numericItemConstant(target.count().item(), origin);
            if (at == null || field == null) {
                return null;
            }
            count = () -> {
                run.visitVarInsn(Opcodes.ALOAD, result);
                push(index);
                run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, NUMERIC_ITEM);
                at.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "storeUnstringCount",
                        "(L" + resultType + ";I" + NUMERIC_ITEM + "L" + STORAGE + ";I)V", false);
            };
        }

        // 受取項目が数字なら、切り出したものを<b>符号なし整数</b>として入れる。
        // 英数字として詰めると、桁があふれたときに上の桁が残る (NC218A)
        boolean numeric = DataCategory.of(target.field()).isNumeric();
        String numericField = numeric
                ? numericItemConstant(target.field().item(), origin)
                : null;
        if (numeric && numericField == null) {
            return null;
        }
        boolean justifiedField = target.field().item().justified();
        Runnable writeDelimiter = delimiter;
        Runnable writeCount = count;
        return () -> {
            run.visitVarInsn(Opcodes.ALOAD, result);
            push(index);
            if (numeric) {
                run.visitFieldInsn(Opcodes.GETSTATIC, internal, numericField, NUMERIC_ITEM);
                fieldOffset.run();
                loadCodePage();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "storeUnstringNumeric",
                        "(L" + resultType + ";I" + NUMERIC_ITEM + "L" + STORAGE + ";I"
                                + CODE_PAGE + ")V", false);
            } else {
                fieldOffset.run();
                push(fieldLength.getAsInt());
                run.visitInsn(justifiedField ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                loadCodePage();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "storeUnstringField",
                        "(L" + resultType + ";IL" + STORAGE + ";IIZ" + CODE_PAGE + ")V", false);
            }
            if (writeDelimiter != null) {
                writeDelimiter.run();
            }
            if (writeCount != null) {
                writeCount.run();
            }
        };
    }

    /** {@code WITH POINTER} の現在値。指定がなければ 1 から書き始める。 */
    private Runnable planPointerValue(DataReference pointer, Origin origin) {
        if (pointer == null) {
            return () -> push(1);
        }
        Runnable value = planSourceDecimal(new Operand.Reference(pointer), origin);
        if (value == null) {
            return null;
        }
        return () -> {
            value.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "toInt", "(" + DECIMAL + ")I", false);
        };
    }

    /** 実行結果の整数を項目へ書き戻す命令。書き戻す先がなければ何もしない。 */
    /**
     * {@code UNSTRING} が返した数を受取項目へ入れる。
     *
     * @param accumulate 入れ替えずに<b>足し込む</b>か。{@code TALLYING} がそうである
     */
    private Runnable planStoreResultInt(DataReference target, int result, String resultType,
                                        String accessor, boolean accumulate, Origin origin) {
        if (target == null) {
            return () -> { };
        }
        Runnable offset = planAddress(target, origin);
        String field = numericItemConstant(target.item(), origin);
        if (offset == null || field == null) {
            return null;
        }
        String entry = accumulate ? "addInteger" : "storeInteger";
        return () -> {
            run.visitVarInsn(Opcodes.ALOAD, result);
            run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, resultType, accessor, "()I", false);
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, NUMERIC_ITEM);
            offset.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, entry,
                    "(I" + NUMERIC_ITEM + "L" + STORAGE + ";I)V", false);
        };
    }

    private static List<Statement> overflowOf(Statement.Overflow overflow, boolean onOverflow) {
        if (overflow == null) {
            return List.of();
        }
        return onOverflow ? overflow.onOverflow() : overflow.otherwise();
    }

    private void emitOverflowBranch(Statement.Overflow overflow, int result, String resultType,
                                    List<Runnable> onOverflow, List<Runnable> otherwise) {
        if (overflow == null) {
            return;
        }
        Label noOverflow = new Label();
        Label end = new Label();
        run.visitVarInsn(Opcodes.ALOAD, result);
        run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, resultType, "overflow", "()Z", false);
        run.visitJumpInsn(Opcodes.IFEQ, noOverflow);
        onOverflow.forEach(Runnable::run);
        run.visitJumpInsn(Opcodes.GOTO, end);
        run.visitLabel(noOverflow);
        otherwise.forEach(Runnable::run);
        run.visitLabel(end);
    }

    /**
     * {@code SEARCH} を組み立てる (要件 FR-066)。
     *
     * <p>形は素直な繰り返しである。<b>指標を初期化しない</b>のが要で、どこから見はじめるかは
     * 直前の {@code SET} が決める。すでに範囲の外なら一度も見ずに {@code AT END} へ行く。
     *
     * <pre>
     * 先頭:  指標 &gt; 回数 ならば 終わり へ
     *        条件1 が成り立てば 当たり1 へ
     *        条件2 が成り立てば 当たり2 へ
     *        指標 = 指標 + 1
     *        先頭 へ
     * 終わり: AT END の文
     *        出口 へ
     * 当たり1: その文 ; 出口 へ
     * 当たり2: その文 ; 出口 へ
     * 出口:
     * </pre>
     *
     * <p>当たったところで<b>繰り返しから抜ける</b>。{@code PERFORM} の形では書けないのは
     * ここであり、飛び先を直に置いている。
     */
    private void planSearch(Statement.Search statement, List<Runnable> body) {
        Runnable step = planIndexStep(statement.index(), statement.origin());
        if (step == null) {
            return;
        }
        Runnable stepVarying = null;
        if (statement.varying() != null) {
            stepVarying = planIndexStep(statement.varying(), statement.origin());
            if (stepVarying == null) {
                return;
            }
        }
        Runnable limit = planSourceDecimal(new Operand.Reference(statement.index()),
                statement.origin());
        Runnable bound = planOccurs(statement.occurs(), statement.occursDepending(),
                statement.origin());
        if (limit == null || bound == null) {
            return;
        }

        List<Runnable> atEnd = planStatements(statement.atEnd());
        List<List<Runnable>> matched = new ArrayList<>();
        for (Statement.Search.When when : statement.whens()) {
            matched.add(planStatements(when.statements()));
        }
        Runnable advance = stepVarying;
        body.add(() -> {
            Label top = new Label();
            Label exhausted = new Label();
            Label done = new Label();
            Label[] hit = new Label[statement.whens().size()];
            for (int i = 0; i < hit.length; i++) {
                hit[i] = new Label();
            }

            run.visitLabel(top);
            // 指標が回数を超えていたら、そこで終わりである
            limit.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "toInt", "(" + DECIMAL + ")I", false);
            bound.run();
            run.visitJumpInsn(Opcodes.IF_ICMPGT, exhausted);
            for (int i = 0; i < hit.length; i++) {
                emitCondition(statement.whens().get(i).condition(), hit[i], true);
            }
            step.run();
            if (advance != null) {
                advance.run();
            }
            run.visitJumpInsn(Opcodes.GOTO, top);

            run.visitLabel(exhausted);
            atEnd.forEach(Runnable::run);
            run.visitJumpInsn(Opcodes.GOTO, done);
            for (int i = 0; i < hit.length; i++) {
                run.visitLabel(hit[i]);
                matched.get(i).forEach(Runnable::run);
                run.visitJumpInsn(Opcodes.GOTO, done);
            }
            run.visitLabel(done);
        });
    }

    /**
     * {@code SEARCH ALL} を組み立てる (要件 FR-066)。
     *
     * <p>2 分探索である。<b>指標は使う側が用意しなくてよい</b>。探索そのものが範囲を
     * 狭めながら指標を決める。
     *
     * <pre>
     * 下 = 1 ; 上 = 回数
     * 先頭:   下 &gt; 上 ならば 終わり へ
     *         指標 = (下 + 上) / 2
     *         鍵1 を比べる。小さければ 手前 へ、大きければ 奥 へ
     *         鍵2 を比べる。… (すべて等しければ落ちる)
     *         当たりの文 ; 出口 へ
     * 手前:   上 = 指標 - 1 ; 先頭 へ
     * 奥:     下 = 指標 + 1 ; 先頭 へ
     * 終わり: AT END の文
     * 出口:
     * </pre>
     *
     * <p>「手前」と「奥」のどちらへ行くかは<b>鍵の向きで入れ替わる</b>。昇順なら鍵が
     * 小さいときに奥を、降順なら手前を見る。捨てる半分が逆になる。
     */
    private void planSearchAll(Statement.SearchAll statement, List<Runnable> body) {
        Runnable store = planStoreIndex(statement.index(), statement.origin());
        if (store == null) {
            return;
        }
        List<Runnable> comparisons = new ArrayList<>();
        for (Statement.SearchAll.KeyTest key : statement.keys()) {
            Runnable comparison = planComparison(key.test());
            if (comparison == null) {
                return;
            }
            comparisons.add(comparison);
        }
        Runnable bound = planOccurs(statement.occurs(), statement.occursDepending(),
                statement.origin());
        if (bound == null) {
            return;
        }
        List<Runnable> atEnd = planStatements(statement.atEnd());
        List<Runnable> matched = planStatements(statement.whenStatements());

        int low = local("low", "I");
        int high = local("high", "I");
        int compared = local("compared", "I");
        body.add(() -> {
            Label top = new Label();
            Label lower = new Label();
            Label upper = new Label();
            Label exhausted = new Label();
            Label done = new Label();

            run.visitInsn(Opcodes.ICONST_1);
            run.visitVarInsn(Opcodes.ISTORE, low);
            bound.run();
            run.visitVarInsn(Opcodes.ISTORE, high);

            run.visitLabel(top);
            run.visitVarInsn(Opcodes.ILOAD, low);
            run.visitVarInsn(Opcodes.ILOAD, high);
            run.visitJumpInsn(Opcodes.IF_ICMPGT, exhausted);
            // 指標を真ん中へ置く。鍵の添字がこれを読む
            run.visitVarInsn(Opcodes.ILOAD, low);
            run.visitVarInsn(Opcodes.ILOAD, high);
            run.visitInsn(Opcodes.IADD);
            run.visitInsn(Opcodes.ICONST_2);
            run.visitInsn(Opcodes.IDIV);
            store.run();

            for (int i = 0; i < comparisons.size(); i++) {
                boolean ascending = statement.keys().get(i).ascending();
                // 比較の値は局所変数へ取る。飛び先ごとに作用対象の深さが変わらないようにする
                comparisons.get(i).run();
                run.visitVarInsn(Opcodes.ISTORE, compared);
                run.visitVarInsn(Opcodes.ILOAD, compared);
                run.visitJumpInsn(Opcodes.IFLT, ascending ? upper : lower);
                run.visitVarInsn(Opcodes.ILOAD, compared);
                run.visitJumpInsn(Opcodes.IFGT, ascending ? lower : upper);
            }
            matched.forEach(Runnable::run);
            run.visitJumpInsn(Opcodes.GOTO, done);

            // 前半分を捨てる
            run.visitLabel(upper);
            emitHalf(low, high, true);
            run.visitJumpInsn(Opcodes.GOTO, top);
            // 後ろ半分を捨てる
            run.visitLabel(lower);
            emitHalf(low, high, false);
            run.visitJumpInsn(Opcodes.GOTO, top);

            run.visitLabel(exhausted);
            atEnd.forEach(Runnable::run);
            run.visitLabel(done);
        });
    }

    /** 範囲を半分に狭める。{@code toUpper} なら真ん中の次から、そうでなければ手前まで。 */
    private void emitHalf(int low, int high, boolean toUpper) {
        run.visitVarInsn(Opcodes.ILOAD, low);
        run.visitVarInsn(Opcodes.ILOAD, high);
        run.visitInsn(Opcodes.IADD);
        run.visitInsn(Opcodes.ICONST_2);
        run.visitInsn(Opcodes.IDIV);
        run.visitInsn(Opcodes.ICONST_1);
        if (toUpper) {
            run.visitInsn(Opcodes.IADD);
            run.visitVarInsn(Opcodes.ISTORE, low);
        } else {
            run.visitInsn(Opcodes.ISUB);
            run.visitVarInsn(Opcodes.ISTORE, high);
        }
    }

    /** 積んである {@code int} を指標へ書き込む命令。 */
    private Runnable planStoreIndex(DataReference index, Origin origin) {
        Runnable address = planAddress(index, origin);
        String field = numericItemConstant(index.item(), origin);
        if (address == null || field == null) {
            return null;
        }
        return () -> {
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, NUMERIC_ITEM);
            address.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "storeInteger",
                    "(I" + NUMERIC_ITEM + "L" + STORAGE + ";I)V", false);
        };
    }

    /** 指標を 1 進める命令。 */
    private Runnable planIndexStep(DataReference index, Origin origin) {
        Runnable current = planSourceDecimal(new Operand.Reference(index), origin);
        if (current == null) {
            return null;
        }
        String one = decimalConstant(Decimal.of(1, 0));
        return planStore(index, () -> {
            current.run();
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, one, DECIMAL);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "add",
                    "(" + DECIMAL + DECIMAL + ")" + DECIMAL, false);
        }, origin);
    }

    /**
     * {@code ACCEPT} を組み立てる (要件 FR-060、テスト時の固定は FR-204)。
     *
     * <p>送出側は<b>符号なし整数の表示形式のバイト列</b>である。日付でも端末からの入力でも
     * 同じ形なので、違うのは値を作る呼び出しだけである。詰め方は普通の転記と同じ規則で決まる。
     */
    private void planAccept(Statement.Accept statement, List<Runnable> body) {
        Runnable address = planAddress(statement.target(), statement.origin());
        OptionalInt length = lengthOf(statement.target(), statement.origin());
        if (address == null || length.isEmpty()) {
            return;
        }
        String register = statement.register();
        Runnable source = statement.source() == Statement.Accept.Source.REGISTER
                ? () -> {
                    run.visitVarInsn(Opcodes.ALOAD, 2);
                    run.visitLdcInsn(register);
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "register",
                            "(" + Type.getDescriptor(ProgramContext.class)
                                    + "Ljava/lang/String;)[B", false);
                }
                : () -> {
                    run.visitVarInsn(Opcodes.ALOAD, 2);
                    // 受取項目が 1 レコードに収まらなければ、収まるまで読む (要件 FR-090)
                    pushItemLength(statement.target().item(), length.getAsInt());
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "acceptLine",
                            "(" + Type.getDescriptor(ProgramContext.class) + "I)[B", false);
                };

        if (statement.kind() == MoveRules.Kind.ALPHANUMERIC) {
            boolean justified = statement.target().item().justified();
            body.add(() -> {
                source.run();
                address.run();
                pushItemLength(statement.target().item(), length.getAsInt());
                run.visitInsn(justified ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                loadCodePage();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "moveAlphanumeric",
                        "([BL" + STORAGE + ";IIZ" + CODE_PAGE + ")V", false);
            });
            return;
        }
        String field = numericItemConstant(statement.target().item(), statement.origin());
        if (field == null) {
            return;
        }
        body.add(() -> {
            source.run();
            loadCodePage();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "asInteger",
                    "([B" + CODE_PAGE + ")" + DECIMAL, false);
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, NUMERIC_ITEM);
            address.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "moveNumeric",
                    "(" + DECIMAL + NUMERIC_ITEM + "L" + STORAGE + ";I)V", false);
        });
    }

    /**
     * {@code INITIALIZE} を組み立てる (要件 FR-060)。
     *
     * <p>入る値は翻訳時に決まるので、<b>書き込むバイト列も決まる</b>。基本項目ごとの転記へ
     * 展開せず、連続する部分ごとにまとめて 1 回で書く。表の反復の数だけ転記が並ぶのを
     * 避けるためである。
     *
     * <p>{@code FILLER} と {@code REDEFINES} で重ねた項目は初期化しない。だから
     * 一括で塗り潰すのではなく、書く場所だけを選んで書いている。
     */
    private void planInitialize(Statement.Initialize statement, List<Runnable> body) {
        Runnable address = planAddress(statement.target(), statement.origin());
        if (address == null) {
            return;
        }
        DataItem item = statement.target().item();
        byte[] initial = item.section() == DataSection.LINKAGE
                ? linkageInitialImages.get(item.record()) : initialStorageBytes;
        InitializeImage.Result image = InitializeImage.build(item,
                statement.withFiller(), statement.replacing(), statement.toValue(),
                statement.toDefault(), initial, codePage,
                specialNames.highValue(), specialNames.lowValue());
        diagnostics.addAll(image.diagnostics());
        if (!image.succeeded()) {
            return;
        }
        if (image.runs().isEmpty()) {
            // 何も書き込まない INITIALIZE は書き間違いである
            report(statement.origin(), "INITIALIZE has nothing to initialize");
            return;
        }
        for (InitializeImage.Run runSpec : image.runs()) {
            String field = bytesConstant(runSpec.bytes());
            int at = runSpec.offset();
            int length = runSpec.bytes().length;
            body.add(() -> {
                run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, "[B");
                address.run();
                if (at != 0) {
                    push(at);
                    run.visitInsn(Opcodes.IADD);
                }
                push(length);
                run.visitInsn(Opcodes.ICONST_0);
                loadCodePage();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "moveAlphanumeric",
                        "([BL" + STORAGE + ";IIZ" + CODE_PAGE + ")V", false);
            });
        }
    }

    // ---- ファイル入出力 ----

    /**
     * {@code OPEN} を組み立てる (要件 FR-102)。
     *
     * <p>ファイルごとに 1 回ずつ呼ぶ。1 つの文にいくつ並べても、それぞれが独立に
     * 開かれ、独立に状態コードを返す。
     */
    private void planOpen(Statement.Open statement, List<Runnable> body) {
        for (Statement.Open.Opened opened : statement.files()) {
            FileDescription file = opened.file();
            int slot = local("ioStatus", "[B");
            Runnable status = planFileStatus(file, statement.origin(), slot, false, false,
                    opened.mode());
            if (status == null) {
                return;
            }
            int mode = opened.mode().ordinal();
            int organization = file.organization().ordinal();
            int format = file.format().ordinal();
            int length = file.recordLength();
            boolean optional = file.optional();
            boolean indexed = file.organization() == Organization.INDEXED;
            List<Runnable> watched = planStatements(opened.debug());
            boolean ascii = file.ascii();
            body.add(() -> {
                int carriage = carriageModes.getOrDefault(file.name(), 0);
                if (carriage != 0) {
                    // 印刷ファイル。開く前に、制御文字の種類を実行単位へ告げる
                    run.visitVarInsn(Opcodes.ALOAD, 2);
                    run.visitLdcInsn(file.name());
                    push(carriage);
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "carriage",
                            "(" + CONTEXT + "Ljava/lang/String;I)V", false);
                }
                if (ascii) {
                    // CODE-SET。開く前に、外のレコードが ASCII であることを実行単位へ告げる
                    run.visitVarInsn(Opcodes.ALOAD, 2);
                    run.visitLdcInsn(file.name());
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "codeSetAscii",
                            "(" + CONTEXT + "Ljava/lang/String;)V", false);
                }
                emitFileName(file);
                push(mode);
                if (!indexed) {
                    push(organization);
                }
                push(format);
                push(length);
                run.visitInsn(optional ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                if (indexed) {
                    emitKeyPositions(file);
                }
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS,
                        indexed ? "openIndexed" : "open",
                        "(" + CONTEXT + "Ljava/lang/String;Ljava/lang/String;II"
                                + (indexed ? "" : "I") + "IZ" + (indexed ? "[I" : "") + ")[B",
                        false);
                if (opened.noRewind()) {
                    // 巻き戻さないという指示は、巻を持たない媒体では行いようがない。
                    // 開けたことは変わらないので、成功したときだけ 07 に置き換える
                    run.visitVarInsn(Opcodes.ALOAD, 2);
                    run.visitLdcInsn(file.ddName());
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "nonReel",
                            "([B" + CONTEXT + "Ljava/lang/String;)[B", false);
                }
                if (opened.reversed()) {
                    run.visitVarInsn(Opcodes.ALOAD, 2);
                    run.visitLdcInsn(file.name());
                    run.visitLdcInsn(file.ddName());
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "reverse",
                            "([B" + CONTEXT + "Ljava/lang/String;Ljava/lang/String;)[B", false);
                }
                run.visitVarInsn(Opcodes.ASTORE, slot);
                status.run();
                // 開けば頁は初めからである。形を読み直し、行数を 0 に戻す
                if (file.linage() != null) {
                    emitLinageSetup(file.linage(), statement.origin());
                }
                watched.forEach(Runnable::run);
            });
        }
    }

    /** {@code CLOSE} を組み立てる (要件 FR-102)。 */
    private void planClose(Statement.Close statement, List<Runnable> body) {
        for (Statement.Close.Closed closed : statement.files()) {
            FileDescription file = closed.file();
            int slot = local("ioStatus", "[B");
            Runnable status = planFileStatus(file, statement.origin(), slot, false, false);
            if (status == null) {
                return;
            }
            List<Runnable> watched = planStatements(closed.debug());
            body.add(() -> {
                emitFileName(file);
                switch (closed.volume()) {
                    // REEL / UNIT は閉じない。巻を送るだけなので、ファイルは開いたままである
                    case REEL -> run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "closeReel",
                            "(" + CONTEXT + "Ljava/lang/String;Ljava/lang/String;)[B", false);
                    case NO_REWIND -> run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS,
                            "closeNoRewind",
                            "(" + CONTEXT + "Ljava/lang/String;Ljava/lang/String;)[B", false);
                    case NONE -> {
                        push(closed.lock() ? 1 : 0);
                        run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "close",
                                "(" + CONTEXT + "Ljava/lang/String;Ljava/lang/String;Z)[B", false);
                    }
                }
                run.visitVarInsn(Opcodes.ASTORE, slot);
                status.run();
                watched.forEach(Runnable::run);
            });
        }
    }

    /**
     * {@code READ} を組み立てる (要件 FR-102, FR-103)。
     *
     * <p>状態コードで 3 つに分かれる。読めたなら {@code INTO} の転記と
     * {@code NOT AT END}、終わりなら {@code AT END}、それ以外の誤りなら<b>どちらも
     * 通らない</b>。誤りのときにレコード領域の中身は決まっておらず、読めたことにして
     * 先へ進めるわけにはいかない。
     */
    private void planRead(Statement.Read statement, List<Runnable> body) {
        FileDescription file = statement.file();
        int slot = local("ioStatus", "[B");
        Runnable status = planFileStatus(file, statement.origin(), slot,
                !statement.atEnd().isEmpty(), statement.keyCheck() != null);
        Runnable area = planAddress(areaOf(file, statement.origin()), statement.origin());
        if (status == null || area == null) {
            return;
        }
        Runnable depending = planReadLength(file, statement.origin());
        if (depending == null && file.varying() != null && file.varying().depending() != null) {
            return;
        }
        boolean byKey = keyed(file, statement.next());
        boolean indexed = file.organization() == Organization.INDEXED;
        Runnable key = null;
        Runnable recordOffset = null;
        if (byKey && indexed) {
            key = planRecordKey(file, statement.keyIndex(), statement.origin());
            recordOffset = planOffset(areaOf(file, statement.origin()), statement.origin());
            if (key == null || recordOffset == null) {
                return;
            }
        } else if (byKey) {
            key = planKeyValue(file.relativeKey(), statement.origin());
            if (key == null) {
                return;
            }
        }
        // 順次読みでは読んでみるまで番号が決まらない。読めた番号を鍵の項目へ返す
        Runnable number = !byKey && file.organization() == Organization.RELATIVE
                        && file.relativeKey() != null
                ? planRelativeNumber(file, slot, statement.origin())
                : null;
        List<Runnable> into = statement.into() == null
                ? List.of()
                : planStatements(List.of(statement.into()));
        List<Runnable> atEnd = planStatements(statement.atEnd());
        List<Runnable> notAtEnd = planStatements(statement.notAtEnd());
        List<Runnable> onInvalid = planStatements(onInvalidOf(statement.keyCheck(), true));
        List<Runnable> otherwise = planStatements(onInvalidOf(statement.keyCheck(), false));
        // ファイル名を見張るデバッグの節は、<b>レコードが渡ったときだけ</b>動く
        // (要件 FR-193)。AT END や INVALID KEY では動かない。読めていないのだから
        // DEBUG-CONTENTS に入れるものが無い。DB203A の READ-TEST-2 がそこを見ている。
        // ほかの入出力文は成否によらず動くので、そちらとは置き場所が違う
        List<Runnable> watched = planStatements(statement.debug());
        int length = file.recordLength();
        Runnable keyArguments = key;
        Runnable offset = recordOffset;
        int keyIndex = statement.keyIndex();
        body.add(() -> {
            emitFileName(file);
            if (byKey && indexed) {
                // 鍵の値はレコード領域の中にある。位置と長さを渡して読ませる
                push(keyIndex);
                keyArguments.run();
                offset.run();
                push(length);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "readKey",
                        "(" + CONTEXT + "Ljava/lang/String;Ljava/lang/String;IL" + STORAGE
                                + ";IIII)[B", false);
            } else {
                if (byKey) {
                    keyArguments.run();
                }
                area.run();
                push(length);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, byKey ? "readAt" : "read",
                        "(" + CONTEXT + "Ljava/lang/String;Ljava/lang/String;"
                                + (byKey ? "I" : "") + "L" + STORAGE + ";II)[B", false);
            }
            run.visitVarInsn(Opcodes.ASTORE, slot);
            // 番号を返せなければ<b>読めなかったことになる</b>。状態を判定するより前に置く
            if (number != null) {
                number.run();
            }
            status.run();

            Label ended = new Label();
            Label invalid = new Label();
            Label end = new Label();
            emitStatusTest(slot, "fileAtEnd", Opcodes.IFNE, ended);
            emitStatusTest(slot, "fileInvalidKey", Opcodes.IFNE, invalid);
            emitStatusTest(slot, "fileSucceeded", Opcodes.IFEQ, end);
            if (depending != null) {
                depending.run();
            }
            watched.forEach(Runnable::run);
            into.forEach(Runnable::run);
            notAtEnd.forEach(Runnable::run);
            otherwise.forEach(Runnable::run);
            run.visitJumpInsn(Opcodes.GOTO, end);
            run.visitLabel(invalid);
            onInvalid.forEach(Runnable::run);
            run.visitJumpInsn(Opcodes.GOTO, end);
            run.visitLabel(ended);
            atEnd.forEach(Runnable::run);
            run.visitLabel(end);
        });
    }

    /** その文が鍵で引く形かどうか。動的アクセスでは {@code NEXT} の有無で決まる。 */
    private static boolean keyed(FileDescription file, boolean next) {
        return switch (file.access()) {
            case SEQUENTIAL -> false;
            case RANDOM -> true;
            case DYNAMIC -> !next;
        };
    }

    private static List<Statement> onInvalidOf(Statement.KeyCheck keyCheck, boolean invalid) {
        if (keyCheck == null) {
            return List.of();
        }
        return invalid ? keyCheck.onInvalid() : keyCheck.otherwise();
    }

    /** 状態コードを判定して飛ぶ。 */
    private void emitStatusTest(int slot, String test, int jump, Label target) {
        run.visitVarInsn(Opcodes.ALOAD, slot);
        loadCodePage();
        run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, test, "([B" + CODE_PAGE + ")Z", false);
        run.visitJumpInsn(jump, target);
    }

    /**
     * 索引編成の鍵の場所を積む (要件 FR-101)。
     *
     * <p>積むのは<b>記憶域・位置・長さ</b>である。鍵の値はレコード領域の中にあり、
     * プログラムがそこへ入れてから読む。
     */
    private Runnable planRecordKey(FileDescription file, int keyIndex, Origin origin) {
        if (keyIndex < 0 || keyIndex >= file.keys().size()) {
            report(origin, "no such key on " + file.name());
            return null;
        }
        DataReference key = file.keys().get(keyIndex).reference();
        Runnable address = planAddress(key, origin);
        OptionalInt length = lengthOf(key, origin);
        if (address == null || length.isEmpty()) {
            return null;
        }
        int size = length.getAsInt();
        return () -> {
            address.run();
            push(size);
        };
    }

    /** 項目のバイト列を、番地と長さの組として積む。 */
    private Runnable planKeyBytes(DataReference key, Origin origin) {
        Runnable address = planAddress(key, origin);
        OptionalInt length = lengthOf(key, origin);
        if (address == null || length.isEmpty()) {
            return null;
        }
        int size = length.getAsInt();
        return () -> {
            address.run();
            push(size);
        };
    }

    /** 数値項目の値を {@code int} として積む。相対レコード番号とレコード長に使う。 */
    private Runnable planKeyValue(DataReference key, Origin origin) {
        Runnable address = planAddress(key, origin);
        String field = numericItemConstant(key.item(), origin);
        if (address == null || field == null) {
            return null;
        }
        return () -> {
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, NUMERIC_ITEM);
            address.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "readInteger",
                    "(" + NUMERIC_ITEM + "L" + STORAGE + ";I)I", false);
        };
    }

    /**
     * 読めたレコードの相対レコード番号を {@code RELATIVE KEY} の項目へ入れる。
     *
     * <p>桁が足りなければ番号を返せない。<b>状態コードごと差し替える</b>ので、
     * 状態を判定するより前に置かなければならない (要件 FR-101)。
     *
     * @param slot 状態コードを置いた局所変数。入れたあとの状態で上書きする
     */
    private Runnable planRelativeNumber(FileDescription file, int slot, Origin origin) {
        DataReference key = file.relativeKey();
        Runnable address = planAddress(key, origin);
        String field = numericItemConstant(key.item(), origin);
        if (address == null || field == null) {
            return null;
        }
        return () -> {
            run.visitVarInsn(Opcodes.ALOAD, slot);
            emitFileName(file);
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, NUMERIC_ITEM);
            address.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "relativeNumberInto",
                    "([B" + CONTEXT + "Ljava/lang/String;Ljava/lang/String;" + NUMERIC_ITEM
                            + "L" + STORAGE + ";I)[B", false);
            run.visitVarInsn(Opcodes.ASTORE, slot);
        };
    }

    /**
     * {@code WRITE} を組み立てる (要件 FR-102)。
     *
     * <p>{@code FROM} はレコード記述への転記に展開されている。転記が先で、
     * 書き出しがあとである。
     */
    /**
     * 印刷ファイルの制御文字の種類。ADVANCING を書いた WRITE があるファイルは印刷ファイルで
     * あり、AFTER だけなら ASA 制御文字 (1)、BEFORE があれば機械制御文字 (2) を使う
     * (Language Reference, WRITE statement, ADVANCING phrase)。段落をすべて組み立ててから
     * 命令を出すので、OPEN の命令を出すときには全部の WRITE を見たあとである。
     */
    private final Map<String, Integer> carriageModes = new java.util.HashMap<>();

    private void planWrite(Statement.Write statement, List<Runnable> body) {
        if (statement.advancing() != null && !statement.file().access().isKeyed()) {
            carriageModes.merge(statement.file().name(), statement.advancing().before() ? 2 : 1,
                    Math::max);
        }
        planRecordOutput(statement.file(), statement.record(), statement.from(),
                statement.keyCheck(), "write", statement.advancing(), statement.debug(),
                statement.origin(), body);
        planPageCheck(statement.pageCheck(), body);
    }

    /**
     * {@code AT END-OF-PAGE} の分岐を組み立てる (要件 FR-113)。
     *
     * <p>頁の終わりに達したかは、書いた側 (実行時) しか知らない。記憶域に残すと
     * プログラムから見えてしまうので、実行時の入口が覚えたものを読む。
     */
    private void planPageCheck(Statement.PageCheck pageCheck, List<Runnable> body) {
        if (pageCheck == null) {
            return;
        }
        List<Runnable> atEnd = planStatements(pageCheck.atEnd());
        List<Runnable> otherwise = planStatements(pageCheck.otherwise());
        body.add(() -> {
            Label reached = new Label();
            Label end = new Label();
            run.visitVarInsn(Opcodes.ALOAD, 2);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "atEndOfPage",
                    "(" + CONTEXT + ")Z", false);
            run.visitJumpInsn(Opcodes.IFNE, reached);
            otherwise.forEach(Runnable::run);
            run.visitJumpInsn(Opcodes.GOTO, end);
            run.visitLabel(reached);
            atEnd.forEach(Runnable::run);
            run.visitLabel(end);
        });
    }

    /**
     * {@code REWRITE} を組み立てる (要件 FR-102)。
     *
     * <p>{@code WRITE} と組み立ては同じである。違うのは呼ぶ先だけであり、
     * 「どのレコードを書き換えるか」を知っているのは開いているファイルのほうである。
     */
    private void planRewrite(Statement.Rewrite statement, List<Runnable> body) {
        planRecordOutput(statement.file(), statement.record(), statement.from(),
                statement.keyCheck(), "rewrite", null, statement.debug(),
                statement.origin(), body);
    }

    /**
     * {@code WRITE} と {@code REWRITE} を組み立てる (要件 FR-101, FR-102)。
     *
     * <p>2 つの違いは呼ぶ先だけである。鍵で引く様式なら番号を渡す形になり、
     * どちらを呼ぶかは<b>アクセス様式で翻訳時に決まる</b>。
     */
    private void planRecordOutput(FileDescription file, DataItem record, Statement.Move from,
                                  Statement.KeyCheck keyCheck, String verb,
                                  Statement.Advancing advancing, List<Statement> debug,
                                  Origin origin, List<Runnable> body) {
        int slot = local("ioStatus", "[B");
        Runnable status = planFileStatus(file, origin, slot, false, keyCheck != null);
        Runnable area = planAddress(new DataReference(record, List.of(), null, origin), origin);
        Runnable length = planWrittenLength(file, record, origin);
        if (status == null || area == null || length == null) {
            return;
        }
        boolean indexed = file.organization() == Organization.INDEXED;
        boolean byKey = file.access().isKeyed();
        // 索引編成の鍵はレコードの中にある。渡すものは順アクセスと変わらない
        Runnable key = byKey && !indexed ? planKeyValue(file.relativeKey(), origin) : null;
        if (byKey && !indexed && key == null) {
            return;
        }
        if (from != null) {
            planMove(from, body);
        }
        String entry = verb;
        if (byKey) {
            entry = indexed ? verb + "Key" : verb + "At";
        }
        boolean withNumber = byKey && !indexed;
        Runnable lines = null;
        if (advancing != null) {
            if (byKey) {
                // 行送りは印字するファイルのものである。鍵で引くファイルには行がない
                report(origin, "ADVANCING cannot be used on a keyed file: " + file.name());
                return;
            }
            lines = planAdvancing(advancing, origin);
            if (lines == null) {
                return;
            }
            entry = "writeLine";
        }
        // LINAGE を書いたファイルは、行送りを書かない WRITE も 1 行を使う。
        // 頁の中の位置を数え続けなければならないので、常にこちらの道を通す
        FileDescription.Linage linage = "write".equals(verb) && !byKey ? file.linage() : null;
        if (linage != null) {
            entry = "writeLinage";
        }
        String called = entry;
        Runnable advance = lines;
        boolean before = advancing != null && advancing.before();
        Runnable page = linage == null ? null : planLinageShape(linage);
        Runnable call = () -> {
            emitFileName(file);
            if (withNumber) {
                key.run();
            }
            area.run();
            length.run();
            emitLengthBounds(file, record);
            if (linage != null && advance == null) {
                // 行送りを書かない WRITE は AFTER ADVANCING 1 と同じだけ進む
                push(1);
                push(0);
            } else if (advance != null) {
                advance.run();
                push(before ? 1 : 0);
            }
            if (page != null) {
                page.run();
            }
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, called,
                    "(" + CONTEXT + "Ljava/lang/String;Ljava/lang/String;"
                            + (withNumber ? "I" : "") + "L" + STORAGE + ";IIII"
                            + (linage != null || advance != null ? "IZ" : "")
                            + (linage != null ? "IIIIII" : "") + ")[B", false);
        };
        planKeyedCall(call, status, slot, keyCheck, debug, body);
    }

    /**
     * 論理頁の形が<b>どこに置いてあるか</b>を積む (要件 FR-113)。
     *
     * <p>値そのものではなく置き場を渡す。頁の形は項目で書けるので、開くたびに
     * 読み直さなければならない。翻訳時に決まるのは置き場だけである。
     */
    private Runnable planLinageShape(FileDescription.Linage linage) {
        int counterAt = linage.counter().absoluteOffset().orElse(-1);
        int pageAt = linage.page().at().absoluteOffset().orElse(-1);
        int footingAt = linage.footing().at().absoluteOffset().orElse(-1);
        int topAt = linage.top().at().absoluteOffset().orElse(-1);
        int bottomAt = linage.bottom().at().absoluteOffset().orElse(-1);
        int startedAt = linage.started().at().absoluteOffset().orElse(-1);
        return () -> {
            push(counterAt);
            push(pageAt);
            push(footingAt);
            push(topAt);
            push(bottomAt);
            push(startedAt);
        };
    }

    /**
     * 開くときに、頁の形をその置き場へ写す (要件 FR-113)。
     *
     * <p>項目で書かれた形は<b>開くたびに読み直す</b>決まりである。数で書かれた形も
     * 同じ道を通す。書かれていない指定は 0 になる。
     */
    private void emitLinageSetup(FileDescription.Linage linage, Origin origin) {
        storeLinageSlot(linage.page(), origin);
        storeLinageSlot(linage.footing(), origin);
        storeLinageSlot(linage.top(), origin);
        storeLinageSlot(linage.bottom(), origin);
        // 開いた時点で紙は本文の 1 行目にある。規格は LINAGE-COUNTER を
        // <b>1 にする</b>と決めている (85 規格 VII-5 1.3.8、SQ201M WRT-TEST-01)。
        // まだ何も置いていないことは別の置き場で覚える
        emitStoreCounter(linage.counter().absoluteOffset().orElse(0), () -> push(1));
        emitStoreCounter(linage.started().at().absoluteOffset().orElse(0), () -> push(0));
    }

    private void storeLinageSlot(FileDescription.Linage.Slot slot, Origin origin) {
        int at = slot.at().absoluteOffset().orElse(0);
        if (slot.source() == null) {
            emitStoreCounter(at, () -> push(0));
            return;
        }
        Runnable value = planLinageValue(slot.source(), origin);
        if (value == null) {
            return;
        }
        emitStoreCounter(at, value);
    }

    /** 頁の形の値を {@code int} として積む。 */
    private Runnable planLinageValue(Operand source, Origin origin) {
        if (source instanceof Operand.Literal literal) {
            Decimal value = decimalOf(literal.value(), origin);
            if (value == null) {
                return null;
            }
            int written = value.toBigDecimal().intValue();
            return () -> push(written);
        }
        return planKeyValue(((Operand.Reference) source).reference(), origin);
    }

    private void emitStoreCounter(int at, Runnable value) {
        run.visitVarInsn(Opcodes.ALOAD, 1);
        push(at);
        value.run();
        run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "writeCounter",
                "(L" + STORAGE + ";II)V", false);
    }

    /**
     * {@code DELETE} を組み立てる (要件 FR-101, FR-102)。
     *
     * <p>消す相手は文に書かれていない。順アクセスなら直前に読んだレコード、
     * 乱アクセスなら鍵の指すレコードである。
     */
    private void planDelete(Statement.Delete statement, List<Runnable> body) {
        FileDescription file = statement.file();
        int slot = local("ioStatus", "[B");
        Runnable status = planFileStatus(file, statement.origin(), slot, false,
                statement.keyCheck() != null);
        if (status == null) {
            return;
        }
        boolean indexed = file.organization() == Organization.INDEXED;
        boolean byKey = file.access().isKeyed();
        Runnable key = null;
        if (byKey) {
            key = indexed
                    ? planRecordKey(file, 0, statement.origin())
                    : planKeyValue(file.relativeKey(), statement.origin());
            if (key == null) {
                return;
            }
        }
        Runnable keyArguments = key;
        planKeyedCall(() -> {
            emitFileName(file);
            if (byKey) {
                keyArguments.run();
            }
            String entry = byKey ? (indexed ? "deleteKey" : "deleteAt") : "delete";
            String arguments = byKey
                    ? (indexed ? "L" + STORAGE + ";II" : "I")
                    : "";
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, entry,
                    "(" + CONTEXT + "Ljava/lang/String;Ljava/lang/String;" + arguments + ")[B",
                    false);
        }, status, slot, statement.keyCheck(), statement.debug(), body);
    }

    /**
     * {@code START} を組み立てる (要件 FR-101)。
     *
     * <p>読まない。位置を決めるだけである。
     */
    private void planStart(Statement.Start statement, List<Runnable> body) {
        FileDescription file = statement.file();
        int slot = local("ioStatus", "[B");
        Runnable status = planFileStatus(file, statement.origin(), slot, false,
                statement.keyCheck() != null);
        boolean indexed = file.organization() == Organization.INDEXED;
        // 索引編成では<b>書かれた項目</b>を渡す。鍵より短ければ総称鍵になる
        Runnable key = indexed
                ? planKeyBytes(statement.key(), statement.origin())
                : planKeyValue(statement.key(), statement.origin());
        if (status == null || key == null) {
            return;
        }
        int relation = statement.relation().ordinal();
        int keyIndex = statement.keyIndex();
        planKeyedCall(() -> {
            emitFileName(file);
            if (indexed) {
                push(keyIndex);
            }
            key.run();
            push(relation);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, indexed ? "startKey" : "start",
                    "(" + CONTEXT + "Ljava/lang/String;Ljava/lang/String;"
                            + (indexed ? "IL" + STORAGE + ";III" : "II") + ")[B", false);
        }, status, slot, statement.keyCheck(), statement.debug(), body);
    }

    /**
     * 入出力を呼び、状態コードを始末して {@code INVALID KEY} で分かれる。
     *
     * @param call 状態コードのバイト列を積む命令
     */
    private void planKeyedCall(Runnable call, Runnable status, int slot,
                               Statement.KeyCheck keyCheck, List<Statement> debug,
                               List<Runnable> body) {
        // ファイル名を見張るデバッグの節は<b>入出力の直後</b>に動く (要件 FR-193)。
        // INVALID KEY で飛ぶ前でなければならない。飛んだ先で DEBUG-ITEM を読む試験がある
        List<Runnable> watched = planStatements(debug);
        if (keyCheck == null) {
            body.add(() -> {
                call.run();
                run.visitVarInsn(Opcodes.ASTORE, slot);
                status.run();
                watched.forEach(Runnable::run);
            });
            return;
        }
        List<Runnable> onInvalid = planStatements(keyCheck.onInvalid());
        List<Runnable> otherwise = planStatements(keyCheck.otherwise());
        body.add(() -> {
            call.run();
            run.visitVarInsn(Opcodes.ASTORE, slot);
            status.run();
            watched.forEach(Runnable::run);

            Label invalid = new Label();
            Label end = new Label();
            emitStatusTest(slot, "fileInvalidKey", Opcodes.IFNE, invalid);
            otherwise.forEach(Runnable::run);
            run.visitJumpInsn(Opcodes.GOTO, end);
            run.visitLabel(invalid);
            onInvalid.forEach(Runnable::run);
            run.visitLabel(end);
        });
    }

    /**
     * 書き出す長さの下限と上限を積む (要件 FR-106)。
     *
     * <p>固定長ではレコード記述の長さそのものである。可変長では宣言された範囲であり、
     * {@code DEPENDING ON} の項目に範囲外の値が入っていたときにそこへ収める。
     */
    private void emitLengthBounds(FileDescription file, DataItem record) {
        FileDescription.Varying varying = file.varying();
        if (varying == null) {
            pushItemLength(record, record.totalLength());
            pushItemLength(record, record.totalLength());
            return;
        }
        push(Math.max(1, varying.minimum()));
        push(varying.maximum());
    }

    /**
     * 書き出す長さを積む命令 (要件 FR-106)。
     *
     * <p>固定長なら翻訳時に決まる。可変長で {@code DEPENDING ON} が書かれていれば、
     * <b>その項目の値がレコード長である</b>。長さそのものがデータなので、実行時に読む。
     */
    private Runnable planWrittenLength(FileDescription file, DataItem record, Origin origin) {
        FileDescription.Varying varying = file.varying();
        if (varying == null) {
            // 固定長。書いたレコード記述の長さがそのままレコード長である
            int length = record.totalLength();
            return () -> pushItemLength(record, length);
        }
        if (varying.depending() == null) {
            // RECORD IS VARYING に DEPENDING ON を書かなければ、レコード長は
            // <b>レコード記述そのもの</b>が決める。OCCURS ... DEPENDING ON が
            // あればその値ぶんだけ短くなる (要件 FR-106)
            return planDescribedLength(record, origin);
        }
        Runnable address = planAddress(varying.depending(), origin);
        String field = numericItemConstant(varying.depending().item(), origin);
        if (address == null || field == null) {
            return null;
        }
        return () -> {
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, NUMERIC_ITEM);
            address.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "readInteger",
                    "(" + NUMERIC_ITEM + "L" + STORAGE + ";I)I", false);
        };
    }

    /**
     * レコード記述そのものから、いまのレコード長を積む (要件 FR-106)。
     *
     * <p>記憶域は<b>最大の回数</b>で取ってある。実行時に変わるのは「いま何個あるか」
     * だけなので、割り付けた長さから<b>使っていない分</b>を引けばよい。
     *
     * <pre>
     * レコード長 = 割り付けた長さ - Σ (最大回数 - いまの回数) × 1 個分の長さ
     * </pre>
     *
     * <p>この形でよいのは、規格が {@code OCCURS ... DEPENDING ON} の項目を<b>その群の
     * 最後</b>に限っているからである。うしろに何も来ないので、余りは末尾に固まる。
     */
    private Runnable planDescribedLength(DataItem record, Origin origin) {
        List<DataItem> tables = new ArrayList<>();
        collectDependingTables(record, tables, false);
        int whole = record.totalLength();
        if (tables.isEmpty()) {
            return () -> push(whole);
        }
        List<Runnable> parts = new ArrayList<>();
        for (DataItem table : tables) {
            DataItem counter = table.occursDepending();
            String field = numericItemConstant(counter, origin);
            Runnable address = planAddress(
                    new DataReference(counter, List.of(), null, origin), origin);
            if (field == null || address == null) {
                return null;
            }
            int max = table.occurs();
            int element = table.length();
            parts.add(() -> {
                // (最大回数 - いまの回数) × 1 個分
                push(max);
                run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, NUMERIC_ITEM);
                address.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "readInteger",
                        "(" + NUMERIC_ITEM + "L" + STORAGE + ";I)I", false);
                run.visitInsn(Opcodes.ISUB);
                push(element);
                run.visitInsn(Opcodes.IMUL);
                run.visitInsn(Opcodes.ISUB);
            });
        }
        return () -> {
            push(whole);
            parts.forEach(Runnable::run);
        };
    }

    /**
     * レコードの中の {@code OCCURS ... DEPENDING ON} の表を集める。
     *
     * <p>入れ子になった表 (可変長の表の中の可変長の表) は数えない。1 個分の長さ自体が
     * 変わるので、上の引き算では足りないからである。<b>黙って近い値を返さない</b>ため、
     * 見つけたら告げて最大の長さのままにする。
     */
    /** その項目の中に {@code OCCURS ... DEPENDING ON} の表があるか。 */
    private static boolean hasDependingTable(DataItem item) {
        if (item.occursDepending() != null) {
            return true;
        }
        for (DataItem child : item.children()) {
            if (hasDependingTable(child)) {
                return true;
            }
        }
        return false;
    }

    private void collectDependingTables(DataItem item, List<DataItem> tables, boolean inside) {
        boolean depending = item.occursDepending() != null;
        if (depending) {
            if (inside) {
                diagnostics.add(Diagnostic.warning(item.origin(),
                        "a variable-length table inside another variable-length table is not"
                                + " measured yet; the record is written at its maximum length: "
                                + item.name()));
                return;
            }
            tables.add(item);
        }
        for (DataItem child : item.children()) {
            collectDependingTables(child, tables, inside || depending);
        }
    }

    /**
     * 送る行数を積む命令 (要件 FR-102)。
     *
     * <p>頁の先頭へ送る指定は<b>負の数</b>で表す。行数と同じ 1 つの引数に載せられ、
     * 呼ぶ側の形が増えないからである。
     *
     * @return 読めなければ {@code null}
     */
    private Runnable planAdvancing(Statement.Advancing advancing, Origin origin) {
        if (advancing.page()) {
            return () -> push(Ops.PAGE);
        }
        if (advancing.fixed()) {
            int lines = advancing.lines();
            return () -> push(lines);
        }
        Runnable address = planAddress(advancing.count(), origin);
        String field = numericItemConstant(advancing.count().item(), origin);
        if (address == null || field == null) {
            return null;
        }
        return () -> {
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, NUMERIC_ITEM);
            address.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "readInteger",
                    "(" + NUMERIC_ITEM + "L" + STORAGE + ";I)I", false);
        };
    }

    /**
     * 読めた長さを {@code DEPENDING ON} の項目へ入れる命令 (要件 FR-106)。
     *
     * @return 可変長でなければ {@code null}
     */
    private Runnable planReadLength(FileDescription file, Origin origin) {
        FileDescription.Varying varying = file.varying();
        if (varying == null || varying.depending() == null) {
            return null;
        }
        Runnable address = planAddress(varying.depending(), origin);
        String field = numericItemConstant(varying.depending().item(), origin);
        if (address == null || field == null) {
            return null;
        }
        return () -> {
            emitFileName(file);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "recordLength",
                    "(" + CONTEXT + "Ljava/lang/String;Ljava/lang/String;)I", false);
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, NUMERIC_ITEM);
            address.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "storeInteger",
                    "(I" + NUMERIC_ITEM + "L" + STORAGE + ";I)V", false);
        };
    }

    /**
     * 索引編成の鍵の場所を積む (要件 FR-100)。
     *
     * <p>位置・長さ・重複を許すかの 3 つ組を並べた {@code int[]} である。先頭の組が主鍵で、
     * 以降が副鍵である。鍵の場所はファイルではなくプログラムが決めるので、開くときに渡す。
     */
    private void emitKeyPositions(FileDescription file) {
        List<FileDescription.RecordKey> keys = file.keys();
        push(keys.size() * 3);
        run.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_INT);
        for (int i = 0; i < keys.size(); i++) {
            FileDescription.RecordKey key = keys.get(i);
            emitIntElement(i * 3, key.offset());
            emitIntElement(i * 3 + 1, key.length());
            emitIntElement(i * 3 + 2, key.duplicates() ? 1 : 0);
        }
    }

    private void emitIntElement(int index, int value) {
        run.visitInsn(Opcodes.DUP);
        push(index);
        push(value);
        run.visitInsn(Opcodes.IASTORE);
    }

    // ---- 整列と合併 ----

    /**
     * {@code SORT} と {@code MERGE} を組み立てる (要件 FR-120, FR-121)。
     *
     * <p>出すのは<b>溜めて、並べ替えて、配る</b>の 3 つである。入口と出口がファイルなら
     * ランタイムの入口を呼び、手続きなら段落の範囲を実行する。並べ替えそのものは
     * ランタイムが持つ (方針 ARC-7)。
     */
    private void planSort(Statement.Sort statement, List<Runnable> body) {
        FileDescription work = statement.work();
        List<Runnable> keys = new ArrayList<>();
        for (Statement.Sort.SortKeySpec key : statement.keys()) {
            Runnable element = planSortKey(key, statement.origin());
            if (element == null) {
                return;
            }
            keys.add(element);
        }
        Runnable input = planSortSide(statement.using(), statement.input(), "sortUsing",
                work, statement.merge(), statement.origin());
        Runnable output = planSortSide(statement.giving(), statement.output(), "sortGiving",
                work, statement.merge(), statement.origin());
        if (input == null || output == null) {
            return;
        }
        String name = work.name();
        byte[] sequence = statement.sequence();
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            run.visitLdcInsn(name);
            emitArray(keys, Type.getInternalName(SortKey.class));
            // 並べ替えの鍵も、文が指した (なければプログラムの) 照合順序に従う。
            // ここだけコードページの並びで並べると、同じプログラムの中で
            // 場所によって順序が食い違う
            if (sequence != null) {
                run.visitFieldInsn(Opcodes.GETSTATIC, internal,
                        collatingConstant(sequence), COLLATING);
            }
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "sortOpen",
                    "(" + CONTEXT + "Ljava/lang/String;[" + Type.getDescriptor(SortKey.class)
                            + (sequence != null ? COLLATING : "") + ")V", false);
            input.run();
            run.visitVarInsn(Opcodes.ALOAD, 2);
            run.visitLdcInsn(name);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "sortRecords",
                    "(" + CONTEXT + "Ljava/lang/String;)V", false);
            output.run();
        });
    }

    /**
     * 鍵 1 個を作る命令。
     *
     * <p>数値項目なら<b>値として</b>比べる。{@code 010} と {@code 9} はバイトで比べれば
     * {@code 010} が小さいが、値としては {@code 9} が小さい。
     */
    private Runnable planSortKey(Statement.Sort.SortKeySpec key, Origin origin) {
        DataReference reference = key.reference();
        OptionalInt offset = reference.constantOffset();
        OptionalInt length = reference.constantLength();
        if (offset.isEmpty() || length.isEmpty()) {
            report(origin, "a sort key must have a fixed position and length");
            return null;
        }
        String field = DataCategory.of(reference).isNumeric()
                ? numericItemConstant(reference.item(), origin)
                : null;
        if (DataCategory.of(reference).isNumeric() && field == null) {
            return null;
        }
        int at = offset.getAsInt();
        int size = length.getAsInt();
        boolean ascending = key.ascending();
        return () -> {
            run.visitTypeInsn(Opcodes.NEW, Type.getInternalName(SortKey.class));
            run.visitInsn(Opcodes.DUP);
            push(at);
            push(size);
            run.visitInsn(ascending ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            if (field == null) {
                run.visitInsn(Opcodes.ACONST_NULL);
            } else {
                run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, NUMERIC_ITEM);
            }
            run.visitMethodInsn(Opcodes.INVOKESPECIAL, Type.getInternalName(SortKey.class),
                    "<init>", "(IIZ" + NUMERIC_ITEM + ")V", false);
        };
    }

    /**
     * 入口と出口を組み立てる。
     *
     * @param files ファイルで指定したもの。手続きで指定していれば空
     * @param entry ランタイムの入口の名前 ({@code sortUsing} か {@code sortGiving})
     */
    private Runnable planSortSide(List<FileDescription> files,
                                  Statement.Sort.Procedure procedure, String entry,
                                  FileDescription work, boolean merge, Origin origin) {
        if (procedure != null) {
            int from = paragraphNames.indexOf(procedure.from());
            int through = procedure.through() == null
                    ? lastOf(procedure.from(), from)
                    : lastOf(procedure.through(), paragraphNames.indexOf(procedure.through()));
            if (from < 0 || through < 0) {
                report(origin, "undefined paragraph: " + procedure.from());
                return null;
            }
            String reason = "sortUsing".equals(entry)
                    ? "SORT INPUT"
                    : (merge ? "MERGE OUTPUT" : "SORT OUTPUT");
            return () -> {
                // 整列の手続きへ入る (要件 FR-193)
                emitDebugReason(reason);
                emitPerformRange(from, through);
            };
        }
        String name = work.name();
        List<Runnable> calls = new ArrayList<>();
        for (FileDescription file : files) {
            int organization = file.organization().ordinal();
            int format = file.format().ordinal();
            int length = file.recordLength();
            calls.add(() -> {
                run.visitVarInsn(Opcodes.ALOAD, 2);
                run.visitLdcInsn(name);
                run.visitLdcInsn(file.name());
                run.visitLdcInsn(file.ddName());
                push(organization);
                push(format);
                push(length);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, entry,
                        "(" + CONTEXT + "Ljava/lang/String;Ljava/lang/String;"
                                + "Ljava/lang/String;III)V", false);
            });
        }
        return () -> calls.forEach(Runnable::run);
    }

    /** {@code RELEASE} を組み立てる (要件 FR-120)。 */
    private void planRelease(Statement.Release statement, List<Runnable> body) {
        Runnable area = planAddress(
                new DataReference(statement.record(), List.of(), null, statement.origin()),
                statement.origin());
        if (area == null) {
            return;
        }
        if (statement.from() != null) {
            planMove(statement.from(), body);
        }
        String name = statement.work().name();
        int length = statement.record().totalLength();
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            run.visitLdcInsn(name);
            area.run();
            pushItemLength(statement.record(), length);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "release",
                    "(" + CONTEXT + "Ljava/lang/String;L" + STORAGE + ";II)V", false);
        });
    }

    /**
     * {@code RETURN} を組み立てる (要件 FR-120)。
     *
     * <p>返すものが尽きたかどうかで分かれるだけである。ファイルの状態コードは持たない。
     * 整列作業ファイルはデータセットではないので、状態を持たせる先がない。
     */
    private void planReturn(Statement.Return statement, List<Runnable> body) {
        FileDescription work = statement.work();
        Runnable area = planAddress(areaOf(work, statement.origin()), statement.origin());
        if (area == null) {
            return;
        }
        List<Runnable> into = statement.into() == null
                ? List.of()
                : planStatements(List.of(statement.into()));
        List<Runnable> atEnd = planStatements(statement.atEnd());
        List<Runnable> notAtEnd = planStatements(statement.notAtEnd());
        String name = work.name();
        int length = work.recordLength();
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            run.visitLdcInsn(name);
            area.run();
            push(length);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "sortReturn",
                    "(" + CONTEXT + "Ljava/lang/String;L" + STORAGE + ";II)Z", false);
            Label ended = new Label();
            Label end = new Label();
            run.visitJumpInsn(Opcodes.IFEQ, ended);
            into.forEach(Runnable::run);
            notAtEnd.forEach(Runnable::run);
            run.visitJumpInsn(Opcodes.GOTO, end);
            run.visitLabel(ended);
            atEnd.forEach(Runnable::run);
            run.visitLabel(end);
        });
    }

    /** 実行時の入口とファイル名・DD 名を積む。どの入出力にも要る前置きである。 */
    private void emitFileName(FileDescription file) {
        run.visitVarInsn(Opcodes.ALOAD, 2);
        run.visitLdcInsn(file.name());
        run.visitLdcInsn(file.ddName());
    }

    /** レコード領域の先頭への参照。 */
    private static DataReference areaOf(FileDescription file, Origin origin) {
        return new DataReference(file.area(), List.of(), null, origin);
    }

    /**
     * 状態コードの始末 (要件 FR-103, FR-104)。
     *
     * <p>積まれているバイト列を消費する。{@code FILE STATUS} が書かれていればそこへ入れ、
     * 書かれていなければ<b>異常なら止める</b>。黙って続けると、読めていないデータで
     * 処理が進んでしまう。
     */
    private Runnable planFileStatus(FileDescription file, Origin origin, int slot,
                                    boolean atEndHandled, boolean invalidKeyHandled) {
        return planFileStatus(file, origin, slot, atEndHandled, invalidKeyHandled, null);
    }

    /**
     * 状態コードの始末 (要件 FR-103, FR-104, FR-105)。
     *
     * <p>やることは 3 つある。{@code FILE STATUS} が書かれていればそこへ入れる。
     * 宣言節があれば、受け止め手のない異常のときにそれを動かす。どちらもなければ止める。
     * 黙って続けると、読めていないデータで処理が進む。
     *
     * @param slc   状態コードのバイト列が入っている局所変数
     * @param opened {@code OPEN} で開こうとした開き方。ほかの文では {@code null}
     */
    private Runnable planFileStatus(FileDescription file, Origin origin, int slot,
                                    boolean atEndHandled, boolean invalidKeyHandled,
                                    OpenMode opened) {
        Runnable store = null;
        if (file.status() != null) {
            Runnable address = planAddress(file.status(), origin);
            if (address == null) {
                return null;
            }
            Runnable extended = file.vsamStatus() == null ? null
                    : planAddress(file.vsamStatus(), origin);
            boolean vsam = file.organization() == Organization.INDEXED
                    || file.organization() == Organization.RELATIVE;
            store = () -> {
                run.visitVarInsn(Opcodes.ALOAD, slot);
                address.run();
                push(FILE_STATUS_LENGTH);
                run.visitInsn(Opcodes.ICONST_0);
                loadCodePage();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "moveAlphanumeric",
                        "([BL" + STORAGE + ";IIZ" + CODE_PAGE + ")V", false);
                if (extended != null && vsam) {
                    // VSAM のファイルだけが 2 つ目の項目を持つ。QSAM では触らない
                    emitFileName(file);
                    run.visitVarInsn(Opcodes.ALOAD, slot);
                    extended.run();
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "vsamStatus",
                            "(" + CONTEXT + "Ljava/lang/String;Ljava/lang/String;[BL"
                                    + STORAGE + ";I)V", false);
                }
            };
        }
        Runnable handler = planDeclarative(file, slot, atEndHandled, invalidKeyHandled, opened);
        if (handler == null && file.status() == null) {
            String name = file.name();
            handler = () -> {
                run.visitVarInsn(Opcodes.ALOAD, slot);
                loadCodePage();
                run.visitLdcInsn(name);
                run.visitInsn(atEndHandled ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                run.visitInsn(invalidKeyHandled ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                // 領域を使い切ったときの異常終了コードは割当てが決める (SD37 / SB37 / SE37)
                run.visitVarInsn(Opcodes.ALOAD, 2);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "checkFile",
                        "([B" + CODE_PAGE + "Ljava/lang/String;ZZ"
                                + Type.getDescriptor(ProgramContext.class) + ")V", false);
            };
        }
        Runnable storing = store;
        Runnable handling = handler;
        return () -> {
            if (storing != null) {
                storing.run();
            }
            if (handling != null) {
                handling.run();
            }
        };
    }

    /**
     * 宣言節を動かす命令 (要件 FR-105)。
     *
     * <p>受け持ちの決め方は 2 つある。<b>ファイル名で指定したもの</b>が先で、なければ
     * <b>開き方で指定したもの</b>を見る。開き方は {@code OPEN} では書いてあるとおりに決まり、
     * ほかの文では実行時のものを見る。
     *
     * @return 受け持つ宣言節がなければ {@code null}
     */
    private Runnable planDeclarative(FileDescription file, int slot, boolean atEndHandled,
                                     boolean invalidKeyHandled, OpenMode opened) {
        ProcedureBuilder.Declarative named = null;
        List<ProcedureBuilder.Declarative> byMode = new ArrayList<>();
        for (ProcedureBuilder.Declarative declarative : declaratives) {
            if (declarative.files().stream().anyMatch(f -> f.name().equals(file.name()))) {
                named = declarative;
            } else if (declarative.mode() != null) {
                byMode.add(declarative);
            }
        }
        if (named != null) {
            return planDeclarativeCall(named, slot, atEndHandled, invalidKeyHandled, null);
        }
        if (opened != null) {
            // OPEN の開き方は書いてあるとおりに決まる。実行時に見るまでもない
            for (ProcedureBuilder.Declarative declarative : byMode) {
                if (declarative.mode() == opened) {
                    return planDeclarativeCall(declarative, slot, atEndHandled, invalidKeyHandled,
                            null);
                }
            }
            return planInheritedDeclarative(file, slot, atEndHandled, invalidKeyHandled, opened);
        }
        if (byMode.isEmpty()) {
            return planInheritedDeclarative(file, slot, atEndHandled, invalidKeyHandled, opened);
        }
        List<Runnable> tests = new ArrayList<>();
        for (ProcedureBuilder.Declarative declarative : byMode) {
            tests.add(planDeclarativeCall(declarative, slot, atEndHandled, invalidKeyHandled,
                    file));
        }
        return () -> tests.forEach(Runnable::run);
    }

    /**
     * 囲む側の {@code USE GLOBAL} 宣言節を動かす命令 (要件 FR-091, FR-105)。
     *
     * <p>自分に受け持つ節がないときだけ通る。規格がそう決めている——内側の宣言が
     * 外側を隠す。受け持ちの決め方は自分の節と同じで、ファイル名が先、次に開き方である。
     *
     * @return 受け持つ節がなければ {@code null}
     */
    private Runnable planInheritedDeclarative(FileDescription file, int slot,
                                              boolean atEndHandled, boolean invalidKeyHandled,
                                              OpenMode opened) {
        ProcedureBuilder.GlobalDeclarative named = null;
        List<ProcedureBuilder.GlobalDeclarative> byMode = new ArrayList<>();
        for (ProcedureBuilder.GlobalDeclarative declarative : inheritedDeclaratives) {
            if (declarative.files().stream().anyMatch(f -> f.equalsIgnoreCase(file.name()))) {
                named = declarative;
            } else if (declarative.mode() != null) {
                byMode.add(declarative);
            }
        }
        if (named != null) {
            return planGlobalDeclarativeCall(named, slot, atEndHandled, invalidKeyHandled, null);
        }
        if (opened != null) {
            for (ProcedureBuilder.GlobalDeclarative declarative : byMode) {
                if (declarative.mode() == opened) {
                    return planGlobalDeclarativeCall(declarative, slot, atEndHandled,
                            invalidKeyHandled, null);
                }
            }
            return null;
        }
        if (byMode.isEmpty()) {
            return null;
        }
        List<Runnable> tests = new ArrayList<>();
        for (ProcedureBuilder.GlobalDeclarative declarative : byMode) {
            tests.add(planGlobalDeclarativeCall(declarative, slot, atEndHandled,
                    invalidKeyHandled, file));
        }
        return () -> tests.forEach(Runnable::run);
    }

    /** 囲む側の宣言節 1 つを呼ぶ命令。段落の番号は<b>囲む側の並び</b>での番号である。 */
    private Runnable planGlobalDeclarativeCall(ProcedureBuilder.GlobalDeclarative declarative,
                                               int slot, boolean atEndHandled,
                                               boolean invalidKeyHandled,
                                               FileDescription modeCheck) {
        int mode = declarative.mode() == null ? -1 : declarative.mode().ordinal();
        return () -> {
            Label skip = new Label();
            run.visitVarInsn(Opcodes.ALOAD, slot);
            loadCodePage();
            run.visitInsn(atEndHandled ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            run.visitInsn(invalidKeyHandled ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "fileFailed",
                    "([B" + CODE_PAGE + "ZZ)Z", false);
            run.visitJumpInsn(Opcodes.IFEQ, skip);
            if (modeCheck != null) {
                emitFileName(modeCheck);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "fileMode",
                        "(" + CONTEXT + "Ljava/lang/String;Ljava/lang/String;)I", false);
                push(mode);
                run.visitJumpInsn(Opcodes.IF_ICMPNE, skip);
            }
            run.visitVarInsn(Opcodes.ALOAD, 2);
            run.visitLdcInsn(declarative.owner());
            push(declarative.from());
            push(declarative.through());
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "globalDeclarative",
                    "(" + CONTEXT + "Ljava/lang/String;II)V", false);
            run.visitLabel(skip);
        };
    }

    /**
     * 宣言節 1 つを呼ぶ命令。
     *
     * @param modeCheck 開き方を実行時に見るファイル。ファイル名で指定した節では {@code null}
     */
    private Runnable planDeclarativeCall(ProcedureBuilder.Declarative declarative, int slot,
                                         boolean atEndHandled, boolean invalidKeyHandled,
                                         FileDescription modeCheck) {
        int from = paragraphNames.indexOf(declarative.first());
        int through = paragraphNames.indexOf(declarative.last());
        int mode = declarative.mode() == null ? -1 : declarative.mode().ordinal();
        return () -> {
            Label skip = new Label();
            run.visitVarInsn(Opcodes.ALOAD, slot);
            loadCodePage();
            run.visitInsn(atEndHandled ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            run.visitInsn(invalidKeyHandled ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "fileFailed",
                    "([B" + CODE_PAGE + "ZZ)Z", false);
            run.visitJumpInsn(Opcodes.IFEQ, skip);
            if (modeCheck != null) {
                emitFileName(modeCheck);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "fileMode",
                        "(" + CONTEXT + "Ljava/lang/String;Ljava/lang/String;)I", false);
                push(mode);
                run.visitJumpInsn(Opcodes.IF_ICMPNE, skip);
            }
            // 宣言節へ入る。DEBUG-CONTENTS は USE PROCEDURE である (要件 FR-193)
            emitDebugReason("USE PROCEDURE");
            emitPerformRange(from, through);
            run.visitLabel(skip);
        };
    }

    // ---- CALL ----

    /**
     * {@code CALL} を組み立てる (要件 FR-080, FR-081)。
     *
     * <p>やることは<b>引数の並びを作って渡す</b>だけである。呼び先を探すのも、作業場所を
     * 呼び出しをまたいで持ち続けるのも、{@code GOBACK} を受け止めるのもランタイムの仕事である
     * (方針 ARC-7)。
     *
     * <p>呼び先を探すクラスローダは<b>呼ぶ側のもの</b>を渡す。生成クラスは同じところに
     * 置かれるためであり、これがないと試験のように独自のローダで読み込んだ場合に見つからない。
     */
    private void planCall(Statement.Call statement, List<Runnable> body) {
        Runnable target = planCallTarget(statement.target(), statement.origin());
        if (target == null) {
            return;
        }
        List<Runnable> arguments = new ArrayList<>();
        for (Statement.Call.Argument argument : statement.arguments()) {
            Runnable planned = planCallArgument(argument, statement.origin());
            if (planned == null) {
                return;
            }
            arguments.add(planned);
        }
        // 手続きポインタ越しの呼び出しは、名前ではなく入口の番号を渡す
        boolean throughPointer = statement.target() instanceof Operand.Reference called
                && called.reference().item().isEntryPointer();
        boolean staticCall = statement.target() instanceof Operand.Literal
                && switch (statement.origin().callInterface()) {
                    case STATIC -> true;
                    case DEFAULT -> staticCallsByDefault;
                    default -> false;
                };
        String descriptor = "(" + Type.getDescriptor(ProgramContext.class)
                + (statement.target() instanceof Operand.Literal
                        ? "Ljava/lang/String;" : "[B")
                + "Ljava/lang/ClassLoader;[" + Type.getDescriptor(DataView.class) + ")V";
        // RETURNING つきの CALL は RETURN-CODE を変えない (Enterprise COBOL 言語解説書の
        // CALL 文: RETURNING を書くと RETURN-CODE 特殊レジスタは設定されない)。
        // RETURN-CODE は実行の全体で 1 つなので、呼ぶ前の値を取っておいて戻す
        int saved = statement.returning() ? local("returnCode", "I") : -1;
        String contextName = Type.getInternalName(ProgramContext.class);

        Runnable invoke = () -> {
            if (saved >= 0) {
                run.visitVarInsn(Opcodes.ALOAD, 2);
                run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, contextName, "returnCode", "()I",
                        false);
                run.visitVarInsn(Opcodes.ISTORE, saved);
            }
            run.visitVarInsn(Opcodes.ALOAD, 2);
            target.run();
            emitClassLoader();
            emitArray(arguments, DATA_VIEW);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS,
                    throughPointer ? "callEntry" : staticCall ? "callStatic" : "call",
                    descriptor, false);
            if (saved >= 0) {
                run.visitVarInsn(Opcodes.ALOAD, 2);
                run.visitVarInsn(Opcodes.ILOAD, saved);
                run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, contextName, "setReturnCode", "(I)V",
                        false);
            }
        };

        Runnable transferAware = planCallTransfer(invoke);
        if (statement.exception() == null) {
            body.add(transferAware);
            return;
        }
        planCheckedCall(statement, transferAware, body);
    }

    /**
     * CALL先を越えて戻るsubsystem制御を、所有programの段落移送へ変換する。
     * 別の外側program宛てならOpsが同じsignalを投げ直す。
     */
    private Runnable planCallTransfer(Runnable invoke) {
        int transfer = local("transfer", "L" + PROGRAM_TARGET_TRANSFER + ";");
        return () -> {
            Label start = new Label();
            Label called = new Label();
            Label handler = new Label();
            Label complete = new Label();
            run.visitTryCatchBlock(start, called, handler, PROGRAM_TARGET_TRANSFER);
            run.visitLabel(start);
            invoke.run();
            run.visitLabel(called);
            run.visitJumpInsn(Opcodes.GOTO, complete);
            run.visitLabel(handler);
            run.visitVarInsn(Opcodes.ASTORE, transfer);
            run.visitVarInsn(Opcodes.ALOAD, 2);
            run.visitVarInsn(Opcodes.ALOAD, transfer);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "resumeTransfer",
                    "(" + CONTEXT + "L" + PROGRAM_TARGET_TRANSFER + ";)I", false);
            run.visitInsn(Opcodes.IRETURN);
            run.visitLabel(complete);
        };
    }

    /**
     * {@code ON EXCEPTION} つきの {@code CALL}。
     *
     * <p>呼び先が見つからないことを条件として受け止める。ランタイムが投げる
     * {@code ProgramNotFoundException} を旗へ読み替える。{@code COMPUTE} の 0 除算と同じ形である。
     */
    private void planCheckedCall(Statement.Call statement, Runnable invoke, List<Runnable> body) {
        int flag = local("exception", "Z");
        List<Runnable> onException = planStatements(statement.exception().onOverflow());
        List<Runnable> otherwise = planStatements(statement.exception().otherwise());

        body.add(() -> {
            run.visitInsn(Opcodes.ICONST_0);
            run.visitVarInsn(Opcodes.ISTORE, flag);

            Label start = new Label();
            Label caught = new Label();
            Label handler = new Label();
            Label called = new Label();
            run.visitTryCatchBlock(start, caught, handler,
                    Type.getInternalName(ProgramNotFoundException.class));
            run.visitLabel(start);
            invoke.run();
            run.visitLabel(caught);
            run.visitJumpInsn(Opcodes.GOTO, called);
            run.visitLabel(handler);
            run.visitInsn(Opcodes.POP);
            run.visitInsn(Opcodes.ICONST_1);
            run.visitVarInsn(Opcodes.ISTORE, flag);
            run.visitLabel(called);

            Label noException = new Label();
            Label end = new Label();
            run.visitVarInsn(Opcodes.ILOAD, flag);
            run.visitJumpInsn(Opcodes.IFEQ, noException);
            onException.forEach(Runnable::run);
            run.visitJumpInsn(Opcodes.GOTO, end);
            run.visitLabel(noException);
            otherwise.forEach(Runnable::run);
            run.visitLabel(end);
        });
    }

    /**
     * 呼び先の名前を積む。
     *
     * <p>文字定数なら<b>翻訳時に文字列として決まる</b>。データ項目ならバイト列を積み、
     * 名前へ直すのはランタイムに任せる。実行時のコードページを知っているのはそちらである。
     */
    private Runnable planCallTarget(Operand target, Origin origin) {
        if (target instanceof Operand.Literal literal) {
            if (!(literal.value() instanceof LiteralValue.Text text) || text.isHex()) {
                // 名前は文字として読む。16 進定数の文字は実行時の code page を知らないと決まらない
                report(origin, "a program name must be an alphanumeric literal");
                return null;
            }
            String name = text.text().trim();
            return () -> run.visitLdcInsn(name);
        }
        DataReference reference = ((Operand.Reference) target).reference();
        OptionalInt length = lengthOf(reference, origin);
        Runnable address = planAddress(reference, origin);
        if (address == null || length.isEmpty()) {
            return null;
        }
        return () -> {
            address.run();
            pushItemLength(reference.item(), length.getAsInt());
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "read",
                    "(L" + STORAGE + ";II)[B", false);
        };
    }

    /**
     * 引数 1 個を積む。
     *
     * <p>{@code BY REFERENCE} は<b>呼ぶ側の領域そのもの</b>を渡す。{@code BY CONTENT} は
     * 写しを渡す。この違いが、呼ばれた側の書き換えが呼ぶ側に届くかどうかを決める。
     */
    private Runnable planCallArgument(Statement.Call.Argument argument, Origin origin) {
        if (argument.omitted()) {
            // 渡さない。呼ばれた側では、その項目の番地が NULL になる
            return () -> run.visitInsn(Opcodes.ACONST_NULL);
        }
        if (argument.byValue() && argument.value() instanceof Operand.Literal literal
                && literal.value() instanceof LiteralValue.Number number) {
            // BY VALUE の整数の定数は 4 byte の 2 進数で渡る (Enterprise COBOL 言語解説書の
            // CALL 文: 数字定数は fullword の 2 進数として渡される)
            java.math.BigDecimal value = number.value().toBigDecimal();
            if (value.scale() > 0 || value.abs().compareTo(java.math.BigDecimal.valueOf(
                    Integer.MAX_VALUE)) > 0) {
                report(origin, "a BY VALUE numeric literal must be an integer that fits a"
                        + " fullword: " + number.source());
                return null;
            }
            int word = value.intValueExact();
            String field = bytesConstant(new byte[] {(byte) (word >>> 24), (byte) (word >>> 16),
                (byte) (word >>> 8), (byte) word});
            return () -> {
                run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, "[B");
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "byContent",
                        "([B)" + Type.getDescriptor(DataView.class), false);
            };
        }
        if (argument.value() instanceof Operand.Literal literal) {
            if (literal.value() instanceof LiteralValue.Figure
                    || literal.value() instanceof LiteralValue.Repeated) {
                // 図形定数は「項目いっぱいまで埋める」ものであり、渡す先の長さが決まらない
                report(origin, "a figurative constant cannot be passed as a CALL argument");
                return null;
            }
            byte[] bytes = literalBytes(literal.value(), 0);
            String field = bytesConstant(bytes);
            return () -> {
                run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, "[B");
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "byContent",
                        "([B)" + Type.getDescriptor(DataView.class), false);
            };
        }
        DataReference reference = ((Operand.Reference) argument.value()).reference();
        OptionalInt length = lengthOf(reference, origin);
        Runnable address = planAddress(reference, origin);
        if (address == null || length.isEmpty()) {
            return null;
        }
        String name = argument.byContent() ? "byContent" : "byReference";
        return () -> {
            address.run();
            push(length.getAsInt());
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, name,
                    "(L" + STORAGE + ";II)" + Type.getDescriptor(DataView.class), false);
        };
    }

    /** {@code CANCEL}。次に呼ばれたときの作業場所を初期状態へ戻す。 */
    /** 関数の値を数える INSPECT。値のバイト列をそのまま走査する。 */
    private void planInspectValue(Statement.Inspect statement, List<Runnable> body) {
        Runnable bytes = planSourceBytes(statement.source(), statement.origin(), 0);
        List<Statement.Inspect.InspectClause> tallying = statement.clauses();
        List<Runnable> clauses = planInspectClauses(tallying, statement.origin());
        if (bytes == null || clauses == null) {
            return;
        }
        List<Runnable> counters = new ArrayList<>();
        int array = local("tallies", "[I");
        for (int i = 0; i < tallying.size(); i++) {
            Runnable add = planTallyAdd(tallying.get(i), i, array, statement.origin());
            if (add == null) {
                return;
            }
            counters.add(add);
        }
        body.add(() -> {
            bytes.run();
            emitClauseArray(clauses);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "tallyValue",
                    "([B[" + CLAUSE + ")[I", false);
            run.visitVarInsn(Opcodes.ASTORE, array);
            counters.forEach(Runnable::run);
        });
    }

    private void planCancel(Statement.Cancel statement, List<Runnable> body) {
        for (Operand target : statement.targets()) {
            Runnable name = planCallTarget(target, statement.origin());
            if (name == null) {
                return;
            }
            String descriptor = "(" + Type.getDescriptor(ProgramContext.class)
                    + (target instanceof Operand.Literal ? "Ljava/lang/String;" : "[B") + ")V";
            body.add(() -> {
                run.visitVarInsn(Opcodes.ALOAD, 2);
                name.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "cancel", descriptor, false);
            });
        }
    }

    /** 呼ぶ側のクラスを読み込んだクラスローダを積む。 */
    private void emitClassLoader() {
        run.visitLdcInsn(Type.getObjectType(internal));
        run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getClassLoader",
                "()Ljava/lang/ClassLoader;", false);
    }

    private void emitArray(List<Runnable> elements, String type) {
        push(elements.size());
        run.visitTypeInsn(Opcodes.ANEWARRAY, type);
        for (int i = 0; i < elements.size(); i++) {
            run.visitInsn(Opcodes.DUP);
            push(i);
            elements.get(i).run();
            run.visitInsn(Opcodes.AASTORE);
        }
    }

    // ---- INSPECT ----

    /**
     * {@code INSPECT} を組み立てる。
     *
     * <p>句は<b>書かれた順のまま</b>配列にしてランタイムへ渡す。単一の走査で位置ごとに
     * 順に試されるため、並べ替えると結果が変わる。
     *
     * <p>ただし {@code TALLYING} と {@code REPLACING} を同じ文に書いた場合、
     * COBOL は<b>2 つの文を書いたのと同じ</b>に扱う。したがって走査も別々に行う。
     * ひとつの走査にまとめると、数える句が位置を取ってしまい置き換えが起きない。
     */
    private void planInspect(Statement.Inspect statement, List<Runnable> body) {
        if (statement.source() != null) {
            planInspectValue(statement, body);
            return;
        }
        Runnable offset = planAddress(statement.target(), statement.origin());
        // 可変長の表を含む群なら、走査するのは<b>いま何個あるか</b>までである
        Runnable size = planSendingLength(statement.target(), statement.origin());
        if (offset == null || size == null) {
            return;
        }
        String signed = signedNumericTarget(statement.target(), statement.origin());

        if (statement.converting() != null) {
            planConverting(statement, offset, size, signed, body);
            return;
        }

        List<Statement.Inspect.InspectClause> tallying = statement.clauses().stream()
                .filter(c -> c.counter() != null).toList();
        List<Statement.Inspect.InspectClause> replacing = statement.clauses().stream()
                .filter(c -> c.to() != null).toList();

        List<Runnable> tallyClauses = planInspectClauses(tallying, statement.origin());
        List<Runnable> replaceClauses = planInspectClauses(replacing, statement.origin());
        if (tallyClauses == null || replaceClauses == null) {
            return;
        }

        List<Runnable> counters = new ArrayList<>();
        int array = tallying.isEmpty() ? -1 : local("tallies", "[I");
        for (int i = 0; i < tallying.size(); i++) {
            Runnable add = planTallyAdd(tallying.get(i), i, array, statement.origin());
            if (add == null) {
                return;
            }
            counters.add(add);
        }

        body.add(() -> {
            if (!tallyClauses.isEmpty()) {
                if (signed == null) {
                    offset.run();
                    size.run();
                    emitClauseArray(tallyClauses);
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "tally",
                            "(L" + STORAGE + ";II[" + CLAUSE + ")[I", false);
                } else {
                    run.visitFieldInsn(Opcodes.GETSTATIC, internal, signed, NUMERIC_ITEM);
                    offset.run();
                    loadCodePage();
                    emitClauseArray(tallyClauses);
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "tallyUnsigned",
                            "(" + NUMERIC_ITEM + "L" + STORAGE + ";I" + CODE_PAGE
                                    + "[" + CLAUSE + ")[I", false);
                }
                run.visitVarInsn(Opcodes.ASTORE, array);
                counters.forEach(Runnable::run);
            }
            if (!replaceClauses.isEmpty()) {
                if (signed == null) {
                    offset.run();
                    size.run();
                    emitClauseArray(replaceClauses);
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "replace",
                            "(L" + STORAGE + ";II[" + CLAUSE + ")V", false);
                } else {
                    run.visitFieldInsn(Opcodes.GETSTATIC, internal, signed, NUMERIC_ITEM);
                    offset.run();
                    loadCodePage();
                    emitClauseArray(replaceClauses);
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "replaceUnsigned",
                            "(" + NUMERIC_ITEM + "L" + STORAGE + ";I" + CODE_PAGE
                                    + "[" + CLAUSE + ")V", false);
                }
            }
        });
    }

    /**
     * 検査するのが<b>符号つきの数字項目</b>なら、その項目を表す定数の名前を返す。
     *
     * <p>規格は「同じ長さの符号なし項目へ移し、英数字として見直したもの」を検査すると
     * 決めている (85 規格 6.19.4 一般規則 2c)。{@code PIC S9(5)} に {@code -12345} を
     * 入れると末尾は {@code 0xD5} であり、{@code "5"} をいくら探しても当たらない
     * (NC216A INS-TEST-F1-23-2)。符号を持たない項目なら {@code null} を返し、
     * 今までどおり記憶域をそのまま走査する。
     */
    private String signedNumericTarget(DataReference reference, Origin origin) {
        DataItem item = reference.item();
        if (!DataCategory.of(reference).isNumeric()
                || (item.usage() != null && item.usage() != Usage.DISPLAY)
                || item.picture() == null
                || !item.picture().signPosition().isSigned()) {
            return null;
        }
        return numericItemConstant(item, origin);
    }

    private List<Runnable> planInspectClauses(List<Statement.Inspect.InspectClause> clauses,
                                              Origin origin) {
        List<Runnable> planned = new ArrayList<>();
        for (Statement.Inspect.InspectClause clause : clauses) {
            Runnable one = planInspectClause(clause, origin);
            if (one == null) {
                return null;
            }
            planned.add(one);
        }
        return planned;
    }

    private void emitClauseArray(List<Runnable> clauses) {
        emitArray(clauses, Type.getInternalName(InspectScan.Clause.class));
    }

    /** 句 1 個を組み立てる命令。 */
    private Runnable planInspectClause(Statement.Inspect.InspectClause clause, Origin origin) {
        Runnable region = planRegion(clause.region(), origin);
        if (region == null) {
            return null;
        }
        Runnable pattern = clause.pattern() == null ? null : planInspectBytes(clause.pattern(), origin);
        Runnable to = clause.to() == null ? null : planInspectBytes(clause.to(), origin);
        if ((clause.pattern() != null && pattern == null) || (clause.to() != null && to == null)) {
            return null;
        }

        String name = factoryOf(clause);
        String descriptor = descriptorOf(clause);
        return () -> {
            if (pattern != null) {
                pattern.run();
            }
            if (to != null) {
                to.run();
            }
            region.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC,
                    Type.getInternalName(InspectScan.Clause.class), name, descriptor, false);
        };
    }

    private static String factoryOf(Statement.Inspect.InspectClause clause) {
        boolean replacing = clause.to() != null;
        return switch (clause.kind()) {
            case CHARACTERS -> replacing ? "replaceCharacters" : "characters";
            case ALL -> replacing ? "replaceAll" : "all";
            case LEADING -> replacing ? "replaceLeading" : "leading";
            case FIRST -> "replaceFirst";
        };
    }

    private static String descriptorOf(Statement.Inspect.InspectClause clause) {
        int arrays = (clause.pattern() == null ? 0 : 1) + (clause.to() == null ? 0 : 1);
        return "(" + "[B".repeat(arrays) + REGION + ")" + CLAUSE;
    }

    private Runnable planRegion(Statement.Inspect.RegionSpec region, Origin origin) {
        Runnable after = region.after() == null ? null : planInspectBytes(region.after(), origin);
        Runnable before = region.before() == null ? null : planInspectBytes(region.before(), origin);
        if ((region.after() != null && after == null) || (region.before() != null && before == null)) {
            return null;
        }
        return () -> {
            if (after == null) {
                run.visitInsn(Opcodes.ACONST_NULL);
            } else {
                after.run();
            }
            if (before == null) {
                run.visitInsn(Opcodes.ACONST_NULL);
            } else {
                before.run();
            }
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "region", "([B[B)" + REGION, false);
        };
    }

    /** 照合や置き換えに使う並び。定数はそのままの長さで用いる。 */
    private Runnable planInspectBytes(Operand operand, Origin origin) {
        if (operand instanceof Operand.Literal literal) {
            byte[] bytes = literalBytes(literal.value(), 1);
            String field = bytesConstant(bytes);
            return () -> run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, "[B");
        }
        return planSourceBytes(operand, origin, operand instanceof Operand.Reference reference
                ? reference.reference().constantLength().orElse(0) : 0);
    }

    private Runnable planTallyAdd(Statement.Inspect.InspectClause clause, int index, int array,
                                  Origin origin) {
        Runnable offset = planAddress(clause.counter(), origin);
        String field = numericItemConstant(clause.counter().item(), origin);
        if (offset == null || field == null) {
            return null;
        }
        return () -> {
            run.visitVarInsn(Opcodes.ALOAD, array);
            push(index);
            run.visitInsn(Opcodes.IALOAD);
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, NUMERIC_ITEM);
            offset.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "addTally",
                    "(I" + NUMERIC_ITEM + "L" + STORAGE + ";I)V", false);
        };
    }

    private void planConverting(Statement.Inspect statement, Runnable offset, Runnable size,
                                String signed, List<Runnable> body) {
        Statement.Inspect.Converting converting = statement.converting();
        Runnable from = planInspectBytes(converting.from(), statement.origin());
        Runnable to = planInspectBytes(converting.to(), statement.origin());
        Runnable region = planRegion(converting.region(), statement.origin());
        if (from == null || to == null || region == null) {
            return;
        }
        body.add(() -> {
            if (signed == null) {
                offset.run();
                size.run();
                from.run();
                to.run();
                region.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "convert",
                        "(L" + STORAGE + ";II[B[B" + REGION + ")V", false);
                return;
            }
            // CONVERTING も「符号なし項目へ移したもの」を検査する。数える走査と同じ規則である
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, signed, NUMERIC_ITEM);
            offset.run();
            loadCodePage();
            from.run();
            to.run();
            region.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "convertUnsigned",
                    "(" + NUMERIC_ITEM + "L" + STORAGE + ";I" + CODE_PAGE + "[B[B"
                            + REGION + ")V", false);
        });
    }

    // ---- 制御構造 ----

    private void planIf(Statement.If statement, List<Runnable> body) {
        List<Runnable> onTrue = planStatements(statement.onTrue());
        List<Runnable> onFalse = planStatements(statement.onFalse());
        body.add(() -> {
            Label otherwise = new Label();
            Label end = new Label();
            // 条件が成り立てば下へ抜け、成り立たなければ ELSE へ飛ぶ
            if (javaNames != null && (statement.condition() instanceof Condition.And
                    || statement.condition() instanceof Condition.Or)) {
                emitWholeCondition(statement.condition(), otherwise);
            } else {
                emitCondition(statement.condition(), otherwise, false);
            }
            onTrue.forEach(Runnable::run);
            run.visitJumpInsn(Opcodes.GOTO, end);
            run.visitLabel(otherwise);
            onFalse.forEach(Runnable::run);
            run.visitLabel(end);
        });
    }

    /**
     * 複合条件を 1 つの真偽値にまとめてから分岐する。
     *
     * <p>短絡のまま飛ばすと、逆コンパイラは条件を否定して {@code IF} と {@code ELSE} の順を
     * 入れ替えることがある。書かれた順を保つほうが、原文と見比べやすい。
     */
    private void emitWholeCondition(Condition condition, Label otherwise) {
        Label no = new Label();
        Label decided = new Label();
        emitCondition(condition, no, false);
        run.visitInsn(Opcodes.ICONST_1);
        run.visitJumpInsn(Opcodes.GOTO, decided);
        run.visitLabel(no);
        run.visitInsn(Opcodes.ICONST_0);
        run.visitLabel(decided);
        run.visitJumpInsn(Opcodes.IFEQ, otherwise);
    }

    /**
     * {@code PERFORM} を組み立てる。
     *
     * <p>繰り返しの指定と、繰り返す中身は<b>独立に決まる</b>。中身は段落の呼び出しか
     * その場に書いた文か、指定は 1 回・回数・条件のいずれか。組み合わせて出す。
     */
    private void planPerform(Statement.Perform statement, List<Runnable> body) {
        // PERFORM で入った手続きの DEBUG-CONTENTS は PERFORM LOOP である (要件 FR-193)。
        // 繰り返しの 2 周目からではなく<b>1 周目から</b>そうである
        planDebugLine(statement.origin(), "PERFORM LOOP", body);
        if (statement.callsParagraph()) {
            Runnable once = planPerformBody(statement);
            if (once != null) {
                planRepetition(statement, once, body);
            }
            return;
        }
        // その場に書いた PERFORM は、EXIT PERFORM の行き先を 2 つ持つ。中身の終わり
        // (CYCLE: 次の回の判定へ進む) と、文の終わり (繰り返しそのものを抜ける) である。
        // ラベルは命令を出すときに作って積む。中身の命令は入れ子の順に出るので、
        // EXIT PERFORM がいちばん上を見れば、いちばん内側の PERFORM に当たる
        Runnable inline = planPerformBody(statement);
        Runnable once = () -> {
            Label cycle = new Label();
            cycleLabels.push(cycle);
            inline.run();
            cycleLabels.pop();
            run.visitLabel(cycle);
        };
        List<Runnable> loop = new ArrayList<>();
        planRepetition(statement, once, loop);
        body.add(() -> {
            Label exit = new Label();
            exitLabels.push(exit);
            loop.forEach(Runnable::run);
            exitLabels.pop();
            run.visitLabel(exit);
        });
    }

    private final java.util.ArrayDeque<Label> cycleLabels = new java.util.ArrayDeque<>();
    private final java.util.ArrayDeque<Label> exitLabels = new java.util.ArrayDeque<>();

    private void planRepetition(Statement.Perform statement, Runnable once, List<Runnable> body) {
        if (statement.forever()) {
            // UNTIL EXIT。条件を持たない。抜けるのは EXIT PERFORM か GO TO だけである
            body.add(() -> {
                Label top = new Label();
                run.visitLabel(top);
                once.run();
                run.visitJumpInsn(Opcodes.GOTO, top);
            });
            return;
        }
        if (statement.times() == null && statement.until() == null
                && statement.varying().isEmpty()) {
            body.add(once);
            return;
        }
        if (statement.times() != null) {
            planTimes(statement, once, body);
            return;
        }
        if (statement.until() != null) {
            planUntil(statement, once, body);
            return;
        }
        planVarying(statement, once, body);
    }

    /**
     * {@code EXIT PERFORM} / {@code EXIT PERFORM CYCLE} / {@code EXIT PARAGRAPH} /
     * {@code EXIT SECTION}。
     *
     * <p>段落と章を抜けるほうは、段落のメソッドの戻り値で伝える。戻り値は
     * 「0 以上なら GO TO の行き先、-1 なら流れ落ちた」であり、そこへ
     * <b>「-(n+2) なら n 番の段落を流れ落ちたことにする」</b>を足した。PERFORM の範囲の
     * 終わりがその段落なら PERFORM から戻り、そうでなければ次の段落へ進む。
     * 流れ落ちたときと同じ判定に乗るので、範囲の終わりの扱いがずれない。
     */
    private void planExit(Statement.Exit statement, List<Runnable> body) {
        switch (statement.kind()) {
            case PERFORM -> body.add(() -> run.visitJumpInsn(Opcodes.GOTO, exitLabels.peek()));
            case CYCLE -> body.add(() -> run.visitJumpInsn(Opcodes.GOTO, cycleLabels.peek()));
            case PARAGRAPH, SECTION -> {
                int here = paragraphNames.indexOf(currentParagraphName);
                int last = lastOf(null, here);
                if (statement.kind() == Statement.Exit.Kind.SECTION) {
                    for (ProcedureBuilder.Section section : sections) {
                        int first = paragraphNames.indexOf(section.first());
                        int end = paragraphNames.indexOf(section.last());
                        if (first <= here && here <= end) {
                            last = end;
                        }
                    }
                }
                int code = -(last + 2);
                String after = javaNames == null || last < 0 ? null
                        : "AFTER_" + javaNames.paragraph(last);
                body.add(() -> {
                    if (after == null) {
                        push(code);
                    } else {
                        // 符号の反転と 2 のずらしは、書かれたとおりに読んでも意味が分からない
                        pushNamedInt(after, code);
                    }
                    run.visitInsn(Opcodes.IRETURN);
                });
            }
            default -> throw new IllegalStateException("unknown EXIT: " + statement.kind());
        }
    }

    /** 繰り返す中身を 1 回分。 */
    private Runnable planPerformBody(Statement.Perform statement) {
        if (!statement.callsParagraph()) {
            List<Runnable> inline = planStatements(statement.body());
            return () -> inline.forEach(Runnable::run);
        }
        int from = paragraphNames.indexOf(statement.target());
        int to = statement.through() == null
                ? lastOf(statement.target(), from)
                : lastOf(statement.through(), paragraphNames.indexOf(statement.through()));
        if (from < 0 || to < 0) {
            report(statement.origin(), "undefined paragraph: " + statement.target());
            return null;
        }
        ProcedureBuilder.Section hooked = hookableSection(statement);
        if (hooked != null && javaNames != null) {
            String caller = currentParagraphName;
            Origin origin = statement.origin();
            return () -> emitPerformSection(hooked, from, to, caller, origin);
        }
        if (hooked != null) {
            int boundary = local("boundary", PROCEDURE_BOUNDARY_DESCRIPTOR);
            int failure = local("failure", "Ljava/lang/Throwable;");
            String caller = currentParagraphName;
            Origin origin = statement.origin();
            return () -> emitHookedSectionPerform(hooked, from, to, caller, origin,
                    boundary, failure);
        }
        return () -> emitPerformRange(from, to);
    }

    /** Mock対象にできるのは、THRUを伴わない通常SECTIONの明示的PERFORMだけである。 */
    private ProcedureBuilder.Section hookableSection(Statement.Perform statement) {
        if (statement.through() != null) {
            return null;
        }
        for (ProcedureBuilder.Section section : sections) {
            if (!section.declarative() && section.name().equals(statement.target())) {
                return section;
            }
        }
        return null;
    }

    /**
     * Java へ戻すときの {@code PERFORM 節名}。
     *
     * <p>前後の hook を {@code PERFORM} のたびに広げると、COBOL の 1 行が Java の 12 行になり、
     * 手続きの流れが埋もれる。同じ中身を 1 つのメソッドに置いて呼ぶ (設計 92)。
     */
    private void emitPerformSection(ProcedureBuilder.Section section, int from, int to,
                                    String caller, Origin origin) {
        performsSection = true;
        run.visitVarInsn(Opcodes.ALOAD, 0);
        run.visitLdcInsn(section.name());
        pushParagraph(from);
        pushParagraph(to);
        emitNullableString(caller);
        emitNullableString(origin == null ? sourceName : origin.fileName());
        push(origin == null ? 0 : origin.line());
        run.visitVarInsn(Opcodes.ALOAD, 1);
        run.visitVarInsn(Opcodes.ALOAD, 2);
        run.visitVarInsn(Opcodes.ALOAD, ARGUMENTS_LOCAL);
        run.visitMethodInsn(Opcodes.INVOKESPECIAL, internal, "performSection",
                PERFORM_SECTION_DESCRIPTOR, false);
    }

    /** {@link #emitPerformSection} が呼ぶメソッド。中身は {@link #emitHookedSectionPerform} と同じ順に動く。 */
    private void emitPerformSectionMethod() {
        if (!performsSection) {
            return;
        }
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PRIVATE, "performSection",
                PERFORM_SECTION_DESCRIPTOR, null, null);
        nameParameters(method, "section", "firstParagraph", "lastParagraph", "caller",
                "sourceFile", "sourceLine", "storage", "context", "arguments");
        int boundary = 10;
        int failure = 11;
        String after = "(" + PROCEDURE_BOUNDARY_DESCRIPTOR + "Z)V";
        Label start = new Label();
        Label mocked = new Label();
        Label realStart = new Label();
        Label realEnd = new Label();
        Label failed = new Label();
        method.visitCode();
        method.visitTryCatchBlock(realStart, realEnd, failed, "java/lang/Throwable");
        method.visitLabel(start);
        method.visitVarInsn(Opcodes.ALOAD, 8);
        method.visitLdcInsn(programId);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitVarInsn(Opcodes.ALOAD, 4);
        method.visitVarInsn(Opcodes.ALOAD, 5);
        method.visitVarInsn(Opcodes.ILOAD, 6);
        method.visitVarInsn(Opcodes.ALOAD, 7);
        method.visitVarInsn(Opcodes.ALOAD, 9);
        method.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "beforeProcedure",
                "(" + CONTEXT + "Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;"
                        + "Ljava/lang/String;IL" + STORAGE + ";["
                        + Type.getDescriptor(DataView.class) + ")" + PROCEDURE_BOUNDARY_DESCRIPTOR,
                false);
        method.visitVarInsn(Opcodes.ASTORE, boundary);
        method.visitVarInsn(Opcodes.ALOAD, boundary);
        method.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "proceedProcedure",
                "(" + PROCEDURE_BOUNDARY_DESCRIPTOR + ")Z", false);
        method.visitJumpInsn(Opcodes.IFEQ, mocked);
        method.visitLabel(realStart);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitVarInsn(Opcodes.ILOAD, 2);
        method.visitVarInsn(Opcodes.ILOAD, 3);
        method.visitVarInsn(Opcodes.ALOAD, 7);
        method.visitVarInsn(Opcodes.ALOAD, 8);
        method.visitVarInsn(Opcodes.ALOAD, 9);
        method.visitMethodInsn(Opcodes.INVOKESPECIAL, internal, "performRange",
                PERFORM_DESCRIPTOR, false);
        method.visitLabel(realEnd);
        method.visitVarInsn(Opcodes.ALOAD, boundary);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "afterProcedure", after, false);
        method.visitInsn(Opcodes.RETURN);
        method.visitLabel(failed);
        method.visitVarInsn(Opcodes.ASTORE, failure);
        method.visitVarInsn(Opcodes.ALOAD, boundary);
        method.visitVarInsn(Opcodes.ALOAD, failure);
        method.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "afterProcedureFailure",
                "(" + PROCEDURE_BOUNDARY_DESCRIPTOR
                        + "Ljava/lang/Throwable;)Ljava/lang/Throwable;", false);
        method.visitInsn(Opcodes.POP);
        method.visitVarInsn(Opcodes.ALOAD, failure);
        method.visitInsn(Opcodes.ATHROW);
        method.visitLabel(mocked);
        method.visitVarInsn(Opcodes.ALOAD, boundary);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "afterProcedure", after, false);
        method.visitInsn(Opcodes.RETURN);
        nameLocals(method, List.of(new Local(boundary, "boundary", PROCEDURE_BOUNDARY_DESCRIPTOR)),
                start);
        method.visitMaxs(0, 0);
        method.visitEnd();
    }

    /** before/after hookで囲んだSECTIONの一回分を生成する。 */
    private void emitHookedSectionPerform(ProcedureBuilder.Section section, int from, int to,
                                          String caller, Origin origin,
                                          int boundaryLocal, int failureLocal) {
        run.visitVarInsn(Opcodes.ALOAD, 2);
        run.visitLdcInsn(programId);
        run.visitLdcInsn(section.name());
        emitNullableString(caller);
        emitNullableString(origin == null ? sourceName : origin.fileName());
        push(origin == null ? 0 : origin.line());
        run.visitVarInsn(Opcodes.ALOAD, 1);
        run.visitVarInsn(Opcodes.ALOAD, ARGUMENTS_LOCAL);
        run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "beforeProcedure",
                "(" + CONTEXT
                        + "Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;"
                        + "Ljava/lang/String;I"
                        + "L" + STORAGE + ";"
                        + "[" + Type.getDescriptor(DataView.class)
                        + ")" + PROCEDURE_BOUNDARY_DESCRIPTOR,
                false);
        run.visitVarInsn(Opcodes.ASTORE, boundaryLocal);

        Label mocked = new Label();
        Label realStart = new Label();
        Label realEnd = new Label();
        Label failed = new Label();
        Label done = new Label();
        run.visitTryCatchBlock(realStart, realEnd, failed, "java/lang/Throwable");

        run.visitVarInsn(Opcodes.ALOAD, boundaryLocal);
        run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "proceedProcedure",
                "(" + PROCEDURE_BOUNDARY_DESCRIPTOR + ")Z", false);
        run.visitJumpInsn(Opcodes.IFEQ, mocked);

        run.visitLabel(realStart);
        emitPerformRange(from, to);
        run.visitLabel(realEnd);
        run.visitVarInsn(Opcodes.ALOAD, boundaryLocal);
        run.visitInsn(Opcodes.ICONST_1);
        run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "afterProcedure",
                "(" + PROCEDURE_BOUNDARY_DESCRIPTOR + "Z)V", false);
        run.visitJumpInsn(Opcodes.GOTO, done);

        run.visitLabel(failed);
        run.visitVarInsn(Opcodes.ASTORE, failureLocal);
        run.visitVarInsn(Opcodes.ALOAD, boundaryLocal);
        run.visitVarInsn(Opcodes.ALOAD, failureLocal);
        run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "afterProcedureFailure",
                "(" + PROCEDURE_BOUNDARY_DESCRIPTOR
                        + "Ljava/lang/Throwable;)Ljava/lang/Throwable;", false);
        // Java に戻したときは catch した変数を再送出し、検査例外の型推論を保つ。
        run.visitInsn(Opcodes.POP);
        run.visitVarInsn(Opcodes.ALOAD, failureLocal);
        run.visitInsn(Opcodes.ATHROW);

        run.visitLabel(mocked);
        run.visitVarInsn(Opcodes.ALOAD, boundaryLocal);
        run.visitInsn(Opcodes.ICONST_0);
        run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "afterProcedure",
                "(" + PROCEDURE_BOUNDARY_DESCRIPTOR + "Z)V", false);
        run.visitLabel(done);
    }

    private void emitNullableString(String value) {
        if (value == null) {
            run.visitInsn(Opcodes.ACONST_NULL);
        } else {
            run.visitLdcInsn(value);
        }
    }

    /**
     * その名前が節なら、節の最後の段落まで含める (要件 FR-061)。
     *
     * <p>{@code PERFORM 節名} は<b>節の全体</b>を動かす。節は段落をまとめたものなので、
     * 範囲の終わりを最後の段落へ広げれば、段落の範囲の実行としてそのまま出せる。
     */
    private int lastOf(String name, int fallback) {
        for (ProcedureBuilder.Section section : sections) {
            if (section.name().equals(name)) {
                return paragraphNames.indexOf(section.last());
            }
        }
        // 副入口で切った後ろ半分は、同じ段落の続きである。範囲に含める
        int last = fallback;
        while (last >= 0 && last + 1 < paragraphNames.size()
                && paragraphNames.get(last + 1) != null
                && paragraphNames.get(last + 1).startsWith(ProcedureBuilder.ENTRY_PARAGRAPH)) {
            last++;
        }
        return last;
    }

    private void planTimes(Statement.Perform statement, Runnable once, List<Runnable> body) {
        Runnable count = planSourceDecimal(statement.times(), statement.origin());
        if (count == null) {
            return;
        }
        int counter = local("counter", "I");
        int limit = local("times", "I");
        body.add(() -> {
            count.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "toInt", "(" + DECIMAL + ")I", false);
            run.visitVarInsn(Opcodes.ISTORE, limit);
            run.visitInsn(Opcodes.ICONST_0);
            run.visitVarInsn(Opcodes.ISTORE, counter);

            Label test = new Label();
            Label end = new Label();
            run.visitLabel(test);
            run.visitVarInsn(Opcodes.ILOAD, counter);
            run.visitVarInsn(Opcodes.ILOAD, limit);
            run.visitJumpInsn(Opcodes.IF_ICMPGE, end);
            once.run();
            run.visitIincInsn(counter, 1);
            run.visitJumpInsn(Opcodes.GOTO, test);
            run.visitLabel(end);
        });
    }

    /**
     * {@code UNTIL} の繰り返し。<b>条件は「やめる条件」である</b>。
     * {@code WITH TEST AFTER} なら中身を 1 度実行してから条件を見る。
     */
    private void planUntil(Statement.Perform statement, Runnable once, List<Runnable> body) {
        // 条件を見るたびに、そこで指した名前を指し直したことになる (要件 FR-193)
        List<Runnable> watched = planStatements(statement.debug());
        body.add(() -> {
            Label top = new Label();
            Label end = new Label();
            run.visitLabel(top);
            if (!statement.testAfter()) {
                watched.forEach(Runnable::run);
                emitCondition(statement.until(), end, true);
            }
            once.run();
            if (statement.testAfter()) {
                watched.forEach(Runnable::run);
                emitCondition(statement.until(), end, true);
            }
            run.visitJumpInsn(Opcodes.GOTO, top);
            run.visitLabel(end);
        });
    }

    /**
     * {@code PERFORM VARYING} … {@code AFTER} … の繰り返し。
     *
     * <p>{@code AFTER} で並べた段は入れ子であり、<b>外側が 1 進むたびに内側は初期値へ戻る</b>。
     * 段ごとに「初期値を入れる」命令と「1 回分足す」命令を作り、両者を組み合わせて出す。
     *
     * <p>{@code TEST BEFORE} では段の数だけ判定を縦に並べ、内側の段が尽きたところで
     * 外側を 1 進めてからその段を初期値へ戻す。{@code TEST AFTER} では中身を先に実行し、
     * 内側の条件から順に見ていく。どちらも<b>初期値へ戻すのは判定に負けた段だけ</b>である。
     *
     * <p><b>外側を進めるのが先である</b>。内側の初期値は外側の変数で書けるので、
     * 順序が答えを変える。
     *
     * <pre>
     * PERFORM P VARYING A FROM 1 BY 1 UNTIL A &gt; 3
     *             AFTER B FROM A BY 1 UNTIL B &gt; 3.
     * </pre>
     *
     * <p>P を呼ぶ回数は 6 である。内側を先に戻すと、戻した先が古い A になるので
     * 8 回になる (NC201A PFM-TEST-F4-23、85 規格 VI-114 6.20.4 GR10(d)1)。
     */
    private void planVarying(Statement.Perform statement, Runnable once, List<Runnable> body) {
        List<Statement.Perform.Varying> levels = statement.varying();
        List<Runnable> set = new ArrayList<>();
        List<Runnable> step = new ArrayList<>();
        List<List<Runnable>> tests = new ArrayList<>();
        for (Statement.Perform.Varying level : levels) {
            tests.add(planStatements(level.debugTest()));
            Runnable initialize = planStore(level.target(),
                    planSourceDecimal(level.from(), statement.origin()), statement.origin());
            Runnable increment = planIncrement(level, statement.origin());
            if (initialize == null || increment == null) {
                return;
            }
            // その段で指した名前は<b>置き直すたび</b>に指し直したことになる (要件 FR-193)
            List<Runnable> watched = planStatements(level.debug());
            if (watched.isEmpty()) {
                set.add(initialize);
                step.add(increment);
            } else {
                set.add(() -> {
                    initialize.run();
                    watched.forEach(Runnable::run);
                });
                step.add(() -> {
                    increment.run();
                    watched.forEach(Runnable::run);
                });
            }
        }

        int depth = levels.size();
        // 本体の後で抜けるループは、抜けた先の文まで Java のループの中へ畳まれる。
        // 続けるかどうかを変数に置けば、do ... while に戻る
        int repeat = javaNames != null && statement.testAfter() ? local("repeat", "Z") : -1;
        body.add(() -> {
            set.forEach(Runnable::run);
            if (statement.testAfter()) {
                emitVaryingTestAfter(levels, set, step, tests, once, repeat);
            } else {
                emitVaryingTestBefore(levels, set, step, tests, once, depth);
            }
        });
    }

    /** 段の条件を見る。見るたびに、そこで指した名前を指し直したことになる (要件 FR-193)。 */
    private void emitVaryingTest(Statement.Perform.Varying level, List<Runnable> watched,
                                 Label exhausted) {
        watched.forEach(Runnable::run);
        emitCondition(level.until(), exhausted, true);
    }

    private void emitVaryingTestBefore(List<Statement.Perform.Varying> levels, List<Runnable> set,
                                       List<Runnable> step, List<List<Runnable>> tests,
                                       Runnable once, int depth) {
        Label end = new Label();
        Label[] test = new Label[depth];
        Label[] exhausted = new Label[depth];
        for (int k = 0; k < depth; k++) {
            test[k] = new Label();
            // いちばん外側が尽きたら文全体が終わる
            exhausted[k] = k == 0 ? end : new Label();
        }
        for (int k = 0; k < depth; k++) {
            run.visitLabel(test[k]);
            emitVaryingTest(levels.get(k), tests.get(k), exhausted[k]);
        }
        once.run();
        step.get(depth - 1).run();
        run.visitJumpInsn(Opcodes.GOTO, test[depth - 1]);
        for (int k = depth - 1; k >= 1; k--) {
            run.visitLabel(exhausted[k]);
            // <b>外側を進めてから</b>内側を初期値へ戻す。順序が答えを変える (NC201A)
            step.get(k - 1).run();
            set.get(k).run();
            run.visitJumpInsn(Opcodes.GOTO, test[k - 1]);
        }
        run.visitLabel(end);
    }

    private void emitVaryingTestAfter(List<Statement.Perform.Varying> levels, List<Runnable> set,
                                      List<Runnable> step, List<List<Runnable>> tests,
                                      Runnable once, int repeat) {
        Label top = new Label();
        Label decided = new Label();
        run.visitLabel(top);
        once.run();
        for (int k = levels.size() - 1; k >= 0; k--) {
            Label exhausted = new Label();
            emitVaryingTest(levels.get(k), tests.get(k), exhausted);
            step.get(k).run();
            // 進めた段より内側は、すべて初期値へ戻す。<b>進めたあとで</b>戻すので、
            // 内側の初期値を外側の変数で書いてあれば新しい値が入る (NC201A)
            for (int inner = k + 1; inner < levels.size(); inner++) {
                set.get(inner).run();
            }
            if (repeat < 0) {
                run.visitJumpInsn(Opcodes.GOTO, top);
            } else {
                run.visitInsn(Opcodes.ICONST_1);
                run.visitVarInsn(Opcodes.ISTORE, repeat);
                run.visitJumpInsn(Opcodes.GOTO, decided);
            }
            run.visitLabel(exhausted);
        }
        if (repeat >= 0) {
            run.visitInsn(Opcodes.ICONST_0);
            run.visitVarInsn(Opcodes.ISTORE, repeat);
            run.visitLabel(decided);
            run.visitVarInsn(Opcodes.ILOAD, repeat);
            run.visitJumpInsn(Opcodes.IFNE, top);
        }
    }

    /** {@code v = v + by} を組み立てる。 */
    private Runnable planIncrement(Statement.Perform.Varying level, Origin origin) {
        Runnable current = planSourceDecimal(new Operand.Reference(level.target()), origin);
        Runnable by = planSourceDecimal(level.by(), origin);
        if (current == null || by == null) {
            return null;
        }
        if (isFloating(level.target()) || isFloating(level.by())) {
            return planReceive(level.target(), () -> {
                current.run();
                by.run();
                emitFloatOperator('+');
            }, "NEAREST_AWAY_FROM_ZERO", origin);
        }
        return planStore(level.target(), () -> {
            current.run();
            by.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "add",
                    "(" + DECIMAL + DECIMAL + ")" + DECIMAL, false);
        }, origin);
    }

    /** 積んだ {@link Decimal} を数値項目へ切り捨てて書き込む命令。 */
    private Runnable planStore(DataReference target, Runnable value, Origin origin) {
        return planStore(target, value, "TRUNCATION", origin);
    }

    /** 受取項目が浮動小数点でも固定小数点でもよい格納。 */
    private Runnable planReceive(DataReference target, Runnable value, String rounding, Origin origin) {
        return isFloating(target) ? planStoreFloat(target, value, origin)
                : planStore(target, value, rounding, origin);
    }

    /** 積んだ 2 つの値を、長形式の浮動小数点で計算する命令。 */
    private void emitFloatOperator(char operator) {
        push(operator);
        run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "floatOperate",
                "(" + DECIMAL + DECIMAL + "I)" + DECIMAL, false);
    }

    private static boolean isFloating(Statement.Arithmetic statement) {
        return statement.operands().stream().anyMatch(ProgramGenerator::isFloating)
                || statement.targets().stream().anyMatch(target -> isFloating(target.reference()));
    }

    /** 積んだ {@link Decimal} を浮動小数点項目へ書き込む命令。 */
    private Runnable planStoreFloat(DataReference target, Runnable value, Origin origin) {
        Runnable offset = planAddress(target, origin);
        OptionalInt length = lengthOf(target, origin);
        if (value == null || offset == null || length.isEmpty()) {
            return null;
        }
        return () -> {
            value.run();
            offset.run();
            push(length.getAsInt());
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS,
                    zeusCompatibility ? "storeFloatNearest" : "storeFloat",
                    "(" + DECIMAL + "L" + STORAGE + ";II)V", false);
        };
    }

    private static boolean isFloating(DataReference reference) {
        Usage usage = reference.item().usage();
        return reference.item().isElementary() && usage != null && usage.isFloatingPoint();
    }

    private static boolean isFloating(Operand operand) {
        // 指数つきの定数と、浮動小数点を返す関数も浮動小数点の被演算子である
        return operand instanceof Operand.Reference reference && isFloating(reference.reference())
                || operand instanceof Operand.Literal literal
                        && literal.value() instanceof LiteralValue.Number number
                        && number.source().toUpperCase(java.util.Locale.ROOT).indexOf('E') >= 0
                || operand instanceof Operand.Function function
                        && function.returns().isNumeric() && function.intrinsic().isFloatingOperand();
    }

    private static boolean hasFloating(Expression expression) {
        return switch (expression) {
            case Expression.Value value -> isFloating(value.operand());
            case Expression.Negate negate -> hasFloating(negate.operand());
            case Expression.Binary binary -> hasFloating(binary.left()) || hasFloating(binary.right())
                    // 指数が整数でないべき乗は、浮動小数点で計算する
                    || binary.operator() == Expression.Operator.POWER && hasDecimals(binary.right());
        };
    }

    private static boolean hasDecimals(Expression expression) {
        return switch (expression) {
            case Expression.Value value -> value.operand() instanceof Operand.Literal literal
                    && literal.value() instanceof LiteralValue.Number number
                    && number.value().toBigDecimal().scale() > 0
                    || value.operand() instanceof Operand.Reference reference
                    && reference.reference().item().picture() != null
                    && reference.reference().item().picture().scale() > 0;
            case Expression.Negate negate -> hasDecimals(negate.operand());
            case Expression.Binary binary -> binary.operator() == Expression.Operator.DIVIDE
                    || hasDecimals(binary.left()) || hasDecimals(binary.right());
        };
    }

    /** 積んだ {@link Decimal} を数値項目へ書き込む命令。 */
    private Runnable planStore(DataReference target, Runnable value, String rounding,
                               Origin origin) {
        if (value == null) {
            return null;
        }
        Runnable offset = planAddress(target, origin);
        DataItem item = target.item();
        if (offset == null) {
            return null;
        }
        if (isFloating(target)) {
            return planStoreFloat(target, value, origin);
        }
        if (DataCategory.of(target) == DataCategory.NUMERIC_EDITED) {
            return planStoreEdited(item, value, offset, rounding);
        }
        String field = numericItemConstant(item, origin);
        if (field == null) {
            return null;
        }
        return () -> {
            value.run();
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, NUMERIC_ITEM);
            offset.run();
            loadRounding(rounding);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "store",
                    "(" + DECIMAL + NUMERIC_ITEM + "L" + STORAGE + ";I"
                            + Type.getDescriptor(CobolRounding.class) + ")V", false);
        };
    }

    /**
     * 積んだ {@link Decimal} を数字編集項目へ書き込む命令 (要件 FR-041)。
     *
     * <p>{@code GIVING} と {@code COMPUTE} の受取側は数字編集項目でもよい。書き込む道が
     * 転記と同じになるのは、<b>編集は転記の規則そのもの</b>だからである。違うのは丸めが
     * 効くことだけで、ランタイムが編集の前に丸める。
     */
    private Runnable planStoreEdited(DataItem item, Runnable value, Runnable offset,
                                     String rounding) {
        String picture = pictureConstant(item.picture());
        return () -> {
            value.run();
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, picture, PICTURE);
            offset.run();
            loadRounding(rounding);
            loadCodePage();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "storeEdited",
                    "(" + DECIMAL + PICTURE + "L" + STORAGE + ";I"
                            + Type.getDescriptor(CobolRounding.class) + CODE_PAGE + ")V", false);
        };
    }

    /**
     * 条件を評価し、{@code jumpWhenTrue} の向きに一致したら {@code target} へ飛ぶ。
     * 一致しなければ下へ抜ける。
     *
     * <p>真のときに飛ぶ形と偽のときに飛ぶ形の両方を持つのは、<b>{@code AND} と
     * {@code OR} の短絡</b>のためである。片方だけだと、どちらかで余計な分岐が要る。
     */
    private void emitCondition(Condition condition, Label target, boolean jumpWhenTrue) {
        if (condition instanceof Condition.Not not) {
            emitCondition(not.inner(), target, !jumpWhenTrue);
            return;
        }
        if (condition instanceof Condition.And and) {
            if (jumpWhenTrue) {
                // 左が偽なら全体も偽。飛ばずに下へ抜ける
                Label skip = new Label();
                emitCondition(and.left(), skip, false);
                emitCondition(and.right(), target, true);
                run.visitLabel(skip);
            } else {
                emitCondition(and.left(), target, false);
                emitCondition(and.right(), target, false);
            }
            return;
        }
        if (condition instanceof Condition.Or or) {
            if (jumpWhenTrue) {
                emitCondition(or.left(), target, true);
                emitCondition(or.right(), target, true);
            } else {
                // 左が真なら全体も真。飛ばずに下へ抜ける
                Label skip = new Label();
                emitCondition(or.left(), skip, true);
                emitCondition(or.right(), target, false);
                run.visitLabel(skip);
            }
            return;
        }
        if (condition instanceof Condition.ClassTest test) {
            emitClassTest(test, target, jumpWhenTrue);
            return;
        }
        if (condition instanceof Condition.SwitchTest test) {
            // 記憶域を見ない。実行の外から立てられたものを読むだけである
            run.visitVarInsn(Opcodes.ALOAD, 2);
            push(test.index());
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "switchState",
                    "(" + CONTEXT + "I)Z", false);
            run.visitJumpInsn(jumpWhenTrue == test.whenOn() ? Opcodes.IFNE : Opcodes.IFEQ, target);
            return;
        }
        emitRelation((Condition.Relation) condition, target, jumpWhenTrue);
    }

    /**
     * 級条件を組み立てる (要件 FR-046)。
     *
     * <p>{@code NUMERIC} の見方は<b>項目の書き方で変わる</b>。符号を持つ数値項目では
     * 符号の場所まで見るので、その項目として読めるかどうかで決める。英数字項目に
     * 符号は無いので、すべてのバイトが数字かどうかだけを見る。
     */
    private void emitClassTest(Condition.ClassTest test, Label target, boolean jumpWhenTrue) {
        Runnable bytes = planSourceBytes(new Operand.Reference(test.item()), test.origin(), 0);
        if (bytes == null) {
            return;
        }
        DataItem item = test.item().item();
        boolean signedNumeric = test.kind() == Condition.ClassTest.Kind.NUMERIC
                && item.picture() != null && item.picture().isNumeric();
        String shape = signedNumeric ? numericItemConstant(item, test.origin()) : null;
        if (signedNumeric && shape == null) {
            return;
        }
        byte[] allowed = test.allowed();
        Condition.ClassTest.Kind kind = test.kind();
        bytes.run();
        switch (kind) {
            case NUMERIC -> {
                if (signedNumeric) {
                    run.visitFieldInsn(Opcodes.GETSTATIC, internal, shape, NUMERIC_ITEM);
                    loadCodePage();
                    push(classSigns);
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, CLASS_TEST, "numeric",
                            "([B" + NUMERIC_ITEM + CODE_PAGE + "I)Z", false);
                } else if (item.picture() != null && item.picture().isExternalFloating()) {
                    loadCodePage();
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, CLASS_TEST,
                            item.picture().isNationalEdited()
                                    ? "externalFloatingNational" : "externalFloating",
                            "([B" + CODE_PAGE + ")Z", false);
                } else {
                    loadCodePage();
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, CLASS_TEST, "digits",
                            "([B" + CODE_PAGE + ")Z", false);
                }
            }
            case DEFINED -> {
                run.visitFieldInsn(Opcodes.GETSTATIC, internal, bytesConstant(allowed), "[B");
                run.visitMethodInsn(Opcodes.INVOKESTATIC, CLASS_TEST, "member", "([B[B)Z", false);
            }
            default -> {
                loadCodePage();
                push(switch (kind) {
                    case ALPHABETIC_LOWER -> 1;
                    case ALPHABETIC_UPPER -> 2;
                    default -> 0;
                });
                run.visitMethodInsn(Opcodes.INVOKESTATIC, CLASS_TEST, "alphabetic",
                        "([B" + CODE_PAGE + "I)Z", false);
            }
        }
        run.visitJumpInsn(jumpWhenTrue ? Opcodes.IFNE : Opcodes.IFEQ, target);
    }

    private void emitRelation(Condition.Relation relation, Label target, boolean jumpWhenTrue) {
        Runnable comparison = planComparison(relation);
        if (comparison == null) {
            return;
        }
        comparison.run();
        Condition.Comparison test =
                jumpWhenTrue ? relation.comparison() : relation.comparison().negate();
        run.visitJumpInsn(branchOpcode(test), target);
    }

    /**
     * 関係の<b>3 方向の比較</b>を {@code int} として積む命令。
     *
     * <p>負なら左が小さく、0 なら等しく、正なら左が大きい。{@code IF} は符号だけを見て
     * 分岐するが、{@code SEARCH ALL} の 2 分探索は<b>3 つの向きを区別する</b>ため
     * 値そのものを使う。
     */
    private Runnable planComparison(Condition.Relation relation) {
        Operand first = Condition.Relation.operandOf(relation.left());
        Operand second = Condition.Relation.operandOf(relation.right());
        if (!relation.numeric() && first instanceof Operand.Reference reference
                && reference.reference().item().isDynamic() && repeatedLiteral(second) != null) {
            return planDynamicPatternComparison(first, repeatedLiteral(second), false, relation.origin());
        }
        if (!relation.numeric() && second instanceof Operand.Reference reference
                && reference.reference().item().isDynamic() && repeatedLiteral(first) != null) {
            return planDynamicPatternComparison(second, repeatedLiteral(first), true, relation.origin());
        }
        if (isUtf8(first) || isUtf8(second)) {
            int widest = comparisonLength(relation);
            Runnable left = planUtf8Bytes(first, relation.origin(), widest);
            Runnable right = planUtf8Bytes(second, relation.origin(), widest);
            if (left == null || right == null) return null;
            return () -> {
                left.run();
                right.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, UTF8, "compare", "([B[B)I", false);
            };
        }
        if (first instanceof Operand.Address || second instanceof Operand.Address
                || dataPointer(first) || dataPointer(second)) {
            Runnable left = planDataPointer(first, relation.origin());
            Runnable right = planDataPointer(second, relation.origin());
            if (left == null || right == null) return null;
            return () -> {
                left.run();
                right.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer",
                        "compareUnsigned", "(II)I", false);
            };
        }
        Runnable left;
        Runnable right;
        if (!relation.numeric() && isNationalRelation(relation)) {
            return planNationalComparison(relation);
        }
        boolean floating = relation.numeric()
                && (hasFloating(relation.left()) || hasFloating(relation.right()));
        if (relation.numeric()) {
            boolean enclosing = floatingArithmetic;
            floatingArithmetic = floating;
            left = planComparisonSide(relation.left(), relation.origin());
            right = planComparisonSide(relation.right(), relation.origin());
            floatingArithmetic = enclosing;
        } else {
            // 英数字の比較に式は書けない。四則の相手は数値しかない。
            // 数字の被演算子は<b>同じ大きさの英数字項目へ移したものとして</b>比べる
            // ——符号は落ち、P は 0 として数える (85 規格 6.15.2)
            int length = comparisonLength(relation);
            left = planAlphanumericComparisonOperand(Condition.Relation.operandOf(relation.left()),
                    relation.origin(), length);
            right = planAlphanumericComparisonOperand(Condition.Relation.operandOf(relation.right()),
                    relation.origin(), length);
        }
        if (left == null || right == null) {
            return null;
        }
        return () -> {
            left.run();
            right.run();
            if (relation.numeric()) {
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, floating ? "compareFloat" : "compareNumeric",
                        "(" + DECIMAL + DECIMAL + ")I", false);
            } else {
                emitAlphanumericComparison();
            }
        };
    }

    private void emitAlphanumericComparison() {
        if (collating != null) loadCollating();
        loadCodePage();
        run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "compareAlphanumeric",
                "([B[B" + (collating == null ? "" : COLLATING) + CODE_PAGE + ")I", false);
    }

    private Runnable planDynamicPatternComparison(Operand value, LiteralValue literal,
                                                  boolean reverse, Origin origin) {
        Runnable bytes = planSourceBytes(value, origin, 0);
        if (bytes == null) return null;
        boolean utf8 = isUtf8(value);
        String pattern = bytesConstant(repeatedPattern(literal, utf8));
        return () -> {
            bytes.run();
            run.visitInsn(Opcodes.DUP);
            run.visitInsn(Opcodes.ARRAYLENGTH);
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, pattern, "[B");
            push(utf8 ? 1 : 0);
            push(isUtf8High(literal, utf8) ? 1 : 0);
            push(literal instanceof LiteralValue.Figure ? 1 : 0);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, DYNAMIC_FIELD, "comparisonPattern",
                    "(I[BZZZ)[B", false);
            if (reverse) run.visitInsn(Opcodes.SWAP);
            if (utf8) {
                run.visitMethodInsn(Opcodes.INVOKESTATIC, UTF8, "compare", "([B[B)I", false);
            } else {
                emitAlphanumericComparison();
            }
        };
    }

    private static boolean dataPointer(Operand operand) {
        return operand instanceof Operand.Reference reference && reference.reference().item().isPointer();
    }

    private Runnable planDataPointer(Operand operand, Origin origin) {
        if (operand instanceof Operand.Address address) {
            DataReference reference = address.reference();
            DataItem item = reference.item();
            if (item.section() == DataSection.LINKAGE && item.record() == item) {
                int index = parameterIndexOf(item);
                return () -> {
                    run.visitVarInsn(Opcodes.ALOAD, 2);
                    run.visitVarInsn(Opcodes.ALOAD, ARGUMENTS_LOCAL);
                    push(index);
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "linkageAddress",
                            "(" + CONTEXT + "[L" + DATA_VIEW + ";I)I", false);
                };
            }
            Runnable position = planAddress(reference, origin);
            if (position == null) return null;
            return () -> {
                run.visitVarInsn(Opcodes.ALOAD, 2);
                position.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "storageAddress",
                        "(" + CONTEXT + "L" + STORAGE + ";I)I", false);
            };
        }
        if (operand instanceof Operand.Reference reference && reference.reference().item().isPointer()) {
            Runnable position = planAddress(reference.reference(), origin);
            if (position == null) return null;
            return () -> {
                position.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "dataPointer",
                        "(L" + STORAGE + ";I)I", false);
            };
        }
        if (operand instanceof Operand.Literal literal
                && literal.value() instanceof LiteralValue.Figure figure
                && figure.constant() == LiteralValue.FigurativeConstant.NULL) {
            return () -> push(0);
        }
        report(origin, "data POINTER comparison requires a POINTER, ADDRESS OF, or NULL");
        return null;
    }

    /** 国字として見たときのバイト数。定数は綴りから、項目は長さから。 */
    static int nationalLength(Operand operand) {
        if (operand instanceof Operand.Literal literal
                && literal.value() instanceof LiteralValue.National national) {
            return national.bytes().length;
        }
        if (categoryOfArgument(operand) == DataCategory.NATIONAL) {
            return lengthOf(operand);
        }
        return 2 * alphanumericLength(operand);
    }

    /** どちらかの辺が国字か。国字があれば、もう一方も国字へ直して比べる。 */
    static boolean isNationalRelation(Condition.Relation relation) {
        Operand left = Condition.Relation.operandOf(relation.left());
        Operand right = Condition.Relation.operandOf(relation.right());
        return (left != null && categoryOfArgument(left) == DataCategory.NATIONAL)
                || (right != null && categoryOfArgument(right) == DataCategory.NATIONAL);
    }

    /**
     * 国字の比較。国字でない辺は国字へ直す。短いほうを国字の空白で埋め、符号単位の値で
     * 比べる。照合順序 ({@code PROGRAM COLLATING SEQUENCE}) は国字には効かない。
     */
    private Runnable planNationalComparison(Condition.Relation relation) {
        Operand leftOperand = Condition.Relation.operandOf(relation.left());
        Operand rightOperand = Condition.Relation.operandOf(relation.right());
        if (leftOperand == null || rightOperand == null) {
            report(relation.origin(), "a national item cannot be compared with an arithmetic"
                    + " expression");
            return null;
        }
        // 図形定数は相手の国字の長さ (バイト数) まで広げる
        int length = Math.max(2, Math.max(nationalLength(leftOperand),
                nationalLength(rightOperand)));
        Runnable left = planNationalBytes(leftOperand, relation.origin(), length);
        Runnable right = planNationalBytes(rightOperand, relation.origin(), length);
        if (left == null || right == null) {
            return null;
        }
        return () -> {
            left.run();
            right.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, NATIONAL, "compare", "([B[B)I", false);
        };
    }

    /**
     * 比べる片側を {@link Decimal} として積む命令。
     *
     * <p>被演算子 1 個なら今までどおり。式なら評価して積む。
     */
    private Runnable planComparisonSide(Expression side, Origin origin) {
        Operand operand = Condition.Relation.operandOf(side);
        return operand != null
                ? planSourceDecimal(operand, origin)
                : planExpression(side,
                        IntermediateDigits.of(side, List.of(), arithmeticDigits), origin);
    }

    /**
     * 図形定数を広げる長さ。相手の項目の長さに合わせる。
     *
     * <p>どちらも図形定数なら合わせる相手がいない。<b>1 文字とする</b>。長さ 0 にすると
     * 両辺が空のバイト列になり、{@code IF HIGH-VALUE = LOW-VALUE} が<b>常に真</b>に
     * なってしまう。図形定数は 1 文字を並べたものなので、1 文字どうしで比べる。
     */
    private static int comparisonLength(Condition.Relation relation) {
        int length = lengthOf(Condition.Relation.operandOf(relation.left()));
        if (length > 0) {
            return length;
        }
        length = lengthOf(Condition.Relation.operandOf(relation.right()));
        return length > 0 ? length : 1;
    }

    private static int lengthOf(Operand operand) {
        if (operand == null) {
            return 0;
        }
        if (operand instanceof Operand.Reference reference) {
            // 長さが実行時に決まる部分参照でも、項目全体を超えることはない。
            // 図形定数を広げる長さとしては、その上限で足りる
            return reference.reference().constantLength()
                    .orElse(reference.reference().item().length());
        }
        if (operand instanceof Operand.Function function) {
            return functionLength(function);
        }
        return 0;
    }

    /**
     * 組み込み関数が返すバイト列の長さ (要件 FR-070)。
     *
     * <p>翻訳時に決まっていなければならない。決まらなければ、転記も比較も長さが決まらない。
     *
     * @return 数値を返す関数なら {@code 0}
     */
    private static int functionLength(Operand.Function function) {
        int length = switch (function.returns()) {
            case ONE_CHARACTER -> 1;
            case TIMESTAMP -> Intrinsics.TIMESTAMP_LENGTH;
            case UUID_TEXT -> 36;
            case SAME_LENGTH -> alphanumericLength(argument(function, 0));
            case WIDEST -> widestArgument(function);
            case NATIONAL -> function.intrinsic().trims() || function.intrinsic() == Intrinsic.CONTENT_OF
                    || function.intrinsic() == Intrinsic.USUBSTR
                    ? nationalLength(argument(function, 0))
                    : 2 * alphanumericLength(argument(function, 0));
            case FROM_NATIONAL -> isUtf8(argument(function, 0))
                    ? lengthOf(argument(function, 0)) : lengthOf(argument(function, 0)) / 2;
            case INTEGER, NUMERIC -> 0;
        };
        length = switch (function.intrinsic()) {
            case HEX_OF -> 2 * length;
            case BIT_OF -> 8 * length;
            case HEX_TO_CHAR -> length / 2;
            case BIT_TO_CHAR -> length / 8;
            default -> length;
        };
        if (function.refMod() == null) {
            return length;
        }
        int width = function.returns() == Intrinsic.Result.NATIONAL ? 2 : 1;
        if (function.refMod().length() instanceof DataReference.Subscript.Constant count) {
            return Math.min(length, (int) Math.min(Integer.MAX_VALUE, (long) count.value() * width));
        }
        if (function.refMod().leftmost() instanceof DataReference.Subscript.Constant start) {
            return (int) Math.max(0, length - ((long) start.value() - 1) * width);
        }
        return length;
    }

    /** いちばん長い引数の長さ。{@code MAX} と {@code MIN} は引数そのものを返す。 */
    private static int widestArgument(Operand.Function function) {
        int widest = 0;
        for (int i = 0; i < function.arguments().size(); i++) {
            widest = Math.max(widest, alphanumericLength(argument(function, i)));
        }
        return widest;
    }

    /** バイト列として見たときの長さ。定数はその綴りの長さである。 */
    private static int alphanumericLength(Operand operand) {
        if (operand instanceof Operand.Literal literal
                && literal.value() instanceof LiteralValue.Text text) {
            return text.text().length();
        }
        return lengthOf(operand);
    }

    /** 文字を受け取る関数の引数。意味解析が式でないことを確かめてある。 */
    private static Operand argument(Operand.Function function, int index) {
        return ((Expression.Value) function.arguments().get(index)).operand();
    }

    // ---- 組み込み関数 ----

    /**
     * 組み込み関数の呼び出しを積む命令 (要件 FR-070)。バイト列を返すもの。
     */
    private Runnable planFunctionBytes(Operand.Function function) {
        Runnable value = planUnmodifiedFunctionBytes(function);
        DataReference.RefMod refMod = function.refMod();
        if (value == null || refMod == null) {
            return value;
        }
        Origin origin = function.origin();
        Runnable start = planSubscriptValue(refMod.leftmost(), origin);
        Runnable length = refMod.length() == null
                ? () -> push(-1) : planSubscriptValue(refMod.length(), origin);
        if (start == null || length == null) {
            return null;
        }
        return () -> {
            value.run();
            start.run();
            length.run();
            push(refMod.length() == null ? 1 : 0);
            push(function.returns() == Intrinsic.Result.NATIONAL ? 2 : 1);
            run.visitLdcInsn(function.intrinsic().spelling());
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "sliceFunctionResult",
                    "([BIIZILjava/lang/String;)[B", false);
        };
    }

    private Runnable planUnmodifiedFunctionBytes(Operand.Function function) {
        Origin origin = function.origin();
        return switch (function.intrinsic()) {
            case HEX_OF, BIT_OF, HEX_TO_CHAR, BIT_TO_CHAR -> {
                Runnable data = planAlphanumericArgument(function, 0);
                yield data == null ? null : () -> {
                    loadCodePage();
                    run.visitLdcInsn(function.intrinsic().spelling());
                    data.run();
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(ConversionFunctions.class),
                            "bytes", "(" + CODE_PAGE + "Ljava/lang/String;[B)[B", false);
                };
            }
            case FORMATTED_DATE, FORMATTED_TIME, FORMATTED_DATETIME, FORMATTED_CURRENT_DATE ->
                    planFormattedDateTime(function);
            case CONTENT_OF -> function.returns() == Intrinsic.Result.NATIONAL
                    ? planNationalBytes(argument(function, 0), origin, nationalLength(argument(function, 0)))
                    : planAlphanumericArgument(function, 0);
            case USUBSTR -> planUnicode(function, true);
            case UUID4 -> () -> {
                loadCodePage();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, "uuid4",
                        "(" + CODE_PAGE + ")[B", false);
            };
            case UPPER_CASE -> planLetterMap(function, "upperCase");
            case LOWER_CASE -> planLetterMap(function, "lowerCase");
            case REVERSE -> {
                Runnable value = planAlphanumericArgument(function, 0);
                yield value == null ? null : () -> {
                    value.run();
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, "reverse",
                            "([B)[B", false);
                };
            }
            case CURRENT_DATE -> () -> {
                run.visitVarInsn(Opcodes.ALOAD, 2);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "currentDate",
                        "(L" + Type.getInternalName(ProgramContext.class) + ";)[B", false);
            };
            // 翻訳した時刻は翻訳時に決まっている。実行時に読むものは何も無い
            case WHEN_COMPILED -> {
                String field = bytesConstant(Intrinsics.timestamp(compiledAt, CodePages.DEFAULT));
                yield () -> run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, "[B");
            }
            case MAX -> planTextFold(function, "maxText", "[B");
            case MIN -> planTextFold(function, "minText", "[B");
            case CHAR -> {
                Runnable ordinal = planNumericArgument(function, 0, origin);
                yield ordinal == null ? null : () -> {
                    ordinal.run();
                    loadCollating();
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, "charOf",
                            "(" + DECIMAL + COLLATING + ")[B", false);
                };
            }
            case NATIONAL_OF -> planNationalOf(function);
            case DISPLAY_OF -> planDisplayOf(function);
            case TRIM, TRIM_LEADING, TRIM_TRAILING -> {
                Operand trimmed = argument(function, 0);
                boolean national = categoryOfArgument(trimmed) == DataCategory.NATIONAL;
                Runnable value = national
                        ? planNationalBytes(trimmed, origin, nationalLength(trimmed))
                        : planAlphanumericArgument(function, 0);
                boolean leading = function.intrinsic() != Intrinsic.TRIM_TRAILING;
                boolean trailing = function.intrinsic() != Intrinsic.TRIM_LEADING;
                yield value == null ? null : () -> {
                    value.run();
                    push(leading ? 1 : 0);
                    push(trailing ? 1 : 0);
                    if (national) {
                        run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, "trimNational",
                                "([BZZ)[B", false);
                    } else {
                        loadCodePage();
                        run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, "trim",
                                "([BZZ" + CODE_PAGE + ")[B", false);
                    }
                };
            }
            default -> {
                report(origin, "FUNCTION " + function.intrinsic().spelling()
                        + " does not return an alphanumeric value");
                yield null;
            }
        };
    }

    /** 引数を文字として受け取る形かどうか。 */
    private static boolean takesText(Operand.Function function) {
        return function.returns() == Intrinsic.Result.WIDEST
                || (function.intrinsic().takes() == Intrinsic.Argument.EITHER
                        && function.returns() == Intrinsic.Result.INTEGER
                        && !allNumericArguments(function));
    }

    /** 引数がぜんぶ数値として読めるか。 */
    private static boolean allNumericArguments(Operand.Function function) {
        for (int i = 0; i < function.arguments().size(); i++) {
            if (!(function.arguments().get(i) instanceof Expression.Value value)) {
                return true;
            }
            Operand operand = value.operand();
            if (operand instanceof Operand.Reference reference
                    && !DataCategory.of(reference.reference()).isNumeric()) {
                return false;
            }
            if (operand instanceof Operand.Literal literal
                    && literal.value() instanceof LiteralValue.Text) {
                return false;
            }
        }
        return true;
    }

    /**
     * 引数を<b>バイト列の配列</b>にして渡す関数 (要件 FR-070)。
     *
     * <p>{@code MAX} と {@code MIN} は引数が英数字なら照合順序で比べる。したがって
     * 並びを一緒に渡す。
     */
    private Runnable planTextFold(Operand.Function function, String method, String returns) {
        List<Runnable> values = new ArrayList<>();
        for (int i = 0; i < function.arguments().size(); i++) {
            Runnable value = planAlphanumericArgument(function, i);
            if (value == null) {
                return null;
            }
            values.add(value);
        }
        return () -> {
            push(values.size());
            run.visitTypeInsn(Opcodes.ANEWARRAY, "[B");
            for (int i = 0; i < values.size(); i++) {
                run.visitInsn(Opcodes.DUP);
                push(i);
                values.get(i).run();
                run.visitInsn(Opcodes.AASTORE);
            }
            loadCollating();
            loadCodePage();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, method,
                    "([[B" + COLLATING + CODE_PAGE + ")" + returns, false);
        };
    }

    private Runnable planLetterMap(Operand.Function function, String method) {
        Runnable value = planAlphanumericArgument(function, 0);
        if (value == null) {
            return null;
        }
        return () -> {
            value.run();
            loadCodePage();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, method,
                    "([B" + CODE_PAGE + ")[B", false);
        };
    }

    /** 組み込み関数の呼び出しを積む命令。{@link Decimal} を返すもの。 */
    private Runnable planFormattedDateTime(Operand.Function function) {
        Runnable format = planAlphanumericArgument(function, 0);
        Runnable first = function.arguments().size() > 1
                ? planNumericArgument(function, 1, function.origin()) : () -> run.visitInsn(Opcodes.ACONST_NULL);
        Runnable second = function.arguments().size() > 2
                ? planNumericArgument(function, 2, function.origin()) : () -> run.visitInsn(Opcodes.ACONST_NULL);
        if (format == null || first == null || second == null) return null;
        return () -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            loadCodePage();
            run.visitLdcInsn(function.intrinsic().spelling());
            format.run();
            first.run();
            second.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(FormattedDateTime.class),
                    "format", "(" + CONTEXT + CODE_PAGE + "Ljava/lang/String;[B" + DECIMAL + DECIMAL + ")[B",
                    false);
        };
    }

    private Runnable planFunctionDecimal(Operand.Function function) {
        Origin origin = function.origin();
        return switch (function.intrinsic()) {
            case CONTENT_OF -> planSourceDecimal(argument(function, 0), origin);
            case ULENGTH, UPOS, UWIDTH, USUPPLEMENTARY, UVALID -> planUnicode(function, false);
            // 長さは翻訳時に決まる。実行時に数えるものは何も無い
            case LENGTH -> planConstantLength(function, origin);
            case MAX -> planFold(function, "max", origin);
            case MIN -> planFold(function, "min", origin);
            case SUM -> planFold(function, "sum", origin);
            case ORD_MAX -> takesText(function)
                    ? planTextFold(function, "ordMaxText", DECIMAL)
                    : planFold(function, "ordMax", origin);
            case ORD_MIN -> takesText(function)
                    ? planTextFold(function, "ordMinText", DECIMAL)
                    : planFold(function, "ordMin", origin);
            case RANGE -> planFold(function, "range", origin);
            case MEDIAN -> planFold(function, "median", origin);
            case MIDRANGE -> planFold(function, "midrange", origin);
            case INTEGER_OF_DATE -> planDateConversion(function,
                    zeusCompatibility ? "integerOfDateZeus" : "integerOfDate");
            case INTEGER_OF_DAY -> planDateConversion(function, "integerOfDay");
            case DATE_OF_INTEGER -> planDateConversion(function, "dateOfInteger");
            case DAY_OF_INTEGER -> planDateConversion(function, "dayOfInteger");
            case INTEGER -> planUnary(function, "integer", origin);
            case INTEGER_PART -> planUnary(function, "integerPart", origin);
            case FACTORIAL -> planUnary(function, "factorial", origin);
            case MOD -> planBinary(function, "mod", origin);
            case REM -> planBinary(function, "rem", origin);
            case ANNUITY -> planBinary(function, "annuity", origin);
            case MEAN -> planFold(function, "mean", origin);
            case VARIANCE -> planFold(function, "variance", origin);
            case STANDARD_DEVIATION -> planFold(function, "standardDeviation", origin);
            case PRESENT_VALUE -> planFold(function, "presentValue", origin);
            case SQRT -> planUnary(function, "sqrt", origin);
            case LOG -> planUnary(function, "log", origin);
            case LOG10 -> planUnary(function, "log10", origin);
            case EXP -> planUnary(function, "exp", origin);
            case EXP10 -> planUnary(function, "exp10", origin);
            case SIGN -> planUnary(function, "sign", origin);
            case SECONDS_PAST_MIDNIGHT -> () -> {
                run.visitVarInsn(Opcodes.ALOAD, 2);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "secondsPastMidnight",
                        "(" + CONTEXT + ")" + DECIMAL, false);
            };
            case E, PI -> {
                String value = function.intrinsic() == Intrinsic.E
                        ? "2.718281828459045235360287471352662"
                        : "3.141592653589793238462643383279503";
                String field = decimalConstant(Decimal.parse(value));
                yield () -> run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, DECIMAL);
            }
            case TEST_DATE_YYYYMMDD, TEST_DAY_YYYYDDD -> {
                Runnable date = planNumericArgument(function, 0, origin);
                yield date == null ? null : () -> {
                    date.run();
                    push(function.intrinsic() == Intrinsic.TEST_DAY_YYYYDDD ? 1 : 0);
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(ConversionFunctions.class),
                            "testDate", "(" + DECIMAL + "Z)" + DECIMAL, false);
                };
            }
            case NUMVAL_F, TEST_NUMVAL_F -> {
                Runnable input = planAlphanumericArgument(function, 0);
                yield input == null ? null : () -> {
                    run.visitVarInsn(Opcodes.ALOAD, 2);
                    loadCodePage();
                    input.run();
                    push(decimalPoint == ',' ? 1 : 0);
                    push(function.intrinsic() == Intrinsic.TEST_NUMVAL_F ? 1 : 0);
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(ConversionFunctions.class),
                            "numvalF", "(" + CONTEXT + CODE_PAGE + "[BZZ)" + DECIMAL, false);
                };
            }
            case COMBINED_DATETIME -> {
                Runnable date = planNumericArgument(function, 0, origin);
                Runnable time = planNumericArgument(function, 1, origin);
                yield date == null || time == null ? null : () -> {
                    date.run();
                    time.run();
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(ConversionFunctions.class),
                            "combinedDateTime", "(" + DECIMAL + DECIMAL + ")" + DECIMAL, false);
                };
            }
            case TEST_FORMATTED_DATETIME, INTEGER_OF_FORMATTED_DATE, SECONDS_FROM_FORMATTED_TIME -> {
                Runnable format = planAlphanumericArgument(function, 0);
                Runnable input = planAlphanumericArgument(function, 1);
                yield format == null || input == null ? null : () -> {
                    loadCodePage();
                    run.visitLdcInsn(function.intrinsic().spelling());
                    format.run();
                    input.run();
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(FormattedDateTime.class),
                            "parse", "(" + CODE_PAGE + "Ljava/lang/String;[B[B)" + DECIMAL, false);
                };
            }
            case SIN -> planUnary(function, "sin", origin);
            case COS -> planUnary(function, "cos", origin);
            case TAN -> planUnary(function, "tan", origin);
            case ASIN -> planUnary(function, "asin", origin);
            case ACOS -> planUnary(function, "acos", origin);
            case ATAN -> planUnary(function, "atan", origin);
            case RANDOM -> planRandom(function, origin);
            case ORD -> planOrd(function);
            // DECIMAL-POINT IS COMMA なら、引数の綴りでも小数点はコンマである
            case NUMVAL -> planNumval(function);
            case NUMVAL_C -> planNumvalC(function);
            case ABS -> planUnary(function, "abs", origin);
            case TEST_NUMVAL, TEST_NUMVAL_C -> planTestNumval(function);
            case BYTE_LENGTH -> {
                Operand measured = argument(function, 0);
                if (measured instanceof Operand.Reference reference && reference.reference().item().isDynamic()) {
                    yield planDynamicLength(reference.reference(), origin);
                }
                int bytes = categoryOfArgument(measured) == DataCategory.NATIONAL
                        ? nationalLength(measured) : alphanumericLength(measured);
                String field = decimalConstant(Decimal.of(bytes, 0));
                yield () -> run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, DECIMAL);
            }
            case YEAR_TO_YYYY -> planWindowed(function, "yearToYyyy", origin);
            case DATE_TO_YYYYMMDD -> planWindowed(function, "dateToYyyymmdd", origin);
            case DAY_TO_YYYYDDD -> planWindowed(function, "dayToYyyyddd", origin);
            default -> {
                report(origin, "FUNCTION " + function.intrinsic().spelling()
                        + " does not return a numeric value");
                yield null;
            }
        };
    }

    /**
     * {@code FUNCTION LENGTH}。
     *
     * <p>項目の文字位置の数は<b>データ部を読んだ時点で決まっている</b>。実行時に数えると、
     * 数えるための命令を出すことになるうえ、答えは同じである。
     */
    private Runnable planConstantLength(Operand.Function function, Origin origin) {
        Operand operand = argument(function, 0);
        if (operand instanceof Operand.Reference reference && reference.reference().item().isDynamic()
                && !isUtf8(operand)) {
            return planDynamicLength(reference.reference(), origin);
        }
        if (isUtf8(operand)) {
            if (operand instanceof Operand.Reference reference && reference.reference().refMod() == null
                    && !reference.reference().item().isDynamic()
                    && reference.reference().item().utf8CharacterLimit() != 0) {
                String field = decimalConstant(Decimal.of(reference.reference().item().utf8CharacterLimit(), 0));
                return () -> run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, DECIMAL);
            }
            Runnable bytes = planSourceBytes(operand, origin, 0);
            return bytes == null ? null : () -> {
                bytes.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, UTF8, "length", "([B)" + DECIMAL, false);
            };
        }
        if (operand instanceof Operand.Function inner
                && inner.returns() == Intrinsic.Result.NATIONAL) {
            // NATIONAL-OF の文字数は実行時に決まる (混在コードページでは SO / SI が消える)
            Runnable bytes = planFunctionBytes(inner);
            return bytes == null ? null : () -> {
                bytes.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, NATIONAL, "characters",
                        "([B)" + DECIMAL, false);
            };
        }
        if (operand instanceof Operand.Reference measured
                && measured.reference().refMod() == null
                && measured.reference().subscripts().isEmpty()
                && hasDependingTable(measured.reference().item())) {
            // OCCURS DEPENDING ON の表を含む項目。長さは<b>いま何個あるか</b>で決まる
            // (Enterprise COBOL 言語解説書の LENGTH: 実行時の現在の長さを返す)。
            // 以前はいちばん大きい形の長さを定数で返していた (ZCVS の ZD105A)
            Runnable length = planSendingLength(measured.reference(), origin);
            return length == null ? null : () -> {
                length.run();
                run.visitInsn(Opcodes.I2L);
                run.visitInsn(Opcodes.ICONST_0);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(Decimal.class),
                        "of", "(JI)" + DECIMAL, false);
            };
        }
        if (operand instanceof Operand.Function inner
                && (inner.intrinsic().trims() || inner.refMod() != null
                        || inner.intrinsic() == Intrinsic.USUBSTR)) {
            // 削ったあとの長さは実行時にしか決まらない
            Runnable bytes = planFunctionBytes(inner);
            boolean national = categoryOfArgument(argument(inner, 0)) == DataCategory.NATIONAL;
            return bytes == null ? null : () -> {
                bytes.run();
                push(national ? 2 : 1);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, "countOf",
                        "([BI)" + DECIMAL, false);
            };
        }
        // 国字の長さは文字 (2 バイト) で数える
        int length = categoryOfArgument(operand) == DataCategory.NATIONAL
                ? nationalLength(operand) / 2
                : alphanumericLength(operand);
        if (length <= 0) {
            report(origin, "FUNCTION LENGTH requires an item whose length is known"
                    + " at compile time");
            return null;
        }
        String field = decimalConstant(Decimal.of(length, 0));
        return () -> run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, DECIMAL);
    }

    /** 引数をいくつでも取る関数。{@link Decimal} の配列にして渡す。 */
    private Runnable planFold(Operand.Function function, String method, Origin origin) {
        List<Runnable> values = new ArrayList<>();
        for (int i = 0; i < function.arguments().size(); i++) {
            Runnable value = planNumericArgument(function, i, origin);
            if (value == null) {
                return null;
            }
            values.add(value);
        }
        return () -> {
            push(values.size());
            run.visitTypeInsn(Opcodes.ANEWARRAY, Type.getInternalName(Decimal.class));
            for (int i = 0; i < values.size(); i++) {
                run.visitInsn(Opcodes.DUP);
                push(i);
                values.get(i).run();
                run.visitInsn(Opcodes.AASTORE);
            }
            run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, method,
                    "([" + DECIMAL + ")" + DECIMAL, false);
        };
    }

    private Runnable planDateConversion(Operand.Function function, String method) {
        Runnable value = planNumericArgument(function, 0, function.origin());
        return value == null ? null : () -> {
            value.run();
            push(lilianDates ? 1 : 0);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, method,
                    "(" + DECIMAL + "Z)" + DECIMAL, false);
        };
    }

    private Runnable planUnary(Operand.Function function, String method, Origin origin) {
        Runnable value = planNumericArgument(function, 0, origin);
        if (value == null) {
            return null;
        }
        return () -> {
            value.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, method,
                    "(" + DECIMAL + ")" + DECIMAL, false);
        };
    }

    private Runnable planBinary(Operand.Function function, String method, Origin origin) {
        Runnable left = planNumericArgument(function, 0, origin);
        Runnable right = planNumericArgument(function, 1, origin);
        if (left == null || right == null) {
            return null;
        }
        return () -> {
            left.run();
            right.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, method,
                    "(" + DECIMAL + DECIMAL + ")" + DECIMAL, false);
        };
    }

    /**
     * {@code TEST-NUMVAL} / {@code TEST-NUMVAL-C}。小数点の文字は
     * {@code DECIMAL-POINT IS COMMA} に従う。
     */
    private Runnable planTestNumval(Operand.Function function) {
        Operand tested = argument(function, 0);
        boolean national = categoryOfArgument(tested) == DataCategory.NATIONAL;
        Runnable value = national
                ? planNationalBytes(tested, function.origin(), nationalLength(tested))
                : planAlphanumericArgument(function, 0);
        boolean currencyForm = function.intrinsic() == Intrinsic.TEST_NUMVAL_C;
        Runnable currency = function.arguments().size() > 1
                ? planAlphanumericArgument(function, 1)
                : () -> run.visitFieldInsn(Opcodes.GETSTATIC, internal,
                        bytesConstant(new byte[0]), "[B");
        if (value == null || currency == null) {
            return null;
        }
        boolean comma = decimalPoint == ',';
        return () -> {
            value.run();
            if (national) {
                // 国字は 1 文字 2 byte。文字の列に直してから調べれば、位置は文字で数えられる
                run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, "nationalText",
                        "([B)Ljava/lang/String;", false);
            } else {
                loadCodePage();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, "text",
                        "([B" + CODE_PAGE + ")Ljava/lang/String;", false);
            }
            currency.run();
            loadCodePage();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, "text",
                    "([B" + CODE_PAGE + ")Ljava/lang/String;", false);
            push(currencyForm ? 1 : 0);
            push(comma ? 1 : 0);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, "testNumval",
                    "(Ljava/lang/String;Ljava/lang/String;ZZ)" + DECIMAL, false);
        };
    }

    /** 2 桁の年を窓で 4 桁にする関数。今年を知っているのは実行時の時計である。 */
    private Runnable planWindowed(Operand.Function function, String method, Origin origin) {
        Runnable value = planNumericArgument(function, 0, origin);
        Runnable window = function.arguments().size() > 1
                ? planNumericArgument(function, 1, origin)
                : () -> run.visitFieldInsn(Opcodes.GETSTATIC, internal,
                        decimalConstant(Decimal.of(50, 0)), DECIMAL);
        if (value == null || window == null) {
            return null;
        }
        return () -> {
            value.run();
            window.run();
            run.visitVarInsn(Opcodes.ALOAD, 2);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "currentYear",
                    "(L" + Type.getInternalName(ProgramContext.class) + ";)I", false);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, method,
                    "(" + DECIMAL + DECIMAL + "I)" + DECIMAL, false);
        };
    }

    /** バイト列を読んで数値を返す関数。 */
    private Runnable planNumval(Operand.Function function) {
        Operand read = argument(function, 0);
        boolean national = categoryOfArgument(read) == DataCategory.NATIONAL;
        Runnable value = national
                ? planNationalBytes(read, function.origin(), nationalLength(read))
                : planAlphanumericArgument(function, 0);
        if (value == null) {
            return null;
        }
        return () -> {
            value.run();
            if (national) {
                // 国字の引数は、読む前にプログラムの文字へ直す。数字と符号はどの
                // コードページにもあるので、直して失うものは無い
                loadCodePage();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, "fromNational",
                        "([B" + CODE_PAGE + ")[B", false);
            }
            loadCodePage();
            run.visitVarInsn(Opcodes.ALOAD, 2);
            push(decimalPoint == ',' ? 1 : 0);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "checkedNumval",
                    "([B" + CODE_PAGE + Type.getDescriptor(ProgramContext.class) + "Z)" + DECIMAL, false);
        };
    }

    /** {@code FUNCTION ORD}。答えは<b>照合順序の何番目か</b>である。 */
    private Runnable planOrd(Operand.Function function) {
        Runnable value = planAlphanumericArgument(function, 0);
        if (value == null) {
            return null;
        }
        return () -> {
            value.run();
            loadCollating();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, "ord",
                    "([B" + COLLATING + ")" + DECIMAL, false);
        };
    }

    /** {@code FUNCTION NUMVAL-C}。第 2 引数の通貨記号は省ける。 */
    private Runnable planNumvalC(Operand.Function function) {
        Runnable value = planAlphanumericArgument(function, 0);
        Runnable currency = function.arguments().size() > 1
                ? planAlphanumericArgument(function, 1)
                : () -> run.visitFieldInsn(Opcodes.GETSTATIC, internal,
                        bytesConstant(new byte[0]), "[B");
        if (value == null || currency == null) {
            return null;
        }
        return () -> {
            value.run();
            currency.run();
            loadCodePage();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS,
                    decimalPoint == ',' ? "numvalCComma" : "numvalC",
                    "([B[B" + CODE_PAGE + ")" + DECIMAL, false);
        };
    }

    /**
     * {@code FUNCTION RANDOM} (要件 FR-070)。
     *
     * <p>引数を書けば種になる。書かなければ<b>前の続き</b>を返すので、並びを持っている
     * {@link ProgramContext} を渡す。
     */
    private Runnable planRandom(Operand.Function function, Origin origin) {
        String method = zeusCompatibility ? "zeusRandom" : "random";
        if (function.arguments().isEmpty()) {
            return () -> {
                run.visitVarInsn(Opcodes.ALOAD, 2);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, method,
                        "(L" + Type.getInternalName(ProgramContext.class) + ";)" + DECIMAL,
                        false);
            };
        }
        Runnable seed = planNumericArgument(function, 0, origin);
        if (seed == null) {
            return null;
        }
        return () -> {
            seed.run();
            run.visitVarInsn(Opcodes.ALOAD, 2);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, method,
                    "(" + DECIMAL + "L" + Type.getInternalName(ProgramContext.class) + ";)"
                            + DECIMAL, false);
        };
    }

    /**
     * いま組み立てている算術文の中間結果の桁数。算術文の外では {@code null}。
     *
     * <p>規格の {@code dmax} は<b>文全体</b>から決まる。組み込み関数の引数も文の一部で
     * あって、その中の除算をどこで打ち切るかは受取項目の小数桁に依る。
     *
     * <pre>
     * 01 WS-NUM PIC S9(5)V9(7).
     * COMPUTE WS-NUM = FUNCTION SQRT(8 / 2.1).
     * </pre>
     *
     * <p>引数だけを見て {@code dmax} を決めると、被除数 {@code 8} の小数桁は 0 なので
     * {@code 8 / 2.1} は 3 になり、平方根は 1.732 になる。受取項目の 7 桁を見れば
     * 3.8095238 となり、1.9518 が出る。IF136A の F-SQRT-16 がそこだけを確かめている。
     */
    private IntermediateDigits statementDigits;

    /** 数値の引数。式を書いてもよい。 */
    private Runnable planNumericArgument(Operand.Function function, int index, Origin origin) {
        Expression argument = function.arguments().get(index);
        IntermediateDigits digits = statementDigits != null
                ? statementDigits
                : IntermediateDigits.of(argument, List.of(), arithmeticDigits);
        return planExpression(argument, digits, origin);
    }

    /** 文字の引数。式は書けないことを意味解析が確かめてある。 */
    /**
     * {@code FUNCTION NATIONAL-OF}。英数字をコードページ (または第 2 引数の CCSID) の文字として
     * 読み、国字にする。
     */
    /** DBCS の項目を国字 (UTF-16) にして積む。字は実行時のコードページで読む。 */
    private Runnable planDbcsAsNational(Operand source, Origin origin) {
        Runnable bytes = planSourceBytes(source, origin, 0);
        if (bytes == null) {
            return null;
        }
        return () -> {
            bytes.run();
            loadCodePage();
            run.visitMethodInsn(Opcodes.INVOKESTATIC,
                    Type.getInternalName(dev.cobolonjava.runtime.data.Dbcs.class), "toNational",
                    "([B" + CODE_PAGE + ")[B", false);
        };
    }

    private Runnable planNationalOf(Operand.Function function) {
        Operand operand = argument(function, 0);
        if (isUtf8(operand) && function.arguments().size() == 1) {
            return planNationalBytes(operand, function.origin(), lengthOf(operand));
        }
        if (categoryOfArgument(operand) == DataCategory.NATIONAL) {
            report(function.origin(), "the argument of FUNCTION NATIONAL-OF must not be national");
            return null;
        }
        if (categoryOfArgument(operand) == DataCategory.DBCS && function.arguments().size() == 1) {
            // DBCS の項目は SO / SI を持たないので、囲んでから字に直す
            return planDbcsAsNational(operand, function.origin());
        }
        Runnable bytes = planAlphanumericArgument(function, 0);
        Integer ccsid = ccsidArgument(function);
        Runnable item = ccsid != null && ccsid == -2
                ? planNumericArgument(function, 1, function.origin()) : null;
        if (bytes == null || ccsid == null || (ccsid == -2 && item == null)) {
            return null;
        }
        return () -> {
            bytes.run();
            if (ccsid == -2) {
                item.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, NATIONAL, "fromCcsid",
                        "([B" + DECIMAL + ")[B", false);
            } else if (ccsid < 0) {
                loadCodePage();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, NATIONAL, "fromAlphanumeric",
                        "([B" + CODE_PAGE + ")[B", false);
            } else {
                push(ccsid);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, NATIONAL, "fromCcsid", "([BI)[B", false);
            }
        };
    }

    /** {@code FUNCTION DISPLAY-OF}。国字を、コードページ (または第 2 引数の CCSID) の英数字にする。 */
    private Runnable planDisplayOf(Operand.Function function) {
        Operand operand = argument(function, 0);
        if (isUtf8(operand) && function.arguments().size() == 1) {
            return planUtf8AsDisplay(operand, function.origin());
        }
        if (categoryOfArgument(operand) != DataCategory.NATIONAL) {
            report(function.origin(), "the argument of FUNCTION DISPLAY-OF must be national");
            return null;
        }
        Runnable bytes = planNationalBytes(operand, function.origin(), lengthOf(operand));
        Integer ccsid = ccsidArgument(function);
        Runnable item = ccsid != null && ccsid == -2
                ? planNumericArgument(function, 1, function.origin()) : null;
        if (bytes == null || ccsid == null || (ccsid == -2 && item == null)) {
            return null;
        }
        return () -> {
            bytes.run();
            if (ccsid == -2) {
                item.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, NATIONAL, "toCcsid",
                        "([B" + DECIMAL + ")[B", false);
            } else if (ccsid < 0) {
                loadCodePage();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, NATIONAL, "toAlphanumeric",
                        "([B" + CODE_PAGE + ")[B", false);
            } else {
                push(ccsid);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, NATIONAL, "toCcsid", "([BI)[B", false);
            }
        };
    }

    /**
     * 第 2 引数の CCSID。書かれていなければ -1 (プログラムのコードページ)、項目で書かれていれば
     * -2 (実行時に読む)。
     *
     * <p>定数なら、持っていない CCSID (1390 / 1399 など、P-002) を翻訳時に断る。項目なら
     * 実行時に断る。
     */
    private Integer ccsidArgument(Operand.Function function) {
        if (function.arguments().size() < 2) {
            return -1;
        }
        Operand operand = argument(function, 1);
        if (!(operand instanceof Operand.Literal literal)) {
            return -2;
        }
        if (!(literal.value() instanceof LiteralValue.Number number)
                || number.value().scale() > 0) {
            report(function.origin(), "the CCSID of FUNCTION " + function.intrinsic().spelling()
                    + " must be an integer");
            return null;
        }
        int ccsid = number.value().toBigDecimal().intValue();
        try {
            dev.cobolonjava.runtime.data.National.charsetOf(ccsid);
        } catch (java.nio.charset.UnsupportedCharsetException failure) {
            report(function.origin(), failure.getMessage());
            return null;
        }
        return ccsid;
    }

    static DataCategory categoryOfArgument(Operand operand) {
        if (operand instanceof Operand.Reference reference) {
            return DataCategory.of(reference.reference());
        }
        if (operand instanceof Operand.Literal literal) {
            return DataCategory.of(literal.value(), false);
        }
        return ((Operand.Function) operand).returns() == Intrinsic.Result.NATIONAL
                ? DataCategory.NATIONAL : DataCategory.ALPHANUMERIC;
    }

    private Runnable planAlphanumericArgument(Operand.Function function, int index) {
        Operand operand = argument(function, index);
        return planSourceBytes(operand, function.origin(), alphanumericLength(operand));
    }

    private Runnable planUnicode(Operand.Function function, boolean substring) {
        Origin origin = function.origin();
        Operand input = argument(function, 0);
        boolean national = categoryOfArgument(input) == DataCategory.NATIONAL;
        Runnable bytes = national ? planNationalBytes(input, origin, nationalLength(input))
                : planAlphanumericArgument(function, 0);
        Runnable position = function.arguments().size() > 1
                ? planNumericArgument(function, 1, origin) : null;
        Runnable count = substring ? planNumericArgument(function, 2, origin) : null;
        if (bytes == null || (function.arguments().size() > 1 && position == null)
                || (substring && count == null)) {
            return null;
        }
        String runtime = Type.getInternalName(
                dev.cobolonjava.runtime.function.UnicodeFunctions.class);
        return () -> {
            bytes.run();
            push(national ? 1 : 0);
            if (position == null) {
                push(0);
            } else {
                position.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "toInt", "(" + DECIMAL + ")I", false);
            }
            if (substring) {
                count.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "toInt", "(" + DECIMAL + ")I", false);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, runtime, "substring", "([BZII)[B", false);
            } else {
                run.visitLdcInsn(function.intrinsic().spelling());
                run.visitMethodInsn(Opcodes.INVOKESTATIC, runtime, "measure",
                        "([BZILjava/lang/String;)" + DECIMAL, false);
            }
        };
    }

    private static int branchOpcode(Condition.Comparison comparison) {
        return switch (comparison) {
            case EQUAL -> Opcodes.IFEQ;
            case NOT_EQUAL -> Opcodes.IFNE;
            case LESS -> Opcodes.IFLT;
            case LESS_OR_EQUAL -> Opcodes.IFLE;
            case GREATER -> Opcodes.IFGT;
            case GREATER_OR_EQUAL -> Opcodes.IFGE;
        };
    }

    /**
     * {@code run} は段落全体を 1 つの範囲として実行する。
     *
     * <p>素直に流れる実行も {@code PERFORM} も、同じ「範囲を実行する」機構で書ける。
     * 違いは範囲の終わりがどこかだけである。
     */
    /**
     * 実行の入口。
     *
     * <p>始まるのは<b>宣言部分のうしろから</b>である (要件 FR-105)。宣言節は入出力で異常が
     * 起きたときにだけ呼ばれるものであり、通常の流れで通ってはならない。
     */
    private void emitRun(int from, int paragraphCount) {
        run = writer.visitMethod(Opcodes.ACC_PUBLIC, "run", RUN_DESCRIPTOR, null, null);
        nameParameters(run, "storage", "context", "arguments");
        run.visitCode();
        List<DataItem> unlisted = unlistedLinkageRecords();
        if (!unlisted.isEmpty() || !parameters.isEmpty()) {
            // SET ADDRESS OF が枠を書き換えるので、呼ぶ側の配列を写してから持ち回る (設計 85 §6、暫定判断 P-150)
            run.visitVarInsn(Opcodes.ALOAD, ARGUMENTS_LOCAL);
            push(parameters.size() + unlisted.size());
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "linkageSlots",
                    "([L" + DATA_VIEW + ";I)[L" + DATA_VIEW + ";", false);
            run.visitVarInsn(Opcodes.ASTORE, ARGUMENTS_LOCAL);
        }
        emitLocalStorage(run, ARGUMENTS_LOCAL);
        if (paragraphCount > from) {
            // いちばん最初に入る手続きの DEBUG-CONTENTS である (要件 FR-193)
            emitDebugReason("START PROGRAM");
            emitPerformRange(from, paragraphCount - 1);
        }
        run.visitInsn(Opcodes.RETURN);
        run.visitMaxs(0, 0);
        run.visitEnd();
    }

    /**
     * 副入口から入る口 ({@code ENTRY '名前' USING ...})。
     *
     * <p>副入口は自分の {@code USING} を持つ。渡された引数を、その項目の枠へ並べ替えてから
     * 入口の段落へ入る。作業場所は主入口と同じものである——ホストでも、どの入口から
     * 入っても同じ WORKING-STORAGE を見る。
     *
     * <p>ホストでは連絡節の番地は前の呼び出しのものが残るが、ここでは<b>呼び出しごとに
     * 置き直す</b>。この入口の USING に無い項目を読めば S0C4 で終わる。
     */
    private void emitRunEntry(List<ProcedureBuilder.Entry> entries, int paragraphCount) {
        if (entries.isEmpty()) {
            return;
        }
        run = writer.visitMethod(Opcodes.ACC_PUBLIC, "runEntry",
                "(" + FRAME + "Ljava/lang/String;)V", null, null);
        nameParameters(run, "storage", "context", "arguments", "entry");
        run.visitCode();
        int slots = parameters.size() + unlistedLinkageRecords().size();
        for (ProcedureBuilder.Entry entry : entries) {
            Label next = new Label();
            run.visitLdcInsn(entry.name());
            run.visitVarInsn(Opcodes.ALOAD, ARGUMENTS_LOCAL + 1);
            run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "equals",
                    "(Ljava/lang/Object;)Z", false);
            run.visitJumpInsn(Opcodes.IFEQ, next);
            run.visitVarInsn(Opcodes.ALOAD, ARGUMENTS_LOCAL);
            push(entry.parameters().size());
            run.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_INT);
            for (int i = 0; i < entry.parameters().size(); i++) {
                run.visitInsn(Opcodes.DUP);
                push(i);
                push(parameterIndexOf(entry.parameters().get(i)));
                run.visitInsn(Opcodes.IASTORE);
            }
            push(slots);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "entrySlots",
                    "([L" + DATA_VIEW + ";[II)[L" + DATA_VIEW + ";", false);
            run.visitVarInsn(Opcodes.ASTORE, ARGUMENTS_LOCAL);
            emitLocalStorage(run, ARGUMENTS_LOCAL);
            emitPerformRange(paragraphNames.indexOf(entry.paragraph()), paragraphCount - 1);
            run.visitInsn(Opcodes.RETURN);
            run.visitLabel(next);
        }
        run.visitVarInsn(Opcodes.ALOAD, 0);
        run.visitVarInsn(Opcodes.ALOAD, 1);
        run.visitVarInsn(Opcodes.ALOAD, 2);
        run.visitVarInsn(Opcodes.ALOAD, ARGUMENTS_LOCAL);
        run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, internal, "run", RUN_DESCRIPTOR, false);
        run.visitInsn(Opcodes.RETURN);
        run.visitMaxs(0, 0);
        run.visitEnd();
    }

    /**
     * 副入口の名前で引けるようにする小さなクラス。
     *
     * <p>{@code CALL '入口名'} は名前からクラスを探す。副入口の名前のクラスを 1 つ置き、
     * 「本体はこのプログラムである」とだけ答えさせる。実行するのはランタイムが本体へ
     * つなぎ替えてからなので、{@code run} が呼ばれることはない。
     */
    public static byte[] entryAlias(String entryName, String ownerName) {
        ClassWriter alias = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        String internalName = classNameOf(entryName).replace('.', '/');
        alias.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                internalName, null, "java/lang/Object",
                new String[] {Type.getInternalName(CobolProgram.class)});
        MethodVisitor init = alias.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
        for (String[] answer : new String[][] {{"name", entryName}, {"entryOwner", ownerName}}) {
            MethodVisitor method = alias.visitMethod(Opcodes.ACC_PUBLIC, answer[0],
                    "()Ljava/lang/String;", null, null);
            method.visitCode();
            method.visitLdcInsn(answer[1]);
            method.visitInsn(Opcodes.ARETURN);
            method.visitMaxs(0, 0);
            method.visitEnd();
        }
        MethodVisitor storage = alias.visitMethod(Opcodes.ACC_PUBLIC, "initialStorage", "()[B",
                null, null);
        storage.visitCode();
        storage.visitInsn(Opcodes.ICONST_0);
        storage.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_BYTE);
        storage.visitInsn(Opcodes.ARETURN);
        storage.visitMaxs(0, 0);
        storage.visitEnd();
        MethodVisitor body = alias.visitMethod(Opcodes.ACC_PUBLIC, "run", RUN_DESCRIPTOR, null,
                null);
        body.visitCode();
        body.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalStateException");
        body.visitInsn(Opcodes.DUP);
        body.visitLdcInsn(entryName + " is an entry point of " + ownerName
                + " and must be called through the program context");
        body.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException", "<init>",
                "(Ljava/lang/String;)V", false);
        body.visitInsn(Opcodes.ATHROW);
        body.visitMaxs(0, 0);
        body.visitEnd();
        alias.visitEnd();
        return alias.toByteArray();
    }

    /**
     * 段落の番号から段落のメソッドへ振り分ける。
     *
     * <p>{@code GO TO} の行き先は<b>実行時にしか分からない</b>。飛び先の番号を受け取って
     * 呼び分ける入口が要る。表引きの分岐 1 つで済む。
     */
    private void emitDispatch(int paragraphCount) {
        for (int i = 0; javaNames != null && i < paragraphCount; i++) {
            declareNamedInt("PARAGRAPH_" + javaNames.paragraph(i), i);
        }
        MethodVisitor dispatch = writer.visitMethod(Opcodes.ACC_PRIVATE, "dispatch",
                DISPATCH_DESCRIPTOR, null, null);
        nameParameters(dispatch, "paragraphIndex", "storage", "context", "arguments");
        dispatch.visitCode();
        Label[] targets = new Label[paragraphCount];
        for (int i = 0; i < paragraphCount; i++) {
            targets[i] = new Label();
        }
        Label fallthrough = new Label();
        if (hasAlterable && hasIndependentSegment) {
            // 独立段へ別の段から入るたびに、その段の ALTER を元へ戻す (要件 FR-061)
            dispatch.visitVarInsn(Opcodes.ALOAD, 0);
            dispatch.visitVarInsn(Opcodes.ALOAD, 0);
            dispatch.visitFieldInsn(Opcodes.GETFIELD, internal, ALTERED, "[I");
            dispatch.visitFieldInsn(Opcodes.GETSTATIC, internal, ALTER_INITIAL, "[I");
            dispatch.visitFieldInsn(Opcodes.GETSTATIC, internal, SEGMENTS, "[I");
            dispatch.visitVarInsn(Opcodes.ILOAD, 1);
            dispatch.visitVarInsn(Opcodes.ALOAD, 0);
            dispatch.visitFieldInsn(Opcodes.GETFIELD, internal, CURRENT_SEGMENT, "I");
            dispatch.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "enterParagraph",
                    "([I[I[III)I", false);
            dispatch.visitFieldInsn(Opcodes.PUTFIELD, internal, CURRENT_SEGMENT, "I");
        }
        dispatch.visitVarInsn(Opcodes.ILOAD, 1);
        dispatch.visitTableSwitchInsn(0, paragraphCount - 1, fallthrough, targets);
        for (int i = 0; i < paragraphCount; i++) {
            dispatch.visitLabel(targets[i]);
            dispatch.visitVarInsn(Opcodes.ALOAD, 0);
            dispatch.visitVarInsn(Opcodes.ALOAD, 2);
            dispatch.visitVarInsn(Opcodes.ALOAD, 3);
            dispatch.visitVarInsn(Opcodes.ALOAD, 4);
            dispatch.visitMethodInsn(Opcodes.INVOKESPECIAL, internal, paragraphMethod(i),
                    PARAGRAPH_DESCRIPTOR, false);
            dispatch.visitInsn(Opcodes.IRETURN);
        }
        dispatch.visitLabel(fallthrough);
        pushFallThrough(dispatch);
        dispatch.visitInsn(Opcodes.IRETURN);
        dispatch.visitMaxs(0, 0);
        dispatch.visitEnd();
    }

    /**
     * 段落の範囲 {@code [from, through]} を実行する。
     *
     * <p>段落は「次はどこか」を返す。{@code -1} なら最後まで流れたということであり、
     * 0 以上なら {@code GO TO} で飛んだ先である。
     *
     * <p><b>範囲が終わるのは、最後の段落を最後まで流れきったときだけ</b>である。
     * {@code GO TO} で範囲の外へ出ても戻ってはこない。参照実装が範囲の終わりに戻り口を
     * 置くのと同じであり、そこへ来なければ戻らない。
     *
     * <p>範囲の外へ出たまま手続き部の最後まで流れきったときは、{@code PERFORM} へ
     * 戻るのではなく<b>暗黙の {@code GOBACK}</b> になる。手続き部の終わりに達したのだから、
     * 待っている {@code PERFORM} があってもそこで実行は終わり、呼んだ側へ戻る。
     */
    private void emitPerformMethod(int paragraphCount) {
        emitGlobalRangeBridge();
        emitProcedureRangeBridge();
        MethodVisitor perform = writer.visitMethod(Opcodes.ACC_PRIVATE, "performRange",
                PERFORM_DESCRIPTOR, null, null);
        nameParameters(perform, "firstParagraph", "lastParagraph", "storage", "context", "arguments");
        perform.visitCode();
        int pc = 6;
        int next = 7;
        int saved = 8;
        if (hasAlterable && hasIndependentSegment) {
            // PERFORM から戻ったら、呼んだ側の段へ戻ったことになる (要件 FR-061)。
            // 控えておかないと、同じ段落から独立段を 2 度 PERFORM したときに
            // 「同じ段の中にいる」と見えてしまい、2 度目が初期状態へ戻らない
            perform.visitVarInsn(Opcodes.ALOAD, 0);
            perform.visitFieldInsn(Opcodes.GETFIELD, internal, CURRENT_SEGMENT, "I");
            perform.visitVarInsn(Opcodes.ISTORE, saved);
        }
        Label start = new Label();
        perform.visitLabel(start);
        perform.visitVarInsn(Opcodes.ILOAD, 1);
        perform.visitVarInsn(Opcodes.ISTORE, pc);

        Label top = new Label();
        Label end = new Label();
        Label jumped = new Label();
        perform.visitLabel(top);
        perform.visitVarInsn(Opcodes.ALOAD, 0);
        perform.visitVarInsn(Opcodes.ILOAD, pc);
        perform.visitVarInsn(Opcodes.ALOAD, 3);
        perform.visitVarInsn(Opcodes.ALOAD, 4);
        perform.visitVarInsn(Opcodes.ALOAD, 5);
        perform.visitMethodInsn(Opcodes.INVOKESPECIAL, internal, "dispatch",
                DISPATCH_DESCRIPTOR, false);
        perform.visitVarInsn(Opcodes.ISTORE, next);

        // EXIT PARAGRAPH / EXIT SECTION は「-(n+2)」を返す。n 番の段落を流れ落ちたことにする
        Label fell = new Label();
        perform.visitVarInsn(Opcodes.ILOAD, next);
        perform.visitInsn(Opcodes.ICONST_M1);
        perform.visitJumpInsn(Opcodes.IF_ICMPGE, fell);
        perform.visitVarInsn(Opcodes.ILOAD, next);
        perform.visitInsn(Opcodes.INEG);
        perform.visitInsn(Opcodes.ICONST_2);
        perform.visitInsn(Opcodes.ISUB);
        perform.visitVarInsn(Opcodes.ISTORE, pc);
        perform.visitInsn(Opcodes.ICONST_M1);
        perform.visitVarInsn(Opcodes.ISTORE, next);
        perform.visitLabel(fell);

        // GO TO で飛んだのなら、範囲の終わりに来たとは言えない
        perform.visitVarInsn(Opcodes.ILOAD, next);
        perform.visitJumpInsn(Opcodes.IFGE, jumped);
        perform.visitVarInsn(Opcodes.ILOAD, pc);
        perform.visitVarInsn(Opcodes.ILOAD, 2);
        perform.visitJumpInsn(Opcodes.IF_ICMPEQ, end);
        perform.visitIincInsn(pc, 1);
        // 次の段落へ<b>落ちて</b>入る。移した文があるわけではない (要件 FR-193)
        emitDebugReason(perform, 3, "FALL THROUGH");
        Label check = new Label();
        perform.visitJumpInsn(Opcodes.GOTO, check);
        perform.visitLabel(jumped);
        perform.visitVarInsn(Opcodes.ILOAD, next);
        perform.visitVarInsn(Opcodes.ISTORE, pc);

        // 最後の段落を流れきったら、手続き部の終わりである。暗黙の STOP RUN になる
        Label offEnd = new Label();
        perform.visitLabel(check);
        perform.visitVarInsn(Opcodes.ILOAD, pc);
        push(perform, paragraphCount);
        perform.visitJumpInsn(Opcodes.IF_ICMPGE, offEnd);
        perform.visitJumpInsn(Opcodes.GOTO, top);

        perform.visitLabel(offEnd);
        perform.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "programReturn", "()V", false);

        perform.visitLabel(end);
        if (hasAlterable && hasIndependentSegment) {
            perform.visitVarInsn(Opcodes.ALOAD, 0);
            perform.visitVarInsn(Opcodes.ILOAD, saved);
            perform.visitFieldInsn(Opcodes.PUTFIELD, internal, CURRENT_SEGMENT, "I");
        }
        perform.visitInsn(Opcodes.RETURN);
        nameLocals(perform, List.of(new Local(pc, "paragraph", "I"), new Local(next, "next", "I")),
                start);
        perform.visitMaxs(0, 0);
        perform.visitEnd();
    }

    /**
     * {@code main} を出す。生成したクラスをそのまま {@code java} で起動できるようにする。
     */
    private void emitMain() {
        MethodVisitor main = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "main", "([Ljava/lang/String;)V", null, null);
        nameParameters(main, "args");
        main.visitCode();
        main.visitTypeInsn(Opcodes.NEW, internal);
        main.visitInsn(Opcodes.DUP);
        main.visitMethodInsn(Opcodes.INVOKESPECIAL, internal, "<init>", "()V", false);
        main.visitMethodInsn(Opcodes.INVOKEINTERFACE, Type.getInternalName(CobolProgram.class),
                "runMain", "()I", true);
        // RETURN-CODE がプロセスの終了コードになる (要件 FR-084)
        main.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "exit", "(I)V", false);
        main.visitInsn(Opcodes.RETURN);
        main.visitMaxs(0, 0);
        main.visitEnd();
    }

    /**
     * 段落 1 つをメソッドとして出す。
     *
     * <p>返す値は<b>次にどこへ行くか</b>である。最後まで流れたら {@code -1}、
     * {@code GO TO} で飛ぶならその段落の番号。{@code GO TO} を素直な {@code return} に
     * できるので、段落の途中からでも抜けられる。
     */
    private void emitParagraph(int index, List<Runnable> body) {
        run = writer.visitMethod(Opcodes.ACC_PRIVATE, paragraphMethod(index),
                PARAGRAPH_DESCRIPTOR, null, null);
        nameParameters(run, "storage", "context", "arguments");
        run.visitCode();
        Label start = new Label();
        run.visitLabel(start);
        // 書き換えられる段落でもデバッグの節は動く。飛び先を返す前に出す (要件 FR-193)
        debugEntries.get(index).forEach(Runnable::run);
        if (alterInitial[index] != NOT_ALTERABLE) {
            // 中身の GO TO は出さないが、それが移した文であることは控える
            alterableTransfers.get(index).forEach(Runnable::run);
            // 書き換えられる段落は、飛び先を表から読んで返す。
            // 中身は GO TO 1 つだけなので、これで置き換えてしまってよい
            if (hasAlterable) {
                run.visitVarInsn(Opcodes.ALOAD, 0);
                run.visitFieldInsn(Opcodes.GETFIELD, internal, ALTERED, "[I");
                pushParagraph(index);
                run.visitInsn(Opcodes.IALOAD);
            } else {
                pushParagraph(alterInitial[index]);
            }
            if (alterInitial[index] == ALTER_UNSET) {
                // 行き先を持たずに書かれた段落。ALTER される前に通ったら止める
                Label decided = new Label();
                run.visitInsn(Opcodes.DUP);
                run.visitJumpInsn(Opcodes.IFGE, decided);
                run.visitInsn(Opcodes.POP);
                emitUnalteredGoTo(paragraphNames.get(index));
                run.visitLabel(decided);
            }
            run.visitInsn(Opcodes.IRETURN);
            run.visitMaxs(0, 0);
            run.visitEnd();
            return;
        }
        body.forEach(Runnable::run);
        pushFallThrough(run);
        run.visitInsn(Opcodes.IRETURN);
        nameLocals(paragraphLocals.get(index), start);
        run.visitMaxs(0, 0);
        run.visitEnd();
    }

    /**
     * 囲まれたプログラムから宣言節を動かすための入口を出す (要件 FR-091, FR-105)。
     *
     * <p>{@code performRange} は private であり、記憶域も文脈も引数で受ける。外から
     * 呼べる形に包んでおく。引数の並びは空でよい——宣言節は {@code USING} を取らない。
     */
    private void emitGlobalRangeBridge() {
        MethodVisitor bridge = writer.visitMethod(Opcodes.ACC_PUBLIC, "performGlobalRange",
                "(IIL" + STORAGE + ";" + CONTEXT + ")V", null, null);
        nameParameters(bridge, "firstParagraph", "lastParagraph", "storage", "context");
        bridge.visitCode();
        bridge.visitVarInsn(Opcodes.ALOAD, 0);
        bridge.visitVarInsn(Opcodes.ILOAD, 1);
        bridge.visitVarInsn(Opcodes.ILOAD, 2);
        bridge.visitVarInsn(Opcodes.ALOAD, 3);
        bridge.visitVarInsn(Opcodes.ALOAD, 4);
        bridge.visitFieldInsn(Opcodes.GETSTATIC, Type.getInternalName(CobolProgram.class),
                "NO_ARGUMENTS", "[" + Type.getDescriptor(DataView.class));
        // 宣言節だけを動かす入口でも、LOCAL-STORAGE は無ければ読めない
        bridge.visitVarInsn(Opcodes.ASTORE, 5);
        Label named = new Label();
        bridge.visitLabel(named);
        emitLocalStorage(bridge, 5);
        bridge.visitVarInsn(Opcodes.ALOAD, 5);
        bridge.visitMethodInsn(Opcodes.INVOKESPECIAL, internal, "performRange",
                PERFORM_DESCRIPTOR, false);
        bridge.visitInsn(Opcodes.RETURN);
        nameLocals(bridge, List.of(new Local(5, "arguments",
                "[" + Type.getDescriptor(DataView.class))), named);
        bridge.visitMaxs(0, 0);
        bridge.visitEnd();
    }

    /** manifestで適格性を確認した通常SECTIONをテスト・デバッガから起動するbridge。 */
    private void emitProcedureRangeBridge() {
        MethodVisitor bridge = writer.visitMethod(Opcodes.ACC_PUBLIC, "performProcedureRange",
                PERFORM_DESCRIPTOR, null, null);
        nameParameters(bridge, "firstParagraph", "lastParagraph", "storage", "context", "arguments");
        bridge.visitCode();
        bridge.visitVarInsn(Opcodes.ALOAD, 0);
        bridge.visitVarInsn(Opcodes.ILOAD, 1);
        bridge.visitVarInsn(Opcodes.ILOAD, 2);
        bridge.visitVarInsn(Opcodes.ALOAD, 3);
        bridge.visitVarInsn(Opcodes.ALOAD, 4);
        emitLocalStorage(bridge, 5);
        bridge.visitVarInsn(Opcodes.ALOAD, 5);
        bridge.visitMethodInsn(Opcodes.INVOKESPECIAL, internal, "performRange",
                PERFORM_DESCRIPTOR, false);
        bridge.visitInsn(Opcodes.RETURN);
        bridge.visitMaxs(0, 0);
        bridge.visitEnd();
    }

    /** 段落の範囲を実行する呼び出しを積む。 */
    private void emitPerformRange(int from, int through) {
        run.visitVarInsn(Opcodes.ALOAD, 0);
        pushParagraph(from);
        pushParagraph(through);
        run.visitVarInsn(Opcodes.ALOAD, 1);
        run.visitVarInsn(Opcodes.ALOAD, 2);
        run.visitVarInsn(Opcodes.ALOAD, ARGUMENTS_LOCAL);
        run.visitMethodInsn(Opcodes.INVOKESPECIAL, internal, "performRange",
                PERFORM_DESCRIPTOR, false);
    }

    /**
     * {@code ALTER} で書き換えられる段落と、段分けの段番号を控える (要件 FR-061, FR-063)。
     *
     * <p>書き換えられる段落は<b>{@code GO TO} だけを書いた段落</b>である。その段落は
     * 飛び先を定数で返すのではなく、書き換えられる<b>表から読んで返す</b>ようにする。
     */
    private void planAlterable(List<ProcedureBuilder.Paragraph> paragraphs) {
        alterInitial = new int[paragraphs.size()];
        segments = new int[paragraphs.size()];
        hasAlterable = false;
        hasIndependentSegment = false;
        for (int i = 0; i < paragraphs.size(); i++) {
            ProcedureBuilder.Paragraph paragraph = paragraphs.get(i);
            segments[i] = paragraph.segment();
            hasIndependentSegment |= paragraph.segment() >= INDEPENDENT_SEGMENT;
            Statement.GoTo goTo = paragraph.alterableGoTo();
            alterInitial[i] = alterInitialOf(goTo);
            hasAlterable |= alterInitial[i] != NOT_ALTERABLE;
        }
    }

    /**
     * 書かれたままの飛び先。
     *
     * <p>3 通りある。<b>書き換えられない段落</b> ({@link #NOT_ALTERABLE})、
     * 書き換えられて<b>初めの行き先を持つ</b>段落 (0 以上)、そして書き換えられるが
     * <b>行き先をまだ持たない</b>段落 ({@link #ALTER_UNSET}) である。3 つ目は
     * {@code GO TO.} とだけ書いた段落で、{@code ALTER} が書き込むまで通ってはならない。
     */
    private int alterInitialOf(Statement.GoTo goTo) {
        if (goTo == null) {
            return NOT_ALTERABLE;
        }
        return goTo.target() == null ? ALTER_UNSET : paragraphNames.indexOf(goTo.target());
    }

    /** 書き換えられない段落。 */
    private static final int NOT_ALTERABLE = -1;
    /** 書き換えられるが、行き先をまだ持たない段落。 */
    private static final int ALTER_UNSET = -2;

    /** ここから上が独立段である ({@code Ops.enterParagraph} と対)。 */
    private static final int INDEPENDENT_SEGMENT = 50;

    /** 段落ごとの、書かれたままの飛び先。書き換えられない段落は {@code -1}。 */
    private int[] alterInitial = new int[0];

    /** {@code ALTER} を書いているか。 */
    private boolean altersGoTo;

    /** 段落ごとの、デバッグの節を動かす命令の並び (要件 FR-193)。 */
    private List<List<Runnable>> debugEntries = new ArrayList<>();

    /** 書き換えられる段落が持つ {@code GO TO} の、行番号と理由を控える命令 (要件 FR-193)。 */
    private List<List<Runnable>> alterableTransfers = new ArrayList<>();
    /** 段落ごとの段番号。 */
    private int[] segments = new int[0];
    /** 書き換えられる段落があるか。無ければ表そのものを出さない。 */
    private boolean hasAlterable;
    /** 独立段があるか。 */
    private boolean hasIndependentSegment;

    private String paragraphMethod(int index) {
        return "paragraph$" + (javaNames == null ? index : javaNames.paragraph(index));
    }

    /** 段落を最後まで流れたことを示す値。 */
    private void pushFallThrough(MethodVisitor method) {
        if (javaNames == null) {
            method.visitInsn(Opcodes.ICONST_M1);
        } else {
            pushNamedInt(method, "FALL_THROUGH", -1);
        }
    }

    private void pushParagraph(int index) {
        if (javaNames == null || index < 0 || index >= paragraphNames.size()) {
            push(index);
        } else {
            pushNamedInt("PARAGRAPH_" + javaNames.paragraph(index), index);
        }
    }

    private void nameParameters(MethodVisitor method, String... names) {
        if (javaNames != null) {
            for (String name : names) {
                method.visitParameter(name, 0);
            }
        }
    }

    private void planMove(Statement.Move move, List<Runnable> body) {
        for (Statement.Move.Target target : move.targets()) {
            if (target.reference().item().isDynamic()) {
                planDynamicMove(move, target.reference(), body);
                continue;
            }
            Runnable offset = planAddress(target.reference(), move.origin());
            if (offset == null) {
                return;
            }
            if (target.reference().item().isUtf8()) {
                planUtf8Move(move, target.reference(), offset, body);
                continue;
            }
            switch (target.kind()) {
                case ALPHANUMERIC -> planAlphanumericMove(move, target, offset, body);
                case NUMERIC -> planNumericMove(move, target, offset, body);
                case NUMERIC_EDITED -> planEditedMove(move, target, offset, body);
                case ALPHANUMERIC_EDITED ->
                        planAlphanumericEditedMove(move, target, offset, body);
                case NATIONAL -> planNationalMove(move, target, offset, body);
                case DBCS -> planDbcsMove(move, target, offset, body);
            }
        }
    }

    private void planDynamicMove(Statement.Move move, DataReference target, List<Runnable> body) {
        Origin origin = move.origin();
        Runnable field = planDynamicField(target, origin);
        Runnable slice = planDynamicSlice(target, origin);
        if (field == null || slice == null) return;

        boolean utf8 = target.refMod() == null && target.item().isUtf8();
        LiteralValue literal = repeatedLiteral(move.source());
        boolean repeat = literal != null;
        boolean highUtf8 = isUtf8High(literal, utf8);
        Runnable source;
        if (repeat) {
            String fieldName = bytesConstant(repeatedPattern(literal, utf8));
            source = () -> run.visitFieldInsn(Opcodes.GETSTATIC, internal, fieldName, "[B");
        } else {
            source = utf8 ? planUtf8Bytes(move.source(), origin, 0)
                    : planMoveSourceBytes(move.source(), target, origin, 0);
        }
        if (source == null) return;
        body.add(() -> {
            field.run();
            source.run();
            if (target.refMod() == null) {
                push(target.item().dynamicLimit());
                push(utf8 ? 1 : 0);
                push(repeat ? 1 : 0);
                push(highUtf8 ? 1 : 0);
                run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, DYNAMIC_FIELD, "move", "([BIZZZ)V", false);
            } else {
                slice.run();
                push(repeat ? 1 : 0);
                push(codePage.space());
                run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, DYNAMIC_FIELD, "move", "([BIIZZB)V", false);
            }
        });
    }

    private static LiteralValue repeatedLiteral(Operand operand) {
        if (operand instanceof Operand.Literal literal
                && (literal.value() instanceof LiteralValue.Figure
                        || literal.value() instanceof LiteralValue.Repeated)) {
            return literal.value();
        }
        return null;
    }

    private static boolean isUtf8High(LiteralValue literal, boolean utf8) {
        return utf8 && literal instanceof LiteralValue.Figure figure
                && figure.constant() == LiteralValue.FigurativeConstant.HIGH_VALUE;
    }

    private byte[] repeatedPattern(LiteralValue literal, boolean utf8) {
        if (literal instanceof LiteralValue.Repeated repeated) {
            byte[] pattern = repeated.bytes(codePage);
            return utf8 ? Utf8.fromDisplay(pattern, codePage) : pattern;
        }
        return utf8 ? Utf8Literals.image(literal, 1, 0, codePage, '"') : literalBytes(literal, 1);
    }

    private void planUtf8Move(Statement.Move move, DataReference target, Runnable address,
                             List<Runnable> body) {
        int size = target.item().length();
        int characters = target.item().utf8CharacterLimit();
        Runnable source;
        if (move.source() instanceof Operand.Literal literal) {
            byte[] bytes;
            try {
                bytes = Utf8Literals.image(literal.value(), size, characters, codePage, '"');
            } catch (IllegalArgumentException invalid) {
                report(move.origin(), invalid.getMessage());
                return;
            }
            String field = bytesConstant(bytes);
            source = () -> run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, "[B");
        } else {
            source = planUtf8Bytes(move.source(), move.origin(), size);
        }
        if (source == null) return;
        body.add(() -> {
            source.run();
            address.run();
            pushItemLength(target.item(), size);
            push(characters);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, UTF8, "move",
                    "([BL" + STORAGE + ";III)V", false);
        });
    }

    private static boolean isUtf8(Operand operand) {
        return operand instanceof Operand.Reference item && item.reference().item().isUtf8()
                        && item.reference().refMod() == null
                || operand instanceof Operand.Literal literal
                        && literal.value() instanceof LiteralValue.Text text && text.utf8();
    }

    private Runnable planUtf8Bytes(Operand source, Origin origin, int widest) {
        if (source == null) {
            report(origin, "UTF-8 comparison requires character operands");
            return null;
        }
        if (isUtf8(source)) return planSourceBytes(source, origin, widest);
        DataCategory category = categoryOfArgument(source);
        boolean national = category == DataCategory.NATIONAL || category == DataCategory.DBCS;
        Runnable bytes = national ? planNationalBytes(source, origin, widest)
                : planNumericAsAlphanumeric(source, origin, widest);
        if (bytes == null) return null;
        return () -> {
            bytes.run();
            if (national) {
                run.visitMethodInsn(Opcodes.INVOKESTATIC, UTF8, "fromNational", "([B)[B", false);
            } else {
                loadCodePage();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, UTF8, "fromDisplay",
                        "([B" + CODE_PAGE + ")[B", false);
            }
        };
    }

    private Runnable planUtf8AsDisplay(Operand source, Origin origin) {
        Runnable bytes = planSourceBytes(source, origin, 0);
        return bytes == null ? null : () -> {
            bytes.run();
            loadCodePage();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, UTF8, "toDisplay",
                    "([B" + CODE_PAGE + ")[B", false);
        };
    }

    /**
     * 英数字転記。
     *
     * <p>受取側の長さは<b>実行時に決まってよい</b> ({@code WS-A (1: WS-N)})。
     * 図形定数を広げる長さだけは翻訳時に要るので、そこには<b>項目全体の長さ</b>を使う。
     * 部分参照の長さは項目全体を超えないので、広げてから切り詰めた結果は同じになる。
     */
    private void planAlphanumericMove(Statement.Move move, Statement.Move.Target target,
                                      Runnable offset, List<Runnable> body) {
        Runnable length = planLength(target.reference(), move.origin());
        if (length == null) {
            return;
        }
        int widest = target.reference().constantLength()
                .orElse(target.reference().item().length());
        Runnable source = planMoveSourceBytes(move.source(), target.reference(),
                move.origin(), widest);
        if (source == null) {
            return;
        }
        boolean justified = target.reference().item().justified();
        body.add(() -> {
            source.run();
            offset.run();
            length.run();
            run.visitInsn(justified ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            loadCodePage();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "moveAlphanumeric",
                    "([BL" + STORAGE + ";IIZ" + CODE_PAGE + ")V", false);
        });
    }

    /**
     * 国字転記。国字の空白 ({@code X'0020'}) で埋めながら詰める。
     *
     * <p>送り側が国字でなければ、英数字として読んだバイトをプログラムのコードページの文字として
     * 国字へ直す。定数と図形定数は翻訳時に直しておく。
     */
    private void planNationalMove(Statement.Move move, Statement.Move.Target target,
                                  Runnable offset, List<Runnable> body) {
        Runnable length = planLength(target.reference(), move.origin());
        if (length == null) {
            return;
        }
        int widest = target.reference().constantLength()
                .orElse(target.reference().item().length());
        Runnable source = planNationalBytes(move.source(), move.origin(), widest);
        if (source == null) {
            return;
        }
        boolean justified = target.reference().item().justified();
        Picture picture = target.reference().item().picture();
        if (picture != null && picture.isNationalEdited() && target.reference().refMod() == null) {
            // 国字編集 (PIC NBN)。挿入の字を置きながら詰める
            String field = pictureConstant(picture);
            body.add(() -> {
                source.run();
                run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, PICTURE);
                offset.run();
                loadCodePage();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "moveAlphanumericEdited",
                        "([B" + PICTURE + "L" + STORAGE + ";I" + CODE_PAGE + ")V", false);
            });
            return;
        }
        body.add(() -> {
            source.run();
            offset.run();
            length.run();
            run.visitInsn(justified ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, NATIONAL, "move",
                    "([BL" + STORAGE + ";IIZ)V", false);
        });
    }

    /** DBCS の受取項目への転記。左詰めで、余りは DBCS の空白で埋める。 */
    private void planDbcsMove(Statement.Move move, Statement.Move.Target target,
                              Runnable offset, List<Runnable> body) {
        Runnable length = planLength(target.reference(), move.origin());
        int widest = target.reference().constantLength()
                .orElse(target.reference().item().length());
        Runnable source;
        if (move.source() instanceof Operand.Literal literal) {
            byte[] bytes;
            if (literal.value() instanceof LiteralValue.Dbcs dbcs) {
                bytes = dbcs.bytes();
            } else if (literal.value() instanceof LiteralValue.Figure figure
                    && figure.constant() == LiteralValue.FigurativeConstant.SPACE) {
                bytes = new byte[0];
            } else {
                report(move.origin(), "only a DBCS literal or SPACE can be moved to a DBCS item");
                return;
            }
            String field = bytesConstant(bytes);
            source = () -> run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, "[B");
        } else {
            source = planSourceBytes(move.source(), move.origin(), widest);
        }
        if (length == null || source == null) {
            return;
        }
        body.add(() -> {
            source.run();
            offset.run();
            length.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC,
                    Type.getInternalName(dev.cobolonjava.runtime.data.Dbcs.class), "move",
                    "([BL" + STORAGE + ";II)V", false);
        });
    }

    /**
     * 国字のバイト列を積む命令。国字でない送り側は国字へ直す。
     *
     * @param widest 図形定数を広げるバイト数
     */
    private Runnable planNationalBytes(Operand source, Origin origin, int widest) {
        if (isUtf8(source)) {
            Runnable bytes = planSourceBytes(source, origin, widest);
            return bytes == null ? null : () -> {
                bytes.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, UTF8, "toNational", "([B)[B", false);
            };
        }
        if (source instanceof Operand.Literal literal) {
            byte[] bytes = nationalLiteralBytes(literal.value(), widest, origin);
            if (bytes == null) {
                return null;
            }
            String field = bytesConstant(bytes);
            return () -> run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, "[B");
        }
        if (source instanceof Operand.Reference reference
                && (DataCategory.of(reference.reference()) == DataCategory.NATIONAL
                    || (reference.reference().item().picture() != null
                        && reference.reference().item().picture().isNationalEdited()))) {
            // 国字の数字編集の項目も、字はもう UTF-16 である
            return planSourceBytes(source, origin, widest);
        }
        if (source instanceof Operand.Reference reference
                && DataCategory.of(reference.reference()) == DataCategory.DBCS) {
            return planDbcsAsNational(source, origin);
        }
        if (source instanceof Operand.Function function
                && function.returns() == Intrinsic.Result.NATIONAL) {
            return planFunctionBytes(function);
        }
        Runnable bytes = source instanceof Operand.Reference
                ? planNumericAsAlphanumeric(source, origin, widest)
                : planSourceBytes(source, origin, widest);
        if (bytes == null) {
            return null;
        }
        return () -> {
            bytes.run();
            loadCodePage();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, NATIONAL, "fromAlphanumeric",
                    "([B" + CODE_PAGE + ")[B", false);
        };
    }

    /**
     * 定数を国字にしたバイト列。図形定数は {@code widest} バイトまで広げる。
     *
     * <p>国字の図形定数は英数字の図形定数をコードページで直したものではない。
     * {@code HIGH-VALUE} は {@code X'FFFF'} であり、IBM-1047 の {@code X'FF'} を直した
     * {@code U+009F} ではない。
     */
    private byte[] nationalLiteralBytes(LiteralValue value, int widest, Origin origin) {
        try {
            return dev.cobolonjava.compiler.semantic.NationalLiterals.bytesOf(value, widest,
                    codePage);
        } catch (IllegalArgumentException failure) {
            report(origin, "the literal cannot be converted to national characters: "
                    + failure.getMessage());
            return null;
        }
    }

    /**
     * 英数字編集転記 (要件 FR-030)。
     *
     * <p>受取側の文字位置 ({@code A} と {@code X}) の数だけ送出データを採り、挿入文字
     * ({@code B} {@code 0} {@code /}) をその場所に置く。<b>広げる長さは項目の長さでは
     * なく文字位置の数</b>である。図形定数を項目の長さぶん広げてしまうと、挿入文字が
     * 入る分だけ多く採ってしまい、うしろがずれる。
     */
    private void planAlphanumericEditedMove(Statement.Move move, Statement.Move.Target target,
                                            Runnable offset, List<Runnable> body) {
        Picture picture = target.reference().item().picture();
        Runnable source = planMoveSourceBytes(move.source(), target.reference(),
                move.origin(), dataPositions(picture));
        if (source == null) {
            return;
        }
        String field = pictureConstant(picture);
        body.add(() -> {
            source.run();
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, PICTURE);
            offset.run();
            loadCodePage();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "moveAlphanumericEdited",
                    "([B" + PICTURE + "L" + STORAGE + ";I" + CODE_PAGE + ")V", false);
        });
    }

    /**
     * 転記の送出データを積む命令 (要件 FR-060)。
     *
     * <p>{@link #planSourceBytes} との違いは 1 つだけである。<b>符号付きの表示形式の
     * 項目からは、符号を落とした数字の並びを送る</b>。規格が絶対値を送ると決めている。
     * そのまま読むと、ゾーンに埋め込んだ符号のせいで最後の桁が英字に見える
     * (NC105A の MOVE-TEST-F1-92 / -93 がそこだけを確かめている)。
     *
     * <p>転記に限る。{@code DISPLAY} や {@code STRING} は記憶域の字面をそのまま送る。
     */
    private Runnable planMoveSourceBytes(Operand source, DataReference target, Origin origin,
                                         int targetLength) {
        if (isUtf8(source) && DataCategory.of(target) != DataCategory.GROUP) {
            return planUtf8AsDisplay(source, origin);
        }
        if (!(source instanceof Operand.Reference operand)
                || DataCategory.of(target) == DataCategory.GROUP) {
            // 受取側が集団項目なら<b>バイト範囲そのもの</b>への転記であり、変換は起きない。
            // 符号も落とさない。SQ111A は符号の 1 バイトを FILLER で受けて数える
            return planSourceBytes(source, origin, targetLength);
        }
        return planNumericAsAlphanumeric(source, origin, targetLength);
    }

    /**
     * 数字項目を<b>英数字項目へ移したかのように</b>読む命令 (要件 FR-060)。
     *
     * <p>2 つのことが起きる。符号は落ち、{@code PICTURE} の {@code P} は 0 として
     * 数える。どちらも規格が「格納した文字ではなく代数値を使う」と決めている
     * ところである (85 規格 5.9.4)。数字項目でなければ、そのままバイトを読む。
     *
     * <p>転記の送り出し側と、英数字との比較の両方で通る。比較の規則は「数字の
     * 被演算子を<b>同じ大きさの英数字項目へ移したものとして</b>比べる」であり、
     * 転記と同じ扱いである (85 規格 6.15.2)。
     */
    private Runnable planAlphanumericComparisonOperand(Operand source, Origin origin, int targetLength) {
        if (noZwb && source instanceof Operand.Reference item) {
            DataItem data = item.reference().item();
            if ((data.usage() == null || data.usage() == Usage.DISPLAY)
                    && data.picture() != null && data.picture().signPosition().isSigned()
                    && !data.picture().signPosition().isSeparate()) {
                // NOZWB では英数字の比較で埋込み符号を取り除かない (Zeus sema/operand.rs)。
                return planSourceBytes(source, origin, targetLength);
            }
        }
        return planNumericAsAlphanumeric(source, origin, targetLength);
    }

    private Runnable planNumericAsAlphanumeric(Operand source, Origin origin, int targetLength) {
        if (!(source instanceof Operand.Reference operand)) {
            return planSourceBytes(source, origin, targetLength);
        }
        DataReference reference = operand.reference();
        DataItem item = reference.item();
        // PICTURE の P は<b>桁を数えるが記憶域は取らない</b>。S9PP に 200 を入れて
        // 英数字へ移せば "200" である
        int scalingZeros = scalingZerosOf(item);
        if (DataCategory.of(reference) != DataCategory.NUMERIC_INTEGER
                || item.picture() == null
                || ((item.usage() == null || item.usage() == Usage.DISPLAY)
                    && !item.picture().signPosition().isSigned() && scalingZeros == 0)) {
            // 符号は PICTURE の S が決める。SIGN IS 句は<b>持ち方</b>を変えるだけである
            return planSourceBytes(source, origin, targetLength);
        }
        Runnable offset = planAddress(reference, origin);
        String field = numericItemConstant(item, origin);
        if (offset == null || field == null) {
            return null;
        }
        return () -> {
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, NUMERIC_ITEM);
            offset.run();
            loadCodePage();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "readUnsignedDigits",
                    "(" + NUMERIC_ITEM + "L" + STORAGE + ";I" + CODE_PAGE + ")[B", false);
            if (scalingZeros > 0) {
                push(scalingZeros);
                loadCodePage();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "withScalingZeros",
                        "([BI" + CODE_PAGE + ")[B", false);
            }
        };
    }

    /**
     * 小数点の右側にある {@code P} の数 (要件 FR-031)。
     *
     * <p>{@code S9PP} なら 2 である。記憶域は 1 桁しか取らないが、値は<b>その 100 倍</b>で
     * ある。転記の送り出し側になったときは、格納した数字のうしろに 0 を 2 つ置く。
     *
     * <p>左側の {@code P} ({@code PP99} のような書き方) は数えない。そちらは値が
     * 小数になるので、そもそも英数字へは移せない。
     */
    static int scalingZerosOf(DataItem item) {
        if (item.picture() == null || item.picture().scale() >= 0) {
            return 0;
        }
        return -item.picture().scale();
    }

    /** 英数字編集項目の<b>文字位置</b>の数。挿入文字は数えない。 */
    static int dataPositions(Picture picture) {
        int count = 0;
        for (Picture.Cell cell : picture.cells()) {
            if (cell.kind() != Picture.Kind.INSERT) {
                count++;
            }
        }
        return count;
    }

    private void planNumericMove(Statement.Move move, Statement.Move.Target target,
                                 Runnable offset, List<Runnable> body) {
        Runnable source;
        if (move.source() instanceof Operand.Function function && !function.returns().isNumeric()) {
            Runnable bytes = planFunctionBytes(function);
            source = bytes == null ? null : () -> {
                bytes.run();
                loadCodePage();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, INTRINSICS, "numval",
                        "([B" + CODE_PAGE + ")" + DECIMAL, false);
            };
        } else {
            source = planSourceDecimal(move.source(), move.origin());
        }
        if (source == null) {
            return;
        }
        DataItem item = target.reference().item();
        if (isFloating(target.reference())) {
            Runnable store = planStoreFloat(target.reference(), source, move.origin());
            if (store != null) {
                body.add(store);
            }
            return;
        }
        if (isFloating(move.source())) {
            // 浮動小数点から固定小数点への変換は、受取項目の最下位の桁で丸める
            // (Enterprise COBOL Programming Guide「Conversions and precision」、暫定判断 P-127)
            Runnable store = planStore(target.reference(), source, "NEAREST_AWAY_FROM_ZERO", move.origin());
            if (store != null) {
                body.add(store);
            }
            return;
        }
        String field = numericItemConstant(item, move.origin());
        if (field == null) {
            return;
        }
        body.add(() -> {
            source.run();
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, NUMERIC_ITEM);
            offset.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "moveNumeric",
                    "(" + DECIMAL + NUMERIC_ITEM + "L" + STORAGE + ";I)V", false);
        });
    }

    private void planEditedMove(Statement.Move move, Statement.Move.Target target,
                                Runnable offset, List<Runnable> body) {
        Runnable source = planSourceDecimal(move.source(), move.origin());
        if (source == null) {
            return;
        }
        Picture edited = target.reference().item().picture();
        boolean round = isFloating(move.source()) && !edited.isExternalFloating();
        String field = pictureConstant(edited);
        body.add(() -> {
            source.run();
            if (round) {
                // 固定小数点へ移すときと同じく、受取項目の最下位の桁で丸める
                push(edited.scale());
                loadRounding("NEAREST_AWAY_FROM_ZERO");
                run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, Type.getInternalName(Decimal.class), "rescale",
                        "(I" + Type.getDescriptor(CobolRounding.class) + ")" + DECIMAL, false);
            }
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, PICTURE);
            offset.run();
            loadCodePage();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "moveNumericEdited",
                    "(" + DECIMAL + PICTURE + "L" + STORAGE + ";I" + CODE_PAGE + ")V", false);
        });
    }

    // ---- 算術文 ----

    /**
     * 算術文を組み立てる。
     *
     * <p>受取項目ごとに計算をまるごと出す。<b>除算の商の桁数は受取項目に合わせる</b>ため、
     * 受取項目が複数あれば計算そのものが変わりうるからである。
     */
    /**
     * {@code COMPUTE} を組み立てる。
     *
     * <p>式は<b>1 度だけ</b>評価し、局所変数へ取ってから受取項目へ配る。受取項目ごとに
     * 評価しなおすと、式の中に受取項目が現れたときに 2 つ目以降の値が変わってしまう。
     *
     * <p>中間結果の桁数は {@link IntermediateDigits} が決める (要件 5.5.1)。
     * 除算だけは結果の桁数が被演算子から決まらないため、この桁数がなければ命令が出せない。
     */
    private void planCompute(Statement.Compute statement, List<Runnable> body) {
        IntermediateDigits digits = IntermediateDigits.of(
                statement.value(), statement.targets(), arithmeticDigits);
        IntermediateDigits enclosing = statementDigits;
        boolean enclosingFloating = floatingArithmetic;
        statementDigits = digits;
        try {
            planCompute(statement, digits, body);
        } finally {
            statementDigits = enclosing;
            floatingArithmetic = enclosingFloating;
        }
    }

    private void planCompute(Statement.Compute statement, IntermediateDigits digits,
                             List<Runnable> body) {
        boolean floating = hasFloating(statement.value())
                || statement.targets().stream().anyMatch(target -> isFloating(target.reference()));
        // 被演算子か受取項目に浮動小数点があれば、式の全体を浮動小数点で評価する (P-127)
        floatingArithmetic = floating;
        Runnable value = planExpression(statement.value(), digits, statement.origin());
        if (value == null) {
            return;
        }
        if (statement.isChecked()) {
            planCheckedCompute(statement, value, body);
            return;
        }
        boolean floatingOperand = floating;
        int slot = local("result", DECIMAL);
        List<Runnable> stores = new ArrayList<>();
        for (Statement.Arithmetic.Target target : statement.targets()) {
            Runnable load = () -> run.visitVarInsn(Opcodes.ALOAD, slot);
            Runnable store = isFloating(target.reference())
                    ? planStoreFloat(target.reference(), load, statement.origin())
                    : planStore(target.reference(), load,
                    // 浮動小数点の結果を固定小数点へ入れるときは丸める (P-127)
                    target.rounded() || floatingOperand ? "NEAREST_AWAY_FROM_ZERO" : "TRUNCATION",
                    statement.origin());
            if (store == null) {
                return;
            }
            stores.add(store);
        }
        body.add(() -> {
            value.run();
            run.visitVarInsn(Opcodes.ASTORE, slot);
            stores.forEach(Runnable::run);
        });
    }

    /**
     * {@code ON SIZE ERROR} つきの {@code COMPUTE}。
     *
     * <p>0 除算は<b>式のどこにでも現れうる</b>。ほかの算術文のように割る前に除数を調べる形は
     * 取れないため、式の評価そのものを {@code try} で囲み、ランタイムが投げる
     * {@code DecimalDivideException} を条件へ読み替える。
     */
    private void planCheckedCompute(Statement.Compute statement, Runnable value,
                                    List<Runnable> body) {
        int flag = local("sizeError", "Z");
        int slot = local("result", DECIMAL);
        List<Runnable> stores = new ArrayList<>();
        for (Statement.Arithmetic.Target target : statement.targets()) {
            Runnable store = planCheckedStore(target, slot, flag, statement.origin());
            if (store == null) {
                return;
            }
            stores.add(store);
        }
        floatingArithmetic = false;
        List<Runnable> onError = planStatements(statement.sizeError().onError());
        List<Runnable> otherwise = planStatements(statement.sizeError().otherwise());

        body.add(() -> {
            run.visitInsn(Opcodes.ICONST_0);
            run.visitVarInsn(Opcodes.ISTORE, flag);

            Label start = new Label();
            Label caught = new Label();
            Label handler = new Label();
            Label evaluated = new Label();
            run.visitTryCatchBlock(start, caught, handler,
                    Type.getInternalName(DecimalDivideException.class));
            run.visitLabel(start);
            value.run();
            run.visitVarInsn(Opcodes.ASTORE, slot);
            run.visitLabel(caught);
            run.visitJumpInsn(Opcodes.GOTO, evaluated);
            run.visitLabel(handler);
            run.visitInsn(Opcodes.POP);
            run.visitInsn(Opcodes.ICONST_1);
            run.visitVarInsn(Opcodes.ISTORE, flag);
            run.visitInsn(Opcodes.ACONST_NULL);
            run.visitVarInsn(Opcodes.ASTORE, slot);
            run.visitLabel(evaluated);

            // 0 除算なら受取項目には触れない
            Label stored = new Label();
            run.visitVarInsn(Opcodes.ILOAD, flag);
            run.visitJumpInsn(Opcodes.IFNE, stored);
            stores.forEach(Runnable::run);
            run.visitLabel(stored);

            Label noError = new Label();
            Label end = new Label();
            run.visitVarInsn(Opcodes.ILOAD, flag);
            run.visitJumpInsn(Opcodes.IFEQ, noError);
            onError.forEach(Runnable::run);
            run.visitJumpInsn(Opcodes.GOTO, end);
            run.visitLabel(noError);
            otherwise.forEach(Runnable::run);
            run.visitLabel(end);
        });
    }

    /** 収まらなければ受取項目を変えず、条件を立てる格納。 */
    private Runnable planCheckedStore(Statement.Arithmetic.Target target, int slot, int flag,
                                      Origin origin) {
        Runnable offset = planAddress(target.reference(), origin);
        DataItem item = target.reference().item();
        if (offset != null && isFloating(target.reference())) {
            return () -> {
                Label done = new Label();
                run.visitVarInsn(Opcodes.ALOAD, slot);
                offset.run();
                push(item.length());
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "storeFloatChecked",
                        "(" + DECIMAL + "L" + STORAGE + ";II)Z", false);
                run.visitJumpInsn(Opcodes.IFEQ, done);
                run.visitInsn(Opcodes.ICONST_1);
                run.visitVarInsn(Opcodes.ISTORE, flag);
                run.visitLabel(done);
            };
        }
        if (offset == null || item.picture() == null) {
            return null;
        }
        String rounding = target.rounded() || floatingArithmetic ? "NEAREST_AWAY_FROM_ZERO" : "TRUNCATION";
        boolean edited = DataCategory.of(target.reference()) == DataCategory.NUMERIC_EDITED;
        String field = edited
                ? pictureConstant(item.picture())
                : numericItemConstant(item, origin);
        if (field == null) {
            return null;
        }
        return () -> {
            Label done = new Label();
            run.visitVarInsn(Opcodes.ALOAD, slot);
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, field,
                    edited ? PICTURE : NUMERIC_ITEM);
            offset.run();
            loadRounding(rounding);
            if (edited) {
                loadCodePage();
            }
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS,
                    edited ? "storeEditedChecked" : "storeChecked",
                    "(" + DECIMAL + (edited ? PICTURE : NUMERIC_ITEM) + "L" + STORAGE + ";I"
                            + Type.getDescriptor(CobolRounding.class)
                            + (edited ? CODE_PAGE : "") + ")Z", false);
            run.visitJumpInsn(Opcodes.IFEQ, done);
            run.visitInsn(Opcodes.ICONST_1);
            run.visitVarInsn(Opcodes.ISTORE, flag);
            run.visitLabel(done);
        };
    }

    /**
     * 算術式を評価して {@link Decimal} を 1 個積む命令。
     *
     * <p>加減乗は正確に計算でき、結果の小数桁は規則どおりになる。上限を超えて桁を削った
     * ときだけ切り捨てを挟む。除算は<b>この節に決まった桁数で打ち切る</b>。
     */
    private Runnable planExpression(Expression expression, IntermediateDigits digits,
                                    Origin origin) {
        if (expression instanceof Expression.Value value) {
            return planSourceDecimal(value.operand(), origin);
        }
        if (expression instanceof Expression.Negate negate) {
            Runnable inner = planExpression(negate.operand(), digits, origin);
            if (inner == null) {
                return null;
            }
            return () -> {
                inner.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "negate",
                        "(" + DECIMAL + ")" + DECIMAL, false);
            };
        }
        Expression.Binary binary = (Expression.Binary) expression;
        Runnable left = planExpression(binary.left(), digits, origin);
        Runnable right = planExpression(binary.right(), digits, origin);
        if (left == null || right == null) {
            return null;
        }
        if (floatingArithmetic) {
            char operator = switch (binary.operator()) {
                case ADD -> '+';
                case SUBTRACT -> '-';
                case MULTIPLY -> '*';
                case DIVIDE -> '/';
                case POWER -> '^';
            };
            return () -> {
                left.run();
                right.run();
                emitFloatOperator(operator);
            };
        }
        int scale = digits.of(expression).scale();
        if (binary.operator() == Expression.Operator.DIVIDE) {
            return () -> {
                left.run();
                right.run();
                push(scale);
                loadRounding("TRUNCATION");
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "divide",
                        "(" + DECIMAL + DECIMAL + "I"
                                + Type.getDescriptor(CobolRounding.class) + ")" + DECIMAL, false);
            };
        }
        if (binary.operator() == Expression.Operator.POWER) {
            return () -> {
                left.run();
                right.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "power",
                        "(" + DECIMAL + DECIMAL + ")" + DECIMAL, false);
                // 近似が入る答えは桁が伸びる。中間結果の上限まで削る
                push(scale);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "truncate",
                        "(" + DECIMAL + "I)" + DECIMAL, false);
            };
        }
        String name = switch (binary.operator()) {
            case ADD -> "add";
            case SUBTRACT -> "subtract";
            case MULTIPLY -> "multiply";
            case DIVIDE, POWER -> throw new IllegalStateException("handled above");
        };
        int natural = naturalScale(binary, digits);
        return () -> {
            left.run();
            right.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, name,
                    "(" + DECIMAL + DECIMAL + ")" + DECIMAL, false);
            if (scale < natural) {
                // 総桁数の上限を超えたぶんだけ小数部を削る (要件 FR-047)
                push(scale);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "truncate",
                        "(" + DECIMAL + "I)" + DECIMAL, false);
            }
        };
    }

    /** 加減乗を正確に計算したときの小数桁。上限で削られる前の値である。 */
    static int naturalScale(Expression.Binary binary, IntermediateDigits digits) {
        int left = digits.of(binary.left()).scale();
        int right = digits.of(binary.right()).scale();
        return binary.operator() == Expression.Operator.MULTIPLY
                ? left + right
                : Math.max(left, right);
    }

    private void planArithmetic(Statement.Arithmetic statement, List<Runnable> body) {
        // 被演算子に組み込み関数を書けるので、その引数にも文全体の dmax を渡す
        IntermediateDigits enclosing = statementDigits;
        boolean enclosingFloating = floatingArithmetic;
        floatingArithmetic = isFloating(statement);
        statementDigits = IntermediateDigits.of(
                new Expression.Value(statement.operands().get(0)), statement.targets(),
                arithmeticDigits);
        try {
            boolean ignoreZeroDivide = zeusCompatibility && !statement.isChecked()
                    && (statement.fold() == Statement.Arithmetic.Operator.DIVIDE
                            || statement.accumulate() == Statement.Arithmetic.Operator.DIVIDE);
            if (ignoreZeroDivide) {
                List<Runnable> operations = new ArrayList<>();
                planArithmeticBody(statement, operations);
                if (!operations.isEmpty()) {
                    body.add(continueAfterZeroDivide(() -> operations.forEach(Runnable::run)));
                }
            } else {
                planArithmeticBody(statement, body);
            }
        } finally {
            floatingArithmetic = enclosingFloating;
            statementDigits = enclosing;
        }
    }

    private Runnable continueAfterZeroDivide(Runnable division) {
        return () -> {
            Label start = new Label();
            Label end = new Label();
            Label handler = new Label();
            Label next = new Label();
            run.visitTryCatchBlock(start, end, handler, Type.getInternalName(DecimalDivideException.class));
            run.visitLabel(start);
            division.run();
            run.visitLabel(end);
            run.visitJumpInsn(Opcodes.GOTO, next);
            run.visitLabel(handler);
            run.visitInsn(Opcodes.POP);
            run.visitLabel(next);
        };
    }

    private void planArithmeticBody(Statement.Arithmetic statement, List<Runnable> body) {
        if (statement.isChecked()) {
            planCheckedArithmetic(statement, body);
            return;
        }
        List<Integer> slots = planOperandSlots(statement, body);
        if (slots == null) {
            return;
        }
        for (Statement.Arithmetic.Target target : statement.targets()) {
            DataItem item = target.reference().item();
            int scale = item.picture() == null ? 0 : item.picture().scale();
            String rounding = target.rounded() || floatingArithmetic ? "NEAREST_AWAY_FROM_ZERO" : "TRUNCATION";

            List<Runnable> value = new ArrayList<>();
            if (statement.accumulate() != null) {
                // 受取項目の現在値から始める。この形の受取項目は数値に限られる
                Runnable read = planReadReceiver(target.reference(), statement.origin());
                if (read == null) {
                    return;
                }
                value.add(read);
            }
            planFold(statement, slots, value, scale, rounding);
            if (statement.accumulate() != null) {
                value.add(operatorOf(statement.accumulate(), scale, rounding));
            }

            Runnable store = planReceive(target.reference(), () -> value.forEach(Runnable::run),
                    rounding, statement.origin());
            if (store == null) {
                return;
            }
            body.add(store);
        }
    }

    /**
     * {@code GIVING} を書かない算術文が、受取項目の現在値を読む命令。
     *
     * <p>この形の受取項目は<b>計算に加わる</b>ので数値項目に限られる。数字編集項目が
     * ここへ来ることは意味解析が防いでいる。
     */
    private Runnable planReadReceiver(DataReference reference, Origin origin) {
        if (isFloating(reference)) {
            return planSourceDecimal(new Operand.Reference(reference), origin);
        }
        Runnable offset = planAddress(reference, origin);
        String field = numericItemConstant(reference.item(), origin);
        if (offset == null || field == null) {
            return null;
        }
        return () -> {
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, NUMERIC_ITEM);
            offset.run();
            emitReadNumeric();
        };
    }

    /**
     * {@code ON SIZE ERROR} つきの算術文。
     *
     * <p>指定がないときとの違いは<b>桁があふれたときに受取項目に何が残るか</b>である。
     * 指定があれば受取項目は変わらず、なければ上位桁を切り捨てた値が入る。
     *
     * <p>0 除算も条件を立てる。<b>割る前に除数を調べる</b>ため、被演算子はいったん
     * 局所変数へ取る。計算の途中で飛ぶと、作用対象のスタックが揃わなくなるためである。
     */
    private void planCheckedArithmetic(Statement.Arithmetic statement, List<Runnable> body) {
        int flag = local("sizeError", "Z");
        // 被演算子は受取項目より先に、1 度だけ読む。条件文の中で読むので
        // 「旗を立てる前」ではなく<b>受取項目の並びの先頭</b>へ置く
        List<Runnable> prologue = new ArrayList<>();
        List<Integer> slots = planOperandSlots(statement, prologue);
        if (slots == null) {
            return;
        }
        List<Runnable> perTarget = new ArrayList<>(prologue);
        for (Statement.Arithmetic.Target target : statement.targets()) {
            Runnable planned = planCheckedTarget(statement, target, flag, slots);
            if (planned == null) {
                return;
            }
            perTarget.add(planned);
        }
        floatingArithmetic = false;
        planSizeErrorBranch(perTarget, statement.sizeError(), flag, body);
    }

    /**
     * 計算のあとに条件を見る形を組み立てる。
     *
     * <p>旗は<b>計算の全体で 1 つ</b>である。受取項目が複数あっても、
     * {@code CORRESPONDING} で組が複数あっても、条件文を通るのは 1 度だけである。
     */
    private void planSizeErrorBranch(List<Runnable> operations,
                                     Statement.Arithmetic.SizeError sizeError, int flag,
                                     List<Runnable> body) {
        List<Runnable> onError = planStatements(sizeError.onError());
        List<Runnable> otherwise = planStatements(sizeError.otherwise());

        body.add(() -> {
            run.visitInsn(Opcodes.ICONST_0);
            run.visitVarInsn(Opcodes.ISTORE, flag);
            operations.forEach(Runnable::run);

            Label noError = new Label();
            Label end = new Label();
            run.visitVarInsn(Opcodes.ILOAD, flag);
            run.visitJumpInsn(Opcodes.IFEQ, noError);
            onError.forEach(Runnable::run);
            run.visitJumpInsn(Opcodes.GOTO, end);
            run.visitLabel(noError);
            otherwise.forEach(Runnable::run);
            run.visitLabel(end);
        });
    }

    /**
     * {@code DIVIDE ... REMAINDER} を組み立てる。
     *
     * <p>商と剰余は<b>どちらも書き込む前に求める</b>。商を先に書き込むと、割られる側が
     * 商の受取項目と同じだったときに剰余が狂う。
     *
     * <p>剰余は切り捨てた商から求める。商に {@code ROUNDED} を書いても、剰余の計算に使う
     * 商は丸めない。丸めた商から求めると、商と剰余を足し戻したときに元の値にならない。
     */
    private void planDivideRemainder(Statement.DivideRemainder statement, List<Runnable> body) {
        Runnable dividend = planSourceDecimal(statement.dividend(), statement.origin());
        Runnable divisor = planSourceDecimal(statement.divisor(), statement.origin());
        Picture quotientPicture = statement.quotient().reference().item().picture();
        if (isFloating(statement.dividend()) || isFloating(statement.divisor())
                || isFloating(statement.quotient().reference())
                || isFloating(statement.remainder().reference())) {
            // Language Reference "DIVIDE statement": REMAINDER の書き方に浮動小数点は書けない
            report(statement.origin(), "DIVIDE ... REMAINDER does not allow floating-point items");
            return;
        }
        if (dividend == null || divisor == null || quotientPicture == null) {
            return;
        }
        int quotientScale = quotientPicture.scale();
        String rounding = statement.quotient().rounded()
                ? "NEAREST_AWAY_FROM_ZERO"
                : "TRUNCATION";

        int quotient = local("quotient", DECIMAL);
        int remainder = local("remainder", DECIMAL);
        Runnable compute = () -> {
            dividend.run();
            divisor.run();
            push(quotientScale);
            loadRounding(rounding);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "divide",
                    "(" + DECIMAL + DECIMAL + "I" + Type.getDescriptor(CobolRounding.class) + ")"
                            + DECIMAL, false);
            run.visitVarInsn(Opcodes.ASTORE, quotient);
            dividend.run();
            divisor.run();
            push(quotientScale);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "remainder",
                    "(" + DECIMAL + DECIMAL + "I)" + DECIMAL, false);
            run.visitVarInsn(Opcodes.ASTORE, remainder);
        };

        if (!statement.isChecked()) {
            Runnable storeQuotient = planStore(statement.quotient().reference(),
                    () -> run.visitVarInsn(Opcodes.ALOAD, quotient), rounding, statement.origin());
            Runnable storeRemainder = planStore(statement.remainder().reference(),
                    () -> run.visitVarInsn(Opcodes.ALOAD, remainder),
                    statement.remainder().rounded() ? "NEAREST_AWAY_FROM_ZERO" : "TRUNCATION",
                    statement.origin());
            if (storeQuotient == null || storeRemainder == null) {
                return;
            }
            Runnable uncheckedDivision = () -> {
                compute.run();
                storeQuotient.run();
                storeRemainder.run();
            };
            body.add(zeusCompatibility ? continueAfterZeroDivide(uncheckedDivision) : uncheckedDivision);
            return;
        }
        planCheckedDivideRemainder(statement, compute, quotient, remainder, body);
    }

    /**
     * {@code ON SIZE ERROR} つきの {@code DIVIDE ... REMAINDER}。
     *
     * <p>0 除算は商と剰余の<b>どちらの計算でも</b>起きる。計算をまとめて {@code try} で囲み、
     * ランタイムが投げる {@code DecimalDivideException} を条件へ読み替える。
     *
     * <p>商が受取項目に収まらなければ<b>剰余も書き込まない</b>。入らなかった商から求めた
     * 剰余に意味はないためである。剰余だけが収まらなければ、剰余だけが変わらずに残る。
     */
    private void planCheckedDivideRemainder(Statement.DivideRemainder statement, Runnable compute,
                                            int quotient, int remainder, List<Runnable> body) {
        int flag = local("sizeError", "Z");
        Runnable storeQuotient = planCheckedStore(statement.quotient(), quotient, flag,
                statement.origin());
        Runnable storeRemainder = planCheckedStore(statement.remainder(), remainder, flag,
                statement.origin());
        if (storeQuotient == null || storeRemainder == null) {
            return;
        }
        List<Runnable> operations = List.of(() -> {
            Label start = new Label();
            Label caught = new Label();
            Label handler = new Label();
            Label computed = new Label();
            run.visitTryCatchBlock(start, caught, handler,
                    Type.getInternalName(DecimalDivideException.class));
            run.visitLabel(start);
            compute.run();
            run.visitLabel(caught);
            run.visitJumpInsn(Opcodes.GOTO, computed);
            run.visitLabel(handler);
            run.visitInsn(Opcodes.POP);
            run.visitInsn(Opcodes.ICONST_1);
            run.visitVarInsn(Opcodes.ISTORE, flag);
            run.visitInsn(Opcodes.ACONST_NULL);
            run.visitVarInsn(Opcodes.ASTORE, quotient);
            run.visitInsn(Opcodes.ACONST_NULL);
            run.visitVarInsn(Opcodes.ASTORE, remainder);
            run.visitLabel(computed);

            // 0 除算なら受取項目には触れない
            Label stored = new Label();
            run.visitVarInsn(Opcodes.ILOAD, flag);
            run.visitJumpInsn(Opcodes.IFNE, stored);
            storeQuotient.run();
            // 商が収まらなければ剰余も書かない。入らなかった商から求めた剰余に意味はない
            run.visitVarInsn(Opcodes.ILOAD, flag);
            run.visitJumpInsn(Opcodes.IFNE, stored);
            storeRemainder.run();
            run.visitLabel(stored);
        });
        planSizeErrorBranch(operations, statement.sizeError(), flag, body);
    }

    /**
     * 1 つの {@code ON SIZE ERROR} を分け合う算術文の集まりを組み立てる。
     *
     * <p>指定がなければ、ただ順に出すだけである。指定があれば<b>旗を 1 つだけ作り</b>、
     * すべての計算で共有する。組ごとに条件文を通ってしまわないようにするためである。
     */
    private void planArithmeticGroup(Statement.ArithmeticGroup group, List<Runnable> body) {
        if (group.sizeError() == null) {
            group.operations().forEach(operation -> planArithmetic(operation, body));
            return;
        }
        int flag = local("sizeError", "Z");
        List<Runnable> operations = new ArrayList<>();
        for (Statement.Arithmetic operation : group.operations()) {
            List<Integer> slots = planOperandSlots(operation, operations);
            if (slots == null) {
                return;
            }
            Runnable planned =
                    planCheckedTarget(operation, operation.targets().get(0), flag, slots);
            if (planned == null) {
                return;
            }
            operations.add(planned);
        }
        planSizeErrorBranch(operations, group.sizeError(), flag, body);
    }

    private Runnable planCheckedTarget(Statement.Arithmetic statement,
                                       Statement.Arithmetic.Target target, int flag,
                                       List<Integer> slots) {
        DataItem item = target.reference().item();
        int scale = item.picture() == null ? 0 : item.picture().scale();
        String rounding = target.rounded() || floatingArithmetic ? "NEAREST_AWAY_FROM_ZERO" : "TRUNCATION";
        Runnable read = statement.accumulate() == null
                ? () -> { }
                : planReadReceiver(target.reference(), statement.origin());
        if (read == null) {
            return null;
        }
        int result = local("result", DECIMAL);
        Runnable store = planCheckedStore(target, result, flag, statement.origin());
        if (store == null) {
            return null;
        }

        int folded = local("operands", DECIMAL);
        Runnable fold = operatorOf(statement.fold(), scale, rounding);
        Runnable accumulate = operatorOf(statement.accumulate(), scale, rounding);
        boolean foldDivides = statement.fold() == Statement.Arithmetic.Operator.DIVIDE;
        boolean accumulateDivides =
                statement.accumulate() == Statement.Arithmetic.Operator.DIVIDE;

        return () -> {
            Label failed = new Label();
            Label done = new Label();
            if (foldDivides) {
                // 2 個目以降が除数になる
                for (int i = 1; i < slots.size(); i++) {
                    emitZeroCheck(slots.get(i), failed);
                }
            }
            for (int i = 0; i < slots.size(); i++) {
                run.visitVarInsn(Opcodes.ALOAD, slots.get(i));
                if (i > 0) {
                    fold.run();
                }
            }
            run.visitVarInsn(Opcodes.ASTORE, folded);
            if (accumulateDivides) {
                emitZeroCheck(folded, failed);
            }

            if (statement.accumulate() != null) {
                read.run();
                run.visitVarInsn(Opcodes.ALOAD, folded);
                accumulate.run();
            } else {
                run.visitVarInsn(Opcodes.ALOAD, folded);
            }
            run.visitVarInsn(Opcodes.ASTORE, result);
            store.run();
            run.visitJumpInsn(Opcodes.GOTO, done);
            run.visitLabel(failed);
            run.visitInsn(Opcodes.ICONST_1);
            run.visitVarInsn(Opcodes.ISTORE, flag);
            run.visitLabel(done);
        };
    }

    /** 除数が 0 なら {@code failed} へ飛ぶ。 */
    private void emitZeroCheck(int slot, Label failed) {
        run.visitVarInsn(Opcodes.ALOAD, slot);
        run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "isZero", "(" + DECIMAL + ")Z", false);
        run.visitJumpInsn(Opcodes.IFNE, failed);
    }

    /**
     * 被演算子を<b>1 度だけ</b>読んで局所変数へ取る命令を {@code body} へ積む
     * (要件 FR-043、規格 6.11.4 GR2)。
     *
     * <p>受取項目が被演算子でもあることがある。
     *
     * <pre>
     * DIVIDE B INTO A GIVING R1 A ROUNDED R2 R3
     * </pre>
     *
     * <p>2 つ目の受取項目が {@code A} を書き換える。そのあとで {@code A} を読み直すと、
     * 3 つ目からは<b>別の計算</b>になる。規格は被演算子を文の実行前に評価すると決めて
     * いる。NC172A / NC173A がこの形を 32 通り確かめている。
     *
     * @return 被演算子ごとの局所変数の番号。読めなければ {@code null}
     */
    private List<Integer> planOperandSlots(Statement.Arithmetic statement, List<Runnable> body) {
        List<Integer> slots = new ArrayList<>();
        List<Runnable> loads = new ArrayList<>();
        for (Operand operand : statement.operands()) {
            Runnable push = planSourceDecimal(operand, statement.origin());
            if (push == null) {
                return null;
            }
            int slot = local("operand", DECIMAL);
            slots.add(slot);
            loads.add(() -> {
                push.run();
                run.visitVarInsn(Opcodes.ASTORE, slot);
            });
        }
        body.add(() -> loads.forEach(Runnable::run));
        return slots;
    }

    /** 控えておいた被演算子を左から畳む命令を積む。 */
    private void planFold(Statement.Arithmetic statement, List<Integer> slots,
                          List<Runnable> value, int scale, String rounding) {
        for (int i = 0; i < slots.size(); i++) {
            int slot = slots.get(i);
            value.add(() -> run.visitVarInsn(Opcodes.ALOAD, slot));
            if (i > 0) {
                value.add(operatorOf(statement.fold(), scale, rounding));
            }
        }
    }

    /** 2 項演算の命令。浮動小数点で評価するかは、出すときでなく<b>組み立てるとき</b>に決める。 */
    private Runnable operatorOf(Statement.Arithmetic.Operator operator, int scale, String rounding) {
        if (!floatingArithmetic || operator == null) {
            return () -> emitOperator(operator, scale, rounding);
        }
        char symbol = switch (operator) {
            case ADD -> '+';
            case SUBTRACT -> '-';
            case MULTIPLY -> '*';
            case DIVIDE -> '/';
        };
        return () -> emitFloatOperator(symbol);
    }

    private void emitOperator(Statement.Arithmetic.Operator operator, int scale, String rounding) {
        if (operator == Statement.Arithmetic.Operator.DIVIDE) {
            push(scale);
            loadRounding(rounding);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "divide",
                    "(" + DECIMAL + DECIMAL + "I" + Type.getDescriptor(CobolRounding.class) + ")"
                            + DECIMAL, false);
            return;
        }
        String name = switch (operator) {
            case ADD -> "add";
            case SUBTRACT -> "subtract";
            case MULTIPLY -> "multiply";
            case DIVIDE -> throw new IllegalStateException("handled above");
        };
        run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, name,
                "(" + DECIMAL + DECIMAL + ")" + DECIMAL, false);
    }

    private void loadRounding(String name) {
        run.visitFieldInsn(Opcodes.GETSTATIC, Type.getInternalName(CobolRounding.class), name,
                Type.getDescriptor(CobolRounding.class));
    }

    // ---- 位置と長さ ----

    /**
     * 参照の位置を {@code int} として積む命令。
     *
     * <p>添字がすべて定数なら定数を積むだけである。データ項目で書いた添字が混ざれば、
     * <b>定数の分をまとめてから、変数の分を実行時に足す</b>。
     *
     * <pre>
     * 位置 = 項目の変位 + Σ (添字 - 1) x その表の 1 回分の長さ
     * </pre>
     */
    /**
     * 記憶域と、その中の位置を<b>この順に</b>積む命令。
     *
     * <p>ランタイムの入口はどれも「記憶域」「位置」をこの順で取る。1 つの組にしてあるので、
     * <b>記憶域が項目ごとに違っても</b>呼び出し側は変わらない。
     *
     * <p>連絡節の項目は記憶域を持たない。呼ぶ側から渡された領域が実体であり、
     * 記憶域も位置もその領域から取る。
     */
    /**
     * 連絡節の 01 レベルが、渡された引数の何番目か。
     *
     * <p>{@code REDEFINES} で重ねた 01 は {@code USING} に並ばない。<b>重ねる先が
     * 同じ領域を指している</b>ので、その引数を使う (IC237A が
     * 「01 L-A1 REDEFINES L-A」と書いている)。重ねた項目をさらに重ねることもできるので、
     * 名前をたどる。
     *
     * @return 見つからなければ {@code -1}
     */
    private int parameterIndexOf(DataItem record) {
        DataItem base = record;
        for (DataItem current = record; current != null; current = redefined(current)) {
            int index = parameters.indexOf(current);
            if (index >= 0) {
                return index;
            }
            base = current;
        }
        // USING に並ばない連絡節の 01 は、SET ADDRESS OF で番地を置く枠を使う (設計 85 §6、暫定判断 P-150)。
        // 番地を置かずに参照すれば枠が空なので、実行時に S0C4 で止まる
        int unlisted = unlistedLinkageRecords().indexOf(base);
        return unlisted < 0 ? -1 : parameters.size() + unlisted;
    }

    /**
     * LOCAL-STORAGE の範囲。{@code [0]} が始まり、{@code [1]} が長さ。無ければ {@code null}。
     *
     * <p>LOCAL-STORAGE は<b>呼び出しのたびに作り直す</b>記憶域である (Enterprise COBOL
     * 言語解説書の LOCAL-STORAGE SECTION: 呼び出しごとに割り当てられ、VALUE 句の値で
     * 初期化され、戻るときに解放される)。再帰した呼び出しはそれぞれ自分の写しを持つ。
     * 以前は WORKING-STORAGE と同じ 1 つの場所に置いていたので、前の呼び出しの値が残り、
     * 再帰が外側の値を壊していた (ZCVS の ZP101A・ZP102A・ZP109A・ZP112A で見つかった)。
     *
     * <p>初期イメージの上では WORKING-STORAGE と同じ並びの中に居場所を持つ。呼び出しの
     * たびにその範囲だけを写し、引数の枠の後ろの枠に置く。段落のメソッドは枠の配列を
     * 持ち回るので、枠に置けば<b>呼び出しごとの記憶域</b>になる。
     */
    private int[] localStorageRange() {
        if (layout == null) {
            return null;
        }
        int from = Integer.MAX_VALUE;
        int to = -1;
        for (DataItem record : layout.records()) {
            if (record.section() == DataSection.LOCAL_STORAGE) {
                from = Math.min(from, record.base());
                to = Math.max(to, record.base() + record.totalLength());
            }
        }
        return to < 0 ? null : new int[] {from, to - from};
    }

    /** LOCAL-STORAGE を置く枠の番号。連絡節の枠のうしろである。 */
    private int localStorageSlot() {
        return parameters.size() + unlistedLinkageRecords().size();
    }

    /** {@code local} 番の局所変数にある枠の配列へ、作りたての LOCAL-STORAGE を足す。 */
    private void emitLocalStorage(MethodVisitor method, int local) {
        int[] range = localStorageRange();
        if (range == null) {
            return;
        }
        method.visitVarInsn(Opcodes.ALOAD, local);
        emitInt(method, localStorageSlot());
        method.visitFieldInsn(Opcodes.GETSTATIC, internal, "INITIAL", "[B");
        emitInt(method, range[0]);
        emitInt(method, range[1]);
        method.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "withLocalStorage",
                "([L" + DATA_VIEW + ";I[BII)[L" + DATA_VIEW + ";", false);
        method.visitVarInsn(Opcodes.ASTORE, local);
    }

    /** USING に並ばない連絡節の 01。REDEFINES は重ねる先の枠を使うので数えない。 */
    private List<DataItem> unlistedLinkageRecords() {
        if (layout == null) {
            return List.of();
        }
        List<DataItem> unlisted = new ArrayList<>();
        for (DataItem record : layout.records()) {
            if (record.section() == DataSection.LINKAGE && !parameters.contains(record)
                    && record.redefinesName() == null) {
                unlisted.add(record);
            }
        }
        return unlisted;
    }

    private void planAllocate(Statement.Allocate statement, List<Runnable> body) {
        DataItem record = statement.record();
        Origin origin = statement.origin();
        int index = record == null ? -1 : parameterIndexOf(record);
        if (record != null && index < 0) {
            report(origin, "ALLOCATE requires a LINKAGE SECTION slot: " + describe(record));
            return;
        }
        Runnable size;
        if (record == null) {
            Expression count = statement.characters();
            size = planExpression(count, IntermediateDigits.of(count, List.of(), arithmeticDigits), origin);
        } else {
            size = planSourceDecimal(new Operand.Literal(
                    new LiteralValue.Number(Decimal.of(java.math.BigInteger.valueOf(record.length()), 0),
                            Integer.toString(record.length()))), origin);
        }
        if (size == null) return;
        Runnable returning = statement.returning() == null ? () -> {
            run.visitInsn(Opcodes.ACONST_NULL);
            push(0);
        } : planAddress(statement.returning(), origin);
        if (returning == null) return;
        byte[] initial = record == null || !statement.initialized() ? null : linkageInitialImages.get(record);
        String image = initial == null ? null : bytesConstant(initial);
        body.add(() -> {
            run.visitVarInsn(Opcodes.ALOAD, 2);
            run.visitVarInsn(Opcodes.ALOAD, ARGUMENTS_LOCAL);
            push(index);
            size.run();
            if (image == null) {
                run.visitInsn(Opcodes.ACONST_NULL);
            } else {
                run.visitFieldInsn(Opcodes.GETSTATIC, internal, image, "[B");
            }
            returning.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "allocate",
                    "(" + CONTEXT + "[L" + DATA_VIEW + ";I" + DECIMAL + "[BL" + STORAGE + ";I)V",
                    false);
        });
    }

    private void planFree(Statement.Free statement, List<Runnable> body) {
        for (DataReference pointer : statement.pointers()) {
            Runnable address = planAddress(pointer, statement.origin());
            if (address == null) return;
            body.add(() -> {
                run.visitVarInsn(Opcodes.ALOAD, 2);
                address.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "free",
                        "(" + CONTEXT + "L" + STORAGE + ";I)V", false);
            });
        }
    }

    /** SET ADDRESS OF (設計 85 §6、暫定判断 P-150)。連絡節の 01 の枠を、番地が指す記憶域の view に替える。 */
    private void planSetAddress(Statement.SetAddress statement, List<Runnable> body) {
        for (DataItem record : statement.records()) {
            int index = parameterIndexOf(record);
            if (index < 0) {
                report(statement.origin(), "SET ADDRESS OF requires a LINKAGE SECTION record: " + describe(record));
                return;
            }
            String item = describe(record);
            int length = record.length();
            Runnable value;
            if (statement.pointer() != null) {
                Runnable pointer = planAddress(statement.pointer(), statement.origin());
                if (pointer == null) {
                    return;
                }
                value = () -> {
                    run.visitVarInsn(Opcodes.ALOAD, 2);
                    pointer.run();
                    pushItemLength(record, length);
                    run.visitLdcInsn(item);
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "addressed",
                            "(" + CONTEXT + "L" + STORAGE + ";IILjava/lang/String;)L" + DATA_VIEW + ";", false);
                };
            } else if (statement.addressOf() != null) {
                Runnable target = planAddress(statement.addressOf(), statement.origin());
                if (target == null) {
                    return;
                }
                value = () -> {
                    target.run();
                    pushItemLength(record, length);
                    run.visitLdcInsn(item);
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "addressView",
                            "(L" + STORAGE + ";IILjava/lang/String;)L" + DATA_VIEW + ";", false);
                };
            } else {
                value = () -> run.visitInsn(Opcodes.ACONST_NULL);
            }
            body.add(() -> {
                run.visitVarInsn(Opcodes.ALOAD, ARGUMENTS_LOCAL);
                push(index);
                value.run();
                run.visitInsn(Opcodes.AASTORE);
            });
        }
    }

    /** SET 手続きポインタ TO ENTRY。入口の名前に振った番号を置く。 */
    private void planSetEntry(Statement.SetEntry statement, List<Runnable> body) {
        Runnable name = planCallTarget(statement.target(), statement.origin());
        if (name == null) {
            return;
        }
        String descriptor = "(L" + STORAGE + ";II" + CONTEXT
                + (statement.target() instanceof Operand.Literal ? "Ljava/lang/String;" : "[B")
                + ")V";
        for (DataReference pointer : statement.pointers()) {
            Runnable target = planAddress(pointer, statement.origin());
            if (target == null) {
                return;
            }
            int length = pointer.item().entryPointerBytes();
            body.add(() -> {
                target.run();
                push(length);
                run.visitVarInsn(Opcodes.ALOAD, 2);
                name.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "setEntry", descriptor, false);
            });
        }
    }

    /** SET POINTER UP BY / DOWN BY。POINTER の 4 byte を番地として進める。 */
    private void planStepPointer(Statement.StepPointer statement, List<Runnable> body) {
        Runnable amount = planSourceDecimal(statement.amount(), statement.origin());
        if (amount == null) {
            return;
        }
        for (DataReference pointer : statement.pointers()) {
            Runnable target = planAddress(pointer, statement.origin());
            if (target == null) {
                return;
            }
            body.add(() -> {
                target.run();
                amount.run();
                push(statement.down() ? 1 : 0);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "stepPointer",
                        "(L" + STORAGE + ";I" + DECIMAL + "I)V", false);
            });
        }
    }

    /** SET POINTER TO ADDRESS OF (設計 85 §6、暫定判断 P-150)。項目の位置に振った番号を POINTER に置く。 */
    private void planSetPointer(Statement.SetPointer statement, List<Runnable> body) {
        DataItem addressed = statement.addressOf().item();
        if (addressed.section() == DataSection.LINKAGE && addressed == addressed.record()
                && parameterIndexOf(addressed) >= 0) {
            // 連絡節の 01 の番地は、渡されていなければ (OMITTED、SET ADDRESS OF ... TO NULL)
            // NULL である。「渡されたか」を調べる書き方なので、打ち切らずに NULL を置く
            int index = parameterIndexOf(addressed);
            for (DataReference pointer : statement.pointers()) {
                Runnable target = planAddress(pointer, statement.origin());
                if (target == null) {
                    return;
                }
                body.add(() -> {
                    target.run();
                    run.visitVarInsn(Opcodes.ALOAD, 2);
                    run.visitVarInsn(Opcodes.ALOAD, ARGUMENTS_LOCAL);
                    push(index);
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "setAddressOfLinkage",
                            "(L" + STORAGE + ";I" + CONTEXT + "[L" + DATA_VIEW + ";I)V", false);
                });
            }
            return;
        }
        Runnable source = planAddress(statement.addressOf(), statement.origin());
        if (source == null) {
            return;
        }
        for (DataReference pointer : statement.pointers()) {
            Runnable target = planAddress(pointer, statement.origin());
            if (target == null) {
                return;
            }
            body.add(() -> {
                target.run();
                run.visitVarInsn(Opcodes.ALOAD, 2);
                source.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "setAddressOf",
                        "(L" + STORAGE + ";I" + CONTEXT + "L" + STORAGE + ";I)V", false);
            });
        }
    }

    private DataItem redefined(DataItem item) {
        if (item.redefinesName() == null) {
            return null;
        }
        for (DataItem candidate : parameters) {
            if (item.redefinesName().equals(candidate.name())) {
                return candidate;
            }
        }
        for (DataItem candidate : layout.all()) {
            if (candidate.record() == candidate && item.redefinesName().equals(candidate.name())) {
                return candidate;
            }
        }
        return null;
    }

    private Runnable planAddress(DataReference reference, Origin origin) {
        if (reference.item().isDynamic()) {
            report(origin, "a dynamic-length item cannot be used as a fixed storage area: "
                    + reference.item().name());
            return null;
        }
        return planFixedAddress(reference, origin);
    }

    private Runnable planDynamicField(DataReference reference, Origin origin) {
        DataReference descriptor = new DataReference(reference.item(), List.of(), null, origin);
        Runnable address = planFixedAddress(descriptor, origin);
        return address == null ? null : () -> {
            address.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, DYNAMIC_FIELD, "at",
                    "(L" + STORAGE + ";I)L" + DYNAMIC_FIELD + ";", false);
        };
    }

    private Runnable planDynamicSlice(DataReference reference, Origin origin) {
        DataReference.RefMod refMod = reference.refMod();
        if (refMod == null) return () -> { };
        Runnable start = planSubscriptValue(refMod.leftmost(), origin);
        Runnable count = refMod.length() == null ? () -> push(0) : planSubscriptValue(refMod.length(), origin);
        return start == null || count == null ? null : () -> {
            start.run();
            count.run();
            push(refMod.length() == null ? 1 : 0);
        };
    }

    private Runnable planDynamicLength(DataReference reference, Origin origin) {
        return planDynamicRead(reference, origin, "length", DECIMAL);
    }

    private Runnable planDynamicRead(DataReference reference, Origin origin, String method, String result) {
        Runnable field = planDynamicField(reference, origin);
        Runnable slice = planDynamicSlice(reference, origin);
        return field == null || slice == null ? null : () -> {
            field.run();
            slice.run();
            String arguments = reference.refMod() == null ? "()" : "(IIZ)";
            run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, DYNAMIC_FIELD, method, arguments + result, false);
        };
    }

    private Runnable planFixedAddress(DataReference reference, Origin origin) {
        Runnable offset = planOffset(reference, origin);
        if (offset == null) {
            return null;
        }
        DataItem record = reference.item().record();
        if (record.section() == DataSection.SPECIAL_REGISTER) {
            // 実行の全体で 1 つの置き場を指す。呼ぶ側と呼ばれる側が同じものを見る
            return () -> {
                run.visitVarInsn(Opcodes.ALOAD, 2);
                run.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                        Type.getInternalName(ProgramContext.class), "registers",
                        "()L" + STORAGE + ";", false);
                offset.run();
            };
        }
        if (record.section() == DataSection.CICS_EIB) {
            return () -> {
                run.visitVarInsn(Opcodes.ALOAD, 2);
                run.visitMethodInsn(Opcodes.INVOKESTATIC,
                        Type.getInternalName(CicsRuntimeOps.class), "eibStorage",
                        "(L" + Type.getInternalName(ProgramContext.class) + ";)L" + STORAGE + ";",
                        false);
                offset.run();
            };
        }
        if (record.section() == DataSection.LOCAL_STORAGE && localStorageRange() != null) {
            // 呼び出しごとの記憶域。枠に置いた写しの中の位置になる
            int slot = localStorageSlot();
            int from = localStorageRange()[0];
            return () -> {
                run.visitVarInsn(Opcodes.ALOAD, ARGUMENTS_LOCAL);
                push(slot);
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "localStorage",
                        "([L" + DATA_VIEW + ";I)L" + STORAGE + ";", false);
                offset.run();
                push(from);
                run.visitInsn(Opcodes.ISUB);
            };
        }
        if (record.section() != DataSection.LINKAGE) {
            return () -> {
                run.visitVarInsn(Opcodes.ALOAD, 1);
                offset.run();
            };
        }
        int index = parameterIndexOf(record);
        if (index < 0) {
            report(origin, "a LINKAGE SECTION item is not listed in PROCEDURE DIVISION USING: "
                    + describe(record));
            return null;
        }
        String item = describe(record);
        return () -> {
            emitArgument(index, item);
            run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, DATA_VIEW, "storage",
                    "()L" + Type.getInternalName(Storage.class) + ";", false);
            // 渡された領域の始まりからの位置になる
            emitArgument(index, item);
            run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, DATA_VIEW, "offset", "()I", false);
            offset.run();
            run.visitInsn(Opcodes.IADD);
        };
    }

    /**
     * {@code USING} の {@code index} 番目に渡された領域を積む。
     *
     * <p>配列から直に取らずランタイムを通すのは、<b>渡されていないときに打ち切る</b>ため
     * である。ホストではその場合の中身が定まらず、運が悪ければ {@code S0C4} で終わり、
     * 運がよければ誤った値のまま処理が進む (要件 FR-141)。
     */
    private void emitArgument(int index, String item) {
        run.visitVarInsn(Opcodes.ALOAD, 2);
        run.visitVarInsn(Opcodes.ALOAD, ARGUMENTS_LOCAL);
        push(index);
        run.visitLdcInsn(item);
        run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "linkage",
                "(" + CONTEXT + "[L" + DATA_VIEW + ";ILjava/lang/String;)L" + DATA_VIEW + ";", false);
    }

    /**
     * 参照の位置。可変長の表のうしろにある項目は、表の<b>いまの個数</b>のぶんだけ前へ詰まる。
     *
     * <p>{@code OCCURS DEPENDING ON} の表のあとに同じレコードの項目が続くと、その項目は
     * <b>位置が変わる項目</b>になる (Enterprise COBOL 言語解説書の「複合 OCCURS DEPENDING
     * ON」、variably located item)。表が縮めば前へ詰まり、伸びればうしろへずれる。
     * 以前はいちばん大きい形の位置に固定していたので、表を縮めると表とうしろの項目の
     * あいだに隙間ができ、群として送り出したときにうしろの項目が切れていた
     * (ZCVS の ZD113A で見つかった)。
     *
     * <p>85 規格は可変長の表をレコードの最後に置くことを求めているので、規格どおりの
     * プログラムではここを通っても何も変わらない。
     */
    private Runnable planOffset(DataReference reference, Origin origin) {
        Runnable fixed = planStaticOffset(reference, origin);
        List<DataItem> tables = precedingDependingTables(reference.item());
        if (fixed == null || tables.isEmpty()) {
            return fixed;
        }
        List<Runnable> shrink = new ArrayList<>();
        for (DataItem table : tables) {
            DataItem counter = table.occursDepending();
            String field = numericItemConstant(counter, origin);
            Runnable address = planAddress(
                    new DataReference(counter, List.of(), null, origin), origin);
            if (field == null || address == null) {
                return null;
            }
            int max = table.occurs();
            int element = table.length();
            shrink.add(() -> {
                // (最大回数 - いまの回数) × 1 個分だけ前へ
                push(max);
                run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, NUMERIC_ITEM);
                address.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "readInteger",
                        "(" + NUMERIC_ITEM + "L" + STORAGE + ";I)I", false);
                run.visitInsn(Opcodes.ISUB);
                push(element);
                run.visitInsn(Opcodes.IMUL);
                run.visitInsn(Opcodes.ISUB);
            });
        }
        return () -> {
            fixed.run();
            shrink.forEach(Runnable::run);
        };
    }

    /**
     * その項目より<b>前に</b>ある、同じレコードの可変長の表。
     *
     * <p>項目から上へたどり、それぞれの段で自分より前に並ぶ兄弟の中の表を集める。
     * 自分を含む表 (祖先) は数えない——それは添字が決める。別の可変長の表の中にある
     * 表も数えない。1 個分の長さ自体が変わるので、ここの式では表せない。
     */
    static List<DataItem> precedingDependingTables(DataItem item) {
        List<DataItem> tables = new ArrayList<>();
        for (DataItem current = item; current.parent() != null; current = current.parent()) {
            for (DataItem sibling : current.parent().children()) {
                if (sibling == current) {
                    break;
                }
                if (sibling.redefinesName() == null) {
                    collectTopDependingTables(sibling, tables);
                }
            }
        }
        return tables;
    }

    static void collectTopDependingTables(DataItem item, List<DataItem> tables) {
        if (item.occursDepending() != null) {
            tables.add(item);
            return;
        }
        for (DataItem child : item.children()) {
            collectTopDependingTables(child, tables);
        }
    }

    private Runnable planStaticOffset(DataReference reference, Origin origin) {
        OptionalInt constant = reference.absoluteOffset();
        if (constant.isPresent()) {
            int value = constant.getAsInt();
            return () -> pushItemOffset(reference.item(), value);
        }

        List<DataItem> tables = DataReference.tableChain(reference.item());
        int fixed = reference.item().record().base() + reference.item().offset();
        List<Runnable> variable = new ArrayList<>();
        for (int i = 0; i < tables.size(); i++) {
            DataReference.Subscript subscript = reference.subscripts().get(i);
            int unit = tables.get(i).length();
            if (subscript instanceof DataReference.Subscript.Constant value) {
                fixed += (value.value() - 1) * unit;
                continue;
            }
            DataReference.Subscript.Variable given =
                    (DataReference.Subscript.Variable) subscript;
            Runnable push = planSourceDecimal(new Operand.Reference(given.reference()), origin);
            if (push == null) {
                return null;
            }
            DataItem table = tables.get(i);
            variable.add(() -> {
                push.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "toInt", "(" + DECIMAL + ")I", false);
                // 相対指定のずれは、範囲を確かめる前に足す。確かめるのは足したあとの値である
                addOffset(given.offset());
                emitSubscriptCheck(table);
                run.visitInsn(Opcodes.ICONST_1);
                run.visitInsn(Opcodes.ISUB);
                pushItemLength(table, unit);
                run.visitInsn(Opcodes.IMUL);
                run.visitInsn(Opcodes.IADD);
            });
        }
        if (reference.refMod() != null) {
            Runnable leftmost = planRefModLeftmost(reference, origin);
            if (leftmost == null) {
                return null;
            }
            if (reference.refMod().leftmost() instanceof DataReference.Subscript.Constant value) {
                fixed += (value.value() - 1) * reference.characterWidth();
            } else {
                variable.add(leftmost);
            }
        }
        int base = fixed;
        return () -> {
            pushItemOffset(reference.item(), base);
            variable.forEach(Runnable::run);
        };
    }

    private void pushItemOffset(DataItem item, int offset) {
        if (javaNames == null || item.name() == null) {
            push(offset);
            return;
        }
        int base = item.record().base() + item.offset();
        pushNamedInt("OFFSET_" + javaNames.item(item), base);
        addOffset(offset - base);
    }

    private void pushItemLength(DataItem item, int length) {
        if (javaNames == null || item.name() == null || length != item.length()) {
            push(length);
        } else {
            pushNamedInt("LENGTH_" + javaNames.item(item), length);
        }
    }

    private void pushNamedInt(String name, int value) {
        pushNamedInt(run, name, value);
    }

    private void declareNamedInt(String name, int value) {
        if (javaNames.declareField(name)) {
            writer.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                    name, "I", null, value).visitEnd();
        }
    }

    private void pushNamedInt(MethodVisitor method, String name, int value) {
        declareNamedInt(name, value);
        method.visitFieldInsn(Opcodes.GETSTATIC, internal, name, "I");
    }

    /**
     * 表の回数を積む命令。
     *
     * <p>{@code OCCURS ... DEPENDING ON} を書いた表では、いま何個あるかは<b>実行時に
     * しか決まらない</b>。記憶域は最大の回数で取ってあるので、最大まで走ると
     * まだ入っていない場所を読んで「見つかった」と言ってしまう (NC235A)。
     *
     * @param occurs    書かれた最大の回数
     * @param depending {@code DEPENDING ON} の項目。無ければ {@code null}
     */
    private Runnable planOccurs(int occurs, DataReference depending, Origin origin) {
        if (depending == null) {
            return () -> push(occurs);
        }
        Runnable value = planSourceDecimal(new Operand.Reference(depending), origin);
        if (value == null) {
            return null;
        }
        return () -> {
            value.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "toInt", "(" + DECIMAL + ")I", false);
        };
    }

    /**
     * 添字の範囲検査を積む ({@code SSRANGE} 指定時のみ)。
     *
     * <p>検査は<b>積まれた値をそのまま返す</b>形にしてある。位置の計算の途中に挟むだけで
     * 済み、指定がないときの命令列がまったく変わらない。
     */
    private void emitSubscriptCheck(DataItem table) {
        if (!rangeChecks) {
            return;
        }
        push(table.occurs());
        run.visitLdcInsn(describe(table));
        run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "checkSubscript",
                "(IILjava/lang/String;)I", false);
    }

    /** 部分参照の範囲検査を積む ({@code SSRANGE} 指定時のみ)。 */
    private void emitRefModCheck(DataReference reference, Origin origin) {
        if (!rangeChecks) {
            return;
        }
        OptionalInt length = reference.constantLength();
        if (length.isEmpty()) {
            // 長さが定数でない形はそもそも生成できない (暫定判断 P-027)
            return;
        }
        // 範囲は字で確かめる。国字なら 1 字が 2 byte である
        push(length.getAsInt() / reference.characterWidth());
        push(reference.item().length() / reference.characterWidth());
        run.visitLdcInsn(describe(reference.item()));
        run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "checkRefMod",
                "(IIILjava/lang/String;)I", false);
    }

    /** 診断に出す項目の名前。無名項目は {@code FILLER} である。 */
    private static String describe(DataItem item) {
        return item.name() == null ? "FILLER" : item.name();
    }

    /** 部分参照の開始位置を、すでに積まれた位置へ足す命令。 */
    private Runnable planRefModLeftmost(DataReference reference, Origin origin) {
        if (reference.refMod().leftmost() instanceof DataReference.Subscript.Constant) {
            return () -> { };
        }
        // データ名 (と相対指定) でも算術式でも、値を int として積む道は同じである
        Runnable push = planSubscriptValue(reference.refMod().leftmost(), origin);
        if (push == null) {
            return null;
        }
        return () -> {
            push.run();
            emitRefModCheck(reference, origin);
            run.visitInsn(Opcodes.ICONST_1);
            run.visitInsn(Opcodes.ISUB);
            if (reference.characterWidth() != 1) {
                push(reference.characterWidth());
                run.visitInsn(Opcodes.IMUL);
            }
            run.visitInsn(Opcodes.IADD);
        };
    }

    /**
     * 参照の長さ。<b>長さは翻訳時に決まっていなければならない</b>。
     *
     * <p>長さそのものを翻訳時の値として使う道 (定数のバイト列を作る、編集の形を決める)
     * が引く。実行時に決まってよい道は {@link #planLength} を使う。
     */
    private OptionalInt lengthOf(DataReference reference, Origin origin) {
        OptionalInt length = reference.constantLength();
        if (length.isEmpty()) {
            report(origin, "a reference modification whose length is not a constant"
                    + " is not supported yet");
        }
        return length;
    }

    /**
     * 参照の長さを積む命令 (要件 FR-026、暫定判断 P-027)。
     *
     * <p>部分参照の長さは<b>データ項目で書ける</b>。{@code WS-A (1: WS-N)} の {@code WS-N}
     * は実行時にしか決まらない。ランタイムの演算はどれも長さを引数で受け取るので、
     * <b>定数を積むところを計算に差し替える</b>だけで通る。
     *
     * <p>長さを省いた {@code WS-A (WS-I:)} は「項目の終わりまで」であり、
     * 開始位置が実行時に決まればこれも実行時に決まる。
     *
     * @return 積む命令。組み立てられなければ {@code null}
     */
    /**
     * <b>送り出す</b>ときの長さ (要件 FR-020)。
     *
     * <p>可変長の表を含む群を送り出すときは、長さが<b>実行時に決まる</b>。いま何個
     * あるかまでしか送らない。受け取るときは違って<b>いちばん大きい形</b>を使う。
     * 規格がそう分けている。分けないと、受取側の古い個数で切ってしまう
     * (NC247A の MOV-TEST-F1-6)。
     */
    private Runnable planSendingLength(DataReference reference, Origin origin) {
        // 添字を書けば<b>1 個分</b>である。表そのものを添字なしで指したときだけ、
        // いま何個あるかで長さが決まる
        if (reference.refMod() == null && reference.subscripts().isEmpty()
                && hasDependingTable(reference.item())) {
            return planDescribedLength(reference.item(), origin);
        }
        return planLength(reference, origin);
    }

    private Runnable planLength(DataReference reference, Origin origin) {
        OptionalInt constant = reference.constantLength();
        if (constant.isPresent()) {
            int length = constant.getAsInt();
            return () -> pushItemLength(reference.item(), length);
        }
        DataReference.RefMod refMod = reference.refMod();
        int unit = reference.characterWidth();
        if (refMod.length() != null) {
            Runnable characters = planSubscriptValue(refMod.length(), origin);
            if (characters == null || unit == 1) {
                return characters;
            }
            return () -> {
                characters.run();
                push(unit);
                run.visitInsn(Opcodes.IMUL);
            };
        }
        // 長さの省略。項目の終わりまでなので「全体の長さ - (開始位置 - 1)」である
        Runnable leftmost = planSubscriptValue(refMod.leftmost(), origin);
        if (leftmost == null) {
            return null;
        }
        int whole = reference.item().length();
        return () -> {
            push(whole + unit);
            leftmost.run();
            if (unit != 1) {
                push(unit);
                run.visitInsn(Opcodes.IMUL);
            }
            run.visitInsn(Opcodes.ISUB);
        };
    }

    /** 添字 1 個の値を {@code int} として積む命令。 */
    private Runnable planSubscriptValue(DataReference.Subscript subscript, Origin origin) {
        if (subscript instanceof DataReference.Subscript.Constant value) {
            return () -> push(value.value());
        }
        if (subscript instanceof DataReference.Subscript.Computed computed) {
            // 部分参照の算術式。COMPUTE と同じ規則で評価し、整数部を位置にする
            Runnable value = planExpression(computed.expression(),
                    IntermediateDigits.of(computed.expression(), List.of(), arithmeticDigits), origin);
            if (value == null) {
                return null;
            }
            return () -> {
                value.run();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "toInt",
                        "(" + DECIMAL + ")I", false);
            };
        }
        if (!(subscript instanceof DataReference.Subscript.Variable given)) {
            report(origin, "ALL may not be written as a reference modification");
            return null;
        }
        Runnable push = planSourceDecimal(new Operand.Reference(given.reference()), origin);
        if (push == null) {
            return null;
        }
        return () -> {
            push.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "toInt", "(" + DECIMAL + ")I", false);
            addOffset(given.offset());
        };
    }

    // ---- 送出側 ----

    /** 送出側をバイト列として積む命令。 */
    private Runnable planSourceBytes(Operand source, Origin origin, int targetLength) {
        if (source instanceof Operand.Function function) {
            return planFunctionBytes(function);
        }
        if (source instanceof Operand.Literal literal) {
            byte[] bytes = literalBytes(literal.value(), targetLength);
            String field = bytesConstant(bytes);
            return () -> run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, "[B");
        }
        DataReference reference = ((Operand.Reference) source).reference();
        if (reference.item().isDynamic()) {
            return planDynamicRead(reference, origin, "read", "[B");
        }
        Runnable offset = planAddress(reference, origin);
        Runnable length = planSendingLength(reference, origin);
        if (offset == null || length == null) {
            return null;
        }
        return () -> {
            offset.run();
            length.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "read",
                    "(L" + STORAGE + ";II)[B", false);
        };
    }

    /** 送出側を {@link Decimal} として積む命令。 */
    private Runnable planSourceDecimal(Operand source, Origin origin) {
        if (source instanceof Operand.Function function) {
            return planFunctionDecimal(function);
        }
        if (source instanceof Operand.Literal literal) {
            Decimal value = decimalOf(literal.value(), origin);
            if (value == null) {
                return null;
            }
            String field = decimalConstant(value);
            return () -> run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, DECIMAL);
        }
        DataReference reference = ((Operand.Reference) source).reference();
        Runnable offset = planAddress(reference, origin);
        OptionalInt length = lengthOf(reference, origin);
        if (offset == null || length.isEmpty()) {
            return null;
        }
        if (DataCategory.of(reference) == DataCategory.NUMERIC_EDITED) {
            // 数字編集項目からは<b>編集を解いて</b>値を取り出す (de-editing)
            int scale = reference.item().picture() == null ? 0 : reference.item().picture().scale();
            if (reference.item().picture() != null
                    && reference.item().picture().isExternalFloating()) {
                int implied = reference.item().picture().floatingImpliedScale();
                return () -> {
                    offset.run();
                    push(length.getAsInt());
                    push(implied);
                    loadCodePage();
                    run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS,
                            reference.item().picture().isNationalEdited()
                                    ? "deEditFloatingNational" : "deEditFloating",
                            "(L" + STORAGE + ";III" + CODE_PAGE + ")" + DECIMAL, false);
                };
            }
            boolean national = reference.item().picture() != null
                    && reference.item().picture().isNationalEdited();
            return () -> {
                offset.run();
                push(length.getAsInt());
                push(scale);
                loadCodePage();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS,
                        national ? "deEditNational" : "deEdit",
                        "(L" + STORAGE + ";III" + CODE_PAGE + ")" + DECIMAL, false);
            };
        }
        if (isFloating(reference)) {
            return () -> {
                offset.run();
                push(length.getAsInt());
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "readFloat",
                        "(L" + STORAGE + ";II)" + DECIMAL, false);
            };
        }
        if (!DataCategory.of(reference).isNumeric()) {
            // 英数字項目から数値項目への転記。送出側は符号なしの整数として読む
            return () -> {
                offset.run();
                push(length.getAsInt());
                loadCodePage();
                run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "readAsInteger",
                        "(L" + STORAGE + ";II" + CODE_PAGE + ")" + DECIMAL, false);
            };
        }
        String field = numericItemConstant(reference.item(), origin);
        if (field == null) {
            return null;
        }
        return () -> {
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, NUMERIC_ITEM);
            offset.run();
            emitReadNumeric();
        };
    }

    private void emitReadNumeric() {
        String item = "(" + NUMERIC_ITEM + "L" + STORAGE + ";I";
        if (numCheck == 0) {
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "readNumeric", item + ")" + DECIMAL, false);
            return;
        }
        run.visitVarInsn(Opcodes.ALOAD, 2);
        loadCodePage();
        push(numCheck);
        push(classSigns);
        run.visitMethodInsn(Opcodes.INVOKESTATIC,
                Type.getInternalName(dev.cobolonjava.runtime.program.NumCheck.class), "read",
                item + CONTEXT + CODE_PAGE + "II)" + DECIMAL, false);
    }

    private Decimal decimalOf(LiteralValue value, Origin origin) {
        if (value instanceof LiteralValue.Number number) {
            return number.value();
        }
        if (value instanceof LiteralValue.Figure figure
                && figure.constant() == LiteralValue.FigurativeConstant.ZERO) {
            return Decimal.zero(0);
        }
        if (value instanceof LiteralValue.Text text && isDigits(text.text())) {
            // 数字だけでできた英数字定数は、<b>符号なしの整数</b>として読む。
            // 英数字の項目を数値へ移すのと同じ扱いである
            return Decimal.parse(text.text());
        }
        report(origin, "a numeric receiver requires a numeric literal");
        return null;
    }

    private static boolean isDigits(String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) < '0' || text.charAt(i) > '9') {
                return false;
            }
        }
        return true;
    }

    /** 定数を受取項目の長さまで広げたバイト列。図形定数と {@code ALL} はここで埋める。 */
    private byte[] literalBytes(LiteralValue value, int targetLength) {
        return literalBytes(value, targetLength, codePage, specialNames);
    }

    static byte[] literalBytes(LiteralValue value, int targetLength, CodePage codePage,
                               SpecialNames specialNames) {
        if (value instanceof LiteralValue.Text text) {
            return text.bytes(codePage);
        }
        if (value instanceof LiteralValue.Repeated repeated) {
            byte[] unit = repeated.bytes(codePage);
            byte[] out = new byte[targetLength];
            for (int i = 0; i < targetLength; i++) {
                out[i] = unit[i % unit.length];
            }
            return out;
        }
        if (value instanceof LiteralValue.Number number) {
            // 規格は英数字の受取項目に対する数字定数を<b>英数字定数として扱う</b>と
            // 決めている。値に直してから書き戻すと 0123456789 の先頭の 0 が消える
            // (CCVS85 の NC105A / NC202A)
            return codePage.encode(number.source());
        }
        if (value instanceof LiteralValue.Dbcs dbcs) {
            // DBCS の定数と比べるときは、DBCS のバイト列のまま比べる。余りの空白 (X'40') は
            // DBCS の空白 X'4040' と同じバイトになる
            return dbcs.bytes();
        }
        if (value instanceof LiteralValue.National national) {
            // 国字の定数を群へ移すと、UTF-16 のバイト列をそのまま群の転記で移す
            // (言語解説書の MOVE の表: 群の受取項目は英数字の基本項目として扱う)
            return national.bytes();
        }
        byte[] out = new byte[targetLength];
        Arrays.fill(out, figureByte(((LiteralValue.Figure) value).constant(), codePage, specialNames));
        return out;
    }

    /**
     * 図形定数 1 個が表すバイト。
     *
     * <p>{@code HIGH-VALUE} と {@code LOW-VALUE} は<b>照合順序の端に来る文字</b>で
     * ある。{@code PROGRAM COLLATING SEQUENCE} を書けば変わる (要件 FR-054)。
     * {@code NULL} は「あて先を持たない」を表すものであり、照合順序とは関わらない。
     */
    private static byte figureByte(LiteralValue.FigurativeConstant constant, CodePage codePage,
                                   SpecialNames specialNames) {
        return switch (constant) {
            case ZERO -> codePage.digit(0);
            case SPACE -> codePage.space();
            case HIGH_VALUE -> specialNames.highValue();
            case LOW_VALUE -> specialNames.lowValue();
            case NULL -> (byte) 0x00;
            case QUOTE -> codePage.ch('"');
        };
    }

    // ---- 定数 ----

    private String numericItemConstant(DataItem item, Origin origin) {
        if (item.picture() == null) {
            report(origin, "floating-point items are not supported by the generator yet");
            return null;
        }
        Usage usage = item.usage() == null ? Usage.DISPLAY : item.usage();
        String key = "N:" + item.picture().source() + ":" + usage + ":" + item.signPosition()
                + ":" + decimalPoint;
        return constants.computeIfAbsent(key, k -> {
            String name = constantName("N", "PIC", item.picture().source() + " " + usage);
            return new Constant(name, NUMERIC_ITEM, () -> {
                clinit.visitLdcInsn(item.picture().source());
                clinit.visitFieldInsn(Opcodes.GETSTATIC, Type.getInternalName(Usage.class),
                        usage.name(), Type.getDescriptor(Usage.class));
                // 通貨記号は翻訳時に決まる。PICTURE の解釈がこれに依る
                clinit.visitLdcInsn((int) currency);
                // 小数点も翻訳時に決まる。ここが食い違うと、実行時に PICTURE が
                // 別の意味に読まれる
                clinit.visitLdcInsn((int) decimalPoint);
                clinit.visitMethodInsn(Opcodes.INVOKESTATIC,
                        Type.getInternalName(NumericItem.class), "of",
                        "(Ljava/lang/String;" + Type.getDescriptor(Usage.class) + "CC)"
                                + NUMERIC_ITEM, false);
                if (item.signPosition() != SignPosition.UNSIGNED) {
                    clinit.visitFieldInsn(Opcodes.GETSTATIC,
                            Type.getInternalName(SignPosition.class),
                            item.signPosition().name(),
                            Type.getDescriptor(SignPosition.class));
                    clinit.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            Type.getInternalName(NumericItem.class), "withSignPosition",
                            "(" + Type.getDescriptor(SignPosition.class)
                                    + ")" + NUMERIC_ITEM, false);
                }
                if (usage == Usage.COMP && !trunc.equals("STD")) {
                    String mode = Type.getInternalName(
                            dev.cobolonjava.runtime.data.TruncMode.class);
                    clinit.visitFieldInsn(Opcodes.GETSTATIC, mode, trunc, "L" + mode + ";");
                    clinit.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            Type.getInternalName(NumericItem.class), "withTruncMode",
                            "(L" + mode + ";)" + NUMERIC_ITEM, false);
                }
            });
        }).name();
    }

    /**
     * PICTURE を組み立てる定数。
     *
     * <p>字面だけでは足りない。{@code BLANK WHEN ZERO} は PICTURE 文字列の外に書く
     * 句なので、字面から作り直すと落ちてしまう。定数の名前もこれで分ける
     * — 同じ {@code 9(5)} でも、空白にするものとしないものは別の PICTURE である。
     */
    private String pictureConstant(Picture picture) {
        boolean blank = picture.blankWhenZero();
        String key = "P:" + picture.source() + ":" + decimalPoint + ":" + blank + ":"
                + picture.isNationalEdited();
        return constants.computeIfAbsent(key, k -> {
            String name = constantName("P", "EDIT", picture.source());
            return new Constant(name, PICTURE, () -> {
                clinit.visitLdcInsn(picture.source());
                clinit.visitLdcInsn((int) currency);
                clinit.visitLdcInsn((int) decimalPoint);
                clinit.visitMethodInsn(Opcodes.INVOKESTATIC,
                        Type.getInternalName(PictureParser.class), "parse",
                        "(Ljava/lang/String;CC)" + PICTURE, false);
                if (blank) {
                    clinit.visitInsn(Opcodes.ICONST_1);
                    clinit.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            Type.getInternalName(Picture.class), "withBlankWhenZero",
                            "(Z)" + PICTURE, false);
                }
                if (picture.isNationalEdited()) {
                    // USAGE NATIONAL の数字編集は、原文の PICTURE だけからは分からない
                    clinit.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            Type.getInternalName(Picture.class), "asNational",
                            "()" + PICTURE, false);
                }
            });
        }).name();
    }

    /** 定数の名前。Java へ戻すときは中身の分かる名前、クラスの出力では短い番号にする。 */
    private String constantName(String shortKind, String kind, String value) {
        return javaNames == null ? shortKind + constants.size() : javaNames.constant(kind, value);
    }

    /** 文字として書いても同じバイト列に戻るときだけ、その文字列を返す。 */
    private String readable(byte[] bytes) {
        String text = codePage.decode(bytes);
        return bytes.length > 0 && text.chars().noneMatch(c -> Character.isISOControl(c) || c == 0xFFFD)
                && Arrays.equals(codePage.encode(text), bytes) ? text : null;
    }

    private String bytesConstant(byte[] bytes) {
        String latin1 = new String(bytes, StandardCharsets.ISO_8859_1);
        String text = javaNames == null ? null : readable(bytes);
        return constants.computeIfAbsent("B:" + latin1, k -> {
            String name = text == null ? constantName("B", "BYTES", "")
                    : constantName("B", "TEXT", text.isBlank() ? "SPACE" : text);
            return new Constant(name, "[B", () -> {
                if (text != null) {
                    loadCodePage(clinit);
                    clinit.visitLdcInsn(text);
                    clinit.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                            Type.getInternalName(CodePage.class), "encode",
                            "(Ljava/lang/String;)[B", false);
                    return;
                }
                clinit.visitLdcInsn(latin1);
                clinit.visitMethodInsn(Opcodes.INVOKESTATIC, SUPPORT, "bytes",
                        "(Ljava/lang/String;)[B", false);
            });
        }).name();
    }

    /**
     * 照合順序を組み立てる定数 (要件 FR-054)。
     *
     * <p>256 バイトの表を定数として持ち、クラスの初期化で
     * {@link CollatingSequence} に包む。表そのものは翻訳時に決まっている。
     */
    private String collatingConstant(byte[] table) {
        String bytes = bytesConstant(table);
        return constants.computeIfAbsent("C:" + bytes, k -> {
            String name = constantName("C", "COLLATING", "");
            return new Constant(name, COLLATING, () -> {
                clinit.visitFieldInsn(Opcodes.GETSTATIC, internal, bytes, "[B");
                clinit.visitMethodInsn(Opcodes.INVOKESTATIC,
                        Type.getInternalName(CollatingSequence.class), "of",
                        "([B)" + COLLATING, false);
            });
        }).name();
    }

    /** このプログラムの照合順序を積む。既定なら恒等の並びを積む。 */
    private void loadCollating() {
        if (collating == null) {
            String field = constants.computeIfAbsent("C:native", k -> {
                String name = constantName("C", "COLLATING", "");
                return new Constant(name, COLLATING, () -> clinit.visitMethodInsn(
                        Opcodes.INVOKESTATIC, Type.getInternalName(CollatingSequence.class),
                        "nativeOrder", "()" + COLLATING, false));
            }).name();
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, COLLATING);
            return;
        }
        run.visitFieldInsn(Opcodes.GETSTATIC, internal, collatingConstant(collating), COLLATING);
    }

    private String decimalConstant(Decimal value) {
        String text = value.toBigDecimal().toPlainString();
        return constants.computeIfAbsent("D:" + text, k -> {
            String name = constantName("D", value.signum() < 0 ? "MINUS" : "NUMBER", text);
            return new Constant(name, DECIMAL, () -> {
                clinit.visitLdcInsn(text);
                clinit.visitMethodInsn(Opcodes.INVOKESTATIC,
                        Type.getInternalName(Decimal.class), "parse",
                        "(Ljava/lang/String;)" + DECIMAL, false);
            });
        }).name();
    }

    /**
     * 作業場所の割り付けを生成クラスへ埋める (要件 FR-142)。
     *
     * <p>どのバイトがどの項目かを知っているのは翻訳の側である。実行時に手元にあるのは
     * バイト列だけなので、割り付けを持ち歩かせる。項目ごとにバイトコードを吐くと項目の
     * 多いプログラムでクラスファイルが膨らむので、初期イメージと同じく<b>文字列定数
     * 1 個</b>に畳む。
     */
    private void emitStorageMap() {
        StorageMap map = storageMapOf(layout);
        if (map.isEmpty()) {
            return;
        }
        String encoded = map.encoded();
        // フィールドの宣言は静的初期化子を書くところがまとめて行う
        constants.put("\0storageMap", new Constant("STORAGE_MAP", STORAGE_MAP, () -> {
            clinit.visitLdcInsn(encoded);
            clinit.visitMethodInsn(Opcodes.INVOKESTATIC,
                    Type.getInternalName(StorageMap.class), "parse",
                    "(Ljava/lang/String;)" + STORAGE_MAP, false);
        }));

        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC, "storageMap",
                "()" + STORAGE_MAP, null, null);
        method.visitCode();
        method.visitFieldInsn(Opcodes.GETSTATIC, internal, "STORAGE_MAP", STORAGE_MAP);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
    }

    static StorageMap storageMapOf(DataLayout layout) {
        if (layout == null) {
            return StorageMap.EMPTY;
        }
        List<StorageMap.Entry> entries = new ArrayList<>();
        for (DataItem record : layout.records()) {
            if (record.section() != DataSection.LINKAGE
                    && record.section() != DataSection.SPECIAL_REGISTER) {
                collectEntries(record, 0, entries);
            }
        }
        return new StorageMap(entries);
    }

    /**
     * {@code EXTERNAL} を書いた 01 レベルの領域を返す {@code externalRegions} を出す
     * (要件 FR-014)。
     *
     * <p>返すのは名前と位置だけである。突き合わせるのは実行時の
     * {@link dev.cobolonjava.runtime.program.ProgramContext} であり、
     * 生成コードは<b>ふつうに自分の記憶域を指す</b>。参照 1 つずつを実行単位の領域へ
     * 振り分けると、添字も部分参照も二重に持たなければならなくなる。
     */
    private void emitExternalRegions() {
        if (layout == null) {
            return;
        }
        List<CobolProgram.ExternalRegion> shared = sharedRegions();
        if (shared.isEmpty()) {
            return;
        }
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC, "externalRegions",
                "()[" + EXTERNAL_REGION, null, null);
        method.visitCode();
        emitInt(method, shared.size());
        method.visitTypeInsn(Opcodes.ANEWARRAY, EXTERNAL_REGION_INTERNAL);
        for (int i = 0; i < shared.size(); i++) {
            CobolProgram.ExternalRegion region = shared.get(i);
            method.visitInsn(Opcodes.DUP);
            emitInt(method, i);
            method.visitTypeInsn(Opcodes.NEW, EXTERNAL_REGION_INTERNAL);
            method.visitInsn(Opcodes.DUP);
            method.visitLdcInsn(region.name());
            emitInt(method, region.offset());
            emitInt(method, region.length());
            method.visitMethodInsn(Opcodes.INVOKESPECIAL, EXTERNAL_REGION_INTERNAL, "<init>",
                    "(Ljava/lang/String;II)V", false);
            method.visitInsn(Opcodes.AASTORE);
        }
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
    }

    /**
     * 実行単位で分け合う領域を数え上げる (要件 FR-014)。
     *
     * <p>{@code GLOBAL} は<b>囲む側のプログラム名とデータ名</b>で分け合う。別の
     * プログラムが同じ名前の {@code GLOBAL} 項目を持っていても、別の領域である。
     *
     * <p>作業場所の 01 レベルは<b>データ名</b>で分け合う。ファイル節のレコード領域は
     * <b>ファイル名</b>で分け合う — 規格が結び付けているのはファイル結合子であって
     * レコード記述ではないので、両側でレコードの名前が違っていてもよい。1 つの
     * {@code FD} に複数の 01 を書けば同じ領域に重なるので、いちばん遠くまで届いた
     * ものが領域の長さになる。
     */
    private List<CobolProgram.ExternalRegion> sharedRegions() {
        List<CobolProgram.ExternalRegion> regions = new ArrayList<>();
        Map<String, int[]> files = new LinkedHashMap<>();
        for (DataItem record : layout.records()) {
            if (record.section() == DataSection.LINKAGE) {
                continue;
            }
            if (record.globalOwner() != null) {
                // 囲む側が持つ 1 つの領域を分け合う。名前だけでは足りない —
                // 別のプログラムの同じ名前は別の領域である (要件 FR-091)
                String key = record.section() == DataSection.FILE && record.fileName() != null
                        ? "GLOBAL:" + record.globalOwner() + ":FD:" + record.fileName()
                        : "GLOBAL:" + record.globalOwner() + ":" + record.name();
                int[] span = files.computeIfAbsent(key,
                        k -> new int[] {record.base(), record.base()});
                span[0] = Math.min(span[0], record.base());
                span[1] = Math.max(span[1], record.base() + record.length());
                continue;
            }
            if (!record.external()) {
                continue;
            }
            if (record.section() == DataSection.FILE && record.fileName() != null) {
                int[] span = files.computeIfAbsent("FD:" + record.fileName(),
                        k -> new int[] {record.base(), record.base()});
                span[0] = Math.min(span[0], record.base());
                span[1] = Math.max(span[1], record.base() + record.length());
                continue;
            }
            regions.add(new CobolProgram.ExternalRegion(
                    record.name(), record.base(), record.length()));
        }
        for (Map.Entry<String, int[]> file : files.entrySet()) {
            regions.add(new CobolProgram.ExternalRegion(file.getKey(),
                    file.getValue()[0], file.getValue()[1] - file.getValue()[0]));
        }
        return regions;
    }

    /** 定数を積む。{@code push} は {@code run} へ出すので、ここでは使えない。 */
    private static void emitInt(MethodVisitor into, int value) {
        if (value >= -1 && value <= 5) {
            into.visitInsn(Opcodes.ICONST_0 + value);
        } else if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) {
            into.visitIntInsn(Opcodes.BIPUSH, value);
        } else if (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) {
            into.visitIntInsn(Opcodes.SIPUSH, value);
        } else {
            into.visitLdcInsn(value);
        }
    }

    /** 項目とその下位を、書かれた順に並べる。 */
    private static void collectEntries(DataItem item, int depth, List<StorageMap.Entry> out) {
        if (item.name() != null) {
            // base() が立つのは 01 レベルだけである。配下の項目は根から辿る
            int offset = item.record().base() + item.offset();
            out.add(new StorageMap.Entry(depth, item.level(), item.name(), offset,
                    item.length(), Math.max(item.occurs(), 1), kindOf(item), pictureOf(item),
                    usageOf(item)));
        }
        for (DataItem child : item.children()) {
            // 名前のない項目 (FILLER) は段を増やさない。見せ方だけの話である
            collectEntries(child, item.name() == null ? depth : depth + 1, out);
        }
    }

    private static StorageMap.Kind kindOf(DataItem item) {
        if (!item.isElementary()) {
            return StorageMap.Kind.GROUP;
        }
        if (item.isIndex()) {
            return StorageMap.Kind.INDEX;
        }
        Picture picture = item.picture();
        return picture != null && picture.isNumeric()
                ? StorageMap.Kind.NUMBER
                : StorageMap.Kind.TEXT;
    }

    /** {@code USAGE} を書かなければ {@code DISPLAY} である。 */
    private static Usage usageOf(DataItem item) {
        return item.usage() == null ? Usage.DISPLAY : item.usage();
    }

    private static String pictureOf(DataItem item) {
        Picture picture = item.picture();
        return picture == null ? "" : picture.source();
    }

    private void emitStaticInitializer() {
        // フィールドの宣言を先に済ませてから静的初期化子を書く
        for (Constant constant : constants.values()) {
            if (constant.emit() != null) {
                writer.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                        constant.name(), constant.descriptor(), null, null).visitEnd();
            }
        }
        clinit = writer.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        clinit.visitCode();

        clinit.visitLdcInsn(new String(initialStorageBytes, StandardCharsets.ISO_8859_1));
        clinit.visitMethodInsn(Opcodes.INVOKESTATIC, SUPPORT, "bytes",
                "(Ljava/lang/String;)[B", false);
        clinit.visitFieldInsn(Opcodes.PUTSTATIC, internal, "INITIAL", "[B");
        initAlterTables();

        for (Constant constant : constants.values()) {
            if (constant.emit() == null) {
                continue;
            }
            constant.emit().run();
            clinit.visitFieldInsn(Opcodes.PUTSTATIC, internal, constant.name(),
                    constant.descriptor());
        }
        clinit.visitInsn(Opcodes.RETURN);
        clinit.visitMaxs(0, 0);
        clinit.visitEnd();
    }

    private void loadCodePage() {
        loadCodePage(run);
    }

    private void loadCodePage(MethodVisitor method) {
        if (codePage == CodePages.DEFAULT) {
            method.visitFieldInsn(Opcodes.GETSTATIC, Type.getInternalName(CodePages.class),
                    "DEFAULT", CODE_PAGE);
            return;
        }
        // 翻訳時に選んだコードページ (CODEPAGE オプション) で読み書きする。以前はいつも
        // IBM-1047 を積んでいたので、CODEPAGE(939) で翻訳したプログラムの DBCS や
        // 英小文字が、実行時に別の字として読まれていた
        method.visitLdcInsn(codePage.name());
        method.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(CodePages.class),
                "forName", "(Ljava/lang/String;)" + CODE_PAGE, false);
    }

    private void push(int value) {
        push(run, value);
    }

    private static void push(MethodVisitor method, int value) {
        method.visitLdcInsn(value);
    }

    /**
     * {@code GO TO} を組み立てる。
     *
     * <p>段落のメソッドから<b>飛び先の番号を返して抜ける</b>だけである。段落の途中でも
     * 入れ子の {@code IF} や {@code PERFORM} の中でも、その場で {@code return} できる。
     * これが段落を別々のメソッドにしている構えの効いているところである。
     */
    /** デバッグの節を動かす文を組み立てている間は、行番号を控えない。 */
    private boolean planningDebugEntry;

    /**
     * 制御を移す文の行番号を控える (要件 FR-193)。
     *
     * <p>{@code DEBUG-LINE} は<b>制御を移した文</b>の行番号である。入られた手続きの
     * ほうからは分からないので、移す側に控えさせる。控え先は意味解析が置いた
     * {@code DBG-LINE$} である。デバッグを書いていないプログラムには置き場が無いので、
     * <b>命令はまったく出ない</b>。
     */
    private void planDebugLine(Origin origin, String reason, List<Runnable> body) {
        if (planningDebugEntry || origin == null || debugLineSlot == null) {
            return;
        }
        Runnable offset = planAddress(debugLineSlot, origin);
        if (offset == null) {
            return;
        }
        String field = bytesConstant(codePage.encode(lineText(origin)));
        int length = debugLineSlot.item().length();
        body.add(() -> {
            run.visitFieldInsn(Opcodes.GETSTATIC, internal, field, "[B");
            offset.run();
            push(length);
            run.visitInsn(Opcodes.ICONST_0);
            loadCodePage();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "moveAlphanumeric",
                    "([BL" + STORAGE + ";IIZ" + CODE_PAGE + ")V", false);
            // なぜその手続きへ来たか。GO TO は空白、PERFORM は PERFORM LOOP である
            emitDebugReason(reason);
        });
    }

    /** 行番号を 6 桁の文字にする。{@code DEBUG-LINE} の桁割りである。 */
    private static String lineText(Origin origin) {
        return DataDivisionBuilder.debugLine(origin);
    }

    /** {@code DBG-LINE$} への参照。デバッグを書いていなければ {@code null}。 */
    private DataReference debugLineSlot;

    private DataReference debugLineSlotOf() {
        List<DataItem> found = layout.findAll(DataDivisionBuilder.DEBUG_LINE_SLOT);
        return found.isEmpty() ? null : new DataReference(found.get(0), List.of(), null, null);
    }

    /**
     * {@code DBG-WHY$} の絶対位置 (要件 FR-193)。デバッグを書いていなければ {@code -1}。
     *
     * <p>{@code DEBUG-CONTENTS} には<b>なぜその手続きへ来たか</b>が入る。規格が決めている
     * 文字は {@code START PROGRAM} {@code FALL THROUGH} {@code PERFORM LOOP}
     * {@code USE PROCEDURE} {@code SORT INPUT} {@code SORT OUTPUT} {@code MERGE OUTPUT}
     * であり、{@code GO TO} や 1 度目の {@code PERFORM} では空白である。
     *
     * <p>来た理由を知っているのは<b>移す側</b>だけなので、そこで控えさせる。控え先は
     * 記憶域の中なので、どのメソッドからでも書ける。位置は定数である。
     */
    private int debugReasonAt = -1;

    private int debugReasonAtOf() {
        List<DataItem> found = layout.findAll(DataDivisionBuilder.DEBUG_REASON_SLOT);
        return found.isEmpty()
                ? -1
                : new DataReference(found.get(0), List.of(), null, null)
                        .absoluteOffset().orElse(-1);
    }

    /**
     * デバッグの節を動かすかたまりを組み立てる (要件 FR-193)。
     *
     * <p><b>実行時の切り替えで丸ごと止まる</b>。切ると 7 桁目の {@code D} の行は
     * 動いたまま、デバッグの節だけが動かなくなる。参照実装ではジョブの指定で切る。
     */
    private void planDebugEntry(Statement.DebugEntry statement, List<Runnable> body) {
        List<Runnable> inner = planStatements(statement.body());
        body.add(() -> {
            Label skip = new Label();
            run.visitVarInsn(Opcodes.ALOAD, 2);
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "debuggingProcedures",
                    "(" + CONTEXT + ")Z", false);
            run.visitJumpInsn(Opcodes.IFEQ, skip);
            inner.forEach(Runnable::run);
            run.visitLabel(skip);
        });
    }

    /** 手続きへ来た理由を控える。{@code storageLocal} はそのメソッドでの記憶域の番号。 */
    private void emitDebugReason(MethodVisitor into, int storageLocal, String text) {
        if (debugReasonAt < 0) {
            return;
        }
        int width = DataDivisionBuilder.DEBUG_REASON_SIZE;
        String padded = text.length() >= width
                ? text.substring(0, width)
                : text + " ".repeat(width - text.length());
        String field = bytesConstant(codePage.encode(padded));
        into.visitFieldInsn(Opcodes.GETSTATIC, internal, field, "[B");
        into.visitVarInsn(Opcodes.ALOAD, storageLocal);
        push(into, debugReasonAt);
        push(into, width);
        into.visitInsn(Opcodes.ICONST_0);
        into.visitFieldInsn(Opcodes.GETSTATIC, Type.getInternalName(CodePages.class), "DEFAULT",
                CODE_PAGE);
        into.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "moveAlphanumeric",
                "([BL" + STORAGE + ";IIZ" + CODE_PAGE + ")V", false);
    }

    /** 段落のメソッドの中から控える。記憶域は局所変数 1 である。 */
    private void emitDebugReason(String text) {
        emitDebugReason(run, 1, text);
    }

    private void planGoTo(Statement.GoTo statement, List<Runnable> body) {
        planDebugLine(statement.origin(), "", body);
        if (statement.target() == null) {
            // 行き先の無い GO TO が、書き換えられる段落の外に書かれていた。
            // 書き換えようが無いので、通ったらそこで止める
            body.add(() -> emitUnalteredGoTo(currentParagraphName));
            return;
        }
        int target = paragraphNames.indexOf(statement.target());
        if (target < 0) {
            report(statement.origin(), "undefined paragraph: " + statement.target());
            return;
        }
        body.add(() -> {
            pushParagraph(target);
            run.visitInsn(Opcodes.IRETURN);
        });
    }

    /**
     * {@code GO TO ... DEPENDING ON} を組み立てる (要件 FR-063)。
     *
     * <p>値が 1 なら 1 つ目、2 なら 2 つ目へ飛ぶ。<b>並びの外なら飛ばない</b>ので、
     * 飛び先表の外れ道は「何もせず下へ抜ける」になる。誤りにはならない。
     */
    private void planGoToDepending(Statement.GoToDepending statement, List<Runnable> body) {
        planDebugLine(statement.origin(), "", body);
        List<Integer> targets = new ArrayList<>();
        for (String name : statement.targets()) {
            int target = paragraphNames.indexOf(name);
            if (target < 0) {
                report(statement.origin(), "undefined paragraph: " + name);
                return;
            }
            targets.add(target);
        }
        Runnable selector = planSourceDecimal(new Operand.Reference(statement.selector()),
                statement.origin());
        if (selector == null) {
            return;
        }
        body.add(() -> {
            Label fallThrough = new Label();
            Label[] cases = new Label[targets.size()];
            for (int i = 0; i < cases.length; i++) {
                cases[i] = new Label();
            }
            selector.run();
            run.visitMethodInsn(Opcodes.INVOKESTATIC, OPS, "toInt", "(" + DECIMAL + ")I", false);
            run.visitTableSwitchInsn(1, targets.size(), fallThrough, cases);
            for (int i = 0; i < cases.length; i++) {
                run.visitLabel(cases[i]);
                pushParagraph(targets.get(i));
                run.visitInsn(Opcodes.IRETURN);
            }
            run.visitLabel(fallThrough);
        });
    }

    /**
     * 1 つの文 (センテンス) を出す (要件 FR-061)。
     *
     * <p>並べて出すだけだが、<b>終わりに印を打つ</b>。{@code NEXT SENTENCE} はここへ飛ぶ。
     * 文は入れ子にならないので印は 1 つでよいが、念のため外側のものを退避しておく。
     */
    private void planSentence(Statement.Sentence sentence, List<Runnable> body) {
        List<Runnable> inner = planStatements(sentence.body());
        body.add(() -> {
            Label end = new Label();
            Label outer = sentenceEnd;
            sentenceEnd = end;
            inner.forEach(Runnable::run);
            sentenceEnd = outer;
            run.visitLabel(end);
        });
    }

    /**
     * {@code NEXT SENTENCE} を出す (要件 FR-061)。
     *
     * <p>いまの文の終わりへ飛ぶ。{@code CONTINUE} との違いはここである。
     * {@code CONTINUE} は何もしないので、囲んでいる {@code IF} の外側にある
     * 同じ文の続きが実行される。
     */
    private void planNextSentence(Origin origin, List<Runnable> body) {
        body.add(() -> {
            if (sentenceEnd == null) {
                report(origin, "NEXT SENTENCE must be written inside a sentence");
                return;
            }
            run.visitJumpInsn(Opcodes.GOTO, sentenceEnd);
        });
    }

    /** いま出している文の終わりの印。{@code NEXT SENTENCE} の飛び先である。 */
    private Label sentenceEnd;

    /**
     * {@code ALTER} を組み立てる (要件 FR-063)。
     *
     * <p>書き換えられる段落は飛び先を表から読んで返すので、ここでするのは
     * <b>表を書き換えること</b>だけである。
     */
    private void planAlter(Statement.Alter statement, List<Runnable> body) {
        // ALTER も見張られる文である。DEBUG-LINE はこの文の行番号になる (要件 FR-193)
        planDebugLine(statement.origin(), "", body);
        altersGoTo = true;
        List<int[]> changes = new ArrayList<>();
        for (Statement.Alter.Change change : statement.changes()) {
            int from = paragraphNames.indexOf(change.from());
            int to = paragraphNames.indexOf(change.to());
            if (from < 0 || to < 0) {
                report(statement.origin(), "undefined paragraph: "
                        + (from < 0 ? change.from() : change.to()));
                return;
            }
            changes.add(new int[] {from, to});
        }
        body.add(() -> {
            for (int[] change : changes) {
                run.visitVarInsn(Opcodes.ALOAD, 0);
                run.visitFieldInsn(Opcodes.GETFIELD, internal, ALTERED, "[I");
                pushParagraph(change[0]);
                pushParagraph(change[1]);
                run.visitInsn(Opcodes.IASTORE);
            }
        });
    }

    /** 相対指定のずれを、積んである添字へ足す。0 なら何も出さない。 */
    private void addOffset(int offset) {
        if (offset == 0) {
            return;
        }
        push(offset);
        run.visitInsn(Opcodes.IADD);
    }

    private void report(Origin origin, String message) {
        diagnostics.add(new Diagnostic(origin, message));
    }
}
