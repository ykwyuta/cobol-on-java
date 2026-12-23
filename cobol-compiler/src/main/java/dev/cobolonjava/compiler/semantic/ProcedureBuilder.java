package dev.cobolonjava.compiler.semantic;

import dev.cobolonjava.cics.AbendCommand;
import dev.cobolonjava.cics.CicsAbendCode;
import dev.cobolonjava.cics.CicsResponseCode;
import dev.cobolonjava.cics.TransId;
import dev.cobolonjava.compiler.parser.CobolParser;
import dev.cobolonjava.compiler.parser.Diagnostic;
import dev.cobolonjava.compiler.source.Origin;
import dev.cobolonjava.runtime.decimal.Decimal;
import dev.cobolonjava.runtime.file.KeyRelation;
import dev.cobolonjava.runtime.file.Organization;
import dev.cobolonjava.runtime.file.OpenMode;
import dev.cobolonjava.runtime.interop.ProgramId;
import dev.cobolonjava.runtime.item.Usage;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.antlr.v4.runtime.ParserRuleContext;

/**
 * 手続き部の構文木から文の並びを作る (要件 FR-060)。
 *
 * <p>一意名はここで記憶域の割り付けへ結び付ける ({@link ReferenceResolver})。
 * 意味論そのものはランタイムが持つため、ここが作るのは<b>何をどれに対して行うか</b>だけである。
 *
 * <h2>段落の前に文を置ける</h2>
 * <p>手続き部は段落を持たずに文だけを書ける。その場合の文は名前のない段落に入れる。
 */
public final class ProcedureBuilder {

    private final ReferenceResolver resolver;
    private final DataLayout layout;
    private final List<Diagnostic> diagnostics;
    private final SpecialNames specialNames;
    private final Map<String, FileDescription> files;
    /** 通常の流れが始まる段落の番号。宣言部分はそれより前にある。 */
    private int firstNormal;

    /** 報告書の記述。{@code INITIATE} / {@code GENERATE} / {@code TERMINATE} が引く。 */
    private final List<ReportDescription> reports;

    /**
     * デバッグの節 (要件 FR-193)。手続きへ制御が移るたびに、この節が先に動く。
     *
     * @param first     節の最初の段落の呼び名
     * @param last      節の最後の段落の呼び名
     * @param all       {@code ALL PROCEDURES} が書かれていたか
     * @param names     見張る手続きの名前 (書かれたとおり)
     * @param files     見張るファイルの名前 (書かれたとおり)
     */
    private record DebugSection(String first, String last, boolean all, Set<String> names,
                                Set<String> files, Set<DataItem> items, Set<DataItem> allRefs) {
    }

    private final List<DebugSection> debugSections = new ArrayList<>();
    /** 宣言部分を読んでいる間は行番号を記録しない。デバッグの節が自分で上書きしてしまう。 */
    private boolean inDeclarative;
    /** デバッグの節そのものを読んでいる間は、見張りを仕掛けない。際限なく呼び合う。 */
    private boolean inDebugSection;
    /** 読んでいる {@code USE BEFORE REPORTING} の節の報告書。ほかの所では {@code null}。 */
    private ReportDescription reportingFor;
    private final ReportLowering reportLowering;

    private ProcedureBuilder(DataLayout layout, List<Diagnostic> diagnostics,
                             SpecialNames specialNames, Map<String, FileDescription> files,
                             List<ReportDescription> reports, boolean extendedQualification) {
        this.resolver = new ReferenceResolver(layout, diagnostics, extendedQualification);
        this.resolver.expressions(context -> expressionOf(context,
                ReferenceResolver.originOf(context)));
        this.layout = layout;
        this.diagnostics = diagnostics;
        this.specialNames = specialNames;
        this.files = files;
        this.reports = reports;
        this.reportLowering = new ReportLowering(this.resolver, diagnostics);
    }

    /**
     * 段落 1 個。
     *
     * @param name       段落名。名前のない先頭の並びは {@code null}
     * @param statements 文の並び
     */
    /**
     * 段落 1 つ。
     *
     * @param segment 段分けの段番号 (要件 FR-061)。50 以上は<b>独立段</b>であり、
     *                別の段から制御が移るたびに {@code ALTER} の書き換えが元へ戻る
     */
    public record Paragraph(String name, List<Statement> statements, int segment,
                            List<Statement> debugEntry, Origin origin) {

        public Paragraph {
            statements = List.copyOf(statements);
            debugEntry = List.copyOf(debugEntry);
        }

        public Paragraph(String name, List<Statement> statements, int segment, Origin origin) {
            this(name, statements, segment, List.of(), origin);
        }

        public Paragraph(String name, List<Statement> statements, Origin origin) {
            this(name, statements, 0, List.of(), origin);
        }

        /**
         * この段落へ入るときに先に動く文 (要件 FR-193)。
         *
         * <p>書かれた文とは<b>別に持つ</b>。混ぜると、{@code ALTER} が書き換えられる
         * 段落かどうかの判定 (「{@code GO TO} だけを書いた段落」) が狂う。
         */
        public boolean hasDebugEntry() {
            return !debugEntry.isEmpty();
        }

        /**
         * {@code ALTER} で飛び先を書き換えられる段落かどうか。
         *
         * <p>規格は<b>「{@code GO TO} だけを書いた段落」</b>に限っている。行き先が
         * 1 つでなければ、書き換える先が定まらない。
         *
         * @return 書き換えられるなら、その {@code GO TO}。そうでなければ {@code null}
         */
        public Statement.GoTo alterableGoTo() {
            List<Statement> body = statements;
            if (body.size() == 1 && body.get(0) instanceof Statement.Sentence sentence) {
                body = sentence.body();
            }
            return body.size() == 1 && body.get(0) instanceof Statement.GoTo goTo
                    ? goTo
                    : null;
        }
    }

    /**
     * 節 1 個。
     *
     * <p>節は段落をまとめたものである。ここが持つのは<b>どこからどこまでか</b>だけであり、
     * 中身は段落の並びのほうにある。
     *
     * @param first       節見出しの段落。節と同じ名前を持つ
     * @param last        節の最後の段落
     * @param declarative 宣言部分の節かどうか。通常の流れでは通らない
     */
    public record Section(String name, String first, String last, boolean declarative) {
    }

    /**
     * 宣言節 1 個 (要件 FR-105)。
     *
     * <p>{@code USE AFTER STANDARD ERROR PROCEDURE} が結び付けるのは、<b>どの入出力で
     * 呼ばれるか</b>である。ファイル名で指定するか、開き方で指定する。
     *
     * @param files ファイル名で指定したもの。開き方で指定していれば空
     * @param mode  開き方で指定したもの。ファイル名で指定していれば {@code null}
     */
    public record Declarative(String section, String first, String last,
                              List<FileDescription> files, OpenMode mode, boolean global,
                              Origin origin) {

        public Declarative {
            files = List.copyOf(files);
        }
    }

    /**
     * 囲む側が書いた {@code USE GLOBAL} 宣言節 1 つ (要件 FR-091)。
     *
     * <p>囲まれたプログラムから動かすので、<b>誰のどの段落か</b>を持つ。段落の番号は
     * 囲む側の並びでの番号である。
     *
     * @param owner 書いたプログラムの名前
     * @param from  最初の段落の番号 (囲む側の並びでの番号)
     * @param through 最後の段落の番号
     * @param files 受け持つファイルの名前。開き方で受け持つ節では空
     * @param mode  受け持つ開き方。ファイル名で受け持つ節では {@code null}
     */
    public record GlobalDeclarative(String owner, int from, int through,
                                    List<String> files, OpenMode mode) {

        public GlobalDeclarative {
            files = List.copyOf(files);
        }
    }

    /**
     * 副入口 1 つ。
     *
     * @param name       入口の名前 ({@code ENTRY '名前'})
     * @param paragraph  そこから始まる段落。{@code ENTRY} の文で段落を切った後ろ半分である
     * @param parameters {@code USING} に並べた 01 レベル。書かれた順
     */
    public record Entry(String name, String paragraph, List<DataItem> parameters) {
    }

    /** 副入口で切った後ろ半分の段落の名前の頭。利用者語には書けない文字 (* と :) を使う。 */
    public static final String ENTRY_PARAGRAPH = "*ENTRY:";

    /**
     * 組み立ての結果。
     *
     * @param parameters {@code PROCEDURE DIVISION USING} に並べた 01 レベル。書かれた順
     * @param entries    副入口。書かれた順
     * @param initialProgram {@code PROGRAM-ID ... IS INITIAL} か。呼ばれるたびに初期状態から始まる
     */
    public record Result(List<Paragraph> paragraphs, List<Section> sections,
                         List<Declarative> declaratives, int firstNormalParagraph,
                         List<DataItem> parameters, List<Diagnostic> diagnostics,
                         List<Entry> entries, boolean initialProgram) {

        public Result(List<Paragraph> paragraphs, List<Section> sections,
                      List<Declarative> declaratives, int firstNormalParagraph,
                      List<DataItem> parameters, List<Diagnostic> diagnostics) {
            this(paragraphs, sections, declaratives, firstNormalParagraph, parameters,
                    diagnostics, List.of(), false);
        }

        public boolean succeeded() {
            return !Diagnostic.blocking(diagnostics);
        }

        /** すべての段落の文を、書かれた順に並べたもの。 */
        public List<Statement> statements() {
            List<Statement> all = new ArrayList<>();
            for (Paragraph paragraph : paragraphs) {
                all.addAll(paragraph.statements());
            }
            return List.copyOf(all);
        }
    }

    /** {@code PROGRAM-ID ... IS RECURSIVE} か。 */
    private boolean recursiveProgram;

    private static boolean recursiveOf(CobolParser.ProgramUnitContext program) {
        CobolParser.ProgramAttributeContext attribute =
                program.identificationDivision().programIdParagraph().programAttribute();
        return attribute != null && attribute.RECURSIVE() != null;
    }

    /**
     * 再帰プログラムに書けないもの。
     *
     * <p>{@code ALTER} が書き換える飛び先と、段分けの独立段の状態は<b>プログラムに 1 つ</b>
     * である。再帰した呼び出しどうしで食い違うので、Enterprise COBOL は RECURSIVE の
     * プログラムに {@code ALTER}・行き先の無い {@code GO TO}・段分けを書かせない
     * (言語解説書の PROGRAM-ID 段落の RECURSIVE 句)。
     */
    private void checkRecursive(CobolParser.ProgramUnitContext unit) {
        if (!recursiveProgram || unit.environmentDivision() == null) {
            return;
        }
        String text = unit.environmentDivision().getText().toUpperCase(Locale.ROOT);
        if (text.contains("SEGMENT-LIMIT")) {
            report(ReferenceResolver.originOf(unit.environmentDivision()),
                    "SEGMENT-LIMIT cannot be specified in a RECURSIVE program");
        }
    }

    private static boolean initialOf(CobolParser.ProgramUnitContext program) {
        CobolParser.ProgramAttributeContext attribute =
                program.identificationDivision().programIdParagraph().programAttribute();
        return attribute != null && attribute.INITIAL() != null;
    }

    /** 構文木の手続き部から文の並びを作る。 */
    public static Result build(CobolParser.ProgramUnitContext program, DataLayout layout) {
        return build(program, layout, SpecialNames.standard());
    }

    /** 環境部の指定を踏まえて手続き部から文の並びを作る。 */
    public static Result build(CobolParser.ProgramUnitContext program, DataLayout layout,
                               SpecialNames specialNames) {
        return build(program, layout, specialNames, Map.of());
    }

    /** ファイルの宣言も踏まえて手続き部から文の並びを作る。 */
    public static Result build(CobolParser.ProgramUnitContext program, DataLayout layout,
                               SpecialNames specialNames, Map<String, FileDescription> files) {
        return build(program, layout, specialNames, files, List.of());
    }

    /** 報告書の記述も踏まえて手続き部から文の並びを作る。 */
    public static Result build(CobolParser.ProgramUnitContext program, DataLayout layout,
                               SpecialNames specialNames, Map<String, FileDescription> files,
                               List<ReportDescription> reports) {
        return build(program, layout, specialNames, files, reports, false);
    }

    public static Result build(CobolParser.ProgramUnitContext program, DataLayout layout,
                               SpecialNames specialNames, Map<String, FileDescription> files,
                               List<ReportDescription> reports, boolean extendedQualification) {
        List<Diagnostic> diagnostics = new ArrayList<>();
        ProcedureBuilder builder = new ProcedureBuilder(layout, diagnostics, specialNames, files,
                reports, extendedQualification);
        List<Paragraph> paragraphs = new ArrayList<>();
        List<Section> sections = new ArrayList<>();
        List<Declarative> declaratives = new ArrayList<>();
        List<DataItem> parameters = new ArrayList<>();
        for (CobolParser.ProgramUnitContext unit : List.of(program)) {
            builder.declareSqlInDataDivision(unit);
            builder.checkProgramId(unit);
            builder.recursiveProgram = recursiveOf(unit);
            builder.checkRecursive(unit);
            if (unit.procedureDivision() != null) {
                parameters.addAll(builder.parametersOf(unit.procedureDivision()));
                if (implicitUsing(unit.procedureDivision())) {
                    // CICS translator は USING を書かない program に USING DFHEIBLK DFHCOMMAREA を補う。
                    // EIB は暗黙項目なので、引数になるのは DFHCOMMAREA だけである (暫定判断 P-122)
                    builder.layout.findAll("DFHCOMMAREA").stream()
                            .filter(item -> item.section() == DataSection.LINKAGE && item == item.record())
                            .findFirst()
                            .ifPresent(parameters::add);
                }
                builder.addBody(unit.procedureDivision().procedureBody(), paragraphs, sections,
                        declaratives);
            }
        }
        builder.checkProcedureTargets(paragraphs);
        builder.checkDeclaratives(declaratives);
        return new Result(List.copyOf(paragraphs), List.copyOf(sections),
                List.copyOf(declaratives), builder.firstNormal, List.copyOf(parameters),
                List.copyOf(diagnostics), List.copyOf(builder.entries),
                initialOf(program));
    }

    /**
     * {@code PROCEDURE DIVISION USING} に並べた項目。
     *
     * <p>並べられるのは<b>連絡節の 01 レベル</b>だけである。作業場所の項目を並べても
     * 渡される先がなく、01 レベル以外を並べても渡された領域の切り出し方が決まらない。
     */
    private List<DataItem> parametersOf(CobolParser.ProcedureDivisionContext context) {
        List<DataItem> parameters = new ArrayList<>();
        // BY VALUE の項目も、渡された領域に重ねて読む。呼ぶ側が写しを渡すので、
        // 書き換えは呼ぶ側に届かない。受ける側の読み書きは BY REFERENCE と変わらない
        for (CobolParser.ProcedureParameterContext parameter : usingOf(context)) {
            addParameter(parameter.identifier(), "PROCEDURE DIVISION USING", parameters);
        }
        if (context.RETURNING() != null && programEntryOf(context) == null) {
            // RETURNING の項目は、USING のうしろにもう 1 つ引数があるものとして受ける。
            // 呼ぶ側の CALL ... RETURNING も同じ位置に受取項目を渡す。ホストは値を
            // 写して返すが、呼ぶ側から見えるのは「受取項目に値が入る」ことだけである
            addParameter(context.identifier(), "PROCEDURE DIVISION RETURNING", parameters);
        }
        return parameters;
    }

    private void addParameter(CobolParser.IdentifierContext identifier, String phrase,
                              List<DataItem> parameters) {
        DataReference reference = resolver.resolve(identifier);
        if (reference == null) {
            return;
        }
        DataItem item = reference.item();
        Origin origin = ReferenceResolver.originOf(identifier);
        if (item.section() != DataSection.LINKAGE) {
            report(origin, phrase + " requires a LINKAGE SECTION item: "
                    + describe(reference));
            return;
        }
        if (item != item.record()) {
            report(origin, phrase + " requires an 01 level item: "
                    + describe(reference));
            return;
        }
        if (parameters.contains(item)) {
            report(origin, phrase + " names the same item twice: "
                    + describe(reference));
            return;
        }
        parameters.add(item);
    }

    /**
     * IMS が呼ぶ入口。手続き部の先頭に書いた {@code ENTRY '名前' USING ...} である。
     *
     * <p>IMS の COBOL プログラムは {@code PROCEDURE DIVISION.} に USING を書かず、先頭の
     * {@code ENTRY 'DLITCBL' USING} で PCB を受け取る。生成クラスは入口を 1 つしか持たないので、
     * 先頭の ENTRY の USING をプログラムの引数とする (暫定判断 P-152)。
     *
     * @return 見出しに USING が無く、手続き部の最初の文が ENTRY なら、その文。ほかは {@code null}
     */
    static CobolParser.EntryStatementContext programEntryOf(
            CobolParser.ProcedureDivisionContext division) {
        if (division == null || !division.procedureParameter().isEmpty()) {
            return null;
        }
        List<CobolParser.SentenceContext> sentences = division.procedureBody().sentence();
        return sentences.isEmpty() ? null : sentences.get(0).statement(0).entryStatement();
    }

    /** 引数を並べた USING。手続き部の見出しか、先頭の ENTRY のどちらかにある。 */
    private static List<CobolParser.ProcedureParameterContext> usingOf(
            CobolParser.ProcedureDivisionContext division) {
        CobolParser.EntryStatementContext entry = programEntryOf(division);
        return entry == null ? division.procedureParameter() : entry.procedureParameter();
    }

    /**
     * {@code PROGRAM-ID. 名前} のあとの終止符が欠けていれば告げる。
     *
     * <p>規格は終止符を求めるが、Enterprise COBOL は補って翻訳を続ける (Bank-of-Z の IBLOGIN1 が
     * 欠いたままホストで翻訳されている)。意味は変わらないので止めない。
     */
    private void checkProgramId(CobolParser.ProgramUnitContext unit) {
        CobolParser.ProgramIdParagraphContext id = unit.identificationDivision().programIdParagraph();
        if (id.PERIOD().size() < 2) {
            warn(ReferenceResolver.originOf(id),
                    "a period is required after the PROGRAM-ID paragraph; one was assumed");
        }
    }

    /** USING をどこにも書いていない。CICS translator が DFHCOMMAREA を補う形である。 */
    public static boolean implicitUsing(CobolParser.ProcedureDivisionContext division) {
        return division != null && usingOf(division).isEmpty();
    }

    /**
     * {@code ENTRY}。IMS が呼ぶ入口だけを受け、流れの中で達しても何もしない。
     *
     * <p>副入口 (手続き部の途中の ENTRY、見出しに USING を書いたプログラムの ENTRY) は、
     * 入口を 1 つしか持たない生成クラスでは表せないので断る。
     */
    private Statement entryOf(CobolParser.EntryStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        ParserRuleContext parent = context.getParent();
        while (parent != null && !(parent instanceof CobolParser.ProcedureDivisionContext)) {
            parent = parent.getParent();
        }
        if (((CobolParser.ProcedureDivisionContext) parent).RETURNING() != null) {
            // 戻り値を返すプログラムは入口を 1 つしか持てない (言語解説書の ENTRY 文)
            report(origin, "ENTRY cannot be used in a program whose PROCEDURE DIVISION"
                    + " specifies RETURNING");
            return null;
        }
        if (programEntryOf((CobolParser.ProcedureDivisionContext) parent) == context) {
            return new Statement.Continue(origin);
        }
        // 副入口。呼ばれたらここから始まるので、段落の頭にできる場所にしか書けない
        boolean opensSentence = context.getParent() instanceof CobolParser.StatementContext statement
                && statement.getParent() instanceof CobolParser.SentenceContext sentence
                && sentence.statement(0) == statement
                && !(sentence.getParent() instanceof CobolParser.DeclarativeSectionContext);
        if (!opensSentence || inDebugSection) {
            report(origin, "ENTRY must be the first statement of a sentence outside the"
                    + " declaratives; an entry point inside another statement is not supported");
            return null;
        }
        String literal = context.LITERAL().getText();
        String name = literal.substring(1, literal.length() - 1).trim()
                .toUpperCase(Locale.ROOT);
        if (name.isEmpty() || entries.stream().anyMatch(known -> known.name().equals(name))) {
            report(origin, "ENTRY requires a name that is not already an entry: " + literal);
            return null;
        }
        List<DataItem> parameters = new ArrayList<>();
        for (CobolParser.ProcedureParameterContext parameter : context.procedureParameter()) {
            addParameter(parameter.identifier(), "ENTRY USING", parameters);
        }
        return new Statement.EntryPoint(name, parameters, origin);
    }

    /**
     * {@code PERFORM} と {@code GO TO} が名指す段落が実在するか確かめる。
     *
     * <p>段落はあとから書かれることもあるため、すべての段落を組み立てたあとに見る。
     */
    /**
     * 宣言節の指定が重なっていないか確かめる (要件 FR-105)。
     *
     * <p>同じファイルを 2 つの節が受け持てば、どちらが動くか決まらない。
     */
    private void checkDeclaratives(List<Declarative> declaratives) {
        List<String> named = new ArrayList<>();
        List<OpenMode> modes = new ArrayList<>();
        for (Declarative declarative : declaratives) {
            for (FileDescription file : declarative.files()) {
                if (named.contains(file.name())) {
                    report(declarative.origin(),
                            "two USE procedures name the same file: " + file.name());
                }
                named.add(file.name());
            }
            OpenMode mode = declarative.mode();
            if (mode == null) {
                continue;
            }
            if (modes.contains(mode)) {
                report(declarative.origin(),
                        "two USE procedures name the same open mode: " + mode);
            }
            modes.add(mode);
        }
    }

    private void checkProcedureTargets(List<Paragraph> paragraphs) {
        List<String> names = new ArrayList<>();
        for (Paragraph paragraph : paragraphs) {
            names.add(paragraph.name());
        }
        alterable = paragraphs;
        for (Paragraph paragraph : paragraphs) {
            for (Statement statement : paragraph.statements()) {
                checkProcedureTargets(statement, names);
            }
        }
    }

    /** {@code ALTER} が書き換えられる段落かを見るために、段落の並びを覚えておく。 */
    private List<Paragraph> alterable = List.of();

    /**
     * {@code ALTER} の書き換え先を確かめる (要件 FR-063)。
     *
     * <p>書き換えられるのは<b>{@code GO TO} だけを書いた段落</b>である。行き先が
     * 1 つでなければ、書き換える先が定まらない。
     */
    private void checkAlter(Statement.Alter alter, List<String> names) {
        for (Statement.Alter.Change change : alter.changes()) {
            if (!names.contains(change.from()) || !names.contains(change.to())) {
                report(alter.origin(), "undefined paragraph: "
                        + (names.contains(change.from()) ? change.to() : change.from()));
                continue;
            }
            Paragraph target = alterable.get(names.indexOf(change.from()));
            if (target.alterableGoTo() == null) {
                report(alter.origin(), "ALTER requires a paragraph that holds"
                        + " a single GO TO: " + change.from());
            }
        }
    }

    private void checkProcedureTargets(Statement statement, List<String> names) {
        for (List<Statement> nested : nestedStatements(statement)) {
            nested.forEach(s -> checkProcedureTargets(s, names));
        }
        if (statement instanceof Statement.GoTo goTo) {
            if (goTo.target() == null) {
                // 行き先が無いのは書かれたとおりである。ALTER が入れる
                return;
            }
            if (!names.contains(goTo.target())) {
                report(goTo.origin(), "undefined paragraph: " + goTo.target());
            }
            return;
        }
        if (statement instanceof Statement.GoToDepending depending) {
            for (String target : depending.targets()) {
                if (!names.contains(target)) {
                    report(depending.origin(), "undefined paragraph: " + target);
                }
            }
            return;
        }
        if (statement instanceof Statement.Alter alter) {
            checkAlter(alter, names);
            return;
        }
        if (statement instanceof Statement.Sort sort) {
            checkSortProcedure(sort.input(), names, sort.origin());
            checkSortProcedure(sort.output(), names, sort.origin());
            return;
        }
        if (!(statement instanceof Statement.Perform perform) || !perform.callsParagraph()) {
            return;
        }
        int from = names.indexOf(perform.target());
        if (from < 0) {
            report(perform.origin(), "undefined paragraph: " + perform.target());
            return;
        }
        if (perform.through() == null) {
            return;
        }
        int to = names.indexOf(perform.through());
        if (to < 0) {
            report(perform.origin(), "undefined paragraph: " + perform.through());
        }
        // 2 つ目の手続き名が<b>物理的に前にあってもよい</b>。範囲が終わるのは
        // 「2 つ目の段落を最後まで流れきったとき」であって、並び順ではない。
        // GO TO で行き来してそこへ達すればよく、規格もそれを許している
    }

    /**
     * 文の中に入れ子になっている文の並び。
     *
     * <p>条件分岐と繰り返しだけでなく、{@code ON SIZE ERROR} や {@code ON OVERFLOW} の
     * 中にも文が書ける。1 か所で数え上げておかないと、新しい文を足すたびに
     * 走査の抜けができる。
     */
    private static List<List<Statement>> nestedStatements(Statement statement) {
        if (statement instanceof Statement.Sequence sequence) {
            return List.of(sequence.statements());
        }
        if (statement instanceof Statement.Shared shared) {
            return List.of(shared.statements());
        }
        if (statement instanceof Statement.DebugEntry entry) {
            return List.of(entry.body());
        }
        if (statement instanceof Statement.Sentence sentence) {
            return List.of(sentence.body());
        }
        if (statement instanceof Statement.If branch) {
            return List.of(branch.onTrue(), branch.onFalse());
        }
        if (statement instanceof Statement.Perform perform) {
            return List.of(perform.body());
        }
        if (statement instanceof Statement.Arithmetic arithmetic) {
            return sizeErrorStatements(arithmetic.sizeError());
        }
        if (statement instanceof Statement.ArithmeticGroup group) {
            return sizeErrorStatements(group.sizeError());
        }
        if (statement instanceof Statement.DivideRemainder divide) {
            return sizeErrorStatements(divide.sizeError());
        }
        if (statement instanceof Statement.Call call) {
            return overflowStatements(call.exception());
        }
        if (statement instanceof Statement.Compute compute) {
            return sizeErrorStatements(compute.sizeError());
        }
        if (statement instanceof Statement.StringStatement text) {
            return overflowStatements(text.overflow());
        }
        if (statement instanceof Statement.Unstring unstring) {
            return overflowStatements(unstring.overflow());
        }
        if (statement instanceof Statement.Read read) {
            List<List<Statement>> nested = new ArrayList<>();
            nested.add(read.atEnd());
            nested.add(read.notAtEnd());
            nested.addAll(keyCheckStatements(read.keyCheck()));
            return List.copyOf(nested);
        }
        if (statement instanceof Statement.Write write) {
            return keyCheckStatements(write.keyCheck());
        }
        if (statement instanceof Statement.Rewrite rewrite) {
            return keyCheckStatements(rewrite.keyCheck());
        }
        if (statement instanceof Statement.Delete delete) {
            return keyCheckStatements(delete.keyCheck());
        }
        if (statement instanceof Statement.Start start) {
            return keyCheckStatements(start.keyCheck());
        }
        if (statement instanceof Statement.Return returned) {
            return List.of(returned.atEnd(), returned.notAtEnd());
        }
        if (statement instanceof Statement.Search search) {
            List<List<Statement>> nested = new ArrayList<>();
            nested.add(search.atEnd());
            search.whens().forEach(when -> nested.add(when.statements()));
            return List.copyOf(nested);
        }
        if (statement instanceof Statement.SearchAll searchAll) {
            return List.of(searchAll.atEnd(), searchAll.whenStatements());
        }
        return List.of();
    }

    /** {@code INPUT PROCEDURE} と {@code OUTPUT PROCEDURE} の名指す節が実在するか。 */
    private void checkSortProcedure(Statement.Sort.Procedure procedure, List<String> names,
                                    Origin origin) {
        if (procedure == null) {
            return;
        }
        if (!names.contains(procedure.from())) {
            report(origin, "undefined paragraph: " + procedure.from());
            return;
        }
        if (procedure.through() != null && !names.contains(procedure.through())) {
            report(origin, "undefined paragraph: " + procedure.through());
        }
    }

    private static List<List<Statement>> sizeErrorStatements(
            Statement.Arithmetic.SizeError sizeError) {
        return sizeError == null
                ? List.of()
                : List.of(sizeError.onError(), sizeError.otherwise());
    }

    private static List<List<Statement>> keyCheckStatements(Statement.KeyCheck keyCheck) {
        return keyCheck == null
                ? List.of()
                : List.of(keyCheck.onInvalid(), keyCheck.otherwise());
    }

    private static List<List<Statement>> overflowStatements(Statement.Overflow overflow) {
        return overflow == null
                ? List.of()
                : List.of(overflow.onOverflow(), overflow.otherwise());
    }

    /**
     * 手続き部の中身を段落の並びにする。
     *
     * <p>節は<b>段落をまとめたもの</b>である。節見出しをその名前の段落として置き、
     * 範囲を別に覚えておけば、{@code PERFORM 節名} は段落の範囲の実行になる。
     * 段落の番号付けと飛び先の仕組みをそのまま使える。
     *
     * <p>宣言部分は<b>いちばん前に置く</b>。通常の流れはそのうしろから始まるので、
     * 落ちて入ってしまうことがない。
     */
    /**
     * 手続き名の置き場 (要件 FR-061)。
     *
     * <p>段落名は<b>節の中でだけ一意であればよい</b>。同じ名前の段落が別の節にあれば、
     * どちらを指すかは書いた側が節の名前で修飾して決める。したがって「名前 → 何番目か」
     * の表を先に作り、そこから<b>一意の呼び名</b>を決める。
     *
     * <p>一意の呼び名は、簡単な名前が 1 つしかなければその名前そのもの、2 つ以上あれば
     * {@code 名前 OF 節名} である。以後の道 (飛び先の表も生成コードも) は、この呼び名を
     * ただの文字列として扱えばよい。
     */
    private record ProcedureName(String simple, String section) {

        /** ほかに同じ簡単な名前があるかどうかで決まる呼び名。 */
        String key(boolean unique) {
            return unique || section == null ? simple : simple + " OF " + section;
        }
    }

    /** 書かれた順の手続き名。 */
    private final List<ProcedureName> procedureNames = new ArrayList<>();
    /** 簡単な名前が 1 つしかないか。 */
    private final Map<String, Boolean> uniqueNames = new LinkedHashMap<>();

    /** 段落と節の名前を先に集める。修飾を解く表になる。 */
    private void collectProcedureNames(CobolParser.ProcedureBodyContext body) {
        if (body.declarativesPart() != null) {
            for (CobolParser.DeclarativeSectionContext section
                    : body.declarativesPart().declarativeSection()) {
                String name = wordOf(section.sectionHeader().paragraphName());
                procedureNames.add(new ProcedureName(name, name));
                for (CobolParser.ParagraphContext paragraph : section.paragraph()) {
                    procedureNames.add(
                            new ProcedureName(wordOf(paragraph.paragraphName()), name));
                }
            }
        }
        for (CobolParser.ParagraphContext paragraph : body.paragraph()) {
            procedureNames.add(new ProcedureName(wordOf(paragraph.paragraphName()), null));
        }
        for (CobolParser.ProcedureSectionContext section : body.procedureSection()) {
            String name = wordOf(section.sectionHeader().paragraphName());
            procedureNames.add(new ProcedureName(name, name));
            for (CobolParser.ParagraphContext paragraph : section.paragraph()) {
                procedureNames.add(new ProcedureName(wordOf(paragraph.paragraphName()), name));
            }
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (ProcedureName one : procedureNames) {
            counts.merge(one.simple(), 1, Integer::sum);
        }
        counts.forEach((name, count) -> uniqueNames.put(name, count == 1));
    }

    /** 修飾を外した先頭の語。 */
    private static String wordOf(CobolParser.ParagraphNameContext context) {
        return context.procedureWord(0).getText().toUpperCase(Locale.ROOT);
    }

    /** その段落の呼び名。同じ名前がほかにあれば節名で修飾した形になる。 */
    private String keyOf(String simple, String section) {
        return new ProcedureName(simple, section)
                .key(Boolean.TRUE.equals(uniqueNames.get(simple)));
    }

    /**
     * 書かれた手続き名を、一意の呼び名へ直す (要件 FR-061)。
     *
     * <p>修飾が書かれていればその節のものを選ぶ。書かれていなくても、同じ名前が
     * 1 つしかなければ決まる。2 つ以上あって修飾も無ければ<b>断る</b> —
     * どちらかを選ぶと、書いた人の意図と違うほうへ飛びかねない。
     */
    private String procedureNameOf(CobolParser.ParagraphNameContext context) {
        String simple = wordOf(context);
        String qualifier = context.procedureWord().size() > 1
                ? context.procedureWord(1).getText().toUpperCase(Locale.ROOT)
                : null;
        if (qualifier != null) {
            return keyOf(simple, qualifier);
        }
        if (!Boolean.FALSE.equals(uniqueNames.get(simple))) {
            return keyOf(simple, null);
        }
        // 修飾が無くても、<b>同じ節の中</b>に同じ名前があればそれを指す。規格がそう決めている
        if (currentSectionName != null
                && procedureNames.contains(new ProcedureName(simple, currentSectionName))) {
            return keyOf(simple, currentSectionName);
        }
        report(ReferenceResolver.originOf(context),
                simple + " is ambiguous; qualify it with OF or IN");
        return keyOf(simple, null);
    }

    /** island parserが取り出した修飾なしの手続き名を、一意の呼び名へ直す。 */
    private String procedureNameOf(String name, Origin origin) {
        String simple = name.toUpperCase(Locale.ROOT);
        if (!Boolean.FALSE.equals(uniqueNames.get(simple))) {
            return keyOf(simple, null);
        }
        if (currentSectionName != null
                && procedureNames.contains(new ProcedureName(simple, currentSectionName))) {
            return keyOf(simple, currentSectionName);
        }
        report(origin, simple + " is ambiguous; qualify it with OF or IN");
        return keyOf(simple, null);
    }

    /** いま組み立てている節の名前。修飾の無い手続き名がここを先に見る。 */
    private String currentSectionName;

    private void addBody(CobolParser.ProcedureBodyContext body, List<Paragraph> paragraphs,
                         List<Section> sections, List<Declarative> declaratives) {
        collectProcedureNames(body);
        if (body.declarativesPart() != null) {
            for (CobolParser.DeclarativeSectionContext section
                    : body.declarativesPart().declarativeSection()) {
                addDeclarative(section, paragraphs, sections, declaratives);
            }
        }
        firstNormal = paragraphs.size();
        List<Statement> leading = statementsOf(body.sentence());
        if (!leading.isEmpty()) {
            addSplitting(paragraphs, new Paragraph(null, leading, leading.get(0).origin()));
        }
        for (CobolParser.ParagraphContext paragraph : body.paragraph()) {
            addParagraph(paragraph, paragraphs);
        }
        for (CobolParser.ProcedureSectionContext section : body.procedureSection()) {
            addSection(section, paragraphs, sections);
        }
    }

    private void addParagraph(CobolParser.ParagraphContext paragraph, List<Paragraph> paragraphs,
                              int segment, String section) {
        currentSectionName = section;
        String simple = wordOf(paragraph.paragraphName());
        Origin origin = ReferenceResolver.originOf(paragraph);
        List<Statement> entry = inDebugSection ? List.of() : debugEntry(simple, origin);
        addSplitting(paragraphs, new Paragraph(keyOf(simple, section),
                statementsOf(paragraph.sentence()), segment, entry, origin));
    }

    private void addParagraph(CobolParser.ParagraphContext paragraph, List<Paragraph> paragraphs) {
        addParagraph(paragraph, paragraphs, 0, null);
    }

    private void addSection(CobolParser.ProcedureSectionContext unit, List<Paragraph> paragraphs,
                            List<Section> sections) {
        String name = wordOf(unit.sectionHeader().paragraphName());
        int segment = segmentOf(unit.sectionHeader());
        currentSectionName = name;
        Origin at = ReferenceResolver.originOf(unit.sectionHeader());
        // 章へ入ると、章の名前と最初の段落の名前で<b>2 度</b>デバッグの節が動く。
        // 章の見出しそのものが 1 つの段落になっているので、そのまま 2 度になる
        addSplitting(paragraphs, new Paragraph(keyOf(name, name), statementsOf(unit.sentence()),
                segment, debugEntry(name, at), at));
        // 章の名前で引くのは見出しの段落である。副入口で切った後ろ半分ではない
        String heading = keyOf(name, name);
        for (CobolParser.ParagraphContext paragraph : unit.paragraph()) {
            addParagraph(paragraph, paragraphs, segment, name);
        }
        sections.add(new Section(name, heading,
                paragraphs.get(paragraphs.size() - 1).name(), false));
    }

    /** 見つけた副入口。書かれた順。 */
    private final List<Entry> entries = new ArrayList<>();

    /**
     * 段落を足す。副入口 ({@code ENTRY}) の文があれば、<b>そこで段落を切る</b>。
     *
     * <p>生成クラスが実行を始められるのは段落の頭だけである。だから副入口を段落の頭にする。
     * 切った後ろ半分は名前を持たない続きであり、前半から流れ落ちてくれば続けて動く。
     * {@code PERFORM} の範囲は続きまで含める ({@code ProgramGenerator} の範囲の終わり)。
     */
    private void addSplitting(List<Paragraph> paragraphs, Paragraph whole) {
        List<Statement> piece = new ArrayList<>();
        String name = whole.name();
        List<Statement> debug = whole.debugEntry();
        Origin origin = whole.origin();
        boolean first = true;
        for (Statement statement : whole.statements()) {
            Statement.EntryPoint entry = statement instanceof Statement.Sentence sentence
                    && !sentence.body().isEmpty()
                    && sentence.body().get(0) instanceof Statement.EntryPoint found
                    ? found : null;
            if (entry != null) {
                if (!(first && name == null && piece.isEmpty())) {
                    paragraphs.add(new Paragraph(name, piece, whole.segment(), debug, origin));
                }
                first = false;
                piece = new ArrayList<>();
                name = ENTRY_PARAGRAPH + entry.name();
                debug = List.of();
                origin = entry.origin();
                entries.add(new Entry(entry.name(), name, entry.parameters()));
            }
            piece.add(statement);
        }
        paragraphs.add(new Paragraph(name, piece, whole.segment(), debug, origin));
    }

    /**
     * 章の段番号 (要件 FR-061)。書かれていなければ 0 である。
     *
     * <p>0〜49 は常駐する段であり、ふつうの章と振る舞いが変わらない。50〜99 は
     * <b>独立段</b>であり、別の段から制御が移るたびに初期状態へ戻る。
     */
    private int segmentOf(CobolParser.SectionHeaderContext context) {
        if (context.NUMBER() == null) {
            return 0;
        }
        try {
            return Integer.parseInt(context.NUMBER().getText());
        } catch (NumberFormatException e) {
            report(ReferenceResolver.originOf(context),
                    "a segment number must be an integer: " + context.NUMBER().getText());
            return 0;
        }
    }

    /**
     * 宣言節を読む (要件 FR-105)。
     *
     * <p>{@code USE AFTER STANDARD ERROR PROCEDURE} は文ではない。その節が<b>いつ動くか</b>の
     * 宣言であり、入出力で異常が起きたときに呼ばれて、終われば元の場所へ戻る。
     *
     * <h2>デバッグの節は読み捨てる (要件 FR-193)</h2>
     * <p>{@code USE FOR DEBUGGING} の節は、{@code WITH DEBUGGING MODE} が書かれて
     * <b>いなければ注釈と同じ</b>である。これは手加減ではなく規格の決まりであり、
     * 7 桁目の {@code D} を落とすのと同じ扱いをここでもする。いまの翻訳系は
     * デバッグを有効にする道を持っていない ({@code FixedFormatReader.standard()}) ので、
     * 節はいつも注釈になる。
     *
     * <p>本体を<b>組み立てない</b>のが肝である。組み立てると、その中の
     * {@code DEBUG-ITEM} のような特殊レジスタを「宣言されていない」と言うことになる。
     * 注釈なのだから、読まないのが正しい。
     */
    private void addDeclarative(CobolParser.DeclarativeSectionContext context,
                                List<Paragraph> paragraphs, List<Section> sections,
                                List<Declarative> declaratives) {
        boolean debugging = context.useStatement().debugTarget() != null;
        if (debugging && !specialNames.debuggingMode()) {
            // WITH DEBUGGING MODE を書かなければ、この節は注釈と同じである。
            // 本体を組み立てないのが肝である。組み立てると、その中の DEBUG-ITEM を
            // 「宣言されていない」と言うことになる
            return;
        }
        String name = wordOf(context.sectionHeader().paragraphName());
        Origin origin = ReferenceResolver.originOf(context.sectionHeader());
        currentSectionName = name;
        boolean outer = inDeclarative;
        boolean outerDebug = inDebugSection;
        boolean reporting = context.useStatement().REPORTING() != null;
        if (reporting && !bindReporting(context.useStatement(), name, origin)) {
            return;
        }
        inDeclarative = true;
        // 見張られるのは<b>デバッグの節でない</b>宣言節である。USE AFTER ERROR の節は
        // 手続き名で見張れて、DEBUG-CONTENTS は USE PROCEDURE になる (要件 FR-193)。
        // デバッグの節そのものを見張ると、際限なく自分を呼ぶことになる
        inDebugSection = debugging;
        try {
            paragraphs.add(new Paragraph(keyOf(name, name), statementsOf(context.sentence()),
                    0, debugging ? List.of() : debugEntry(name, origin), origin));
            for (CobolParser.ParagraphContext paragraph : context.paragraph()) {
                addParagraph(paragraph, paragraphs, 0, name);
            }
        } finally {
            inDeclarative = outer;
            inDebugSection = outerDebug;
            reportingFor = null;
        }
        String last = paragraphs.get(paragraphs.size() - 1).name();
        sections.add(new Section(name, keyOf(name, name), last, true));
        if (debugging) {
            addDebugSection(context, keyOf(name, name), last, origin);
            return;
        }
        if (reporting) {
            // 入出力の誤りでは動かない。集団を置く文がこの節を呼ぶ
            reportLowering.useBefore(reportGroupNamed(context.useStatement().IDENTIFIER().getText()),
                    keyOf(name, name), last);
            return;
        }

        CobolParser.UseTargetContext target = context.useStatement().useTarget();
        OpenMode mode = modeOf(target);
        List<FileDescription> named = new ArrayList<>();
        for (org.antlr.v4.runtime.tree.TerminalNode identifier : target.IDENTIFIER()) {
            FileDescription file = fileOf(identifier.getText(), origin);
            if (file == null) {
                return;
            }
            named.add(file);
        }
        // USE GLOBAL は<b>囲まれたプログラムの入出力でも</b>動く (要件 FR-091)
        boolean global = context.useStatement().GLOBAL() != null;
        declaratives.add(new Declarative(name, name, last, named, mode, global, origin));
    }

    /**
     * デバッグの節が何を見張るかを控える (要件 FR-193)。
     *
     * <p>いま支えているのは<b>手続き名</b>と {@code ALL PROCEDURES} だけである。
     * {@code ALL REFERENCES OF 項目} とファイル名は、まだ動かせない。
     * 断らずに<b>告げて通す</b> — 節が動かないだけで、残りの翻訳は正しいからである
     * (暫定判断 P-079)。
     */
    private void addDebugSection(CobolParser.DeclarativeSectionContext context,
                                 String first, String last, Origin origin) {
        boolean all = false;
        Set<String> names = new LinkedHashSet<>();
        Set<String> watchedFiles = new LinkedHashSet<>();
        Set<DataItem> items = new LinkedHashSet<>();
        Set<DataItem> allRefs = new LinkedHashSet<>();
        for (CobolParser.DebugItemContext item
                : context.useStatement().debugTarget().debugItem()) {
            if (item.PROCEDURES() != null) {
                all = true;
                continue;
            }
            if (item.identifier() != null) {
                // ALL REFERENCES OF 一意名。修飾を書けるので、解決して項目そのものを持つ。
                // <b>添字は書かない</b>。表の 1 個ではなく、その名前そのものを見張る
                DataItem watched = resolver.resolveName(item.identifier().qualifiedDataName(),
                        ReferenceResolver.originOf(item.identifier()));
                if (watched != null) {
                    allRefs.add(watched);
                }
                continue;
            }
            String written = item.IDENTIFIER().getText().toUpperCase(Locale.ROOT);
            if (files.containsKey(written)) {
                watchedFiles.add(written);
                continue;
            }
            List<DataItem> found = layout.findAll(written);
            if (found.size() == 1) {
                // 修飾を書かない一意名。受け取る側になったときだけ動く
                items.add(found.get(0));
                continue;
            }
            names.add(written);
        }
        if (all || !names.isEmpty() || !watchedFiles.isEmpty()
                || !items.isEmpty() || !allRefs.isEmpty()) {
            debugSections.add(new DebugSection(first, last, all, names, watchedFiles,
                    items, allRefs));
        }
    }

    /**
     * 節を動かす文を作る。
     *
     * @param receiving 中身が書き換わる参照。{@code null} なら<b>どれも書き換わる扱い</b>
     *                  にする。{@code PERFORM} の {@code VARYING} / {@code UNTIL} が
     *                  そうで、条件に書いただけの名前でも見張りが動く
     *                  (DB201A の {@code PERFORM-UNTIL-1})
     * @param only      その段に現れる項目だけに絞る。{@code null} なら絞らない
     */
    private List<Statement> entriesFor(List<ReferenceResolver.Traced> referenced,
                                       Set<DataReference> receiving, Origin origin,
                                       Set<DataItem> only) {
        // 受け取る側かどうかは<b>項目で</b>照らす。ADD ID-1 ID-1 TO ID-1 では、
        // 送出側として書かれた ID-1 も同じ項目である (DB201A の ADD-TEST-4)
        Set<DataItem> receivingItems = new LinkedHashSet<>();
        if (receiving != null) {
            receiving.forEach(r -> receivingItems.add(r.item()));
        }
        List<Statement> out = new ArrayList<>();
        Set<DataItem> done = new LinkedHashSet<>();
        for (ReferenceResolver.Traced traced : referenced) {
            DataItem item = traced.reference().item();
            if ((only != null && !only.contains(item)) || !done.add(item)) {
                continue;
            }
            for (DebugSection section : debugSections) {
                if (section.allRefs().contains(item)
                        || (section.items().contains(item)
                                && (receiving == null || receivingItems.contains(item)))) {
                    out.addAll(itemDebugEntry(section, traced, origin));
                }
            }
        }
        return out;
    }

    /**
     * 見張られた一意名を指した文のあとに継ぐ、節を動かす文 (要件 FR-193)。
     *
     * <p>{@code ALL REFERENCES OF} を書けば<b>指したたび</b>に動く。書かなければ
     * <b>受け取る側になったとき</b>だけ動く。書かれた順に並べる。
     *
     * @param referenced その文が書いたとおりに指した一意名 (解決した順)
     */
    private List<Statement> itemDebugEntries(Statement built,
                                             List<ReferenceResolver.Traced> referenced,
                                             Origin origin) {
        if (referenced.isEmpty()) {
            return List.of();
        }
        Set<DataReference> receiving = receivingOf(built);
        List<ReferenceResolver.Traced> ordered = new ArrayList<>(referenced);
        // 書かれた順に並べ直す。添字は一意名より<b>あとに</b>解決されるので、
        // 控えた順のままだと「X (I)」の I が先に来てしまう
        ordered.sort((a, b) -> {
            int line = Integer.compare(a.reference().origin().line(),
                    b.reference().origin().line());
            return line != 0 ? line : Integer.compare(a.reference().origin().column(),
                    b.reference().origin().column());
        });
        // <b>指した回数ではなく、指された名前の数だけ</b>動く。
        // ADD ID-2 ID-2 ID-2 ID-2 TO ID-3 で動くのは 1 度である (DB201A の ADD-TEST-1)
        return entriesFor(ordered, receiving, origin, null);
    }

    /** 一意名 1 個ぶんの、節を動かす文。 */
    private List<Statement> itemDebugEntry(DebugSection section, ReferenceResolver.Traced traced,
                                           Origin origin) {
        DataReference reference = traced.reference();
        DataReference item = resolver.resolveName("DEBUG-ITEM", origin);
        DataReference name = resolver.resolveName("DEBUG-NAME", origin);
        DataReference line = resolver.resolveName("DEBUG-LINE", origin);
        DataReference held = resolver.resolveName("DEBUG-CONTENTS", origin);
        if (item == null || name == null || line == null || held == null) {
            return List.of();
        }
        List<Statement> body = new ArrayList<>();
        body.add(textMove(new Operand.Literal(
                new LiteralValue.Figure(LiteralValue.FigurativeConstant.SPACE)), item, origin));
        body.add(textMove(new Operand.Literal(new LiteralValue.Text(traced.written())),
                name, origin));
        body.add(textMove(new Operand.Literal(
                new LiteralValue.Text(DataDivisionBuilder.debugLine(origin))), line, origin));
        for (int i = 0; i < reference.subscripts().size() && i < 3; i++) {
            Statement move = subscriptMove(reference.subscripts().get(i), i + 1, origin);
            if (move == null) {
                return List.of();
            }
            body.add(move);
        }
        // DEBUG-CONTENTS は<b>文が終わったあとの</b>中身である。継いだ位置がそのまま
        // 「あと」なので、ここで写せばよい
        body.add(textMove(new Operand.Reference(reference), held, origin));
        body.add(new Statement.Perform(section.first(), section.last(), null, null,
                false, List.of(), List.of(), origin));
        return wrapped(body, origin);
    }

    /**
     * その文が<b>中身を書き換える</b>一意名 (要件 FR-193)。
     *
     * <p>{@code ALL REFERENCES OF} を書かない見張りは、ここに挙がったものにだけ効く。
     * 参照の同一性で照らす。手続き部を組み立てたときの参照そのものが意味木に入って
     * いるので、名前で照らすより確かである。
     *
     * <p>挙げていない文もある。挙げ落としは<b>節が動かない</b>ほうへ倒れるので、
     * 誤って動かすより安全である (暫定判断 P-081)。
     */
    private Set<DataReference> receivingOf(Statement statement) {
        Set<DataReference> out = java.util.Collections.newSetFromMap(
                new java.util.IdentityHashMap<>());
        if (statement instanceof Statement.Move move) {
            move.targets().forEach(t -> out.add(t.reference()));
        } else if (statement instanceof Statement.Arithmetic arithmetic) {
            arithmetic.targets().forEach(t -> out.add(t.reference()));
        } else if (statement instanceof Statement.Compute compute) {
            compute.targets().forEach(t -> out.add(t.reference()));
        } else if (statement instanceof Statement.DivideRemainder divide) {
            out.add(divide.quotient().reference());
            out.add(divide.remainder().reference());
        } else if (statement instanceof Statement.Initialize initialize) {
            out.add(initialize.target());
        } else if (statement instanceof Statement.Accept accept) {
            out.add(accept.target());
        } else if (statement instanceof Statement.Inspect inspect) {
            inspect.clauses().stream().filter(c -> c.counter() != null)
                    .forEach(c -> out.add(c.counter()));
            if (inspect.converting() != null
                    || inspect.clauses().stream().anyMatch(c -> c.to() != null)) {
                out.add(inspect.target());
            }
        } else if (statement instanceof Statement.StringStatement text) {
            out.add(text.target());
            if (text.pointer() != null) {
                out.add(text.pointer());
            }
        } else if (statement instanceof Statement.Unstring unstring) {
            unstring.targets().forEach(t -> {
                out.add(t.field());
                if (t.delimiter() != null) {
                    out.add(t.delimiter());
                }
                if (t.count() != null) {
                    out.add(t.count());
                }
            });
            if (unstring.pointer() != null) {
                out.add(unstring.pointer());
            }
            if (unstring.tallying() != null) {
                out.add(unstring.tallying());
            }
        } else if (statement instanceof Statement.Read read && read.into() != null) {
            read.into().targets().forEach(t -> out.add(t.reference()));
        } else if (statement instanceof Statement.Return returned && returned.into() != null) {
            returned.into().targets().forEach(t -> out.add(t.reference()));
        } else if (statement instanceof Statement.Call call) {
            call.arguments().stream()
                    .filter(argument -> !argument.byContent() && !argument.omitted())
                    .map(Statement.Call.Argument::value)
                    .filter(Operand.Reference.class::isInstance)
                    .map(Operand.Reference.class::cast)
                    .forEach(reference -> out.add(reference.reference()));
        } else if (statement instanceof Statement.Cics cics
                && cics.operation() == Statement.CicsOperation.LINK
                && cics.commarea() != null) {
            out.add(cics.commarea());
        } else if (statement instanceof Statement.CicsExtended extended) {
            out.addAll(extended.receivers());
        } else if (statement instanceof Statement.CicsAssign assign) {
            out.add(assign.target());
        } else if (statement instanceof Statement.CicsReceiveMap receive) {
            out.add(receive.into());
        } else if (statement instanceof Statement.CicsDeedit deedit) {
            out.add(deedit.field());
        } else if (statement instanceof Statement.CicsTerminalUctran terminal && !terminal.set()) {
            out.add(terminal.uctranst());
        } else if (statement instanceof Statement.CicsInquireAssociation association) {
            java.util.stream.Stream.of(association.applid(), association.userid(), association.facilityName(),
                    association.networkId(), association.facilityType()).filter(java.util.Objects::nonNull)
                    .forEach(out::add);
        } else if (statement instanceof Statement.CicsAsyncCommand async
                && async.kind() != dev.cobolonjava.cics.CicsRuntimeOps.ASYNC_FREE_CHILD) {
            if (async.kind() != dev.cobolonjava.cics.CicsRuntimeOps.ASYNC_FETCH_CHILD) {
                out.add(async.token());
            }
            if (async.kind() != dev.cobolonjava.cics.CicsRuntimeOps.ASYNC_RUN) {
                java.util.stream.Stream.of(async.channelData(), async.completionStatus(), async.abendCode())
                        .filter(java.util.Objects::nonNull).forEach(out::add);
            }
        } else if (statement instanceof Statement.CicsIntervalCommand interval
                && interval.kind() == dev.cobolonjava.cics.CicsRuntimeOps.INTERVAL_RETRIEVE) {
            java.util.stream.Stream.of(interval.data(), interval.lengthArea(), interval.returnTransactionData(),
                    interval.returnTerminalData(), interval.queueData()).filter(java.util.Objects::nonNull)
                    .forEach(out::add);
        } else if (statement instanceof Statement.CicsQueueCommand queue) {
            int kind = queue.kind();
            if (kind == dev.cobolonjava.cics.CicsRuntimeOps.QUEUE_READQ_TS
                    || kind == dev.cobolonjava.cics.CicsRuntimeOps.QUEUE_READQ_TD) {
                out.add(queue.data());
                if (queue.lengthArea() != null) {
                    out.add(queue.lengthArea());
                }
            }
            if (queue.numItems() != null) {
                out.add(queue.numItems());
            }
            if (kind == dev.cobolonjava.cics.CicsRuntimeOps.QUEUE_WRITEQ_TS && queue.itemArea() != null
                    && (queue.flags() & dev.cobolonjava.cics.CicsRuntimeOps.QUEUE_REWRITE) == 0) {
                out.add(queue.itemArea());
            }
        } else if (statement instanceof Statement.CicsFileCommand file) {
            int kind = file.kind();
            if (kind == dev.cobolonjava.cics.CicsRuntimeOps.FILE_READ
                    || kind == dev.cobolonjava.cics.CicsRuntimeOps.FILE_READNEXT
                    || kind == dev.cobolonjava.cics.CicsRuntimeOps.FILE_READPREV) {
                out.add(file.data());
                out.add(file.ridfld());
                if (file.lengthArea() != null) {
                    out.add(file.lengthArea());
                }
            }
            if (file.numrec() != null) {
                out.add(file.numrec());
            }
        } else if (statement instanceof Statement.CicsContainer container && !container.put()) {
            out.add(container.area());
            if (container.lengthData() != null) {
                out.add(container.lengthData());
            }
        } else if (statement instanceof Statement.Sql sql) {
            out.add(sql.sqlca());
            for (Statement.SqlHost host : sql.outputs()) {
                out.add(host.value());
                if (host.indicator() != null) {
                    out.add(host.indicator());
                }
            }
        } else if (statement instanceof Statement.CicsAskTime ask && ask.abstime() != null) {
            out.add(ask.abstime());
        } else if (statement instanceof Statement.CicsFormatTime format) {
            if (format.date() != null) {
                out.add(format.date());
            }
            if (format.time() != null) {
                out.add(format.time());
            }
        } else if (statement instanceof Statement.Search search && search.varying() != null) {
            out.add(search.varying());
        } else if (statement instanceof Statement.Sequence sequence) {
            sequence.statements().forEach(child -> out.addAll(receivingOf(child)));
        } else if (statement instanceof Statement.Shared shared) {
            shared.statements().forEach(child -> out.addAll(receivingOf(child)));
        } else if (statement instanceof Statement.Perform perform) {
            perform.varying().forEach(varying -> out.add(varying.target()));
        }
        // レコード名は書き換わる側である。FROM を書けば転記され、書かなくても
        // 出力の対象そのものである
        DataItem record = null;
        if (statement instanceof Statement.Write write) {
            record = write.record();
        } else if (statement instanceof Statement.Rewrite rewrite) {
            record = rewrite.record();
        } else if (statement instanceof Statement.Release release) {
            record = release.record();
        }
        if (record != null && writtenRecords.containsKey(record)) {
            out.add(writtenRecords.get(record));
        }
        return out;
    }

    private static LiteralValue numberOf(int value) {
        return new LiteralValue.Number(
                Decimal.of(java.math.BigInteger.valueOf(Math.abs(value)), 0,
                        value < 0 ? -1 : 1));
    }

    /** 添字 1 個を {@code DEBUG-SUB-n} へ入れる文。 */
    private Statement subscriptMove(DataReference.Subscript subscript, int index, Origin origin) {
        DataReference target = resolver.resolveName("DEBUG-SUB-" + index, origin);
        if (target == null) {
            return null;
        }
        if (subscript instanceof DataReference.Subscript.Constant constant) {
            return new Statement.Move(new Operand.Literal(numberOf(constant.value())),
                    List.of(new Statement.Move.Target(target, MoveRules.Kind.NUMERIC)),
                    false, origin);
        }
        if (!(subscript instanceof DataReference.Subscript.Variable variable)) {
            return null;
        }
        // 指標そのものを写す。相対指定のずれは足してから写す
        Operand source = new Operand.Reference(variable.reference());
        if (variable.offset() == 0) {
            return new Statement.Move(source,
                    List.of(new Statement.Move.Target(target, MoveRules.Kind.NUMERIC)),
                    false, origin);
        }
        return new Statement.Arithmetic(Statement.Arithmetic.Operator.ADD,
                List.of(source, new Operand.Literal(numberOf(variable.offset()))),
                null,
                List.of(new Statement.Arithmetic.Target(target, false)),
                null, origin);
    }

    /**
     * 入出力の文の<b>中</b>へ見張りを入れる (要件 FR-193)。
     *
     * <p>入出力そのものの直後、{@code INVALID KEY} や {@code AT END} の枝へ飛ぶ前に
     * 動かす。うしろに継ぐだけでは、飛んでしまって間に合わない。
     *
     * @return 入れられなければ {@code null}
     */
    private static Statement withInnerDebug(Statement built, List<Statement> entries) {
        if (built instanceof Statement.Write write) {
            return new Statement.Write(write.file(), write.record(), write.from(),
                    write.keyCheck(), write.advancing(), write.pageCheck(),
                    joined(write.debug(), entries), write.origin());
        }
        if (built instanceof Statement.Rewrite rewrite) {
            return new Statement.Rewrite(rewrite.file(), rewrite.record(), rewrite.from(),
                    rewrite.keyCheck(), joined(rewrite.debug(), entries), rewrite.origin());
        }
        if (built instanceof Statement.Delete delete) {
            return new Statement.Delete(delete.file(), delete.keyCheck(),
                    joined(delete.debug(), entries), delete.origin());
        }
        if (built instanceof Statement.Start start) {
            return new Statement.Start(start.file(), start.keyIndex(), start.key(),
                    start.relation(), start.keyCheck(), joined(start.debug(), entries),
                    start.origin());
        }
        return null;
    }

    private static List<Statement> joined(List<Statement> first, List<Statement> second) {
        List<Statement> out = new ArrayList<>(first);
        out.addAll(second);
        return List.copyOf(out);
    }

    /**
     * {@code WRITE} / {@code REWRITE} / {@code RELEASE} のレコード名を控える (要件 FR-193)。
     *
     * <p>名前から項目を直に引いているので解決するところを通らない。見張りから見れば
     * <b>書いたとおりに指した名前</b>であり、しかも<b>中身が書き換わる</b>側である。
     */
    private void traceRecord(DataItem record, Origin origin) {
        DataReference reference = new DataReference(record, List.of(), null, origin);
        resolver.trace(reference);
        writtenRecords.put(record, reference);
    }

    /** 控えたレコード名の参照。受け取る側かどうかを見るときに引く。 */
    private final java.util.Map<DataItem, DataReference> writtenRecords =
            new java.util.IdentityHashMap<>();

    /** 見張られている一意名があるか。無ければ文を包む支度そのものを省く。 */
    private boolean watchesItems() {
        for (DebugSection section : debugSections) {
            if (!section.items().isEmpty() || !section.allRefs().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * ファイル名を見張るデバッグの節を動かす文 (要件 FR-193)。
     *
     * <p>そのファイルを名指した入出力文の<b>直後</b>に動く。{@code DEBUG-NAME} には
     * ファイルの名前が入り、{@code DEBUG-CONTENTS} には
     * <b>{@code READ} なら読んだレコード</b>、それ以外なら空白が入る。規格がそう決めている。
     *
     * <p>{@code DEBUG-LINE} はその入出力文の行である。手続き名の見張りと違って
     * 「移した側」が別にいるわけではないので、<b>組み立てるときに文字にして埋める</b>。
     *
     * @param read {@code READ} なら {@code true}。レコードを {@code DEBUG-CONTENTS} へ入れる
     * @return 見張られていなければ空
     */
    private List<Statement> fileDebugEntry(FileDescription file, boolean read, Origin origin) {
        if (debugSections.isEmpty() || inDebugSection || file == null) {
            return List.of();
        }
        String upper = file.name().toUpperCase(Locale.ROOT);
        List<Statement> body = new ArrayList<>();
        for (DebugSection section : debugSections) {
            if (!section.files().contains(upper)) {
                continue;
            }
            DataReference item = resolver.resolveName("DEBUG-ITEM", origin);
            DataReference name = resolver.resolveName("DEBUG-NAME", origin);
            DataReference line = resolver.resolveName("DEBUG-LINE", origin);
            if (item == null || name == null || line == null) {
                return List.of();
            }
            body.add(textMove(new Operand.Literal(
                    new LiteralValue.Figure(LiteralValue.FigurativeConstant.SPACE)), item, origin));
            body.add(textMove(new Operand.Literal(new LiteralValue.Text(file.name())),
                    name, origin));
            body.add(textMove(new Operand.Literal(
                    new LiteralValue.Text(DataDivisionBuilder.debugLine(origin))), line, origin));
            if (read && !file.records().isEmpty()) {
                DataReference held = resolver.resolveName("DEBUG-CONTENTS", origin);
                if (held == null) {
                    return List.of();
                }
                DataReference area =
                        new DataReference(file.records().get(0), List.of(), null, origin);
                body.add(textMove(new Operand.Reference(area), held, origin));
            }
            body.add(new Statement.Perform(section.first(), section.last(), null, null,
                    false, List.of(), List.of(), origin));
        }
        return wrapped(body, origin);
    }

    /**
     * 手続きへ入るときに、デバッグの節を動かす文の並び (要件 FR-193)。
     *
     * <p>まず {@code DEBUG-ITEM} を空白で埋め、名前と行番号を入れてから節を実行する。
     * 全体を空白にするので、{@code DEBUG-SUB-1} から {@code -3} と
     * {@code DEBUG-CONTENTS} は空白になる。手続き名の参照では規格もそう決めている。
     *
     * @param simple 書かれたとおりの手続き名
     * @return 見張られていなければ空
     */
    private List<Statement> debugEntry(String simple, Origin origin) {
        return debugEntry(simple, null, origin);
    }

    /**
     * デバッグの節を動かす文を組み立てる。
     *
     * @param contents {@code DEBUG-CONTENTS} に入れる文字列。無ければ空白のまま
     */
    private List<Statement> debugEntry(String simple, String contents, Origin origin) {
        if (debugSections.isEmpty() || simple == null) {
            return List.of();
        }
        String upper = simple.toUpperCase(Locale.ROOT);
        List<Statement> body = new ArrayList<>();
        for (DebugSection section : debugSections) {
            if (!section.all() && !section.names().contains(upper)) {
                continue;
            }
            DataReference item = resolver.resolveName("DEBUG-ITEM", origin);
            DataReference name = resolver.resolveName("DEBUG-NAME", origin);
            DataReference line = resolver.resolveName("DEBUG-LINE", origin);
            DataReference slot = resolver.resolveName(
                    DataDivisionBuilder.DEBUG_LINE_SLOT, origin);
            if (item == null || name == null || line == null || slot == null) {
                return List.of();
            }
            body.add(textMove(new Operand.Literal(
                    new LiteralValue.Figure(LiteralValue.FigurativeConstant.SPACE)), item, origin));
            body.add(textMove(new Operand.Literal(new LiteralValue.Text(simple)), name, origin));
            body.add(textMove(new Operand.Reference(slot), line, origin));
            DataReference why = resolver.resolveName(DataDivisionBuilder.DEBUG_REASON_SLOT, origin);
            DataReference held0 = resolver.resolveName("DEBUG-CONTENTS", origin);
            if (why == null || held0 == null) {
                return List.of();
            }
            // なぜその手続きへ来たか。移した側が控えたものをそのまま写す (要件 FR-193)
            body.add(textMove(new Operand.Reference(why), held0, origin));
            if (contents != null) {
                DataReference held = resolver.resolveName("DEBUG-CONTENTS", origin);
                if (held == null) {
                    return List.of();
                }
                body.add(textMove(new Operand.Literal(new LiteralValue.Text(contents)),
                        held, origin));
            }
            body.add(new Statement.Perform(section.first(), section.last(), null, null,
                    false, List.of(), List.of(), origin));
        }
        return wrapped(body, origin);
    }

    /**
     * 実行時の切り替えで止められるように包む (要件 FR-193)。
     *
     * <p>空のままなら包まない。デバッグを書いていないプログラムには<b>命令が
     * まったく出ない</b>という性質を保つためである。
     */
    private static List<Statement> wrapped(List<Statement> body, Origin origin) {
        return body.isEmpty() ? List.of() : List.of(new Statement.DebugEntry(body, origin));
    }

    private static Statement textMove(Operand source, DataReference target, Origin origin) {
        return new Statement.Move(source,
                List.of(new Statement.Move.Target(target, MoveRules.Kind.ALPHANUMERIC)),
                false, origin);
    }

    private static OpenMode modeOf(CobolParser.UseTargetContext target) {
        if (target.INPUT() != null) {
            return OpenMode.INPUT;
        }
        if (target.OUTPUT() != null) {
            return OpenMode.OUTPUT;
        }
        if (target.I_O() != null) {
            return OpenMode.IO;
        }
        return target.EXTEND() != null ? OpenMode.EXTEND : null;
    }

    /**
     * 文 (センテンス) の並びを組み立てる。
     *
     * <p>1 つの文を {@link Statement.Sentence} で束ねて残す。並べて出すだけなら束ねる
     * 必要はないが、{@code NEXT SENTENCE} の飛び先が<b>文の終わり</b>だからである。
     */
    private List<Statement> statementsOf(List<CobolParser.SentenceContext> sentences) {
        List<Statement> statements = new ArrayList<>();
        for (CobolParser.SentenceContext sentence : sentences) {
            List<Statement> body = listOf(sentence.statement());
            statements.add(new Statement.Sentence(body,
                    ReferenceResolver.originOf(sentence)));
        }
        return statements;
    }

    /**
     * 文 1 つを組み立てる。見張られた一意名を指していれば、そのあとに節を動かす文を継ぐ
     * (要件 FR-193)。
     *
     * <p>控え帳を<b>文ごとに積む</b>。{@code IF} の条件で指した名前はその {@code IF} の
     * ものであり、中に書いた文のものではない。
     */
    private Statement statementOf(CobolParser.StatementContext context) {
        if (inDebugSection || !watchesItems()) {
            return rejectReadOnlyReceivers(
                    builtStatementOf(context), ReferenceResolver.originOf(context));
        }
        resolver.pushTrace();
        Statement built;
        List<ReferenceResolver.Traced> referenced;
        try {
            built = builtStatementOf(context);
        } finally {
            referenced = resolver.popTrace();
        }
        if (built == null) {
            return null;
        }
        Origin at = ReferenceResolver.originOf(context);
        built = rejectReadOnlyReceivers(built, at);
        if (built == null) {
            return null;
        }
        List<Statement> entries = itemDebugEntries(built, referenced, at);
        if (entries.isEmpty()) {
            return built;
        }
        // 入出力の文は<b>例外の枝へ飛ぶ前</b>に動かす。飛んだ先で DEBUG-ITEM を読む
        // 試験がある (DB203A の REWRITE-TEST-2)。文の中に持たせる場所がある
        Statement inside = withInnerDebug(built, entries);
        if (inside != null) {
            return inside;
        }
        List<Statement> body = new ArrayList<>();
        // 制御を移す文は<b>移す前</b>に動かす。移したあとでは戻ってこない
        // (DB201A の G-T-D-2 は飛び先で見張りが動いたことを確かめる)
        boolean transfers = built instanceof Statement.GoTo
                || built instanceof Statement.GoToDepending;
        if (transfers) {
            body.addAll(entries);
            body.add(built);
        } else {
            body.add(built);
            body.addAll(entries);
        }
        return new Statement.Sequence(List.copyOf(body), at);
    }

    private Statement rejectReadOnlyReceivers(Statement statement, Origin origin) {
        if (statement == null) {
            return null;
        }
        for (DataReference receiver : receivingOf(statement)) {
            if (receiver.item().readOnly()) {
                report(origin, describe(receiver) + " is read-only and cannot receive a value");
                return null;
            }
        }
        return statement;
    }

    private Statement builtStatementOf(CobolParser.StatementContext context) {
        if (context.execStatement() != null) {
            return cicsOf(context.execStatement());
        }
        if (context.moveStatement() != null) {
            return moveOf(context.moveStatement());
        }
        if (context.ifStatement() != null) {
            return ifOf(context.ifStatement());
        }
        if (context.performStatement() != null) {
            return performOf(context.performStatement());
        }
        if (context.evaluateStatement() != null) {
            return evaluateOf(context.evaluateStatement());
        }
        if (context.stopStatement() != null) {
            return stopOf(context.stopStatement());
        }
        if (context.stringStatement() != null) {
            return stringOf(context.stringStatement());
        }
        if (context.unstringStatement() != null) {
            return unstringOf(context.unstringStatement());
        }
        if (context.inspectStatement() != null) {
            return inspectOf(context.inspectStatement());
        }
        if (context.displayStatement() != null) {
            return displayOf(context.displayStatement());
        }
        if (context.continueStatement() != null) {
            return new Statement.Continue(ReferenceResolver.originOf(context));
        }
        if (context.addStatement() != null) {
            return addOf(context.addStatement());
        }
        if (context.subtractStatement() != null) {
            return subtractOf(context.subtractStatement());
        }
        if (context.multiplyStatement() != null) {
            return multiplyOf(context.multiplyStatement());
        }
        if (context.divideStatement() != null) {
            return divideOf(context.divideStatement());
        }
        if (context.computeStatement() != null) {
            return computeOf(context.computeStatement());
        }
        if (context.initiateStatement() != null) {
            return initiateOf(context.initiateStatement());
        }
        if (context.generateStatement() != null) {
            return generateOf(context.generateStatement());
        }
        if (context.terminateStatement() != null) {
            return terminateOf(context.terminateStatement());
        }
        if (context.suppressStatement() != null) {
            return suppressOf(context.suppressStatement());
        }
        if (context.goToStatement() != null) {
            return goToOf(context.goToStatement());
        }
        if (context.alterStatement() != null) {
            return alterOf(context.alterStatement());
        }
        if (context.searchStatement() != null) {
            return searchOf(context.searchStatement());
        }
        if (context.acceptStatement() != null) {
            return acceptOf(context.acceptStatement());
        }
        if (context.communicationStatement() != null) {
            // 支えていない (制約 C-5)。断るときは<b>何を読んだのか</b>まで書く
            report(ReferenceResolver.originOf(context.communicationStatement()),
                    "the communication module is not supported: "
                    + context.communicationStatement().getStart().getText());
            return null;
        }
        if (context.entryStatement() != null) {
            return entryOf(context.entryStatement());
        }
        if (context.initializeStatement() != null) {
            return initializeOf(context.initializeStatement());
        }
        if (context.setStatement() != null) {
            return setOf(context.setStatement());
        }
        if (context.allocateStatement() != null) {
            return allocateOf(context.allocateStatement());
        }
        if (context.freeStatement() != null) {
            var free = context.freeStatement();
            Origin origin = ReferenceResolver.originOf(free);
            List<DataReference> pointers = new ArrayList<>();
            for (var identifier : free.identifier()) {
                DataReference pointer = allocationPointer(identifier, origin);
                if (pointer == null) return null;
                pointers.add(pointer);
            }
            return new Statement.Free(List.copyOf(pointers), origin);
        }
        if (context.callStatement() != null) {
            return callOf(context.callStatement());
        }
        if (context.cancelStatement() != null) {
            return cancelOf(context.cancelStatement());
        }
        if (context.openStatement() != null) {
            return openOf(context.openStatement());
        }
        if (context.closeStatement() != null) {
            return closeOf(context.closeStatement());
        }
        if (context.readStatement() != null) {
            return readOf(context.readStatement());
        }
        if (context.writeStatement() != null) {
            return writeOf(context.writeStatement());
        }
        if (context.rewriteStatement() != null) {
            return rewriteOf(context.rewriteStatement());
        }
        if (context.deleteStatement() != null) {
            return deleteOf(context.deleteStatement());
        }
        if (context.startStatement() != null) {
            return startOf(context.startStatement());
        }
        if (context.sortStatement() != null) {
            return sortOf(context.sortStatement());
        }
        if (context.mergeStatement() != null) {
            return mergeOf(context.mergeStatement());
        }
        if (context.releaseStatement() != null) {
            return releaseOf(context.releaseStatement());
        }
        if (context.returnStatement() != null) {
            return returnOf(context.returnStatement());
        }
        if (context.exitStatement() != null) {
            Origin at = ReferenceResolver.originOf(context.exitStatement());
            if (context.exitStatement().PROGRAM() != null) {
                return new Statement.ExitProgram(at);
            }
            if (context.exitStatement().PERFORM() != null) {
                if (inlinePerformDepth == 0) {
                    report(at, "EXIT PERFORM must be written inside an in-line PERFORM");
                    return null;
                }
                return new Statement.Exit(context.exitStatement().CYCLE() != null
                        ? Statement.Exit.Kind.CYCLE : Statement.Exit.Kind.PERFORM, at);
            }
            if (context.exitStatement().PARAGRAPH() != null) {
                return new Statement.Exit(Statement.Exit.Kind.PARAGRAPH, at);
            }
            if (context.exitStatement().SECTION() != null) {
                if (currentSectionName == null) {
                    report(at, "EXIT SECTION must be written inside a section");
                    return null;
                }
                return new Statement.Exit(Statement.Exit.Kind.SECTION, at);
            }
            // EXIT だけなら何もしない。PERFORM ... THRU の終わりに置く段落のためにある
            return new Statement.Continue(at);
        }
        report(ReferenceResolver.originOf(context), "statement is not supported yet");
        return null;
    }

    /** プログラムの中で宣言された SQL cursor。DECLARE は OPEN より前に書かれる。 */
    /** いま効いている WHENEVER。書いた順に効くので、文を組み立てながら入れ替える。 */
    private Statement.SqlHandlers sqlHandlers = Statement.SqlHandlers.NONE;
    private final Map<String, SqlBlockParser.CursorDeclaration> sqlCursors = new java.util.HashMap<>();

    /** データ部に書かれた EXEC SQL の宣言を読む。 */
    private void declareSqlInDataDivision(CobolParser.ProgramUnitContext unit) {
        if (unit.dataDivision() == null) {
            return;
        }
        for (CobolParser.DataDivisionSectionContext section : unit.dataDivision().dataDivisionSection()) {
            List<CobolParser.ExecDeclarationContext> declarations;
            if (section.workingStorageSection() != null) {
                declarations = section.workingStorageSection().execDeclaration();
            } else if (section.localStorageSection() != null) {
                declarations = section.localStorageSection().execDeclaration();
            } else if (section.linkageSection() != null) {
                declarations = section.linkageSection().execDeclaration();
            } else {
                continue;
            }
            for (CobolParser.ExecDeclarationContext declaration : declarations) {
                Origin origin = ReferenceResolver.originOf(declaration);
                String text = declaration.EXEC_BLOCK().getText();
                if (!text.regionMatches(true, 0, "EXEC SQL", 0, "EXEC SQL".length())) {
                    report(origin, "only EXEC SQL declarations may appear in the DATA DIVISION");
                    continue;
                }
                Statement declared = sqlOf(text, origin);
                if (declared != null && !(declared instanceof Statement.Continue)) {
                    report(origin, "only EXEC SQL DECLARE may appear in the DATA DIVISION");
                }
            }
        }
    }

    /** EXEC SQL の 1 文を作る (要件 FR-150)。宣言は何もしない文になる。 */
    private Statement sqlOf(String text, Origin origin) {
        SqlBlockParser.Parsed parsed;
        try {
            parsed = SqlBlockParser.parse(text);
        } catch (IllegalArgumentException invalid) {
            report(origin, invalid.getMessage());
            return null;
        }
        if (parsed instanceof SqlBlockParser.TableDeclaration) {
            // precompiler が SQL を照合するための宣言であり、実行時の効果は無い (暫定判断 P-121)
            return new Statement.Continue(origin);
        }
        if (parsed instanceof SqlBlockParser.Whenever whenever) {
            sqlHandlers = sqlHandlers.with(whenever.condition(), whenever.target());
            return new Statement.Continue(origin);
        }
        if (parsed instanceof SqlBlockParser.CursorDeclaration cursor) {
            if (sqlCursors.putIfAbsent(cursor.cursor(), cursor) != null) {
                report(origin, "SQL cursor is declared twice: " + cursor.cursor());
                return null;
            }
            return new Statement.Continue(origin);
        }
        DataReference sqlca = sqlcaOf(origin);
        if (sqlca == null) {
            return null;
        }
        String statementId = origin.fileName() + ":" + origin.line();
        if (parsed instanceof SqlBlockParser.Transaction transaction) {
            return new Statement.Sql(transaction.commit() ? Statement.SqlKind.COMMIT
                    : Statement.SqlKind.ROLLBACK, statementId, null, null, null, false,
                    List.of(), List.of(), sqlca, sqlHandlers, origin);
        }
        if (parsed instanceof SqlBlockParser.Dynamic dynamic) {
            List<Statement.SqlHost> hosts = sqlHostsOf(dynamic.inputs(), origin);
            if (hosts != null && dynamic.text() != null) {
                // 文の源を先に、PREPARE INTO の SQLDA をあとに並べる
                List<Statement.SqlHost> source = sqlTextOf(dynamic.text(), origin);
                if (source != null) {
                    source = new ArrayList<>(source);
                    source.addAll(hosts);
                }
                hosts = source;
            }
            // 実行時が先頭の語で動的SQLと見分ける。静的な文は INSERT / UPDATE / DELETE / SELECT で始まる
            return hosts == null ? null : new Statement.Sql(Statement.SqlKind.EXECUTE, statementId,
                    dev.cobolonjava.db2.SqlOperation.UPDATE, dynamic.sql(), null, false,
                    hosts, List.of(), sqlca, sqlHandlers, origin);
        }
        SqlBlockParser.Executable executable = (SqlBlockParser.Executable) parsed;
        String sql = executable.sql();
        boolean withHold = false;
        List<SqlBlockParser.HostRef> inputRefs = executable.inputs();
        if (executable.cursor() != null) {
            SqlBlockParser.CursorDeclaration declared = sqlCursors.get(executable.cursor());
            if (declared == null) {
                report(origin, "SQL cursor is not declared before use: " + executable.cursor());
                return null;
            }
            sql = declared.sql();
            withHold = declared.withHold();
            // cursor の入力は OPEN のときに値を渡す
            inputRefs = executable.operation() == dev.cobolonjava.db2.SqlOperation.OPEN_CURSOR
                    ? declared.inputs() : List.of();
            if (!executable.inputs().isEmpty()) {
                if (!sql.startsWith("STATEMENT ")) {
                    report(origin, "OPEN USING requires a cursor for a prepared statement: "
                            + executable.cursor());
                    return null;
                }
                inputRefs = executable.inputs();
            }
        }
        List<Statement.SqlHost> inputs = sqlHostsOf(inputRefs, origin);
        List<Statement.SqlHost> outputs = sqlHostsOf(executable.outputs(), origin);
        if (inputs == null || outputs == null) {
            return null;
        }
        return new Statement.Sql(Statement.SqlKind.EXECUTE, statementId, executable.operation(), sql,
                executable.cursor(), withHold, inputs, outputs, sqlca, sqlHandlers, origin);
    }

    /** 動的SQLの文を持つ項目。固定長の文字か、長さと文字の2つの 49 レベルを持つ群 (VARCHAR)。 */
    private List<Statement.SqlHost> sqlTextOf(SqlBlockParser.HostRef ref, Origin origin) {
        Statement.SqlHost host = sqlHostOf(ref, origin);
        if (host == null) {
            return null;
        }
        if (host.kind() != dev.cobolonjava.db2.Db2RuntimeOps.CHARACTER
                && host.kind() != dev.cobolonjava.db2.Db2RuntimeOps.VARIABLE_TEXT) {
            report(origin, "dynamic SQL text must be a character item or a VARCHAR group: " + ref.name());
            return null;
        }
        return List.of(host);
    }

    /** 2 byte の 2 進の長さと文字を 49 レベルに持つ群 (VARCHAR) か。 */
    private static boolean isVarchar(DataItem item) {
        List<DataItem> parts = item.children();
        return parts.size() == 2 && parts.stream().allMatch(part -> part.level() == 49)
                && (parts.get(0).usage() == Usage.COMP || parts.get(0).usage() == Usage.COMP_5)
                && parts.get(0).length() == 2;
    }

    private DataReference sqlcaOf(Origin origin) {
        if (layout.findAll("SQLCA").isEmpty()) {
            report(origin, "EXEC SQL requires EXEC SQL INCLUDE SQLCA END-EXEC");
            return null;
        }
        DataReference sqlca = resolver.resolveName("SQLCA", origin);
        if (sqlca != null && (sqlca.constantLength().isEmpty()
                || sqlca.constantLength().getAsInt() != dev.cobolonjava.db2.Db2RuntimeOps.SQLCA_LENGTH)) {
            report(origin, "SQLCA must be " + dev.cobolonjava.db2.Db2RuntimeOps.SQLCA_LENGTH + " bytes");
            return null;
        }
        return sqlca;
    }

    private List<Statement.SqlHost> sqlHostsOf(List<SqlBlockParser.HostRef> refs, Origin origin) {
        List<Statement.SqlHost> out = new ArrayList<>();
        for (SqlBlockParser.HostRef ref : refs) {
            Statement.SqlHost host = sqlHostOf(ref, origin);
            if (host == null) {
                return null;
            }
            out.add(host);
        }
        return out;
    }

    /**
     * host variable の形を翻訳時に決める (要件 FR-152)。
     *
     * <p>固定長の文字、VARCHAR の群 (49 レベル)、国別、2 byte 文字、パック 10 進、ゾーン 10 進、2 進、
     * 浮動小数点を受ける。ほかの群を文字として渡すと、長さや null の扱いが変わるので断る。
     */
    private Statement.SqlHost sqlHostOf(SqlBlockParser.HostRef ref, Origin origin) {
        DataReference value = resolver.resolveName(ref.name(), origin);
        if (value == null) {
            return null;
        }
        DataItem item = value.item();
        if (ref.descriptor()) {
            if (item.children().isEmpty()) {
                report(origin, "an SQLDA must be a group item: " + ref.name());
                return null;
            }
            return new Statement.SqlHost(value, null, dev.cobolonjava.db2.Db2RuntimeOps.DESCRIPTOR, 0, 0, 0);
        }
        DataCategory category = DataCategory.of(value);
        if (value.constantLength().isEmpty()) {
            report(origin, "SQL host variable must have a fixed length: " + ref.name());
            return null;
        }
        int kind;
        int digits = 0;
        int scale = 0;
        int extra = 0;
        if (isVarchar(item)) {
            kind = dev.cobolonjava.db2.Db2RuntimeOps.VARIABLE_TEXT;
        } else if (item.usage() == Usage.COMP_1 || item.usage() == Usage.COMP_2) {
            kind = dev.cobolonjava.db2.Db2RuntimeOps.FLOATING;
        } else if (category == DataCategory.NATIONAL) {
            kind = dev.cobolonjava.db2.Db2RuntimeOps.NATIONAL;
        } else if (category == DataCategory.DBCS) {
            kind = dev.cobolonjava.db2.Db2RuntimeOps.GRAPHIC;
        } else if (category == DataCategory.ALPHANUMERIC || category == DataCategory.ALPHABETIC) {
            kind = dev.cobolonjava.db2.Db2RuntimeOps.CHARACTER;
        } else if ((category == DataCategory.NUMERIC_INTEGER
                || category == DataCategory.NUMERIC_NONINTEGER) && item.picture() != null) {
            Usage usage = item.usage() == null ? Usage.DISPLAY : item.usage();
            digits = item.picture().digits();
            scale = item.picture().scale();
            switch (usage) {
                case COMP_3 -> {
                    kind = dev.cobolonjava.db2.Db2RuntimeOps.PACKED;
                    extra = item.picture().signPosition().isSigned() ? 1 : 0;
                }
                case DISPLAY -> {
                    kind = dev.cobolonjava.db2.Db2RuntimeOps.ZONED;
                    extra = item.picture().signPosition().ordinal();
                }
                // COMP-5 は桁で切り詰めない。COMP / BINARY は TRUNC(STD) である
                case COMP -> kind = dev.cobolonjava.db2.Db2RuntimeOps.BINARY;
                case COMP_5 -> {
                    kind = dev.cobolonjava.db2.Db2RuntimeOps.BINARY;
                    extra = 1;
                }
                default -> {
                    report(origin, "SQL host variable usage is not supported yet: " + ref.name());
                    return null;
                }
            }
        } else {
            report(origin, "SQL host variable must be CHAR, packed, zoned or binary: " + ref.name());
            return null;
        }
        DataReference indicator = null;
        if (ref.indicator() != null) {
            indicator = resolver.resolveName(ref.indicator(), origin);
            if (indicator == null) {
                return null;
            }
            Usage usage = indicator.item().usage();
            if ((usage != Usage.COMP && usage != Usage.COMP_5)
                    || indicator.constantLength().orElse(0) != 2) {
                report(origin, "SQL null indicator must be a 2-byte binary integer: " + ref.indicator());
                return null;
            }
        }
        return new Statement.SqlHost(value, indicator, kind, digits, scale, extra);
    }

    private Statement cicsOf(CobolParser.ExecStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        String text = context.EXEC_BLOCK().getText();
        if (text.regionMatches(true, 0, "EXEC SQL", 0, "EXEC SQL".length())) {
            return sqlOf(text, origin);
        }
        if (!text.regionMatches(true, 0, "EXEC CICS", 0, "EXEC CICS".length())) {
            report(origin, "EXEC processor is not supported yet");
            return null;
        }
        try {
            CicsExtendedParser.Parsed extended = CicsExtendedParser.parse(text);
            if (extended != null) {
                return cicsExtendedStatement(extended, origin);
            }
            CicsBlockParser.Parsed parsed = CicsBlockParser.parse(text);
            if (!parsed.assignments().isEmpty()) {
                List<Statement> assigns = new ArrayList<>();
                for (CicsBlockParser.AssignSpec spec : parsed.assignments()) {
                    DataReference receiver = resolver.resolveName(spec.target(), origin);
                    if (receiver == null) {
                        return null;
                    }
                    int length = spec.option().length();
                    if (receiver.constantLength().isEmpty()
                            || receiver.constantLength().getAsInt() != length
                            || !DataCategory.of(receiver).isAlphanumericLike()) {
                        throw new IllegalArgumentException("ASSIGN " + spec.option()
                                + " receiver must be a " + length + "-byte alphanumeric data area");
                    }
                    assigns.add(new Statement.CicsAssign(spec.option(), receiver, origin));
                }
                return assigns.size() == 1
                        ? assigns.get(0) : new Statement.Sequence(assigns, origin);
            }
            if (parsed.time() != null) {
                return cicsTimeStatement(parsed.time(), origin);
            }
            if (parsed.delay() != null) {
                return cicsDelayStatement(parsed, origin);
            }
            if (parsed.deedit() != null) {
                DataReference field = resolver.resolveName(parsed.deedit(), origin);
                if (field == null) {
                    return null;
                }
                if (field.constantLength().isEmpty() || !DataCategory.of(field).isAlphanumericLike()) {
                    throw new IllegalArgumentException(
                            "BIF DEEDIT FIELD must be an alphanumeric data area of fixed length");
                }
                return new Statement.CicsDeedit(field, origin);
            }
            if (parsed.container() != null) {
                return cicsContainerStatement(parsed, origin);
            }
            if (parsed.association() != null) {
                CicsBlockParser.AssociationSpec spec = parsed.association();
                DataReference[] texts = new DataReference[4];
                String[] names = {spec.applid(), spec.userid(), spec.facilityName(), spec.networkId()};
                for (int i = 0; i < names.length; i++) {
                    if (names[i] == null) {
                        continue;
                    }
                    texts[i] = resolver.resolveName(names[i], origin);
                    if (texts[i] == null) {
                        return null;
                    }
                    if (DataCategory.of(texts[i]) != DataCategory.ALPHANUMERIC
                            || texts[i].constantLength().isEmpty() || texts[i].constantLength().getAsInt() != 8) {
                        throw new IllegalArgumentException(
                                "INQUIRE ASSOCIATION origin data area must be an 8-byte alphanumeric item: " + names[i]);
                    }
                }
                DataReference facilityType = null;
                if (spec.facilityType() != null) {
                    facilityType = resolver.resolveName(spec.facilityType(), origin);
                    if (facilityType == null) {
                        return null;
                    }
                    Usage usage = facilityType.item().usage() == null ? Usage.DISPLAY : facilityType.item().usage();
                    if ((usage != Usage.COMP && usage != Usage.COMP_5) || facilityType.item().length() != Integer.BYTES
                            || !DataCategory.of(facilityType).isNumeric()) {
                        throw new IllegalArgumentException("INQUIRE ASSOCIATION ODFACILTYPE must be a 4-byte binary integer");
                    }
                }
                return withCicsResponse(new Statement.CicsInquireAssociation(texts[0], texts[1], texts[2], texts[3],
                        facilityType, parsed.response() != null || parsed.noHandle(), origin), parsed, origin);
            }
            if (parsed.fileCommand() != null) {
                return cicsFileStatement(parsed, origin);
            }
            if (parsed.queue() != null) {
                return cicsQueueStatement(parsed, origin);
            }
            if (parsed.intervalCommand() != null) {
                return cicsIntervalStatement(parsed, origin);
            }
            if (parsed.async() != null) {
                return cicsAsyncStatement(parsed, origin);
            }
            if (parsed.terminal() != null) {
                CicsBlockParser.TerminalSpec spec = parsed.terminal();
                String command = spec.set() ? "SET TERMINAL" : "INQUIRE TERMINAL";
                DataReference terminal = null;
                if (spec.terminalData() != null) {
                    terminal = resolver.resolveName(spec.terminalData(), origin);
                    if (terminal == null) {
                        return null;
                    }
                    if (DataCategory.of(terminal) != DataCategory.ALPHANUMERIC
                            || terminal.constantLength().isEmpty() || terminal.constantLength().getAsInt() != 4) {
                        throw new IllegalArgumentException(command + " TERMINAL data area must be a 4-byte alphanumeric item");
                    }
                } else if (spec.terminalLiteral().isEmpty() || spec.terminalLiteral().length() > 4) {
                    throw new IllegalArgumentException(command + " TERMINAL name must be 1 to 4 characters");
                }
                DataReference uctranst = resolver.resolveName(spec.uctranst(), origin);
                if (uctranst == null) {
                    return null;
                }
                Usage usage = uctranst.item().usage() == null ? Usage.DISPLAY : uctranst.item().usage();
                if ((usage != Usage.COMP && usage != Usage.COMP_5) || uctranst.item().length() != Integer.BYTES
                        || !DataCategory.of(uctranst).isNumeric()) {
                    throw new IllegalArgumentException(command + " UCTRANST must be a 4-byte binary integer");
                }
                return withCicsResponse(new Statement.CicsTerminalUctran(spec.set(), spec.terminalLiteral(),
                        terminal, uctranst, parsed.response() != null || parsed.noHandle(), origin), parsed, origin);
            }
            if (parsed.enqueue() != null) {
                CicsBlockParser.EnqueueSpec spec = parsed.enqueue();
                String command = spec.enqueue() ? "ENQ" : "DEQ";
                DataReference resource = resolver.resolveName(spec.resource(), origin);
                if (resource == null) {
                    return null;
                }
                if (resource.constantLength().isEmpty()
                        || !(DataCategory.of(resource).isAlphanumericLike()
                                || DataCategory.of(resource) == DataCategory.GROUP)) {
                    throw new IllegalArgumentException(command
                            + " RESOURCE must be an alphanumeric or group data area of fixed length");
                }
                if (spec.length() > resource.constantLength().getAsInt()) {
                    throw new IllegalArgumentException(command + " LENGTH " + spec.length()
                            + " exceeds the RESOURCE data area of " + resource.constantLength().getAsInt() + " bytes");
                }
                return withCicsResponse(new Statement.CicsEnqueue(spec.enqueue(), resource, spec.length(),
                        spec.noSuspend(), spec.taskScope(), parsed.response() != null || parsed.noHandle(),
                        origin), parsed, origin);
            }
            if (parsed.receive() != null) {
                CicsBlockParser.ReceiveSpec spec = parsed.receive();
                DataReference into = resolver.resolveName(spec.into(), origin);
                if (into == null) {
                    return null;
                }
                if (into.constantLength().isEmpty()
                        || !(DataCategory.of(into).isAlphanumericLike()
                                || DataCategory.of(into) == DataCategory.GROUP)) {
                    throw new IllegalArgumentException(
                            "RECEIVE MAP INTO must be an alphanumeric or group data area");
                }
                return withCicsResponse(new Statement.CicsReceiveMap(spec.map(), spec.mapset(),
                        bmsNameArea(spec.mapData(), "RECEIVE MAP MAP", origin),
                        bmsNameArea(spec.mapsetData(), "RECEIVE MAP MAPSET", origin), into, spec.asis(),
                        parsed.response() != null || parsed.noHandle(), origin), parsed, origin);
            }
            if (parsed.send() != null) {
                CicsBlockParser.SendSpec spec = parsed.send();
                DataReference from = null;
                if (spec.from() != null) {
                    from = resolver.resolveName(spec.from(), origin);
                    if (from == null) {
                        return null;
                    }
                    if (from.constantLength().isEmpty()
                            || !(DataCategory.of(from).isAlphanumericLike()
                                    || DataCategory.of(from) == DataCategory.GROUP)) {
                        throw new IllegalArgumentException(
                                "SEND FROM must be an alphanumeric or group data area");
                    }
                }
                DataReference number = null;
                if (spec.cursorData() != null) {
                    number = resolver.resolveName(spec.cursorData(), origin);
                    if (number == null) {
                        return null;
                    }
                    Usage usage = number.item().usage() == null ? Usage.DISPLAY : number.item().usage();
                    if (usage != Usage.COMP && usage != Usage.COMP_5 || !DataCategory.of(number).isNumeric()
                            || number.item().length() != Short.BYTES) {
                        throw new IllegalArgumentException("SEND " + spec.kind()
                                + (spec.kind() == Statement.CicsSendKind.TEXT ? " LENGTH" : " CURSOR")
                                + " must be a halfword binary data area");
                    }
                }
                return withCicsResponse(new Statement.CicsSend(spec.kind(), spec.map(),
                        spec.mapset(), bmsNameArea(spec.mapData(), "SEND MAP MAP", origin),
                        bmsNameArea(spec.mapsetData(), "SEND MAP MAPSET", origin),
                        from, spec.flags(), spec.cursor(), number,
                        parsed.response() != null || parsed.noHandle(), origin), parsed, origin);
            }
            if (parsed.handleStackAction() != null) {
                return new Statement.CicsHandleStack(parsed.handleStackAction(), origin);
            }
            if (parsed.abendHandlerAction() != null) {
                String handler = parsed.abendHandlerTarget() == null
                        ? null : procedureNameOf(parsed.abendHandlerTarget(), origin);
                return new Statement.CicsAbendHandler(
                        parsed.abendHandlerAction(), handler, origin);
            }
            if (parsed.conditionAction() != null) {
                List<Statement> conditions = new ArrayList<>();
                for (CicsBlockParser.ConditionSpec condition : parsed.conditions()) {
                    int responseCode = parsed.conditionAction() == Statement.CicsConditionAction.AID
                            ? CicsBlockParser.aidKey(condition.name())
                            : CicsResponseCode.handlerKey(condition.name());
                    String handler = condition.target() == null
                            ? null : procedureNameOf(condition.target(), origin);
                    conditions.add(new Statement.CicsCondition(
                            parsed.conditionAction(), responseCode, handler, origin));
                }
                return conditions.size() == 1
                        ? conditions.get(0) : new Statement.Sequence(conditions, origin);
            }
            DataReference commarea = parsed.commarea() == null
                    ? null : resolver.resolveName(parsed.commarea().toUpperCase(java.util.Locale.ROOT), origin);
            if (parsed.commarea() != null && commarea == null) {
                return null;
            }
            DataReference programData = parsed.programData() == null
                    ? null : resolver.resolveName(parsed.programData(), origin);
            if (parsed.programData() != null && programData == null) {
                return null;
            }
            String target = switch (parsed.operation()) {
                case LINK, XCTL -> parsed.target() == null
                        ? null : ProgramId.of(parsed.target()).value();
                case RETURN -> parsed.target() == null
                        ? null : TransId.of(parsed.target()).value();
                case SYNCPOINT -> null;
                case ABEND -> parsed.target() == null ? null
                        : AbendCommand.user(CicsAbendCode.of(parsed.target()),
                                parsed.cancel(), parsed.noDump()).effectiveCode().value();
            };
            Statement.Cics command = new Statement.Cics(parsed.operation(), target, programData,
                    commarea,
                    parsed.length(), parsed.response() != null || parsed.noHandle(),
                    parsed.rollback(), parsed.cancel(), parsed.noDump(), parsed.immediate(), origin);
            return withCicsResponse(command, parsed, origin);
        } catch (IllegalArgumentException invalid) {
            report(origin, invalid.getMessage());
            return null;
        }
    }

    /** RESP / RESP2 があれば、command のあとで EIBRESP / EIBRESP2 を受取項目へ転記する。 */
    /** 非同期 API の域を解決する (暫定判断 P-140)。 */
    private Statement cicsAsyncStatement(CicsBlockParser.Parsed parsed, Origin origin) {
        CicsBlockParser.AsyncSpec spec = parsed.async();
        int kind = spec.kind();
        String label = dev.cobolonjava.cics.CicsRuntimeOps.ASYNC_COMMANDS.get(kind);
        // 並びは TRANSID、CHANNEL、token、ABCODE
        String[] names = {spec.transactionData(), spec.channelData(), spec.token(), spec.abendCode()};
        int[] lengths = {4, 16, 16, 4};
        String[] options = {"TRANSID", "CHANNEL",
            kind == dev.cobolonjava.cics.CicsRuntimeOps.ASYNC_FETCH_ANY ? "ANY" : "CHILD", "ABCODE"};
        DataReference[] areas = new DataReference[names.length];
        for (int i = 0; i < names.length; i++) {
            if (names[i] == null) {
                continue;
            }
            areas[i] = resolver.resolveName(names[i], origin);
            if (areas[i] == null) {
                return null;
            }
            if (DataCategory.of(areas[i]) != DataCategory.ALPHANUMERIC || areas[i].constantLength().isEmpty()
                    || areas[i].constantLength().getAsInt() != lengths[i]) {
                throw new IllegalArgumentException(label + " " + options[i] + " data area must be a " + lengths[i]
                        + "-byte alphanumeric item");
            }
        }
        DataReference[] fullwords = new DataReference[2];
        String[] fullwordNames = {spec.completionStatus(), spec.timeout()};
        String[] fullwordOptions = {"COMPSTATUS", "TIMEOUT"};
        for (int i = 0; i < fullwordNames.length; i++) {
            if (fullwordNames[i] == null) {
                continue;
            }
            fullwords[i] = resolver.resolveName(fullwordNames[i], origin);
            if (fullwords[i] == null) {
                return null;
            }
            Usage usage = fullwords[i].item().usage() == null ? Usage.DISPLAY : fullwords[i].item().usage();
            if ((usage != Usage.COMP && usage != Usage.COMP_5) || fullwords[i].item().length() != Integer.BYTES
                    || !DataCategory.of(fullwords[i]).isNumeric()) {
                throw new IllegalArgumentException(label + " " + fullwordOptions[i]
                        + " must be a fullword binary data area");
            }
        }
        return withCicsResponse(new Statement.CicsAsyncCommand(kind, spec.transactionLiteral(), areas[0],
                spec.channelLiteral(), areas[1], areas[2], fullwords[0], areas[3], spec.timeoutLiteral(), fullwords[1],
                spec.noSuspend(), parsed.response() != null || parsed.noHandle(), origin), parsed, origin);
    }

    /** START / RETRIEVE / CANCEL の域を解決する (暫定判断 P-138)。 */
    private Statement cicsIntervalStatement(CicsBlockParser.Parsed parsed, Origin origin) {
        CicsBlockParser.IntervalSpec spec = parsed.intervalCommand();
        int kind = spec.kind();
        String label = dev.cobolonjava.cics.CicsRuntimeOps.INTERVAL_COMMANDS.get(kind);
        boolean retrieve = kind == dev.cobolonjava.cics.CicsRuntimeOps.INTERVAL_RETRIEVE;
        // 並びは TRANSID、REQID、RTRANSID、RTERMID、QUEUE、TERMID、USERID、CHANNEL、SYSID
        String[] names = {spec.transactionData(), spec.requestData(), spec.returnTransactionData(),
            spec.returnTerminalData(), spec.queueData(), spec.terminalData(), spec.userData(), spec.channelData(),
            spec.sysidData()};
        int[] lengths = {4, 8, 4, 4, 8, 4, 8, 16, 4};
        String[] options = {"TRANSID", "REQID", "RTRANSID", "RTERMID", "QUEUE", "TERMID", "USERID", "CHANNEL", "SYSID"};
        DataReference[] areas = new DataReference[names.length];
        for (int i = 0; i < names.length; i++) {
            if (names[i] == null) {
                continue;
            }
            areas[i] = resolver.resolveName(names[i], origin);
            if (areas[i] == null) {
                return null;
            }
            if (DataCategory.of(areas[i]) != DataCategory.ALPHANUMERIC || areas[i].constantLength().isEmpty()
                    || areas[i].constantLength().getAsInt() != lengths[i]) {
                throw new IllegalArgumentException(label + " " + options[i] + " data area must be a " + lengths[i]
                        + "-byte alphanumeric item");
            }
        }
        Operand[] times = new Operand[4];
        String[] timeValues = {spec.hhmmss(), spec.hours(), spec.minutes(), spec.seconds()};
        String[] timeOptions = {"INTERVAL / TIME", "HOURS", "MINUTES", "SECONDS"};
        for (int i = 0; i < timeValues.length; i++) {
            if (timeValues[i] == null) {
                continue;
            }
            if (timeValues[i].chars().allMatch(Character::isDigit)) {
                times[i] = new Operand.Literal(new LiteralValue.Number(
                        dev.cobolonjava.runtime.decimal.Decimal.parse(timeValues[i]), timeValues[i]));
                continue;
            }
            DataReference reference = resolver.resolveName(timeValues[i], origin);
            if (reference == null) {
                return null;
            }
            if (!DataCategory.of(reference).isNumeric()) {
                throw new IllegalArgumentException(label + " " + timeOptions[i] + " must be numeric");
            }
            times[i] = new Operand.Reference(reference);
        }
        DataReference data = null;
        if (spec.data() != null) {
            data = resolver.resolveName(spec.data(), origin);
            if (data == null) {
                return null;
            }
            if (spec.setPointer()) {
                requirePointer(data, label + " SET");
            } else {
                requireRecordArea(data, label + (retrieve ? " INTO" : " FROM"));
            }
        }
        DataReference length = null;
        if (spec.length() != null) {
            length = resolver.resolveName(spec.length(), origin);
            if (length == null) {
                return null;
            }
            Usage usage = length.item().usage() == null ? Usage.DISPLAY : length.item().usage();
            if ((usage != Usage.COMP && usage != Usage.COMP_5) || length.item().length() != Short.BYTES
                    || !DataCategory.of(length).isNumeric()) {
                throw new IllegalArgumentException(label + " LENGTH must be a halfword binary data area");
            }
        }
        if (data != null && spec.lengthLiteral() > data.constantLength().getAsInt()) {
            throw new IllegalArgumentException(label + " LENGTH " + spec.lengthLiteral()
                    + " exceeds the FROM data area of " + data.constantLength().getAsInt() + " bytes");
        }
        return withCicsResponse(new Statement.CicsIntervalCommand(kind, spec.transactionLiteral(), areas[0],
                spec.timing(), times[0], times[1], times[2], times[3], data, length, spec.lengthLiteral(),
                spec.requestLiteral(), areas[1], spec.returnTransactionLiteral(), areas[2],
                spec.returnTerminalLiteral(), areas[3], spec.queueLiteral(), areas[4], spec.terminalLiteral(),
                areas[5], spec.userLiteral(), areas[6], spec.protect(), spec.waitForData(), spec.channelLiteral(),
                areas[7], spec.sysidLiteral(), areas[8], spec.attach(), spec.noCheck(), spec.setPointer(),
                parsed.response() != null || parsed.noHandle(), origin), parsed, origin);
    }

    /** 一時記憶・一時データの命令の域を解決する (暫定判断 P-137)。 */
    private Statement cicsQueueStatement(CicsBlockParser.Parsed parsed, Origin origin) {
        CicsBlockParser.QueueCommandSpec spec = parsed.queue();
        int kind = spec.kind();
        String label = dev.cobolonjava.cics.CicsRuntimeOps.QUEUE_COMMANDS.get(kind);
        boolean reads = kind == dev.cobolonjava.cics.CicsRuntimeOps.QUEUE_READQ_TS
                || kind == dev.cobolonjava.cics.CicsRuntimeOps.QUEUE_READQ_TD;
        DataReference nameData = null;
        if (spec.nameData() != null) {
            nameData = resolver.resolveName(spec.nameData(), origin);
            if (nameData == null) {
                return null;
            }
            if (DataCategory.of(nameData) != DataCategory.ALPHANUMERIC || nameData.constantLength().isEmpty()
                    || nameData.constantLength().getAsInt() != spec.nameLength()) {
                throw new IllegalArgumentException(label + " queue name data area must be a " + spec.nameLength()
                        + "-byte alphanumeric item");
            }
        }
        DataReference sysidData = null;
        if (spec.sysidData() != null) {
            sysidData = resolver.resolveName(spec.sysidData(), origin);
            if (sysidData == null) {
                return null;
            }
            if (DataCategory.of(sysidData) != DataCategory.ALPHANUMERIC || sysidData.constantLength().isEmpty()
                    || sysidData.constantLength().getAsInt() != 4) {
                throw new IllegalArgumentException(label + " SYSID data area must be a 4-byte alphanumeric item");
            }
        }
        DataReference data = null;
        if (spec.data() != null) {
            data = resolver.resolveName(spec.data(), origin);
            if (data == null) {
                return null;
            }
            if ((spec.flags() & dev.cobolonjava.cics.CicsRuntimeOps.QUEUE_SET) != 0) {
                requirePointer(data, label + " SET");
            } else {
                requireRecordArea(data, label + (reads ? " INTO" : " FROM"));
            }
        }
        DataReference[] numbers = new DataReference[3];
        String[] names = {spec.length(), spec.item(), spec.numItems()};
        String[] options = {"LENGTH", "ITEM", "NUMITEMS"};
        for (int i = 0; i < names.length; i++) {
            if (names[i] == null) {
                continue;
            }
            numbers[i] = resolver.resolveName(names[i], origin);
            if (numbers[i] == null) {
                return null;
            }
            Usage usage = numbers[i].item().usage() == null ? Usage.DISPLAY : numbers[i].item().usage();
            if ((usage != Usage.COMP && usage != Usage.COMP_5) || numbers[i].item().length() != Short.BYTES
                    || !DataCategory.of(numbers[i]).isNumeric()) {
                throw new IllegalArgumentException(label + " " + options[i] + " must be a halfword binary data area");
            }
        }
        if (data != null && spec.lengthLiteral() > data.constantLength().getAsInt()) {
            throw new IllegalArgumentException(label + " LENGTH " + spec.lengthLiteral()
                    + " exceeds the FROM data area of " + data.constantLength().getAsInt() + " bytes");
        }
        return withCicsResponse(new Statement.CicsQueueCommand(kind, spec.nameLiteral(), nameData, spec.nameLength(),
                data, numbers[0], spec.lengthLiteral(), numbers[1], spec.itemLiteral(), numbers[2], spec.sysidLiteral(),
                sysidData, spec.flags(), parsed.response() != null || parsed.noHandle(), origin), parsed, origin);
    }

    /** file control の域を解決する (暫定判断 P-131、P-136)。 */
    private Statement cicsFileStatement(CicsBlockParser.Parsed parsed, Origin origin) {
        CicsBlockParser.FileCommandSpec spec = parsed.fileCommand();
        int kind = spec.kind();
        String label = dev.cobolonjava.cics.CicsRuntimeOps.FILE_COMMANDS.get(kind) + " FILE";
        boolean reads = kind == dev.cobolonjava.cics.CicsRuntimeOps.FILE_READ
                || kind == dev.cobolonjava.cics.CicsRuntimeOps.FILE_READNEXT
                || kind == dev.cobolonjava.cics.CicsRuntimeOps.FILE_READPREV;
        boolean rrn = (spec.flags() & dev.cobolonjava.cics.CicsRuntimeOps.FILE_RRN) != 0;
        DataReference fileData = null;
        if (spec.fileData() != null) {
            fileData = resolver.resolveName(spec.fileData(), origin);
            if (fileData == null) {
                return null;
            }
            if (DataCategory.of(fileData) != DataCategory.ALPHANUMERIC
                    || fileData.constantLength().isEmpty() || fileData.constantLength().getAsInt() != 8) {
                throw new IllegalArgumentException(label + " data area must be an 8-byte alphanumeric item");
            }
        }
        DataReference data = null;
        if (spec.data() != null) {
            data = resolver.resolveName(spec.data(), origin);
            if (data == null) {
                return null;
            }
            if ((spec.flags() & dev.cobolonjava.cics.CicsRuntimeOps.FILE_SET) != 0) {
                requirePointer(data, label + " SET");
            } else {
                requireRecordArea(data, label + (reads ? " INTO" : " FROM"));
            }
        }
        DataReference ridfld = null;
        if (spec.ridfld() != null) {
            ridfld = resolver.resolveName(spec.ridfld(), origin);
            if (ridfld == null) {
                return null;
            }
            boolean rba = (spec.flags() & dev.cobolonjava.cics.CicsRuntimeOps.FILE_RBA) != 0;
            boolean xrba = (spec.flags() & dev.cobolonjava.cics.CicsRuntimeOps.FILE_XRBA) != 0;
            boolean block = (spec.flags() & (dev.cobolonjava.cics.CicsRuntimeOps.FILE_DEBKEY
                    | dev.cobolonjava.cics.CicsRuntimeOps.FILE_DEBREC)) != 0;
            if (rrn || rba || xrba) {
                int width = xrba ? Long.BYTES : Integer.BYTES;
                if (!binaryOrBytes(ridfld, width)) {
                    throw new IllegalArgumentException(label + " " + (rrn ? "RRN" : rba ? "RBA" : "XRBA")
                            + " requires a " + width + "-byte RIDFLD");
                }
            } else {
                requireRecordArea(ridfld, label + " RIDFLD");
                if (block && ridfld.constantLength().getAsInt() < Integer.BYTES) {
                    throw new IllegalArgumentException(label + " DEBKEY and DEBREC require a RIDFLD of at least 4 bytes");
                }
            }
        }
        DataReference token = null;
        if (spec.token() != null) {
            token = resolver.resolveName(spec.token(), origin);
            if (token == null) {
                return null;
            }
            if (!binaryOrBytes(token, Integer.BYTES)) {
                throw new IllegalArgumentException(label + " TOKEN must be a fullword data area");
            }
        }
        DataReference sysidData = null;
        if (spec.sysidData() != null) {
            sysidData = resolver.resolveName(spec.sysidData(), origin);
            if (sysidData == null) {
                return null;
            }
            if (DataCategory.of(sysidData) != DataCategory.ALPHANUMERIC
                    || sysidData.constantLength().isEmpty() || sysidData.constantLength().getAsInt() != 4) {
                throw new IllegalArgumentException(label + " SYSID data area must be a 4-byte alphanumeric item");
            }
        }
        DataReference[] numbers = new DataReference[4];
        String[] names = {spec.length(), spec.keyLength(), spec.reqid(), spec.numrec()};
        String[] options = {"LENGTH", "KEYLENGTH", "REQID", "NUMREC"};
        for (int i = 0; i < names.length; i++) {
            if (names[i] == null) {
                continue;
            }
            numbers[i] = resolver.resolveName(names[i], origin);
            if (numbers[i] == null) {
                return null;
            }
            Usage usage = numbers[i].item().usage() == null ? Usage.DISPLAY : numbers[i].item().usage();
            if ((usage != Usage.COMP && usage != Usage.COMP_5) || numbers[i].item().length() != Short.BYTES
                    || !DataCategory.of(numbers[i]).isNumeric()) {
                throw new IllegalArgumentException(label + " " + options[i] + " must be a halfword binary data area");
            }
        }
        if (data != null && spec.lengthLiteral() > data.constantLength().getAsInt()) {
            throw new IllegalArgumentException(label + " LENGTH " + spec.lengthLiteral()
                    + " exceeds the FROM data area of " + data.constantLength().getAsInt() + " bytes");
        }
        if (ridfld != null && spec.keyLengthLiteral() > ridfld.constantLength().getAsInt()) {
            throw new IllegalArgumentException(label + " KEYLENGTH " + spec.keyLengthLiteral()
                    + " exceeds the RIDFLD data area of " + ridfld.constantLength().getAsInt() + " bytes");
        }
        return withCicsResponse(new Statement.CicsFileCommand(kind, spec.fileLiteral(), fileData, data,
                numbers[0], spec.lengthLiteral(), ridfld, numbers[1], spec.keyLengthLiteral(), numbers[2],
                spec.reqidLiteral(), numbers[3], token, spec.sysidLiteral(), sysidData, spec.flags(),
                parsed.response() != null || parsed.noHandle(), origin),
                parsed, origin);
    }

    /** 2 進の整数か、文字・集団の域で、長さが width byte のもの (RRN、RBA、TOKEN など)。 */
    private static boolean binaryOrBytes(DataReference area, int width) {
        Usage usage = area.item().usage() == null ? Usage.DISPLAY : area.item().usage();
        boolean binary = (usage == Usage.COMP || usage == Usage.COMP_5) && DataCategory.of(area).isNumeric();
        return area.constantLength().isPresent() && area.constantLength().getAsInt() == width
                && (binary || DataCategory.of(area).isAlphanumericLike() || DataCategory.of(area) == DataCategory.GROUP);
    }

    /** SET の受取域。CICS が持つ置き場の番地を受ける POINTER の項目 (設計 85 §5.5)。 */
    private static void requirePointer(DataReference area, String option) {
        if (!area.item().isPointer()) {
            throw new IllegalArgumentException(option + " must be a POINTER data area");
        }
    }

    private static void requireRecordArea(DataReference area, String option) {
        if (area.constantLength().isEmpty()
                || !(DataCategory.of(area).isAlphanumericLike() || DataCategory.of(area) == DataCategory.GROUP)) {
            throw new IllegalArgumentException(option + " must be an alphanumeric or group data area of fixed length");
        }
    }

    private Statement withCicsResponse(
            Statement command, CicsBlockParser.Parsed parsed, Origin origin) {
        return withCicsResponse(command, parsed.response(), parsed.response2(), origin);
    }

    /** optionの並びで渡す命令の、データ名を解決する (暫定判断 P-201)。 */
    private Statement cicsExtendedStatement(CicsExtendedParser.Parsed parsed, Origin origin) {
        List<Statement.CicsExtendedOption> options = new ArrayList<>();
        List<DataReference> receivers = new ArrayList<>();
        boolean wide = parsed.command().endsWith("DCOUNTER");
        boolean terminal = parsed.command().equals("SEND") || parsed.command().equals("RECEIVE");
        for (CicsExtendedParser.Option option : parsed.options()) {
            DataReference data = null;
            if (option.kind() == CicsExtendedParser.Kind.NUMBER && option.data() != null
                    && option.data().matches("LENGTH\\s+(?:OF|IN)\\s.*")) {
                DataReference measured = resolver.resolveName(
                        option.data().replaceFirst("LENGTH\\s+(?:OF|IN)\\s+", ""), origin);
                if (measured == null) {
                    return null;
                }
                options.add(new Statement.CicsExtendedOption(option.name(),
                        String.valueOf(measured.constantLength().orElseThrow(() -> new IllegalArgumentException(
                                "LENGTH OF must have a compile-time length"))), null));
                continue;
            }
            if (option.data() != null) {
                data = resolver.resolveName(option.data(), origin);
                if (data == null) {
                    return null;
                }
                String label = parsed.command() + " " + option.name();
                if (data.constantLength().isEmpty()) {
                    throw new IllegalArgumentException(label + " must have a compile-time length");
                }
                int length = data.constantLength().getAsInt();
                Usage usage = data.item().usage() == null ? Usage.DISPLAY : data.item().usage();
                boolean binary = DataCategory.of(data).isNumeric() && (usage == Usage.COMP || usage == Usage.COMP_5);
                switch (option.kind()) {
                    case TEXT, TEXT_AREA -> {
                        if (DataCategory.of(data) != DataCategory.ALPHANUMERIC || length > 16) {
                            throw new IllegalArgumentException(
                                    label + " data area must be alphanumeric and at most 16 bytes");
                        }
                    }
                    case NUMBER, NUMBER_AREA -> {
                        if (terminal && !option.name().endsWith("FLENGTH")) {
                            if (!binary || length != 2) {
                                throw new IllegalArgumentException(label + " must be a halfword binary data area");
                            }
                            break;
                        }
                        boolean valid = option.name().equals("LENGTH") ? length <= 4
                                : length == (wide ? 8 : 4);
                        if (!binary || !valid) {
                            throw new IllegalArgumentException(label + " must be a "
                                    + (option.name().equals("LENGTH") ? "halfword or fullword"
                                            : wide ? "doubleword" : "fullword") + " binary data area");
                        }
                    }
                    case POINTER -> requirePointer(data, label);
                    case CHARACTER -> {
                        if (length != 1) {
                            throw new IllegalArgumentException(label + " must be a 1-byte data area");
                        }
                    }
                    default -> {
                    }
                }
                if (option.kind() == CicsExtendedParser.Kind.TEXT_AREA
                        || option.kind() == CicsExtendedParser.Kind.POINTER
                        || option.kind() == CicsExtendedParser.Kind.NUMBER_AREA
                        || option.kind() == CicsExtendedParser.Kind.AREA
                                && (parsed.command().equals("LINK") || parsed.command().equals("RECEIVE"))) {
                    receivers.add(data);
                }
            }
            options.add(new Statement.CicsExtendedOption(option.name(), option.literal(), data));
        }
        return withCicsResponse(new Statement.CicsExtended(parsed.command(), options, receivers,
                parsed.response() != null || parsed.noHandle(), origin),
                parsed.response(), parsed.response2(), origin);
    }

    private Statement withCicsResponse(
            Statement command, String responseName, String response2Name, Origin origin) {
        if (responseName == null) {
            return command;
        }
        DataReference response = cicsResponseReceiver(responseName, origin);
        DataReference response2 = response2Name == null
                ? null : cicsResponseReceiver(response2Name, origin);
        if (response == null || (response2Name != null && response2 == null)) {
            return null;
        }
        List<Statement> statements = new ArrayList<>();
        statements.add(command);
        if (!addCicsResponseMove("EIBRESP", response, statements, origin)
                || (response2 != null
                && !addCicsResponseMove("EIBRESP2", response2, statements, origin))) {
            return null;
        }
        return new Statement.Sequence(statements, origin);
    }

    /** GET / PUT CONTAINER の名前・域・長さを解決する (設計 79 §9)。 */
    private Statement cicsContainerStatement(CicsBlockParser.Parsed parsed, Origin origin) {
        CicsBlockParser.ContainerSpec spec = parsed.container();
        String command = spec.put() ? "PUT CONTAINER" : "GET CONTAINER";
        DataReference nameData = null;
        if (spec.nameData() != null) {
            nameData = containerNameArea(spec.nameData(), command + " CONTAINER", origin);
            if (nameData == null) {
                return null;
            }
        }
        DataReference channelData = null;
        if (spec.channelData() != null) {
            channelData = containerNameArea(spec.channelData(), command + " CHANNEL", origin);
            if (channelData == null) {
                return null;
            }
        }
        DataReference area = resolver.resolveName(spec.area(), origin);
        if (area == null) {
            return null;
        }
        if (area.constantLength().isEmpty()
                || !(DataCategory.of(area).isAlphanumericLike() || DataCategory.of(area) == DataCategory.GROUP)) {
            throw new IllegalArgumentException(command + (spec.put() ? " FROM" : " INTO")
                    + " must be an alphanumeric or group data area of fixed length");
        }
        DataReference length = null;
        if (spec.lengthData() != null) {
            length = resolver.resolveName(spec.lengthData(), origin);
            if (length == null) {
                return null;
            }
            Usage usage = length.item().usage() == null ? Usage.DISPLAY : length.item().usage();
            if ((usage != Usage.COMP && usage != Usage.COMP_5) || length.item().length() != Integer.BYTES
                    || !DataCategory.of(length).isNumeric()) {
                throw new IllegalArgumentException(command + " FLENGTH must be a 4-byte binary integer");
            }
        }
        return withCicsResponse(new Statement.CicsContainer(spec.put(), spec.nameLiteral(), nameData,
                spec.channelLiteral(), channelData, area, length, spec.lengthLiteral(),
                parsed.response() != null || parsed.noHandle(), origin), parsed, origin);
    }

    /** MAP / MAPSET の名前を持つ域。8 byte までの英数字である。書かれていなければ null。 */
    private DataReference bmsNameArea(String name, String option, Origin origin) {
        if (name == null) {
            return null;
        }
        DataReference reference = resolver.resolveName(name, origin);
        if (reference == null || DataCategory.of(reference) != DataCategory.ALPHANUMERIC
                || reference.constantLength().isEmpty() || reference.constantLength().getAsInt() > 8) {
            throw new IllegalArgumentException(option + " data area must be alphanumeric and at most 8 bytes");
        }
        return reference;
    }

    /** channel / container の名前を持つ域は、公開仕様どおり 16 byte の英数字に限る。 */
    private DataReference containerNameArea(String name, String option, Origin origin) {
        DataReference reference = resolver.resolveName(name, origin);
        if (reference == null) {
            return null;
        }
        if (DataCategory.of(reference) != DataCategory.ALPHANUMERIC
                || reference.constantLength().isEmpty() || reference.constantLength().getAsInt() != 16) {
            throw new IllegalArgumentException(option + " data area must be a 16-byte alphanumeric item");
        }
        return reference;
    }

    /** DELAY の値を被演算子にする。数字だけなら整数定数、それ以外は数字項目 (設計 79 §7)。 */
    private Statement cicsDelayStatement(CicsBlockParser.Parsed parsed, Origin origin) {
        CicsBlockParser.DelaySpec spec = parsed.delay();
        Operand hours = delayOperand(spec.hours(), "HOURS", origin);
        Operand minutes = delayOperand(spec.minutes(), "MINUTES", origin);
        Operand seconds = delayOperand(spec.seconds(), "SECONDS", origin);
        Operand millis = delayOperand(spec.millis(), "MILLISECS", origin);
        Operand interval = delayOperand(spec.interval(), "INTERVAL", origin);
        if ((spec.hours() != null && hours == null) || (spec.minutes() != null && minutes == null)
                || (spec.seconds() != null && seconds == null)
                || (spec.millis() != null && millis == null)
                || (spec.interval() != null && interval == null)) {
            return null;
        }
        Statement delay = new Statement.CicsDelay(hours, minutes, seconds, millis, interval,
                parsed.response() != null || parsed.noHandle(), origin);
        return withCicsResponse(delay, parsed, origin);
    }

    private Operand delayOperand(String value, String option, Origin origin) {
        if (value == null) {
            return null;
        }
        if (value.chars().allMatch(Character::isDigit)) {
            return new Operand.Literal(new LiteralValue.Number(
                    dev.cobolonjava.runtime.decimal.Decimal.parse(value), value));
        }
        DataReference reference = resolver.resolveName(value, origin);
        if (reference == null) {
            return null;
        }
        if (!DataCategory.of(reference).isNumeric()) {
            throw new IllegalArgumentException("DELAY " + option + " must be numeric");
        }
        return new Operand.Reference(reference);
    }

    private DataReference cicsResponseReceiver(String name, Origin origin) {
        DataReference receiver = resolver.resolveName(name.toUpperCase(Locale.ROOT), origin);
        if (receiver == null) {
            return null;
        }
        Usage usage = receiver.item().usage() == null ? Usage.DISPLAY : receiver.item().usage();
        if ((usage != Usage.COMP && usage != Usage.COMP_5)
                || receiver.item().length() != Integer.BYTES
                || !DataCategory.of(receiver).isNumeric()) {
            report(origin, name.toUpperCase(Locale.ROOT)
                    + " used by RESP or RESP2 must be a 4-byte binary integer");
            return null;
        }
        return receiver;
    }

    private boolean addCicsResponseMove(
            String eibName, DataReference receiver, List<Statement> statements, Origin origin) {
        DataReference source = resolver.resolveName(eibName, origin);
        if (source == null) {
            return false;
        }
        Statement.Move.Target target = checkMove(
                new Operand.Reference(source), receiver, origin);
        if (target == null) {
            return false;
        }
        statements.add(new Statement.Move(
                new Operand.Reference(source), List.of(target), false, origin));
        return true;
    }

    // ---- 報告書の文 (要件 FR-214) ----

    /**
     * {@code INITIATE}。
     *
     * <p>報告書ごとに数え札を初期値へ戻すだけである。紙にはまだ何も置かない。
     */
    private Statement initiateOf(CobolParser.InitiateStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        if (insideReporting("INITIATE", origin)) {
            return null;
        }
        List<Statement> body = new ArrayList<>();
        for (org.antlr.v4.runtime.tree.TerminalNode name : context.IDENTIFIER()) {
            ReportDescription report = reportNamed(name.getText(), origin);
            if (report == null) {
                return null;
            }
            body.add(reportLowering.initiate(report, origin));
        }
        return new Statement.Sequence(body, origin);
    }

    /**
     * {@code GENERATE}。
     *
     * <p>引数は本文の報告集団の名前か、報告書の名前である。報告書の名前を書く形 (要約報告) は、
     * 本文を置かずに切れ目と合計だけを進める。
     */
    private Statement generateOf(CobolParser.GenerateStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        if (insideReporting("GENERATE", origin)) {
            return null;
        }
        String name = context.IDENTIFIER().getText().toUpperCase(Locale.ROOT);
        for (ReportDescription report : reports) {
            ReportGroup group = report.group(name);
            if (group == null) {
                continue;
            }
            if (group.type() != ReportGroup.Type.DETAIL) {
                report(origin, "GENERATE names a report group that is not a DETAIL group: "
                        + name);
                return null;
            }
            FileDescription file = files.get(report.file());
            if (file == null) {
                report(origin, "the report file is not declared: " + report.file());
                return null;
            }
            return reportLowering.generate(report, group, file, origin);
        }
        ReportDescription whole = reportNamed(name, null);
        if (whole != null) {
            FileDescription file = files.get(whole.file());
            if (file == null) {
                report(origin, "the report file is not declared: " + whole.file());
                return null;
            }
            return reportLowering.generate(whole, null, file, origin);
        }
        report(origin, "undefined report group: " + name);
        return null;
    }

    /**
     * {@code TERMINATE}。
     *
     * <p>残りの脚注を置いて終える。{@code GENERATE} が一度も動いていなければ何もしない。
     */
    private Statement terminateOf(CobolParser.TerminateStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        if (insideReporting("TERMINATE", origin)) {
            return null;
        }
        List<Statement> body = new ArrayList<>();
        for (org.antlr.v4.runtime.tree.TerminalNode name : context.IDENTIFIER()) {
            ReportDescription report = reportNamed(name.getText(), origin);
            if (report == null) {
                return null;
            }
            FileDescription file = files.get(report.file());
            if (file == null) {
                report(origin, "the report file is not declared: " + report.file());
                return null;
            }
            body.add(reportLowering.terminate(report, file, origin));
        }
        return new Statement.Sequence(body, origin);
    }

    /** {@code USE BEFORE REPORTING} が名指す集団を確かめ、その報告書を控える。 */
    private boolean bindReporting(CobolParser.UseStatementContext use, String section, Origin origin) {
        String name = use.IDENTIFIER().getText().toUpperCase(Locale.ROOT);
        if (use.GLOBAL() != null) {
            report(origin, "USE GLOBAL BEFORE REPORTING is not supported yet: " + section);
            return false;
        }
        ReportGroup group = reportGroupNamed(name);
        if (group == null) {
            report(origin, "USE BEFORE REPORTING names an undefined report group: " + name);
            return false;
        }
        if (!reportedGroups.add(name)) {
            report(origin, "a report group can have only one USE BEFORE REPORTING section: " + name);
            return false;
        }
        for (ReportDescription report : reports) {
            if (report.group(name) != null) {
                reportingFor = report;
                break;
            }
        }
        return true;
    }

    private final Set<String> reportedGroups = new LinkedHashSet<>();

    private ReportGroup reportGroupNamed(String written) {
        for (ReportDescription report : reports) {
            ReportGroup group = report.group(written.toUpperCase(Locale.ROOT));
            if (group != null) {
                return group;
            }
        }
        return null;
    }

    /** {@code USE BEFORE REPORTING} の節に報告書の文は書けない。集団を置く途中で、また集団を置くことになる。 */
    private boolean insideReporting(String verb, Origin origin) {
        if (reportingFor != null) {
            report(origin, verb + " cannot appear in a USE BEFORE REPORTING section");
        }
        return reportingFor != null;
    }

    private Statement suppressOf(CobolParser.SuppressStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        if (reportingFor == null) {
            report(origin, "SUPPRESS PRINTING can appear only in a USE BEFORE REPORTING section");
            return null;
        }
        return reportLowering.suppress(reportingFor, origin);
    }

    /** 名前で報告書を引く。{@code origin} が {@code null} なら誤りを記録しない。 */
    private ReportDescription reportNamed(String written, Origin origin) {
        String name = written.toUpperCase(Locale.ROOT);
        for (ReportDescription report : reports) {
            if (report.name().equals(name)) {
                return report;
            }
        }
        if (origin != null) {
            report(origin, "undefined report: " + name);
        }
        return null;
    }

    private Statement displayOf(CobolParser.DisplayStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        List<Operand> operands = operandsOf(context.arithmeticOperand(), origin);
        if (operands.contains(null)) {
            return null;
        }
        SpecialNames.FunctionName upon = null;
        if (context.UPON() != null) {
            upon = outputOf(context.IDENTIFIER().getText(), origin);
            if (upon == null) {
                return null;
            }
        }
        return new Statement.Display(operands, context.ADVANCING() == null, upon, origin);
    }

    /**
     * 呼び名か、環境名そのもの。{@code UPON} と {@code FROM} には {@code SPECIAL-NAMES} で結んだ
     * 呼び名のほかに、{@code CONSOLE} や {@code SYSOUT} をそのまま書ける (Language Reference
     * "DISPLAY statement"・"ACCEPT statement" の environment-name)。
     */
    private SpecialNames.FunctionName deviceOf(String name) {
        SpecialNames.FunctionName function = specialNames.mnemonic(name);
        if (function != null) {
            return function;
        }
        SpecialNames.FunctionName device = SpecialNames.FunctionName.of(name);
        return device == null || device.isCarriageControl()
                || device == SpecialNames.FunctionName.SYSERR ? null : device;
    }

    /**
     * {@code DISPLAY ... UPON 呼び名} の行き先 (要件 FR-135)。
     *
     * <p>呼び名は環境部の {@code SPECIAL-NAMES} で機能名と結び付ける。読み取る側の機能名を
     * 書いていれば誤りである。
     */
    private SpecialNames.FunctionName outputOf(String mnemonic, Origin origin) {
        SpecialNames.FunctionName function = deviceOf(mnemonic);
        if (function == null) {
            report(origin, "undefined mnemonic name: " + mnemonic
                    + "; declare it in SPECIAL-NAMES");
            return null;
        }
        if (function == SpecialNames.FunctionName.SYSIN || function.isCarriageControl()) {
            report(origin, "DISPLAY UPON requires an output device: " + mnemonic);
            return null;
        }
        return function;
    }

    // ---- STRING / UNSTRING ----

    private Statement stringOf(CobolParser.StringStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        List<CobolParser.IdentifierContext> identifiers = context.identifier();
        DataReference target = resolver.resolve(identifiers.get(0));
        DataReference pointer = context.POINTER() == null
                ? null
                : resolver.resolve(identifiers.get(1));
        if (target == null || (context.POINTER() != null && pointer == null)) {
            return null;
        }
        if (pointer != null && !DataCategory.of(pointer).isNumeric()) {
            report(origin, "WITH POINTER requires a numeric item: " + describe(pointer));
            return null;
        }

        List<Statement.StringStatement.StringSource> sources = new ArrayList<>();
        for (CobolParser.StringSourceContext source : context.stringSource()) {
            List<CobolParser.ArithmeticOperandContext> operands = source.arithmeticOperand();
            // DELIMITED BY SIZE でなければ、最後の被演算子が区切りである
            boolean bySize = source.SIZE() != null || source.DELIMITED() == null;
            int valueCount = bySize ? operands.size() : operands.size() - 1;
            List<Operand> values = new ArrayList<>();
            for (int i = 0; i < valueCount; i++) {
                values.add(operandOf(operands.get(i), origin));
            }
            Operand delimiter = bySize
                    ? null
                    : operandOf(operands.get(operands.size() - 1), origin);
            if (values.contains(null) || (!bySize && delimiter == null)) {
                return null;
            }
            sources.add(new Statement.StringStatement.StringSource(values, delimiter));
        }
        return new Statement.StringStatement(sources, target, pointer,
                overflowOf(context.overflowPhrases()), origin);
    }

    private Statement unstringOf(CobolParser.UnstringStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        DataReference source = resolver.resolve(context.identifier(0));
        if (source == null) {
            return null;
        }

        List<Statement.Unstring.UnstringDelimiter> delimiters = new ArrayList<>();
        for (CobolParser.UnstringDelimiterContext delimiter : context.unstringDelimiter()) {
            Operand value = operandOf(delimiter.arithmeticOperand(), origin);
            if (value == null) {
                return null;
            }
            delimiters.add(new Statement.Unstring.UnstringDelimiter(value,
                    delimiter.ALL() != null));
        }

        List<Statement.Unstring.UnstringTarget> targets = new ArrayList<>();
        for (CobolParser.UnstringTargetContext target : context.unstringTarget()) {
            List<CobolParser.IdentifierContext> parts = target.identifier();
            int next = 1;
            DataReference field = resolver.resolve(parts.get(0));
            DataReference delimiterInto = target.DELIMITER() == null
                    ? null
                    : resolver.resolve(parts.get(next++));
            DataReference countInto = target.COUNT() == null
                    ? null
                    : resolver.resolve(parts.get(next));
            if (field == null
                    || (target.DELIMITER() != null && delimiterInto == null)
                    || (target.COUNT() != null && countInto == null)) {
                return null;
            }
            if (countInto != null && !DataCategory.of(countInto).isNumeric()) {
                report(origin, "COUNT IN requires a numeric item: " + describe(countInto));
                return null;
            }
            targets.add(new Statement.Unstring.UnstringTarget(field, delimiterInto, countInto));
        }

        // 送出項目のあとに並ぶ識別子のうち、POINTER と TALLYING は末尾に来る
        int extra = context.identifier().size() - 1;
        DataReference pointer = null;
        DataReference tallying = null;
        if (context.TALLYING() != null) {
            tallying = resolver.resolve(context.identifier(extra));
            extra--;
            if (tallying == null) {
                return null;
            }
        }
        if (context.POINTER() != null) {
            pointer = resolver.resolve(context.identifier(extra));
            if (pointer == null) {
                return null;
            }
        }
        for (DataReference counter : new DataReference[] {pointer, tallying}) {
            if (counter != null && !DataCategory.of(counter).isNumeric()) {
                report(origin, "POINTER and TALLYING require a numeric item: "
                        + describe(counter));
                return null;
            }
        }
        return new Statement.Unstring(source, delimiters, targets, pointer, tallying,
                overflowOf(context.overflowPhrases()), origin);
    }

    /** {@code ON OVERFLOW} の文。どちらも書かれていなければ {@code null} を返す。 */
    private Statement.Overflow overflowOf(CobolParser.OverflowPhrasesContext phrases) {
        if (phrases == null
                || (phrases.onOverflowPhrase() == null && phrases.notOnOverflowPhrase() == null)) {
            return null;
        }
        List<Statement> onOverflow = phrases.onOverflowPhrase() == null
                ? List.of()
                : listOf(phrases.onOverflowPhrase().statement());
        List<Statement> otherwise = phrases.notOnOverflowPhrase() == null
                ? List.of()
                : listOf(phrases.notOnOverflowPhrase().statement());
        return new Statement.Overflow(onOverflow, otherwise);
    }

    // ---- INSPECT ----

    private Statement inspectOf(CobolParser.InspectStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        // 関数の値も調べられる (Enterprise COBOL 言語解説書 "INSPECT statement": identifier-1 は
        // 関数識別子でもよい)。値は書き換えられないので、数える句だけが書ける
        Operand source = null;
        DataReference target = null;
        if (context.functionCall() != null) {
            source = functionOf(context.functionCall());
            if (source == null) {
                return null;
            }
            if (context.replacingPhrase() != null || context.convertingPhrase() != null) {
                report(origin, "INSPECT of a function value allows only the TALLYING phrase");
                return null;
            }
        } else {
            target = resolver.resolve(context.identifier());
            if (target == null) {
                return null;
            }
        }

        List<Statement.Inspect.InspectClause> clauses = new ArrayList<>();
        if (context.tallyingPhrase() != null) {
            for (CobolParser.TallyingCounterContext counter
                    : context.tallyingPhrase().tallyingCounter()) {
                DataReference into = resolver.resolve(counter.identifier());
                if (into == null) {
                    return null;
                }
                if (!DataCategory.of(into).isNumeric()) {
                    report(origin, "TALLYING requires a numeric counter: " + describe(into));
                    return null;
                }
                for (CobolParser.TallyingSpecContext spec : counter.tallyingSpec()) {
                    List<Statement.Inspect.InspectClause> found =
                            tallyingSpecOf(spec, into, origin);
                    if (found == null) {
                        return null;
                    }
                    clauses.addAll(found);
                }
            }
        }
        if (context.replacingPhrase() != null) {
            for (CobolParser.ReplacingSpecContext spec
                    : context.replacingPhrase().replacingSpec()) {
                List<Statement.Inspect.InspectClause> found = replacingSpecOf(spec, origin);
                if (found == null) {
                    return null;
                }
                clauses.addAll(found);
            }
        }

        Statement.Inspect.Converting converting = null;
        if (context.convertingPhrase() != null) {
            CobolParser.ConvertingPhraseContext phrase = context.convertingPhrase();
            Operand from = inspectOperandOf(phrase.inspectOperand(0), origin);
            Operand to = inspectOperandOf(phrase.inspectOperand(1), origin);
            Statement.Inspect.RegionSpec region = regionOf(phrase.inspectRegion(), origin);
            if (from == null || to == null || region == null) {
                return null;
            }
            converting = new Statement.Inspect.Converting(from, to, region);
        }
        return new Statement.Inspect(target, clauses, converting, origin, source);
    }

    /**
     * {@code TALLYING} の 1 節。
     *
     * <p>{@code ALL} / {@code LEADING} は<b>そのあとの被演算子すべてに効く</b>。
     * 被演算子ごとに書き直す必要はない (NC216A)。だから節 1 つから数え方が複数出る。
     */
    private List<Statement.Inspect.InspectClause> tallyingSpecOf(
            CobolParser.TallyingSpecContext context, DataReference counter, Origin origin) {
        if (context.CHARACTERS() != null) {
            Statement.Inspect.RegionSpec region = regionOf(context.inspectRegion(), origin);
            return region == null ? null : List.of(new Statement.Inspect.InspectClause(
                    Statement.Inspect.Kind.CHARACTERS, null, null, counter, region));
        }
        Statement.Inspect.Kind kind = context.ALL() != null
                ? Statement.Inspect.Kind.ALL
                : Statement.Inspect.Kind.LEADING;
        List<Statement.Inspect.InspectClause> clauses = new ArrayList<>();
        for (CobolParser.TallyingOperandContext operand : context.tallyingOperand()) {
            Statement.Inspect.RegionSpec region = regionOf(operand.inspectRegion(), origin);
            Operand pattern = inspectOperandOf(operand.inspectOperand(), origin);
            if (region == null || pattern == null) {
                return null;
            }
            clauses.add(new Statement.Inspect.InspectClause(kind, pattern, null, counter, region));
        }
        return clauses;
    }

    /** {@code REPLACING} の 1 節。{@code TALLYING} と同じく指定が後ろへ効く。 */
    private List<Statement.Inspect.InspectClause> replacingSpecOf(
            CobolParser.ReplacingSpecContext context, Origin origin) {
        if (context.CHARACTERS() != null) {
            Statement.Inspect.RegionSpec region = regionOf(context.inspectRegion(), origin);
            Operand to = inspectOperandOf(context.inspectOperand(), origin);
            return region == null || to == null ? null : List.of(
                    new Statement.Inspect.InspectClause(
                            Statement.Inspect.Kind.CHARACTERS, null, to, null, region));
        }
        Statement.Inspect.Kind kind;
        if (context.ALL() != null) {
            kind = Statement.Inspect.Kind.ALL;
        } else if (context.LEADING() != null) {
            kind = Statement.Inspect.Kind.LEADING;
        } else {
            kind = Statement.Inspect.Kind.FIRST;
        }
        List<Statement.Inspect.InspectClause> clauses = new ArrayList<>();
        for (CobolParser.ReplacingOperandContext operand : context.replacingOperand()) {
            Statement.Inspect.RegionSpec region = regionOf(operand.inspectRegion(), origin);
            Operand pattern = inspectOperandOf(operand.inspectOperand(0), origin);
            Operand to = inspectOperandOf(operand.inspectOperand(1), origin);
            if (region == null || pattern == null || to == null) {
                return null;
            }
            clauses.add(new Statement.Inspect.InspectClause(kind, pattern, to, null, region));
        }
        return clauses;
    }

    /** {@code BEFORE} / {@code AFTER} の指定。書かれていなければ項目の全体になる。 */
    private Statement.Inspect.RegionSpec regionOf(List<CobolParser.InspectRegionContext> contexts,
                                                  Origin origin) {
        Operand after = null;
        Operand before = null;
        for (CobolParser.InspectRegionContext context : contexts) {
            Operand operand = inspectOperandOf(context.inspectOperand(), origin);
            if (operand == null) {
                return null;
            }
            if (context.AFTER() != null) {
                after = operand;
            } else {
                before = operand;
            }
        }
        return new Statement.Inspect.RegionSpec(after, before);
    }

    private Operand inspectOperandOf(CobolParser.InspectOperandContext context, Origin origin) {
        if (context.inspectLiteral() != null) {
            try {
                return new Operand.Literal(LiteralValue.of(context.inspectLiteral()));
            } catch (RuntimeException e) {
                report(origin, LiteralValue.invalidLiteral(context.inspectLiteral().getText(), e));
                return null;
            }
        }
        DataReference reference = resolver.resolve(context.identifier());
        return reference == null ? null : new Operand.Reference(reference);
    }

    // ---- 制御構造 ----

    private Statement ifOf(CobolParser.IfStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        Condition condition = conditionOf(context.condition());
        if (condition == null) {
            return null;
        }
        List<Statement> onTrue = branchOf(context.ifBranch(0));
        List<Statement> onFalse = context.ifBranch().size() > 1
                ? branchOf(context.ifBranch(1))
                : List.of();
        return new Statement.If(condition, onTrue, onFalse, origin);
    }

    /** {@code NEXT SENTENCE} は「この文の残りを飛ばして次の文へ移る」ことである。 */
    private List<Statement> branchOf(CobolParser.IfBranchContext context) {
        return context.NEXT() != null
                ? List.of(new Statement.NextSentence(ReferenceResolver.originOf(context)))
                : listOf(context.statement());
    }

    /**
     * {@code SEARCH} (要件 FR-066)。
     *
     * <p>表をいまの指標の位置から順に見る。<b>指標は初期化しない</b>のが要である。
     * どこから見はじめるかは直前の {@code SET} が決める。すでに範囲の外なら
     * 一度も見ずに {@code AT END} へ行く。
     */
    private Statement searchOf(CobolParser.SearchStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        CobolParser.IdentifierContext tableName = context.identifier(0);
        DataItem table = resolver.resolveName(tableName.qualifiedDataName(), origin);
        if (table == null) {
            return null;
        }
        String name = table.name();
        if (!table.isTable()) {
            report(origin, "SEARCH requires a table: " + name);
            return null;
        }
        if (table.indexNames().isEmpty()) {
            report(origin, "SEARCH requires INDEXED BY on " + name);
            return null;
        }
        if (tableName.subscripts() != null) {
            report(origin, "SEARCH takes the table itself, not one occurrence: " + name);
            return null;
        }

        DataReference index = indexReference(table.indexNames().get(0), origin);
        if (context.ALL() != null) {
            return searchAllOf(context, table, index, origin);
        }
        DataReference varying = null;
        if (context.VARYING() != null) {
            DataReference given = resolver.resolve(context.identifier(1));
            if (given == null) {
                return null;
            }
            // この表の指標を書いたなら、それが進める指標になる。
            // ほかの項目なら、指標と一緒に進める
            if (given.item().isIndex()
                    && table.indexNames().contains(indexNameOf(given.item()))) {
                index = given;
            } else {
                varying = given;
            }
        }

        List<Statement> atEnd = context.atEndPhrase() == null
                ? List.of()
                : bodyOf(context.atEndPhrase().branchBody());
        List<Statement.Search.When> whens = new ArrayList<>();
        for (CobolParser.SearchWhenContext when : context.searchWhen()) {
            Condition condition = conditionOf(when.condition());
            if (condition == null) {
                return null;
            }
            whens.add(new Statement.Search.When(condition, bodyOf(when.branchBody())));
        }
        return new Statement.Search(index, varying, table.occurs(),
                occursDependingOf(table, origin), atEnd, whens, origin);
    }

    /**
     * {@code SEARCH ALL} (要件 FR-066)。
     *
     * <p>2 分探索は<b>大きいか小さいかで半分を捨てる</b>仕組みである。したがって
     * 書ける条件は鍵と値の等号だけであり、表に {@code ASCENDING} / {@code DESCENDING KEY} が
     * 書かれていなければ向きが決まらない。
     *
     * <p>鍵は<b>書かれた順に、先頭から欠かさず</b>照合しなければならない。2 番目の鍵だけを
     * 指定しても、1 番目で並んでいる表は絞り込めない。
     */
    private Statement searchAllOf(CobolParser.SearchStatementContext context, DataItem table,
                                  DataReference index, Origin origin) {
        // 表が別の表の中にあってもよい。外側の添字は<b>WHEN に書かれた鍵の参照</b>が
        // 持っている。2 分探索が動かすのは自分の指標だけであり、外側は動かさない
        if (table.searchKeys().isEmpty()) {
            report(origin, "SEARCH ALL requires ASCENDING or DESCENDING KEY on " + table.name());
            return null;
        }
        if (context.searchWhen().size() != 1) {
            report(origin, "SEARCH ALL takes a single WHEN");
            return null;
        }
        CobolParser.SearchWhenContext when = context.searchWhen().get(0);
        Condition condition = conditionOf(when.condition());
        if (condition == null) {
            return null;
        }

        List<Condition> parts = new ArrayList<>();
        if (!flattenConjunction(condition, parts)) {
            report(origin, "SEARCH ALL takes equality tests joined by AND");
            return null;
        }
        if (parts.size() > table.searchKeys().size()) {
            report(origin, "SEARCH ALL tests more keys than " + table.name() + " declares");
            return null;
        }

        List<Statement.SearchAll.KeyTest> keys = new ArrayList<>();
        for (int i = 0; i < parts.size(); i++) {
            DataItem.SearchKey declared = table.searchKeys().get(i);
            Condition.Relation test = keyTestOf(parts.get(i), declared.name(), index, origin);
            if (test == null) {
                return null;
            }
            keys.add(new Statement.SearchAll.KeyTest(declared.ascending(), test));
        }

        List<Statement> atEnd = context.atEndPhrase() == null
                ? List.of()
                : bodyOf(context.atEndPhrase().branchBody());
        return new Statement.SearchAll(index, table.occurs(),
                occursDependingOf(table, origin), keys, atEnd,
                bodyOf(when.branchBody()), origin);
    }

    /** 条件を {@code AND} でつないだ等号の並びへ開く。ほかの形が混ざれば偽を返す。 */
    private static boolean flattenConjunction(Condition condition, List<Condition> parts) {
        if (condition instanceof Condition.And and) {
            return flattenConjunction(and.left(), parts) && flattenConjunction(and.right(), parts);
        }
        if (condition instanceof Condition.Relation relation
                && relation.comparison() == Condition.Comparison.EQUAL) {
            parts.add(relation);
            return true;
        }
        return false;
    }

    /**
     * 等号の片側が、期待した鍵かどうかを見る。
     *
     * <p>鍵は左右どちらに書いてもよい。3 方向の比較のために<b>鍵を左へ揃える</b>。
     */
    private Condition.Relation keyTestOf(Condition part, String keyName, DataReference index,
                                        Origin origin) {
        Condition.Relation relation = (Condition.Relation) part;
        Condition.Relation ordered = null;
        if (namesItem(relation.left(), keyName)) {
            ordered = relation;
        } else if (namesItem(relation.right(), keyName)) {
            ordered = new Condition.Relation(relation.right(), Condition.Comparison.EQUAL,
                    relation.left(), relation.numeric(), relation.origin());
        }
        if (ordered == null) {
            report(origin, "SEARCH ALL must test the keys in the order they are declared;"
                    + " expected " + keyName);
            return null;
        }
        // 探索が動かすのはこの指標である。別の添字で引いていたら絞り込みにならない
        if (!subscriptedBy(ordered.left(), index)) {
            report(origin, "SEARCH ALL requires the key to be subscripted by the search index: "
                    + keyName);
            return null;
        }
        return ordered;
    }

    /**
     * {@code GO TO} (要件 FR-063)。
     *
     * <p>{@code DEPENDING ON} があれば、値が<b>何番目か</b>で飛び先が決まる。
     * 無ければ飛び先は 1 つだけである。
     */
    private Statement goToOf(CobolParser.GoToStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        if (recursiveProgram && context.paragraphName().isEmpty()) {
            // 行き先の無い GO TO は ALTER で書き換える前提の文である
            report(origin, "GO TO without a procedure name cannot be used in a RECURSIVE"
                    + " program");
            return null;
        }
        List<String> targets = new ArrayList<>();
        for (CobolParser.ParagraphNameContext name : context.paragraphName()) {
            targets.add(procedureNameOf(name));
        }
        if (context.DEPENDING() == null) {
            if (targets.size() > 1) {
                report(origin, "GO TO takes one procedure name unless DEPENDING ON is written");
                return null;
            }
            // 行き先を書かない GO TO は、ALTER が書き込むまで通ってはならない場所である
            return new Statement.GoTo(targets.isEmpty() ? null : targets.get(0), origin);
        }
        if (targets.isEmpty()) {
            report(origin, "GO TO ... DEPENDING ON needs at least one procedure name");
            return null;
        }
        DataReference selector = resolver.resolve(context.identifier());
        if (selector == null) {
            return null;
        }
        if (!DataCategory.of(selector).isNumeric()) {
            report(origin, "GO TO ... DEPENDING ON requires an integer item: "
                    + describe(selector));
            return null;
        }
        return new Statement.GoToDepending(List.copyOf(targets), selector, origin);
    }

    /** {@code ALTER} (要件 FR-063)。 */
    private Statement alterOf(CobolParser.AlterStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        if (recursiveProgram) {
            report(origin, "ALTER cannot be used in a RECURSIVE program");
            return null;
        }
        List<Statement.Alter.Change> changes = new ArrayList<>();
        for (CobolParser.AlterChangeContext change : context.alterChange()) {
            changes.add(new Statement.Alter.Change(
                    procedureNameOf(change.paragraphName(0)),
                    procedureNameOf(change.paragraphName(1))));
        }
        Statement.Alter alter = new Statement.Alter(List.copyOf(changes), origin);
        if (inDeclarative) {
            return alter;
        }
        // ALTER に書かれた手続き名も<b>見張られている</b>。規格は「ALTER を実行した
        // 直後」と決めており、DEBUG-CONTENTS には書き換え先の手続き名が入る
        List<Statement> body = new ArrayList<>();
        body.add(alter);
        for (int i = 0; i < changes.size(); i++) {
            body.addAll(debugEntry(wordOf(context.alterChange(i).paragraphName(0)),
                    wordOf(context.alterChange(i).paragraphName(1)), origin));
        }
        return body.size() == 1 ? alter : new Statement.Sequence(List.copyOf(body), origin);
    }

    private static boolean namesItem(Expression side, String name) {
        return Condition.Relation.operandOf(side) instanceof Operand.Reference reference
                && name.equals(reference.reference().item().name());
    }

    /** 参照の添字が、探索の指標そのものかどうか。 */
    /**
     * 鍵が探索の指標で引かれているか。
     *
     * <p>見るのは<b>いちばん内側の添字</b>である。表が別の表の中にあれば、外側の添字が
     * 先に並ぶ。2 分探索が動かすのは自分の指標だけなので、外側は何であってもよい —
     * 動かさない添字は、探索のあいだ変わらない。
     */
    private static boolean subscriptedBy(Expression side, DataReference index) {
        List<DataReference.Subscript> subscripts = ((Operand.Reference)
                Condition.Relation.operandOf(side)).reference().subscripts();
        if (subscripts.isEmpty()) {
            return false;
        }
        return subscripts.get(subscripts.size() - 1)
                        instanceof DataReference.Subscript.Variable variable
                && variable.offset() == 0
                && variable.reference().item() == index.item();
    }

    private DataReference indexReference(String name, Origin origin) {
        return new DataReference(layout.findIndex(name), List.of(), null, origin);
    }

    /**
     * 指標の実体から、書かれていた指標名へ戻す。
     *
     * <p>{@code INDEXED BY} が作る隠しデータ項目には印が付いている。
     * {@code USAGE IS INDEX} と書かれた指標データ項目には付かないので、
     * <b>そのときは書かれた名前がそのまま名前である</b>。
     */
    private static String indexNameOf(DataItem item) {
        String name = item.name();
        return name.startsWith(INDEX_MARK) ? name.substring(INDEX_MARK.length()) : name;
    }

    /** {@code INDEXED BY} が作る隠しデータ項目に付く印 ({@code DataDivisionBuilder} と対) 。 */
    private static final String INDEX_MARK = "IDX$";

    /**
     * {@code ACCEPT} (要件 FR-060、テスト時の固定は FR-204)。
     *
     * <p>送出側は日付と時刻の特殊レジスタか、端末から読んだ 1 行である。どちらも
     * <b>符号なし整数の表示形式のバイト列</b>として扱い、受け取る項目への詰め方は
     * 普通の転記と同じ規則で決める。
     */
    private Statement acceptOf(CobolParser.AcceptStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        if (context.COUNT() != null) {
            // ACCEPT ... [MESSAGE] COUNT は通信の文である。支えていない (制約 C-5)
            report(origin, "the communication module is not supported: ACCEPT MESSAGE COUNT");
            return null;
        }
        DataReference target = resolver.resolve(context.identifier());
        if (target == null) {
            return null;
        }

        Statement.Accept.Source source = Statement.Accept.Source.CONSOLE;
        String register = null;
        CobolParser.AcceptSourceContext from = context.acceptSource();
        if (from != null) {
            if (from.identifier() != null) {
                String mnemonic = from.identifier().getText();
                SpecialNames.FunctionName function = deviceOf(mnemonic);
                if (function == null) {
                    report(origin, "undefined mnemonic name: " + mnemonic
                            + "; declare it in SPECIAL-NAMES");
                    return null;
                }
                if (!function.isInput() || function.isCarriageControl()) {
                    report(origin, "ACCEPT FROM requires an input device: " + mnemonic);
                    return null;
                }
                // 端末も標準入力も、読むのは 1 行である
            } else {
                source = Statement.Accept.Source.REGISTER;
                register = registerOf(from);
            }
        }

        DataCategory receiver = DataCategory.of(target);
        // 送出側は符号なし整数の表示形式である。分類は英数字として扱う
        if (!MoveRules.isAllowed(DataCategory.ALPHANUMERIC, receiver)
                && !receiver.isNumeric()) {
            report(origin, "ACCEPT into " + describe(target) + " is not allowed: "
                    + MoveRules.reason(DataCategory.ALPHANUMERIC, receiver));
            return null;
        }
        MoveRules.Kind kind = receiver.isNumeric()
                ? MoveRules.Kind.NUMERIC
                : MoveRules.Kind.ALPHANUMERIC;
        return new Statement.Accept(target, source, register, kind, origin);
    }

    /** 特殊レジスタの形式。ランタイムの {@code SpecialRegisters.Form} に対応する。 */
    private static String registerOf(CobolParser.AcceptSourceContext context) {
        if (context.DATE() != null) {
            return context.YYYYMMDD() != null ? "DATE_YYYYMMDD" : "DATE";
        }
        if (context.DAY() != null) {
            return context.YYYYDDD() != null ? "DAY_YYYYDDD" : "DAY";
        }
        return context.TIME() != null ? "TIME" : "DAY_OF_WEEK";
    }

    /**
     * {@code INITIALIZE} (要件 FR-060)。
     *
     * <p>書き込むバイト列を翻訳時に組み立てる ({@link InitializeImage})。基本項目ごとの
     * 転記へ素直に展開すると、表の反復の数だけ転記が並んでしまう。
     */
    private Statement allocateOf(CobolParser.AllocateStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        DataItem record = null;
        Expression characters = null;
        if (context.expression() != null) {
            characters = expressionOf(context.expression(), origin);
            if (characters == null) return null;
            if (context.RETURNING() == null) {
                report(origin, "ALLOCATE CHARACTERS requires RETURNING");
                return null;
            }
        } else {
            DataReference target = resolver.resolve(context.identifier(0));
            if (target == null) return null;
            record = target.item();
            if (record.section() != DataSection.LINKAGE || record.record() != record
                    || target.refMod() != null || !target.subscripts().isEmpty()) {
                report(origin, "ALLOCATE requires a level 01 or 77 LINKAGE SECTION item");
                return null;
            }
        }
        DataReference returning = null;
        if (context.RETURNING() != null) {
            returning = allocationPointer(context.identifier().getLast(), origin);
            if (returning == null) return null;
        }
        return new Statement.Allocate(record, characters, context.INITIALIZED() != null,
                returning, origin);
    }

    private DataReference allocationPointer(CobolParser.IdentifierContext identifier, Origin origin) {
        DataReference pointer = resolver.resolve(identifier);
        if (pointer != null && (!pointer.item().isPointer() || pointer.refMod() != null)) {
            report(origin, "ALLOCATE RETURNING and FREE require a data POINTER");
            return null;
        }
        return pointer;
    }

    private Statement initializeOf(CobolParser.InitializeStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        boolean withFiller = context.FILLER() != null;
        List<InitializeImage.Replacing> replacing = new ArrayList<>();
        List<ItemReplacing> fromItems = new ArrayList<>();
        Statement.Initialize.ToValue toValue = context.VALUE() == null ? null
                : new Statement.Initialize.ToValue(context.ALL() != null
                        ? null : categoryOf(context.initializeCategory()));
        boolean toDefault = context.DEFAULT() != null;
        java.util.Set<InitializeImage.Category> named = new java.util.HashSet<>();
        for (CobolParser.InitializeReplacingContext rule : context.initializeReplacing()) {
            InitializeImage.Category category = categoryOf(rule.initializeCategory());
            if (!named.add(category)) {
                // 同じ分類を 2 度書くと、どちらの値を入れるのか決まらない
                report(origin, "INITIALIZE REPLACING names the same category twice (duplicate): "
                        + rule.initializeCategory().getText());
                return null;
            }
            if (rule.identifier() != null) {
                DataReference source = resolver.resolve(rule.identifier());
                if (source == null) {
                    return null;
                }
                // 値が実行時に決まるので、まとめて 1 回では書けない。
                // 値を持たない指定として並べておくと、画像はここを飛ばす
                replacing.add(new InitializeImage.Replacing(category, null));
                fromItems.add(new ItemReplacing(category, source));
                continue;
            }
            try {
                replacing.add(new InitializeImage.Replacing(category,
                        LiteralValue.of(rule.literal())));
            } catch (RuntimeException e) {
                report(origin, LiteralValue.invalidLiteral(rule.literal().getText(), e));
                return null;
            }
        }

        List<Statement> statements = new ArrayList<>();
        for (CobolParser.IdentifierContext identifier : context.identifier()) {
            DataReference target = resolver.resolve(identifier);
            if (target == null) {
                return null;
            }
            if (target.refMod() != null) {
                report(origin, "INITIALIZE cannot take a reference modification: "
                        + describe(target));
                return null;
            }
            // 指定が値の決まらないものだけなら、まとめて書く分は何も残らない
            if (fromItems.size() < replacing.size() || replacing.isEmpty()
                    || toValue != null || toDefault) {
                statements.add(new Statement.Initialize(target, withFiller, replacing, toValue,
                        toDefault, origin));
            }
            if (!fromItems.isEmpty()
                    && !addItemReplacements(target, withFiller, fromItems, statements, origin)) {
                return null;
            }
        }
        return statements.size() == 1
                ? statements.get(0)
                : new Statement.Sequence(statements, origin);
    }

    /** {@code REPLACING 分類 DATA BY 項目} の指定 1 個。値は実行時に決まる。 */
    private record ItemReplacing(InitializeImage.Category category, DataReference source) {
    }

    /**
     * 一度に並べてよい転記の数。
     *
     * <p>{@code OCCURS} の大きい表に対して値の決まらない {@code INITIALIZE} を書くと、
     * 反復の数だけ転記が並ぶ。<b>翻訳できないほど並ぶくらいなら断る</b>。
     */
    private static final int REPLACEMENT_LIMIT = 4096;

    /**
     * 値がデータ項目で書かれた {@code REPLACING} を、基本項目ごとの転記へ展開する。
     *
     * <p>定数なら書き込むバイト列が翻訳時に決まるので 1 回で書ける ({@link InitializeImage})。
     * データ項目ではそれができない。<b>反復のある項目は 1 回ずつ</b>転記を並べる。
     *
     * @return 展開できたら {@code true}
     */
    private boolean addItemReplacements(DataReference target, boolean withFiller,
                                        List<ItemReplacing> rules, List<Statement> out,
                                        Origin origin) {
        List<Statement> moves = new ArrayList<>();
        // 書かれた項目そのものは 1 回分である。表なら添字で 1 つに絞られている
        if (!replaceOnce(target.item(), target.subscripts(), withFiller, rules, moves, origin)) {
            return false;
        }
        out.addAll(moves);
        return true;
    }

    /** 反復のある項目は、すべての回を辿る。 */
    private boolean replaceAll(DataItem item, List<DataReference.Subscript> subscripts,
                               boolean withFiller, List<ItemReplacing> rules,
                               List<Statement> out, Origin origin) {
        if (item.redefinesName() != null) {
            // 重ねた項目は初期化しない。重ねる先が同じ場所を持っている
            return true;
        }
        if (!item.isTable()) {
            return replaceOnce(item, subscripts, withFiller, rules, out, origin);
        }
        for (int i = 1; i <= item.occurs(); i++) {
            List<DataReference.Subscript> here = new ArrayList<>(subscripts);
            here.add(new DataReference.Subscript.Constant(i));
            if (!replaceOnce(item, here, withFiller, rules, out, origin)) {
                return false;
            }
        }
        return true;
    }

    private boolean replaceOnce(DataItem item, List<DataReference.Subscript> subscripts,
                                boolean withFiller, List<ItemReplacing> rules,
                                List<Statement> out, Origin origin) {
        if (!item.isElementary()) {
            for (DataItem child : item.children()) {
                if (!replaceAll(child, subscripts, withFiller, rules, out, origin)) {
                    return false;
                }
            }
            return true;
        }
        if (item.name() == null && !withFiller) {
            // FILLER は初期化の対象外である
            return true;
        }
        DataCategory category = DataCategory.of(item);
        for (ItemReplacing rule : rules) {
            if (!rule.category().matches(category)) {
                continue;
            }
            if (out.size() >= REPLACEMENT_LIMIT) {
                report(origin, "INITIALIZE ... REPLACING BY a data item would expand into more"
                        + " than " + REPLACEMENT_LIMIT + " moves");
                return false;
            }
            DataReference into = new DataReference(item, subscripts, null, origin);
            Statement.Move.Target checked = checkMove(
                    new Operand.Reference(rule.source()), into, origin);
            if (checked == null) {
                return false;
            }
            out.add(new Statement.Move(new Operand.Reference(rule.source()),
                    List.of(checked), false, origin));
            return true;
        }
        return true;
    }

    private static InitializeImage.Category categoryOf(
            CobolParser.InitializeCategoryContext context) {
        if (context.ALPHABETIC() != null) {
            return InitializeImage.Category.ALPHABETIC;
        }
        if (context.ALPHANUMERIC_EDITED() != null) {
            return InitializeImage.Category.ALPHANUMERIC_EDITED;
        }
        if (context.ALPHANUMERIC() != null) {
            return InitializeImage.Category.ALPHANUMERIC;
        }
        if (context.NATIONAL() != null) {
            return InitializeImage.Category.NATIONAL;
        }
        if (context.NATIONAL_EDITED() != null) {
            return InitializeImage.Category.NATIONAL_EDITED;
        }
        if (context.DBCS() != null || context.EGCS() != null) {
            return InitializeImage.Category.DBCS;
        }
        return context.NUMERIC_EDITED() != null
                ? InitializeImage.Category.NUMERIC_EDITED
                : InitializeImage.Category.NUMERIC;
    }

    /**
     * {@code SET 条件名 TO TRUE} (要件 FR-068)。
     *
     * <p>条件名を成り立たせるとは、<b>親の項目にその条件名の値を入れる</b>ことである。
     * 値が複数書かれていれば最初のものを入れる。範囲なら下限を入れる。
     * したがって普通の {@code MOVE} へ展開できる。
     */
    private Statement setOf(CobolParser.SetStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        if (context.TRUE() != null || context.FALSE() != null) {
            List<Statement> moves = new ArrayList<>();
            for (CobolParser.IdentifierContext identifier : context.identifier()) {
                String name = identifier.qualifiedDataName().dataName(0).getText()
                        .toUpperCase(Locale.ROOT);
                Statement move = conditionNameMove(identifier, name, context.FALSE() != null,
                        origin);
                if (move == null) {
                    return null;
                }
                moves.add(move);
            }
            return moves.size() == 1 ? moves.get(0) : new Statement.Sequence(moves, origin);
        }
        if (!context.switchSetting().isEmpty()) {
            return switchSetOf(context, origin);
        }
        if (context.entryKeyword() != null) {
            return entrySetOf(context, origin);
        }
        if (context.TO() != null && context.identifier().size() == 1
                && isLengthOf(context.identifier(0))) {
            DataReference reference = lengthOfReference(context.identifier(0), origin);
            if (reference == null) return null;
            if (!reference.item().isDynamic() || context.identifier(0).subscripts() != null) {
                report(origin, "SET LENGTH OF requires a dynamic-length elementary item");
                return null;
            }
            Operand value = operandOf(context.arithmeticOperand(), origin);
            return value == null ? null : new Statement.SetLength(reference, value, origin);
        }
        return indexSetOf(context, origin);
    }

    /**
     * {@code SET 呼び名 TO ON} と {@code SET 呼び名 TO OFF} (要件 FR-135)。
     *
     * <p>書くのは {@code SPECIAL-NAMES} で切り替えに付けた<b>呼び名</b>であって、
     * 条件名ではない。切り替えは記憶域を持たないので、転記にはならない。
     */
    private Statement switchSetOf(CobolParser.SetStatementContext context, Origin origin) {
        List<Statement> moves = new ArrayList<>();
        for (CobolParser.SwitchSettingContext setting : context.switchSetting()) {
            boolean on = setting.ON() != null;
            for (CobolParser.IdentifierContext identifier : setting.identifier()) {
                String name = identifier.qualifiedDataName().dataName(0).getText()
                        .toUpperCase(Locale.ROOT);
                Integer index = specialNames.switchIndexOfMnemonic(name);
                if (index == null) {
                    report(origin, "SET ... TO ON or OFF needs a switch name declared"
                            + " in SPECIAL-NAMES: " + name);
                    return null;
                }
                moves.add(new Statement.SetSwitch(index, on, origin));
            }
        }
        return moves.size() == 1 ? moves.get(0) : new Statement.Sequence(moves, origin);
    }

    /**
     * {@code SET 指標名 TO n} と {@code SET 指標名 UP/DOWN BY n} (要件 FR-025)。
     *
     * <p>指標名が持つのは<b>何番目か</b>である。したがって {@code TO} は転記、
     * {@code UP BY} と {@code DOWN BY} は加算と減算になる。
     *
     * <p>{@code TO} の受取側は<b>指標名でなくてもよい</b>。整数の項目でもよく、そのときは
     * 「何番目か」がそこへ入る。規格がそう決めており、実資産も
     * {@code SET WS-COUNT TO IDX-1} と書く。ここが指標名に限られていると、
     * <b>表の何番目にいるかを取り出す手立てが無くなる</b>。
     *
     * <p>{@code UP BY} と {@code DOWN BY} の受取側は指標名に限る。動かしているのは
     * 表の中の位置そのものだからである。
     */
    private Statement indexSetOf(CobolParser.SetStatementContext context, Origin origin) {
        if (context.TO() != null && (context.identifier().stream().anyMatch(this::isAddressOf)
                || isAddressOf(context.arithmeticOperand().identifier()))) {
            return addressSetOf(context, origin);
        }
        Operand value = operandOf(context.arithmeticOperand(), origin);
        if (value == null) {
            return null;
        }
        boolean stepping = context.TO() == null;
        List<Statement.Arithmetic.Target> targets = new ArrayList<>();
        List<DataReference> stepped = new ArrayList<>();
        for (CobolParser.IdentifierContext identifier : context.identifier()) {
            DataReference reference = resolver.resolve(identifier);
            if (reference == null) {
                return null;
            }
            if (stepping && reference.item().isPointer() && !reference.item().isEntryPointer()) {
                stepped.add(reference);
                continue;
            }
            if (reference.item().isPointer()) {
                // 番地を持たないので、置けるのは NULL だけである (暫定判断 P-123)
                boolean isNull = value instanceof Operand.Literal literal
                        && literal.value() instanceof LiteralValue.Figure figure
                        && figure.constant() == LiteralValue.FigurativeConstant.NULL;
                // 別の POINTER の値を写すのは番地を作らないので扱える
                boolean fromPointer = value instanceof Operand.Reference sent
                        && sent.reference().item().isPointer();
                if (stepping || !(isNull || fromPointer)) {
                    report(origin, "SET of a POINTER item supports only TO NULL or another POINTER: "
                            + describe(reference));
                    return null;
                }
                targets.add(new Statement.Arithmetic.Target(reference, false));
                continue;
            }
            if (stepping && !reference.item().isIndex()) {
                report(origin, "SET UP/DOWN BY requires an index name: " + describe(reference));
                return null;
            }
            if (!stepping && !reference.item().isIndex()
                    && !DataCategory.of(reference).isNumeric()) {
                report(origin, "SET TO requires an index name or an integer item: "
                        + describe(reference));
                return null;
            }
            targets.add(new Statement.Arithmetic.Target(reference, false));
        }

        if (context.TO() != null) {
            List<Statement> moves = new ArrayList<>();
            for (Statement.Arithmetic.Target target : targets) {
                Statement.Move.Target checked =
                        checkMove(value, target.reference(), origin, true);
                if (checked == null) {
                    return null;
                }
                moves.add(new Statement.Move(value, List.of(checked), false, origin));
            }
            return moves.size() == 1 ? moves.get(0) : new Statement.Sequence(moves, origin);
        }
        if (!stepped.isEmpty()) {
            if (!targets.isEmpty()) {
                report(origin, "SET UP/DOWN BY must not mix POINTER items and index names");
                return null;
            }
            if (!isSteppingAmount(value)) {
                report(origin, "SET UP/DOWN BY of a POINTER item requires an integer");
                return null;
            }
            return new Statement.StepPointer(List.copyOf(stepped), value, context.UP() == null, origin);
        }
        Statement.Arithmetic.Operator operator = context.UP() != null
                ? Statement.Arithmetic.Operator.ADD
                : Statement.Arithmetic.Operator.SUBTRACT;
        return new Statement.Arithmetic(Statement.Arithmetic.Operator.ADD, List.of(value),
                operator, targets, null, origin);
    }

    /** POINTER を動かす量に書けるのは整数だけである。 */
    private static boolean isSteppingAmount(Operand value) {
        if (value instanceof Operand.Literal literal) {
            return literal.value() instanceof LiteralValue.Number number
                    && number.value().toBigDecimal().stripTrailingZeros().scale() <= 0;
        }
        if (value instanceof Operand.Reference reference) {
            DataItem item = reference.reference().item();
            return DataCategory.of(reference.reference()).isNumeric() && !item.isPointer()
                    && item.picture() != null && item.picture().scale() <= 0;
        }
        return value instanceof Operand.Function;
    }

    private Statement conditionNameMove(CobolParser.IdentifierContext context, String name,
                                        Origin origin) {
        return conditionNameMove(context, name, false, origin);
    }

    /**
     * @param toFalse {@code SET 条件名 TO FALSE}。{@code WHEN SET TO FALSE} の値を入れる
     */
    private Statement conditionNameMove(CobolParser.IdentifierContext context, String name,
                                        boolean toFalse, Origin origin) {
        DataItem item = conditionNameOwner(context, name);
        if (item == null) {
            report(origin, "undefined condition-name: " + name);
            return null;
        }
        DataItem.ConditionName conditionName = namedCondition(item, name);
        if (conditionName.values().isEmpty()) {
            report(origin, "condition-name has no value: " + name);
            return null;
        }
        if (toFalse && conditionName.whenFalse() == null) {
            // 偽にする値は 1 つに決まらない。書いた人が WHEN SET TO FALSE で決める
            report(origin, "SET " + name + " TO FALSE requires WHEN SET TO FALSE on the"
                    + " condition-name");
            return null;
        }
        Operand source = new Operand.Literal(toFalse
                ? conditionName.whenFalse() : conditionName.values().get(0).from());
        DataReference target = resolver.resolveAs(item, context);
        if (target == null) {
            return null;
        }
        Statement.Move.Target checked = checkMove(source, target, origin);
        return checked == null
                ? null
                : new Statement.Move(source, List.of(checked), false, origin);
    }

    /**
     * 条件名を持つ条件変数を、修飾で絞って引く。
     *
     * <p>同じ条件名を複数の表に書ける。修飾を見ないでいちばん先に見つかったものを
     * 使うと、<b>別の表の添字の数で数えてしまう</b> (NC246A がそれで落ちていた)。
     *
     * @return 1 個に絞れなければ {@code null}
     */
    private DataItem conditionNameOwner(CobolParser.IdentifierContext context, String name) {
        DataItem found = null;
        for (DataItem item : layout.all()) {
            if (namedCondition(item, name) == null) {
                continue;
            }
            if (!ReferenceResolver.conditionQualifiersMatch(item, context.qualifiedDataName())) {
                continue;
            }
            if (found != null) {
                // どれか 1 個を選ぶと、書いた人の意図と違う表を黙って使うことになる
                return null;
            }
            found = item;
        }
        return found;
    }

    private static DataItem.ConditionName namedCondition(DataItem item, String name) {
        for (DataItem.ConditionName conditionName : item.conditionNames()) {
            if (name.equals(conditionName.name())) {
                return conditionName;
            }
        }
        return null;
    }

    /**
     * {@code CALL}。
     *
     * <p>{@code BY REFERENCE} と {@code BY CONTENT} は<b>次の指定が現れるまで</b>
     * 後ろの引数すべてに効く。引数ごとに書き直す必要はない、という参照実装の規則である。
     */
    private Statement callOf(CobolParser.CallStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        if (origin.callInterface() == Origin.CallInterface.DLL) {
            report(origin, "DLL CALLINTERFACE is not supported yet");
            return null;
        }
        Operand target = callTargetOf(context.callTarget(), origin);
        if (target == null) {
            return null;
        }

        boolean byContent = false;
        boolean byValue = false;
        List<Statement.Call.Argument> arguments = new ArrayList<>();
        for (CobolParser.CallArgumentContext argument : context.callArgument()) {
            if (argument.VALUE() != null) {
                byContent = true;
                byValue = true;
                continue;
            }
            if (argument.REFERENCE() != null) {
                byContent = false;
                byValue = false;
                continue;
            }
            if (argument.CONTENT() != null) {
                byContent = true;
                byValue = false;
                continue;
            }
            if (argument.OMITTED() != null) {
                arguments.add(new Statement.Call.Argument(null, false));
                continue;
            }
            Operand value = argumentOf(argument, origin);
            if (value == null) {
                return null;
            }
            // 定数は渡す先の領域を持たない。写しを渡すほかない
            boolean copied = byContent || value instanceof Operand.Literal;
            arguments.add(new Statement.Call.Argument(value, copied, byValue));
        }
        boolean returning = context.RETURNING() != null;
        if (returning) {
            // 受取項目は USING のうしろの引数として、領域そのものを渡す
            DataReference receiver = resolver.resolve(context.identifier());
            if (receiver == null) {
                return null;
            }
            arguments.add(new Statement.Call.Argument(new Operand.Reference(receiver), false));
        }

        Statement.Overflow exception = exceptionOf(context.callExceptionPhrases());
        return new Statement.Call(target, arguments, returning, exception, origin);
    }

    /** {@code SET 手続きポインタ TO ENTRY 名前}。 */
    private Statement entrySetOf(CobolParser.SetStatementContext context, Origin origin) {
        Operand target = callTargetOf(context.callTarget(), origin);
        if (target == null) {
            return null;
        }
        List<DataReference> pointers = new ArrayList<>();
        for (CobolParser.IdentifierContext identifier : context.identifier()) {
            DataReference pointer = resolver.resolve(identifier);
            if (pointer == null) {
                return null;
            }
            if (!pointer.item().isEntryPointer()) {
                report(origin, "SET ... TO ENTRY requires a PROCEDURE-POINTER or"
                        + " FUNCTION-POINTER item: " + describe(pointer));
                return null;
            }
            pointers.add(pointer);
        }
        return new Statement.SetEntry(pointers, target, origin);
    }

    private Operand argumentOf(CobolParser.CallArgumentContext context, Origin origin) {
        if (context.literal() != null) {
            try {
                return new Operand.Literal(LiteralValue.of(context.literal()));
            } catch (RuntimeException e) {
                report(origin, LiteralValue.invalidLiteral(context.literal().getText(), e));
                return null;
            }
        }
        DataReference reference = resolver.resolve(context.identifier());
        return reference == null ? null : new Operand.Reference(reference);
    }

    private Statement cancelOf(CobolParser.CancelStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        List<Operand> targets = new ArrayList<>();
        for (CobolParser.CallTargetContext target : context.callTarget()) {
            Operand resolved = callTargetOf(target, origin);
            if (resolved == null) {
                return null;
            }
            targets.add(resolved);
        }
        return new Statement.Cancel(targets, origin);
    }

    /** 呼び先の名前。文字定数か、実行時に名前が決まるデータ項目である。 */
    private Operand callTargetOf(CobolParser.CallTargetContext context, Origin origin) {
        if (context.literal() != null) {
            try {
                LiteralValue value = LiteralValue.of(context.literal());
                if (!(value instanceof LiteralValue.Text)) {
                    report(origin, "a program name must be an alphanumeric literal");
                    return null;
                }
                return new Operand.Literal(value);
            } catch (RuntimeException e) {
                report(origin, LiteralValue.invalidLiteral(context.literal().getText(), e));
                return null;
            }
        }
        DataReference reference = resolver.resolve(context.identifier());
        return reference == null ? null : new Operand.Reference(reference);
    }

    /** {@code ON EXCEPTION} と {@code NOT ON EXCEPTION} の文。 */
    private Statement.Overflow exceptionOf(CobolParser.CallExceptionPhrasesContext phrases) {
        if (phrases == null
                || (phrases.onExceptionPhrase() == null
                        && phrases.notOnExceptionPhrase() == null)) {
            return null;
        }
        List<Statement> onException = phrases.onExceptionPhrase() == null
                ? List.of()
                : listOf(phrases.onExceptionPhrase().statement());
        List<Statement> otherwise = phrases.notOnExceptionPhrase() == null
                ? List.of()
                : listOf(phrases.notOnExceptionPhrase().statement());
        return new Statement.Overflow(onException, otherwise);
    }

    /** いま組み立てている文を囲んでいる、その場に書いた PERFORM の深さ。 */
    private int inlinePerformDepth;

    private Statement performOf(CobolParser.PerformStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        String target = null;
        String through = null;
        if (context.procedureReference() != null) {
            List<CobolParser.ParagraphNameContext> names =
                    context.procedureReference().paragraphName();
            target = procedureNameOf(names.get(0));
            through = names.size() > 1 ? procedureNameOf(names.get(1)) : null;
        }

        Operand times = null;
        Condition until = null;
        boolean forever = false;
        List<ReferenceResolver.Traced> untilTrace = List.of();
        boolean testAfter = false;
        List<Statement.Perform.Varying> varying = List.of();
        CobolParser.PerformPhraseContext phrase = context.performPhrase();
        if (phrase != null) {
            testAfter = phrase.performTest() != null && phrase.performTest().AFTER() != null;
            if (phrase.TIMES() != null) {
                times = operandOf(phrase.arithmeticOperand(), origin);
                if (times == null) {
                    return null;
                }
            } else if (phrase.varyingPhrase() != null) {
                varying = varyingOf(phrase, origin);
                if (varying == null) {
                    return null;
                }
            } else if (phrase.EXIT() != null) {
                if (phrase.performTest() != null) {
                    // 条件が無いので、いつ見るかも決められない
                    report(origin, "WITH TEST cannot be specified with PERFORM UNTIL EXIT");
                    return null;
                }
                if (target != null) {
                    // 段落を呼ぶ形には EXIT PERFORM が書けないので、抜ける手立てが GO TO しか無い
                    report(origin, "PERFORM UNTIL EXIT is supported only for an in-line PERFORM");
                    return null;
                }
                forever = true;
            } else {
                // UNTIL は条件を見るたびに指し直したことになる (要件 FR-193)
                boolean watching = watchesItems() && !inDebugSection;
                if (watching) {
                    resolver.pushTrace();
                }
                until = conditionOf(phrase.condition());
                untilTrace = watching ? resolver.popTrace() : List.of();
                if (until == null) {
                    return null;
                }
            }
        }

        List<Statement> body = new ArrayList<>();
        if (target == null) {
            inlinePerformDepth++;
        }
        try {
            for (CobolParser.StatementContext statement : context.statement()) {
                Statement built = statementOf(statement);
                if (built != null) {
                    body.add(built);
                }
            }
        } finally {
            if (target == null) {
                inlinePerformDepth--;
            }
        }
        return new Statement.Perform(target, through, times, until, testAfter, varying, body,
                entriesFor(untilTrace, null, origin, null), forever, origin);
    }

    /**
     * {@code VARYING} … {@code AFTER} … を外側から内側の順に並べる。
     *
     * <p>{@code AFTER} は入れ子の内側であり、並び順がそのまま深さになる。
     *
     * @return 組み立てられなければ {@code null}
     */
    private List<Statement.Perform.Varying> varyingOf(CobolParser.PerformPhraseContext phrase,
                                                      Origin origin) {
        List<CobolParser.VaryingSpecContext> specs = new ArrayList<>();
        specs.add(phrase.varyingPhrase().varyingSpec());
        for (CobolParser.VaryingAfterPhraseContext after : phrase.varyingAfterPhrase()) {
            specs.add(after.varyingSpec());
        }

        boolean watching = watchesItems() && !inDebugSection;
        List<Statement.Perform.Varying> varying = new ArrayList<>();
        for (CobolParser.VaryingSpecContext spec : specs) {
            // 段ごとに控え帳を分ける。その段で指した名前は<b>その段が動くたび</b>に
            // 指し直したことになる (要件 FR-193)
            if (watching) {
                resolver.pushTrace();
            }
            DataReference target = resolver.resolve(spec.identifier());
            Operand from = operandOf(spec.arithmeticOperand(0), origin);
            Operand by = operandOf(spec.arithmeticOperand(1), origin);
            List<ReferenceResolver.Traced> stepTrace = watching ? resolver.popTrace() : List.of();
            // 条件は<b>別に</b>控える。変える項目を置くのと条件を見るのは別々に数える。
            // VARYING ID-1 ... UNTIL ID-1 > 5 は 6 + 6 = 12 度である
            // (DB201A の PERFORM-VARY-2)
            if (watching) {
                resolver.pushTrace();
            }
            Condition until = conditionOf(spec.condition());
            List<ReferenceResolver.Traced> testTrace = watching ? resolver.popTrace() : List.of();
            if (target == null || from == null || by == null || until == null) {
                return null;
            }
            varying.add(new Statement.Perform.Varying(target, from, by, until,
                    entriesFor(stepTrace, null, origin, null),
                    entriesFor(testTrace, null, origin, null)));
        }
        return varying;
    }

    /**
     * {@code EVALUATE} を {@code IF} の連なりへ展開する。
     *
     * <p>{@code EVALUATE} は「主語と目的語を突き合わせ、最初に当たった枝を通る」ものであり、
     * <b>{@code IF} … {@code ELSE IF} … {@code ELSE} と同じ意味である</b>。
     * 別の形として持つと、コード生成が同じ分岐を 2 度書くことになる。
     */
    private Statement evaluateOf(CobolParser.EvaluateStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        List<CobolParser.EvaluateSubjectContext> subjects = context.evaluateSubject();

        List<Condition> conditions = new ArrayList<>();
        List<List<Statement>> bodies = new ArrayList<>();
        for (CobolParser.EvaluateBranchContext branch : context.evaluateBranch()) {
            Condition condition = branchCondition(branch, subjects, origin);
            if (condition == null) {
                return null;
            }
            conditions.add(condition);
            bodies.add(bodyOf(branch.branchBody()));
        }

        // WHEN OTHER の文は、いちばん外側の ELSE になる
        List<Statement> otherwise = context.OTHER() == null
                ? List.of()
                : bodyOf(context.branchBody());

        Statement result = null;
        for (int i = conditions.size() - 1; i >= 0; i--) {
            List<Statement> elseBranch = result == null ? otherwise : List.of(result);
            result = new Statement.If(conditions.get(i), bodies.get(i), elseBranch, origin);
        }
        return result;
    }

    /** 枝の中身。{@code NEXT SENTENCE} は「この文の残りを飛ばす」ことである。 */
    private List<Statement> bodyOf(CobolParser.BranchBodyContext context) {
        if (context == null) {
            return List.of();
        }
        return context.NEXT() != null
                ? List.of(new Statement.NextSentence(ReferenceResolver.originOf(context)))
                : listOf(context.statement());
    }

    /** 1 つの枝の条件。同じ本体に並べた複数の {@code WHEN} は選言になる。 */
    private Condition branchCondition(CobolParser.EvaluateBranchContext branch,
                                      List<CobolParser.EvaluateSubjectContext> subjects,
                                      Origin origin) {
        List<CobolParser.EvaluateObjectContext> objects = branch.evaluateObject();
        if (objects.size() % subjects.size() != 0) {
            report(origin, "the number of WHEN objects does not match the number of subjects");
            return null;
        }
        Condition result = null;
        for (int start = 0; start < objects.size(); start += subjects.size()) {
            Condition alternative = null;
            for (int i = 0; i < subjects.size(); i++) {
                Condition test = objectCondition(subjects.get(i), objects.get(start + i), origin);
                if (test == null) {
                    return null;
                }
                if (test == ALWAYS_TRUE) {
                    // ANY はその位置を問わないという指定である
                    continue;
                }
                alternative = alternative == null ? test : new Condition.And(alternative, test);
            }
            if (alternative == null) {
                alternative = alwaysTrue(origin);
            }
            result = result == null ? alternative : new Condition.Or(result, alternative);
        }
        return result;
    }

    /**
     * {@code ANY} を表す印。同一性で見分ける。
     * 万一漏れても<b>つねに成り立つ条件として振る舞う</b>ようにしてある。
     */
    private static final Condition ALWAYS_TRUE = alwaysTrue(null);

    /** つねに成り立つ条件。{@code 0 = 0} で表す。 */
    private static Condition alwaysTrue(Origin origin) {
        Operand zero = new Operand.Literal(
                new LiteralValue.Figure(LiteralValue.FigurativeConstant.ZERO));
        return Condition.Relation.of(zero, Condition.Comparison.EQUAL, zero, true, origin);
    }

    /**
     * 主語 1 個と目的語 1 個の突き合わせ。
     *
     * <p>主語が {@code TRUE} / {@code FALSE} なら目的語は条件そのもの、
     * そうでなければ<b>主語と目的語の値を比べる</b>。
     */
    private Condition objectCondition(CobolParser.EvaluateSubjectContext subject,
                                      CobolParser.EvaluateObjectContext object, Origin origin) {
        if (object.ANY() != null) {
            return ALWAYS_TRUE;
        }
        if (subject.classCondition() != null) {
            // 主語が条件なら、目的語は TRUE か FALSE である。
            // 「EVALUATE X NUMERIC / WHEN TRUE」は「IF X IS NUMERIC」と同じことを問う
            Condition test = classOf(subject.classCondition());
            if (test == null) {
                return null;
            }
            if (object.TRUE() != null) {
                return test;
            }
            if (object.FALSE() != null) {
                return new Condition.Not(test);
            }
            report(origin, "a class condition subject takes TRUE or FALSE in its WHEN");
            return null;
        }
        Condition named = subjectConditionName(subject, origin);
        if (named != null) {
            // 規格は EVALUATE の主語に「条件式」を許している。条件名は条件式である。
            // 文法では名前 1 個の式と見分けが付かないので、ここで読み替える (NC225A)
            if (object.TRUE() != null) {
                return named;
            }
            if (object.FALSE() != null) {
                return new Condition.Not(named);
            }
            report(origin, "a condition-name subject takes TRUE or FALSE in its WHEN");
            return null;
        }
        boolean truthMode = subject.TRUE() != null || subject.FALSE() != null;
        if (truthMode) {
            Condition condition = truthObject(object, origin);
            if (condition == null) {
                return null;
            }
            // EVALUATE FALSE は、当たる枝の条件が成り立たないことを問う
            return subject.FALSE() == null ? condition : new Condition.Not(condition);
        }
        return valueObject(subject.expression(), object, origin);
    }

    /**
     * 主語が条件名なら、その条件。そうでなければ {@code null}。
     *
     * <p>{@code EVALUATE ... ALSO IT-IS-81} のように、主語の位置に 88 レベルの
     * 条件名を書ける。式として読むと「そんな項目は無い」になってしまう。
     */
    private Condition subjectConditionName(CobolParser.EvaluateSubjectContext subject,
                                           Origin origin) {
        if (subject.expression() == null) {
            return null;
        }
        CobolParser.IdentifierContext name = soleIdentifierOf(subject.expression());
        return name == null ? null : conditionNameFor(name, origin);
    }

    /** {@code EVALUATE TRUE} の目的語。条件として読む。 */
    private Condition truthObject(CobolParser.EvaluateObjectContext object, Origin origin) {
        if (object.TRUE() != null) {
            return alwaysTrue(origin);
        }
        if (object.FALSE() != null) {
            return new Condition.Not(alwaysTrue(origin));
        }
        if (object.condition() != null) {
            return conditionOf(object.condition());
        }
        report(origin, "EVALUATE TRUE requires a condition in its WHEN");
        return null;
    }

    /** 値を比べる目的語。{@code THRU} なら範囲になる。 */
    private Condition valueObject(CobolParser.ExpressionContext subject,
                                  CobolParser.EvaluateObjectContext object, Origin origin) {
        Expression left = expressionOf(subject, origin);
        negated = false;
        List<Expression> values = valuesOf(object, origin);
        // 不変の並びは contains(null) を投げる。1 つずつ見る
        if (left == null || values == null) {
            return null;
        }
        for (Expression value : values) {
            if (value == null) {
                return null;
            }
        }
        Condition test = values.size() == 1
                ? relation(left, Condition.Comparison.EQUAL, values.get(0), origin)
                : new Condition.And(
                        relation(left, Condition.Comparison.GREATER_OR_EQUAL, values.get(0), origin),
                        relation(left, Condition.Comparison.LESS_OR_EQUAL, values.get(1), origin));
        return object.NOT() == null && !negated ? test : new Condition.Not(test);
    }

    /**
     * 名前だけの目的語の値。{@code WHEN DFHRESP(名前)} / {@code WHEN DFHVALUE(名前)} は条件の形に読まれるが、
     * 翻訳系が数に置き換える定数である (CRECUST の {@code WHEN DFHVALUE(NORMAL)})。
     */
    private Operand whenValueOf(CobolParser.IdentifierContext name, Origin origin) {
        if (isDfhresp(name)) {
            return dfhrespOf(name, origin);
        }
        if (isDfhvalue(name)) {
            return dfhvalueOf(name, origin);
        }
        DataReference reference = resolver.resolve(name);
        return reference == null ? null : new Operand.Reference(reference);
    }

    /** 目的語が「NOT 名前」の形だったか。{@link #valuesOf} が立てる。 */
    private boolean negated;

    /**
     * 目的語から比べる値を取り出す。
     *
     * <p>主語が {@code TRUE} でない場合、名前だけの目的語は<b>条件名ではなく値</b>である。
     * 文法だけでは見分けられないため、ここで読み替える。
     */
    private List<Expression> valuesOf(CobolParser.EvaluateObjectContext object, Origin origin) {
        if (!object.expression().isEmpty()) {
            List<Expression> values = new ArrayList<>();
            for (CobolParser.ExpressionContext value : object.expression()) {
                values.add(expressionOf(value, origin));
            }
            return values;
        }
        CobolParser.IdentifierContext name = soleNameOf(object.condition());
        if (name != null) {
            Operand operand = whenValueOf(name, origin);
            return operand == null ? null : List.of(new Expression.Value(operand));
        }
        // 「WHEN NOT 名前」は<b>その値と等しくない</b>ことを問う。主語が値なので、
        // 名前は条件名ではなく比べる相手である
        name = soleNameOf(object.condition(), true);
        if (name != null) {
            Operand operand = whenValueOf(name, origin);
            if (operand == null) {
                return null;
            }
            negated = true;
            return List.of(new Expression.Value(operand));
        }
        report(origin, "a WHEN object must be a value when the subject is not TRUE or FALSE");
        return null;
    }

    /** 条件が「名前だけ」であれば、その名前を返す。 */
    private static CobolParser.IdentifierContext soleNameOf(
            CobolParser.ConditionContext condition) {
        return soleNameOf(condition, false);
    }

    /**
     * 条件が「名前だけ」であれば、その名前を返す。
     *
     * @param negated {@code NOT} が前に付いている形を探すかどうか
     */
    private static CobolParser.IdentifierContext soleNameOf(
            CobolParser.ConditionContext condition, boolean negated) {
        if (condition == null || condition.orCondition().andCondition().size() != 1) {
            return null;
        }
        CobolParser.AndConditionContext and = condition.orCondition().andCondition(0);
        if (and.notCondition().size() != 1
                || (and.notCondition(0).NOT() != null) != negated) {
            return null;
        }
        CobolParser.SimpleConditionContext simple = and.notCondition(0).simpleCondition();
        return simple.conditionNameCondition() == null
                ? null
                : simple.conditionNameCondition().identifier();
    }

    // ---- 条件 ----

    private Condition conditionOf(CobolParser.ConditionContext context) {
        return orOf(context.orCondition());
    }

    /**
     * 論理結合を<b>平らに並べてから</b>優先順位で組み直す (要件 FR-046)。
     *
     * <p>省略した比較は「主語と演算子を補った関係条件」であり、書かれた位置に
     * <b>独立した項として並ぶ</b>。関係条件の中で先に束ねてしまってはならない。
     *
     * <pre>
     * IF X = 1 AND Y = 2 OR 3   →   ((X = 1) AND (Y = 2)) OR (Y = 3)
     * </pre>
     *
     * <p>関係条件の中で束ねると {@code (X = 1) AND ((Y = 2) OR (Y = 3))} になり、
     * 答えが変わる (NC211A CC--TEST-GF-38)。だから項と結合子を平らに集めて、
     * 最後に {@code AND} を先に結ぶ。
     */
    private Condition orOf(CobolParser.OrConditionContext context) {
        List<Condition> terms = new ArrayList<>();
        List<Boolean> conjunctions = new ArrayList<>();
        for (int i = 0; i < context.andCondition().size(); i++) {
            if (i > 0) {
                conjunctions.add(false);
            }
            if (!collectAnd(context.andCondition(i), terms, conjunctions)) {
                return null;
            }
        }
        return combined(terms, conjunctions);
    }

    private boolean collectAnd(CobolParser.AndConditionContext context, List<Condition> terms,
                               List<Boolean> conjunctions) {
        for (int i = 0; i < context.notCondition().size(); i++) {
            if (i > 0) {
                conjunctions.add(true);
            }
            if (!collectNot(context.notCondition(i), terms, conjunctions)) {
                return false;
            }
        }
        return true;
    }

    /**
     * {@code NOT} を付けた条件 (要件 FR-046)。
     *
     * <p>関係条件に前置した {@code NOT} が及ぶのは、<b>そこに書かれた関係だけ</b>である。
     * うしろに省略した比較が続いていても、それは独立した項として {@code NOT} の外に並ぶ。
     *
     * <pre>
     * IF NOT ONE &lt; AZE OR TWO   →   (NOT (ONE &lt; AZE)) OR (ONE &lt; TWO)
     * </pre>
     *
     * <p>まとめて否定すると {@code NOT ((ONE < AZE) OR (ONE < TWO))} になり、
     * <b>答えが変わる</b> (NC211A CC--TEST-GF-38)。
     */
    private boolean collectNot(CobolParser.NotConditionContext context, List<Condition> terms,
                               List<Boolean> conjunctions) {
        boolean negated = context.NOT() != null;
        CobolParser.SimpleConditionContext simple = context.simpleCondition();
        if (simple.relationCondition() != null) {
            return collectRelation(simple.relationCondition(), negated, terms, conjunctions);
        }
        Condition inner = simpleOf(simple);
        if (inner == null) {
            return false;
        }
        terms.add(negated ? new Condition.Not(inner) : inner);
        return true;
    }

    private Condition simpleOf(CobolParser.SimpleConditionContext context) {
        if (context.condition() != null) {
            return conditionOf(context.condition());
        }
        if (context.relationCondition() != null) {
            return relationOf(context.relationCondition());
        }
        if (context.classCondition() != null) {
            return classOf(context.classCondition());
        }
        if (context.signCondition() != null) {
            return signOf(context.signCondition());
        }
        return conditionNameOf(context.conditionNameCondition());
    }

    /**
     * 級条件を組み立てる (要件 FR-046)。
     *
     * <p>{@code NUMERIC} と {@code ALPHABETIC} は組み込みである。ほかの名前は
     * {@code SPECIAL-NAMES} の {@code CLASS} 句で書いて決めた級を指す。
     */
    private Condition classOf(CobolParser.ClassConditionContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        DataReference item = resolver.resolve(context.identifier());
        if (item == null) {
            return null;
        }
        CobolParser.ClassNameContext name = context.className();
        Condition.ClassTest.Kind kind;
        byte[] allowed = null;
        if (name.NUMERIC() != null) {
            kind = Condition.ClassTest.Kind.NUMERIC;
        } else if (name.ALPHABETIC_LOWER() != null) {
            kind = Condition.ClassTest.Kind.ALPHABETIC_LOWER;
        } else if (name.ALPHABETIC_UPPER() != null) {
            kind = Condition.ClassTest.Kind.ALPHABETIC_UPPER;
        } else if (name.ALPHABETIC() != null) {
            kind = Condition.ClassTest.Kind.ALPHABETIC;
        } else {
            kind = Condition.ClassTest.Kind.DEFINED;
            allowed = specialNames.classMembers(name.IDENTIFIER().getText());
            if (allowed == null) {
                report(origin, "undefined class-name: "
                        + name.IDENTIFIER().getText().toUpperCase(Locale.ROOT));
                return null;
            }
        }
        Condition test = new Condition.ClassTest(item, kind, allowed, origin);
        return context.NOT() == null ? test : new Condition.Not(test);
    }

    private Condition relationOf(CobolParser.RelationConditionContext context) {
        List<Condition> terms = new ArrayList<>();
        List<Boolean> conjunctions = new ArrayList<>();
        return collectRelation(context, false, terms, conjunctions)
                ? combined(terms, conjunctions)
                : null;
    }

    /**
     * 関係条件と、それに続く省略した比較を項として並べる。
     *
     * @param negated 前に {@code NOT} が書かれていたか。及ぶのは<b>書かれた関係だけ</b>で
     *                あり、省略した比較は否定の外に出る
     */
    private boolean collectRelation(CobolParser.RelationConditionContext context, boolean negated,
                                    List<Condition> terms, List<Boolean> conjunctions) {
        Origin origin = ReferenceResolver.originOf(context);
        Expression left = comparisonExpression(context.expression(0), origin);
        Expression right = comparisonExpression(context.expression(1), origin);
        if (left == null || right == null) {
            return false;
        }
        Condition.Comparison comparison = comparisonOf(context.relationalOperator());
        if (comparison == null) {
            report(origin, "unknown relational operator: "
                    + context.relationalOperator().getText());
            return false;
        }
        Condition condition = relation(left, comparison, right, origin);
        terms.add(negated ? new Condition.Not(condition) : condition);
        return collectAbbreviations(left, comparison, context, origin, terms, conjunctions);
    }

    /**
     * 省略した比較を項として並べる (要件 FR-046)。
     *
     * <p>{@code A > 10 AND < 21} は {@code A > 10 AND A < 21} である。<b>主語は
     * 引き継がれ、演算子は書き直されるまで引き継がれる</b>。書き直した演算子は、
     * そこから先へも引き継がれる。
     *
     * <p>広げた項は<b>囲む条件と同じ高さ</b>に並ぶ。関係条件の中で束ねてしまうと、
     * 外側の {@code AND} / {@code OR} との優先順位が変わってしまう。
     */
    private boolean collectAbbreviations(Expression subject, Condition.Comparison comparison,
                                         CobolParser.RelationConditionContext context,
                                         Origin origin, List<Condition> terms,
                                         List<Boolean> conjunctions) {
        Condition.Comparison carried = comparison;
        for (CobolParser.AbbreviatedRelationContext next : context.abbreviatedRelation()) {
            Expression right;
            if (next.relationalOperator() != null) {
                carried = comparisonOf(next.relationalOperator());
                if (carried == null) {
                    report(origin, "unknown relational operator: "
                            + next.relationalOperator().getText());
                    return false;
                }
            }
            Condition term = conditionNameTerm(next, origin);
            if (term == null) {
                right = comparisonExpression(next.expression(), origin);
                if (right == null) {
                    return false;
                }
                term = relation(subject, carried, right, origin);
            }
            if (next.NOT() != null) {
                term = new Condition.Not(term);
            }
            conjunctions.add(next.AND() != null);
            terms.add(term);
        }
        return true;
    }

    private Expression comparisonExpression(CobolParser.ExpressionContext context, Origin origin) {
        if (context instanceof CobolParser.ParenthesizedExpressionContext parenthesized) {
            return comparisonExpression(parenthesized.expression(), origin);
        }
        if (context instanceof CobolParser.OperandExpressionContext operand
                && isAddressOf(operand.arithmeticOperand().identifier())) {
            DataReference reference = addressTarget(operand.arithmeticOperand().identifier(), origin);
            return reference == null ? null : new Expression.Value(new Operand.Address(reference));
        }
        return expressionOf(context, origin);
    }

    /**
     * 名前 1 個の項が<b>条件名</b>なら、その条件として読む。
     *
     * <p>{@code IF A = B AND SOME-FLAG} の {@code SOME-FLAG} が 88 レベルなら、これは
     * 省略した比較ではなく条件名条件である。文法では見分けられない — <b>名前を
     * 引かないと決まらない</b>。
     *
     * @return 条件名でなければ {@code null}
     */
    private Condition conditionNameTerm(CobolParser.AbbreviatedRelationContext next,
                                        Origin origin) {
        if (next.relationalOperator() != null || next.expression() == null) {
            return null;
        }
        CobolParser.IdentifierContext name = soleIdentifierOf(next.expression());
        return name == null ? null : conditionNameFor(name, origin);
    }

    /**
     * 名前が条件名なら、その条件。
     *
     * @return 条件名でなければ {@code null}
     */
    private Condition conditionNameFor(CobolParser.IdentifierContext context, Origin origin) {
        String name = context.qualifiedDataName().dataName(0).getText().toUpperCase(Locale.ROOT);
        SpecialNames.SwitchStatus status = specialNames.switchStatus(name);
        if (status != null) {
            return new Condition.SwitchTest(status.index(), status.whenOn(), origin);
        }
        DataItem item = conditionNameOwner(context, name);
        if (item == null) {
            return null;
        }
        DataReference parent = resolver.resolveAs(item, context);
        return parent == null
                ? null
                : conditionNameCondition(parent, namedCondition(item, name), origin);
    }

    /**
     * {@code OCCURS ... DEPENDING ON} の項目への参照。書かれていなければ {@code null}。
     *
     * <p>{@code SEARCH} が端まで走る回数は、書かれた最大の回数ではなく<b>この項目の
     * いまの値</b>である。最大まで走ると、まだ入っていない場所を読んで
     * 「見つかった」と言ってしまう (NC235A がそれで落ちていた)。
     */
    private DataReference occursDependingOf(DataItem table, Origin origin) {
        if (table.occursDependingName() == null) {
            return null;
        }
        DataReference reference = resolver.resolveName(table.occursDependingName(), origin);
        if (reference == null) {
            return null;
        }
        if (!DataCategory.of(reference).isNumeric()) {
            report(origin, "OCCURS ... DEPENDING ON requires a numeric item: "
                    + describe(reference));
            return null;
        }
        return reference;
    }

    /** 式が名前 1 個なら、その名前。そうでなければ {@code null}。 */
    private static CobolParser.IdentifierContext soleIdentifierOf(
            CobolParser.ExpressionContext expression) {
        if (!(expression instanceof CobolParser.OperandExpressionContext operand)) {
            return null;
        }
        return operand.arithmeticOperand().identifier();
    }

    /** 項を優先順位どおりに結ぶ。AND を先に結んでから OR で並べる。 */
    private static Condition combined(List<Condition> terms, List<Boolean> conjunctions) {
        List<Condition> groups = new ArrayList<>();
        Condition group = terms.get(0);
        for (int i = 0; i < conjunctions.size(); i++) {
            Condition next = terms.get(i + 1);
            if (conjunctions.get(i)) {
                group = new Condition.And(group, next);
                continue;
            }
            groups.add(group);
            group = next;
        }
        groups.add(group);
        Condition result = groups.get(0);
        for (int i = 1; i < groups.size(); i++) {
            result = new Condition.Or(result, groups.get(i));
        }
        return result;
    }

    /**
     * 関係条件を組み立てる。<b>両辺が数値なら代数的な比較</b>、そうでなければ
     * コードページの照合順序による比較になる。
     */
    private Condition relation(Operand left, Condition.Comparison comparison, Operand right,
                               Origin origin) {
        boolean numeric = isNumeric(left, true) && isNumeric(right, true);
        return Condition.Relation.of(left, comparison, right, numeric, origin);
    }

    /**
     * 式どうしの関係条件を組み立てる。
     *
     * <p>式が被演算子 1 個でなければ<b>必ず数値</b>である。四則の相手は数値しかない。
     */
    private Condition relation(Expression left, Condition.Comparison comparison, Expression right,
                               Origin origin) {
        boolean numeric = isNumeric(left, true) && isNumeric(right, true);
        return new Condition.Relation(left, comparison, right, numeric, origin);
    }

    /** 式が数値として扱われるか。 */
    private static boolean isNumeric(Expression expression, boolean literalDefault) {
        Operand operand = Condition.Relation.operandOf(expression);
        return operand == null || isNumeric(operand, literalDefault);
    }

    /** 被演算子が数値として扱われるか。定数は受取側に合わせるので、既定の見方を渡す。 */
    private static boolean isNumeric(Operand operand, boolean literalDefault) {
        if (operand instanceof Operand.Reference reference) {
            return DataCategory.of(reference.reference()).isNumeric();
        }
        if (operand instanceof Operand.Function function) {
            return function.returns().isNumeric();
        }
        if (operand instanceof Operand.Address) {
            return false;
        }
        LiteralValue value = ((Operand.Literal) operand).value();
        return DataCategory.of(value, literalDefault).isNumeric();
    }

    /**
     * 組み込み関数の呼び出しを組み立てる (要件 FR-070)。
     *
     * <p>知らない関数は<b>断る</b>。近い値を黙って返すより、書けないと言うほうがよい。
     * 三角関数や対数がここに無いのは、結果の桁数が処理系の決めごとであり、
     * その仕様をまだ持っていないからである (暫定判断 P-065)。
     */
    private Operand functionOf(CobolParser.FunctionCallContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        String spelling = context.functionName().getText().toUpperCase(Locale.ROOT);
        Intrinsic intrinsic = Intrinsic.of(spelling);
        boolean side = context.LEADING() != null || context.TRAILING() != null;
        if (intrinsic == Intrinsic.TRIM && side) {
            intrinsic = context.LEADING() != null
                    ? Intrinsic.TRIM_LEADING : Intrinsic.TRIM_TRAILING;
        } else if (side || (intrinsic != null && intrinsic.trims()
                && intrinsic != Intrinsic.TRIM)) {
            // LEADING / TRAILING を取るのは TRIM だけである。中での呼び名は原文に書けない
            report(origin, "LEADING / TRAILING is allowed only in FUNCTION TRIM");
            return null;
        }
        if (intrinsic == null) {
            report(origin, "FUNCTION " + spelling + " is not supported yet");
            return null;
        }
        List<Expression> arguments = new ArrayList<>();
        for (CobolParser.ExpressionContext argument : context.expression()) {
            List<Expression> expanded = argumentsOf(argument, origin);
            if (expanded == null) {
                return null;
            }
            arguments.addAll(expanded);
        }
        if (!intrinsic.accepts(arguments.size())) {
            report(origin, "FUNCTION " + intrinsic.spelling() + " takes " + intrinsic.arity()
                    + " but " + arguments.size() + " were given");
            return null;
        }
        Intrinsic.Result returns = intrinsic.returns();
        if (intrinsic.unicode()) {
            if (!(arguments.getFirst() instanceof Expression.Value value)
                    || isNumeric(value.operand(), false)) {
                report(origin, "FUNCTION " + spelling + " requires character data");
                return null;
            }
            if (arguments.stream().skip(1).anyMatch(argument -> !isNumeric(argument, true))) {
                report(origin, "FUNCTION " + spelling + " requires numeric positions");
                return null;
            }
            if (intrinsic == Intrinsic.USUBSTR
                    && categoryOf(value.operand(), DataCategory.ALPHANUMERIC) == DataCategory.NATIONAL) {
                returns = Intrinsic.Result.NATIONAL;
            }
        }
        if (intrinsic == Intrinsic.CONTENT_OF) {
            if (!(arguments.getFirst() instanceof Expression.Value value)) {
                report(origin, "FUNCTION CONTENT-OF requires an item or a literal");
                return null;
            }
            Operand argument = value.operand();
            boolean national = switch (argument) {
                case Operand.Reference item -> DataCategory.of(item.reference()) == DataCategory.NATIONAL;
                case Operand.Literal literal -> literal.value() instanceof LiteralValue.National;
                case Operand.Function function -> function.returns() == Intrinsic.Result.NATIONAL;
                case Operand.Address ignored -> false;
            };
            if (isNumeric(argument, false)) {
                returns = Intrinsic.Result.NUMERIC;
            } else if (national) {
                returns = Intrinsic.Result.NATIONAL;
            }
        }
        if (intrinsic.takes() == Intrinsic.Argument.EITHER) {
            Boolean text = takesText(arguments, origin);
            if (text == null) {
                return null;
            }
            returns = text ? intrinsic.textResult() : intrinsic.returns();
        }
        if (intrinsic.trims() && arguments.get(0) instanceof Expression.Value trimmed
                && (trimmed.operand() instanceof Operand.Reference item
                        ? DataCategory.of(item.reference()) == DataCategory.NATIONAL
                        : trimmed.operand() instanceof Operand.Literal literal
                                && literal.value() instanceof LiteralValue.National)) {
            // 国字を削れば国字が返る
            returns = Intrinsic.Result.NATIONAL;
        }
        boolean numericArguments = intrinsic.takes() == Intrinsic.Argument.NUMERIC
                || (intrinsic.takes() == Intrinsic.Argument.EITHER
                        && returns == intrinsic.returns());
        if (intrinsic.takes() == Intrinsic.Argument.FORMAT
                && (!(arguments.getFirst() instanceof Expression.Value format)
                    || isNumeric(format.operand(), true)
                    || arguments.stream().skip(1).anyMatch(argument -> !isNumeric(argument, true)))) {
            report(origin, "FUNCTION " + spelling + " requires a format followed by numeric arguments");
            return null;
        }
        if (!numericArguments && !intrinsic.unicode()
                && intrinsic.takes() != Intrinsic.Argument.FORMAT && !plainOperands(arguments)) {
            // 文字を受け取る関数の引数は項目か定数である。式を書いても足す先が無い
            report(origin, "FUNCTION " + intrinsic.spelling()
                    + " takes an item or a literal, not an arithmetic expression");
            return null;
        }
        DataReference.RefMod refMod = null;
        if (context.referenceModifier() != null) {
            if (returns.isNumeric()) {
                report(origin, "reference modification requires a character function result");
                return null;
            }
            refMod = resolver.resolveRefMod(context.referenceModifier(), origin);
            if (refMod == null) {
                return null;
            }
        }
        return new Operand.Function(intrinsic, arguments, returns, origin, refMod);
    }

    /**
     * {@code MAX} や {@code MIN} の引数を<b>文字として</b>比べるかどうか。
     *
     * <p>規格は引数の種別をそろえることを求めている。混ぜて書かれたら断る。
     *
     * @return 文字なら {@code true}、数値なら {@code false}。混ざっていれば {@code null}
     */
    private Boolean takesText(List<Expression> arguments, Origin origin) {
        boolean text = false;
        boolean numeric = false;
        for (Expression argument : arguments) {
            if (!(argument instanceof Expression.Value value)) {
                numeric = true;
                continue;
            }
            if (isNumeric(value.operand(), true)) {
                numeric = true;
            } else {
                text = true;
            }
        }
        if (text && numeric) {
            report(origin, "the arguments of MAX, MIN, ORD-MAX and ORD-MIN must all be"
                    + " numeric or all be alphanumeric");
            return null;
        }
        return text;
    }

    /**
     * 組み込み関数の引数 1 つを組み立てる。
     *
     * <p>{@code ALL} と書いた添字があれば、<b>反復の数だけ引数へ展開する</b>。
     * {@code FUNCTION MAX(IND(ALL))} は {@code FUNCTION MAX(IND(1) … IND(5))} と同じで
     * ある。次元が 2 つ以上あれば、その組み合わせすべてになる。
     *
     * @return 展開した引数。読めなければ {@code null}
     */
    private List<Expression> argumentsOf(CobolParser.ExpressionContext context, Origin origin) {
        CobolParser.IdentifierContext identifier = allSubscriptedIdentifier(context);
        if (identifier == null) {
            Expression built = expressionOf(context, origin);
            return built == null ? null : List.of(built);
        }
        DataReference reference = resolver.resolve(identifier, true);
        if (reference == null) {
            return null;
        }
        return expandAll(reference, origin);
    }

    /**
     * {@code ALL} と書いた添字を持つ一意名 1 個だけの式か。
     *
     * @return そうでなければ {@code null}
     */
    private static CobolParser.IdentifierContext allSubscriptedIdentifier(
            CobolParser.ExpressionContext context) {
        if (!(context instanceof CobolParser.OperandExpressionContext operand)
                || operand.arithmeticOperand().identifier() == null) {
            return null;
        }
        CobolParser.IdentifierContext identifier = operand.arithmeticOperand().identifier();
        if (identifier.subscripts() == null) {
            return null;
        }
        for (CobolParser.SubscriptContext subscript : identifier.subscripts().subscript()) {
            if (subscript.ALL() != null) {
                return identifier;
            }
        }
        return null;
    }

    /**
     * {@code ALL} を反復の数だけ広げる。
     *
     * <p>反復の数が実行時に決まる表 ({@code OCCURS ... DEPENDING ON}) は広げられない。
     * 引数の数が翻訳時に決まらないためである。
     *
     * @return 広げた引数。広げられなければ {@code null}
     */
    private List<Expression> expandAll(DataReference reference, Origin origin) {
        List<DataItem> tables = DataReference.tableChain(reference.item());
        List<List<DataReference.Subscript>> rows = new ArrayList<>();
        rows.add(new ArrayList<>());
        for (int i = 0; i < tables.size(); i++) {
            DataReference.Subscript subscript = reference.subscripts().get(i);
            List<DataReference.Subscript> choices = new ArrayList<>();
            if (subscript instanceof DataReference.Subscript.All) {
                // OCCURS ... DEPENDING ON の表では、規格が言う「すべての反復」は
                // 実行時の個数である。こちらは宣言した最大で広げる (暫定判断 P-068)
                for (int n = 1; n <= tables.get(i).occurs(); n++) {
                    choices.add(new DataReference.Subscript.Constant(n));
                }
            } else {
                choices.add(subscript);
            }
            List<List<DataReference.Subscript>> grown = new ArrayList<>();
            for (List<DataReference.Subscript> row : rows) {
                for (DataReference.Subscript choice : choices) {
                    List<DataReference.Subscript> next = new ArrayList<>(row);
                    next.add(choice);
                    grown.add(next);
                }
            }
            rows = grown;
        }
        List<Expression> arguments = new ArrayList<>();
        for (List<DataReference.Subscript> row : rows) {
            arguments.add(new Expression.Value(new Operand.Reference(new DataReference(
                    reference.item(), row, reference.refMod(), origin))));
        }
        return arguments;
    }

    private static boolean plainOperands(List<Expression> arguments) {
        for (Expression argument : arguments) {
            if (!(argument instanceof Expression.Value)) {
                return false;
            }
        }
        return true;
    }

    private static Condition.Comparison comparisonOf(
            CobolParser.RelationalOperatorContext context) {
        Condition.Comparison comparison = bodyOf(context.relationalOperatorBody());
        if (comparison == null) {
            return null;
        }
        return context.NOT() == null ? comparison : comparison.negate();
    }

    private static Condition.Comparison bodyOf(
            CobolParser.RelationalOperatorBodyContext context) {
        boolean orEqual = context.OR() != null;
        if (context.GREATER() != null || context.GREATER_SIGN() != null) {
            return orEqual ? Condition.Comparison.GREATER_OR_EQUAL : Condition.Comparison.GREATER;
        }
        if (context.LESS() != null || context.LESS_SIGN() != null) {
            return orEqual ? Condition.Comparison.LESS_OR_EQUAL : Condition.Comparison.LESS;
        }
        if (context.GREATER_EQUAL_SIGN() != null) {
            return Condition.Comparison.GREATER_OR_EQUAL;
        }
        if (context.LESS_EQUAL_SIGN() != null) {
            return Condition.Comparison.LESS_OR_EQUAL;
        }
        if (context.NOT_EQUAL_SIGN() != null) {
            return Condition.Comparison.NOT_EQUAL;
        }
        if (context.EQUAL() != null || context.EQUAL_SIGN() != null) {
            return Condition.Comparison.EQUAL;
        }
        return null;
    }

    /** 符号条件はゼロとの比較へ展開する。 */
    private Condition signOf(CobolParser.SignConditionContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        Expression operand = expressionOf(context.expression(), origin);
        if (operand == null) {
            return null;
        }
        if (!isNumeric(operand, true)) {
            report(origin, "a sign condition requires a numeric operand");
            return null;
        }
        Condition.Comparison comparison;
        if (context.POSITIVE() != null) {
            comparison = Condition.Comparison.GREATER;
        } else if (context.NEGATIVE() != null) {
            comparison = Condition.Comparison.LESS;
        } else {
            comparison = Condition.Comparison.EQUAL;
        }
        if (context.NOT() != null) {
            comparison = comparison.negate();
        }
        Expression zero = new Expression.Value(new Operand.Literal(
                new LiteralValue.Figure(LiteralValue.FigurativeConstant.ZERO)));
        return new Condition.Relation(operand, comparison, zero, true, origin);
    }

    /**
     * 条件名 (88 レベル) は、親の項目と値を比べる関係条件へ展開する。
     * 値が複数あれば選言、{@code THRU} の範囲なら 2 つの比較の連言になる。
     */
    private Condition conditionNameOf(CobolParser.ConditionNameConditionContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        String name = context.identifier().qualifiedDataName().dataName(0).getText()
                .toUpperCase(Locale.ROOT);
        SpecialNames.SwitchStatus status = specialNames.switchStatus(name);
        if (status != null) {
            return new Condition.SwitchTest(status.index(), status.whenOn(), origin);
        }
        DataItem item = conditionNameOwner(context.identifier(), name);
        if (item == null) {
            report(origin, hasConditionName(name)
                    ? "condition-name " + name + " is ambiguous; qualify it with OF or IN"
                    : "undefined condition-name: " + name);
            return null;
        }
        // 添字は条件名のほうに書かれる。親が表なら、それを親への参照へ移す
        DataReference parent = resolver.resolveAs(item, context.identifier());
        return parent == null
                ? null
                : conditionNameCondition(parent, namedCondition(item, name), origin);
    }

    /** その名前の条件名がどこかに書かれているか。誤りの文面を選ぶためだけに使う。 */
    private boolean hasConditionName(String name) {
        for (DataItem item : layout.all()) {
            if (namedCondition(item, name) != null) {
                return true;
            }
        }
        return false;
    }

    private Condition conditionNameCondition(DataReference reference,
                                             DataItem.ConditionName conditionName,
                                             Origin origin) {
        Operand subject = new Operand.Reference(reference);
        Condition result = null;
        for (DataItem.ValueRange range : conditionName.values()) {
            Condition test;
            if (range.to() == null) {
                test = relation(subject, Condition.Comparison.EQUAL,
                        new Operand.Literal(range.from()), origin);
            } else {
                test = new Condition.And(
                        relation(subject, Condition.Comparison.GREATER_OR_EQUAL,
                                new Operand.Literal(range.from()), origin),
                        relation(subject, Condition.Comparison.LESS_OR_EQUAL,
                                new Operand.Literal(range.to()), origin));
            }
            result = result == null ? test : new Condition.Or(result, test);
        }
        return result;
    }

    // ---- 算術文 ----

    /**
     * {@code ADD}。{@code GIVING} があれば {@code TO} のあとも被演算子になり、
     * なければ受取項目になる。
     */
    private Statement addOf(CobolParser.AddStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        if (context.CORRESPONDING() != null || context.CORR() != null) {
            return correspondingArithmeticOf(Statement.Arithmetic.Operator.ADD,
                    context.identifier(), context.roundedTarget(0),
                    context.sizeErrorPhrases(), origin);
        }
        List<Operand> operands = operandsOf(context.arithmeticOperand(), origin);
        if (context.GIVING() == null) {
            if (context.roundedOperand().isEmpty()) {
                report(origin, "ADD without GIVING requires TO");
                return null;
            }
            return arithmetic(Statement.Arithmetic.Operator.ADD, operands,
                    Statement.Arithmetic.Operator.ADD,
                    targetsOf(context.roundedOperand(), origin), false,
                    context.sizeErrorPhrases(), origin);
        }
        operands.addAll(operandsOf(context.roundedOperand(), origin));
        return arithmetic(Statement.Arithmetic.Operator.ADD, operands, null,
                targetsOf(context.roundedTarget()), true, context.sizeErrorPhrases(), origin);
    }

    /**
     * {@code SUBTRACT}。{@code GIVING} がなければ引かれる側が受取項目になり、
     * あれば <b>引かれる側を先頭に置いて左から引く</b>。
     */
    private Statement subtractOf(CobolParser.SubtractStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        if (context.CORRESPONDING() != null || context.CORR() != null) {
            return correspondingArithmeticOf(Statement.Arithmetic.Operator.SUBTRACT,
                    context.identifier(), context.roundedTarget(0),
                    context.sizeErrorPhrases(), origin);
        }
        List<Operand> subtrahends = operandsOf(context.arithmeticOperand(), origin);
        if (context.GIVING() == null) {
            // 引く側をまず足し合わせ、その和を受取項目から引く
            return arithmetic(Statement.Arithmetic.Operator.ADD, subtrahends,
                    Statement.Arithmetic.Operator.SUBTRACT,
                    targetsOf(context.roundedOperand(), origin), false,
                    context.sizeErrorPhrases(), origin);
        }
        List<Operand> operands = operandsOf(context.roundedOperand(), origin);
        operands.addAll(subtrahends);
        return arithmetic(Statement.Arithmetic.Operator.SUBTRACT, operands, null,
                targetsOf(context.roundedTarget()), true, context.sizeErrorPhrases(), origin);
    }

    private Statement multiplyOf(CobolParser.MultiplyStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        List<Operand> multiplier = operandsOf(List.of(context.arithmeticOperand()), origin);
        if (context.GIVING() == null) {
            return arithmetic(Statement.Arithmetic.Operator.MULTIPLY, multiplier,
                    Statement.Arithmetic.Operator.MULTIPLY,
                    targetsOf(context.roundedOperand(), origin), false,
                    context.sizeErrorPhrases(), origin);
        }
        List<Operand> operands = new ArrayList<>(multiplier);
        operands.addAll(operandsOf(context.roundedOperand(), origin));
        return arithmetic(Statement.Arithmetic.Operator.MULTIPLY, operands, null,
                targetsOf(context.roundedTarget()), true, context.sizeErrorPhrases(), origin);
    }

    /**
     * {@code DIVIDE}。{@code INTO} と {@code BY} で割る側と割られる側が入れ替わる。
     */
    private Statement divideOf(CobolParser.DivideStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        if (context.REMAINDER() != null) {
            return divideRemainderOf(context, origin);
        }
        List<Operand> first = operandsOf(List.of(context.arithmeticOperand(0)), origin);
        boolean into = context.INTO() != null;
        if (context.GIVING() == null) {
            if (!into) {
                report(origin, "DIVIDE ... BY requires GIVING");
                return null;
            }
            return arithmetic(Statement.Arithmetic.Operator.DIVIDE, first,
                    Statement.Arithmetic.Operator.DIVIDE,
                    targetsOf(context.roundedOperand(), origin), false,
                    context.sizeErrorPhrases(), origin);
        }
        List<Operand> second = operandsOf(context.roundedOperand(), origin);
        List<Operand> operands = new ArrayList<>();
        // INTO は「割られる側があとに書かれる」ので、畳む順に入れ替える
        operands.addAll(into ? second : first);
        operands.addAll(into ? first : second);
        return arithmetic(Statement.Arithmetic.Operator.DIVIDE, operands, null,
                targetsOf(context.roundedTarget()), true, context.sizeErrorPhrases(), origin);
    }

    /**
     * {@code COMPUTE}。ほかの算術文との違いは式を取ることだけである。
     */
    private Statement computeOf(CobolParser.ComputeStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        List<Statement.Arithmetic.Target> targets = targetsOf(context.roundedTarget());
        Expression value = expressionOf(context.expression(), origin);
        if (value == null || targets.contains(null) || targets.isEmpty()) {
            return null;
        }
        if (!checkReceivers(targets, true, origin)) {
            return null;
        }
        return new Statement.Compute(value, targets, sizeErrorOf(context.sizeErrorPhrases()),
                origin);
    }

    /**
     * 算術式を木にする。優先順位と結合は文法が決めており、ここは形を写すだけである。
     *
     * @return 組み立てられなければ {@code null}
     */
    private Expression expressionOf(CobolParser.ExpressionContext context, Origin origin) {
        if (context instanceof CobolParser.OperandExpressionContext operand) {
            Operand value = operandOf(operand.arithmeticOperand(), origin);
            return value == null ? null : new Expression.Value(value);
        }
        if (context instanceof CobolParser.ParenthesizedExpressionContext parens) {
            return expressionOf(parens.expression(), origin);
        }
        if (context instanceof CobolParser.UnaryExpressionContext unary) {
            Expression inner = expressionOf(unary.expression(), origin);
            if (inner == null) {
                return null;
            }
            // 単項の + は何もしない
            return unary.MINUS_SIGN() == null ? inner : new Expression.Negate(inner);
        }
        if (context instanceof CobolParser.PowerExpressionContext power) {
            Expression base = expressionOf(power.expression(0), origin);
            Expression exponent = expressionOf(power.expression(1), origin);
            if (base == null || exponent == null) {
                return null;
            }
            return new Expression.Binary(Expression.Operator.POWER, base, exponent);
        }
        return binaryOf(context, origin);
    }

    private Expression binaryOf(CobolParser.ExpressionContext context, Origin origin) {
        Expression.Operator operator;
        List<CobolParser.ExpressionContext> parts;
        if (context instanceof CobolParser.MultiplicativeExpressionContext multiplicative) {
            operator = multiplicative.TIMES_SIGN() != null
                    ? Expression.Operator.MULTIPLY
                    : Expression.Operator.DIVIDE;
            parts = multiplicative.expression();
        } else {
            CobolParser.AdditiveExpressionContext additive =
                    (CobolParser.AdditiveExpressionContext) context;
            operator = additive.PLUS_SIGN() != null
                    ? Expression.Operator.ADD
                    : Expression.Operator.SUBTRACT;
            parts = additive.expression();
        }
        Expression left = expressionOf(parts.get(0), origin);
        Expression right = expressionOf(parts.get(1), origin);
        if (left == null || right == null) {
            return null;
        }
        return new Expression.Binary(operator, left, right);
    }

    /**
     * {@code ADD CORRESPONDING} と {@code SUBTRACT CORRESPONDING}。
     *
     * <p>名前の合う組ごとに {@code 受取項目 = 受取項目 演算 送出項目} を行う。
     * <b>数値の基本項目どうしの組だけ</b>が対象である。ほかの組は計算しようがないので
     * 選ばない。
     *
     * <p>{@code ON SIZE ERROR} は組ごとではなく<b>全体で 1 つ</b>である。
     * その関係を {@link Statement.ArithmeticGroup} で表す。
     */
    private Statement correspondingArithmeticOf(Statement.Arithmetic.Operator operator,
                                                CobolParser.IdentifierContext sourceContext,
                                                CobolParser.RoundedTargetContext targetContext,
                                                CobolParser.SizeErrorPhrasesContext phrases,
                                                Origin origin) {
        DataReference source = resolver.resolve(sourceContext);
        DataReference target = resolver.resolve(targetContext.identifier());
        if (source == null || target == null) {
            return null;
        }
        if (!checkCorrespondingOperand(source, origin)
                || !checkCorrespondingOperand(target, origin)) {
            return null;
        }
        boolean rounded = targetContext.ROUNDED() != null;

        List<Statement.Arithmetic> operations = new ArrayList<>();
        for (Correspondence.Pair pair : Correspondence.of(source.item(), target.item())) {
            DataReference from =
                    new DataReference(pair.source(), source.subscripts(), null, origin);
            DataReference to =
                    new DataReference(pair.target(), target.subscripts(), null, origin);
            if (!isNumericElementary(from) || !isNumericElementary(to)) {
                continue;
            }
            // 被演算子が 1 個なので畳み方は効かない。受取項目を巻き込む演算だけが意味を持つ
            operations.add(new Statement.Arithmetic(Statement.Arithmetic.Operator.ADD,
                    List.of(new Operand.Reference(from)), operator,
                    List.of(new Statement.Arithmetic.Target(to, rounded)), null, origin));
        }
        if (operations.isEmpty()) {
            // 移す組が無いのと同じで、書き間違いとは限らない。告げて通す
            warn(origin, "CORRESPONDING found no numeric elementary pairs between "
                    + describe(source) + " and " + describe(target) + "; nothing is computed");
            return new Statement.Sequence(List.of(), origin);
        }
        return new Statement.ArithmeticGroup(operations, sizeErrorOf(phrases), origin);
    }

    private static boolean isNumericElementary(DataReference reference) {
        return reference.item().isElementary() && DataCategory.of(reference).isNumeric();
    }

    /**
     * {@code DIVIDE ... REMAINDER}。
     *
     * <p>{@code INTO} と {@code BY} で割る側と割られる側が入れ替わるのはほかの形と同じである。
     */
    private Statement divideRemainderOf(CobolParser.DivideStatementContext context,
                                        Origin origin) {
        Operand first = operandOf(context.arithmeticOperand(0), origin);
        Operand second = operandOf(context.arithmeticOperand(1), origin);
        Statement.Arithmetic.Target quotient = targetOf(context.roundedTarget(0));
        Statement.Arithmetic.Target remainder = targetOf(context.roundedTarget(1));
        if (first == null || second == null || quotient == null || remainder == null) {
            return null;
        }
        // 商も剰余も GIVING の右である。どちらも数字編集項目でよい
        if (!checkReceivers(List.of(quotient, remainder), true, origin)) {
            return null;
        }
        boolean into = context.INTO() != null;
        return new Statement.DivideRemainder(into ? second : first, into ? first : second,
                quotient, remainder, sizeErrorOf(context.sizeErrorPhrases()), origin);
    }

    private Statement.Arithmetic.Target targetOf(CobolParser.RoundedTargetContext context) {
        DataReference reference = resolver.resolve(context.identifier());
        return reference == null
                ? null
                : new Statement.Arithmetic.Target(reference, context.ROUNDED() != null);
    }

    private Statement arithmetic(Statement.Arithmetic.Operator fold, List<Operand> operands,
                                 Statement.Arithmetic.Operator accumulate,
                                 List<Statement.Arithmetic.Target> targets, boolean giving,
                                 CobolParser.SizeErrorPhrasesContext phrases, Origin origin) {
        if (operands.contains(null) || targets.contains(null) || targets.isEmpty()) {
            // 解決できなかった参照は報告済みである
            return null;
        }
        if (!checkReceivers(targets, giving, origin)) {
            return null;
        }
        return new Statement.Arithmetic(fold, operands, accumulate, targets,
                sizeErrorOf(phrases), origin);
    }

    /**
     * 算術文の受取項目が受け取れる形かどうか (要件 FR-041)。
     *
     * <p>{@code GIVING} の右に書かれた受取項目は<b>数字編集項目でもよい</b>。
     * {@code DIVIDE ... GIVING 編集項目 REMAINDER 編集項目} も書ける。
     * {@code GIVING} を書かない形の受取項目は<b>計算に加わる</b>ので、数値でなければならない。
     * 編集した文字列を読み戻して足すことはできない。
     */
    private boolean checkReceivers(List<Statement.Arithmetic.Target> targets, boolean giving,
                                   Origin origin) {
        for (Statement.Arithmetic.Target target : targets) {
            if (!receives(target.reference(), giving)) {
                report(origin, giving
                        ? "an arithmetic statement requires a numeric or numeric-edited receiver: "
                                + describe(target.reference())
                        : "an arithmetic statement requires a numeric receiver: "
                                + describe(target.reference()));
                return false;
            }
        }
        return true;
    }

    private static boolean receives(DataReference reference, boolean giving) {
        DataCategory category = DataCategory.of(reference);
        return category.isNumeric() || (giving && category == DataCategory.NUMERIC_EDITED);
    }

    /**
     * {@code ON SIZE ERROR} と {@code NOT ON SIZE ERROR} の文。
     * どちらも書かれていなければ {@code null} を返し、検査そのものを行わない。
     */
    private Statement.Arithmetic.SizeError sizeErrorOf(
            CobolParser.SizeErrorPhrasesContext phrases) {
        if (phrases == null
                || (phrases.onSizeErrorPhrase() == null && phrases.notOnSizeErrorPhrase() == null)) {
            return null;
        }
        List<Statement> onError = phrases.onSizeErrorPhrase() == null
                ? List.of()
                : listOf(phrases.onSizeErrorPhrase().statement());
        List<Statement> otherwise = phrases.notOnSizeErrorPhrase() == null
                ? List.of()
                : listOf(phrases.notOnSizeErrorPhrase().statement());
        return new Statement.Arithmetic.SizeError(onError, otherwise);
    }

    private List<Statement> listOf(List<CobolParser.StatementContext> contexts) {
        List<Statement> statements = new ArrayList<>();
        for (CobolParser.StatementContext context : contexts) {
            Statement built = statementOf(context);
            if (built != null) {
                statements.add(built);
            }
        }
        return statements;
    }

    private List<Operand> operandsOf(List<? extends ParserRuleContext> contexts, Origin origin) {
        List<Operand> operands = new ArrayList<>();
        for (ParserRuleContext context : contexts) {
            CobolParser.ArithmeticOperandContext operand =
                    context instanceof CobolParser.RoundedOperandContext rounded
                            ? rounded.arithmeticOperand()
                            : (CobolParser.ArithmeticOperandContext) context;
            operands.add(operandOf(operand, origin));
        }
        return operands;
    }

    private Operand operandOf(CobolParser.ArithmeticOperandContext context, Origin origin) {
        if (context.functionCall() != null) {
            return functionOf(context.functionCall());
        }
        if (context.literal() != null) {
            try {
                return new Operand.Literal(LiteralValue.of(context.literal()));
            } catch (RuntimeException e) {
                report(origin, LiteralValue.invalidLiteral(context.literal().getText(), e));
                return null;
            }
        }
        if (isDfhresp(context.identifier())) {
            return dfhrespOf(context.identifier(), origin);
        }
        if (isDfhvalue(context.identifier())) {
            return dfhvalueOf(context.identifier(), origin);
        }
        if (isLengthOf(context.identifier())) {
            return lengthOfOperand(context.identifier(), origin);
        }
        if (isWhenCompiled(context.identifier())) {
            return new Operand.Literal(new LiteralValue.Text(WHEN_COMPILED));
        }
        Operand shift = shiftCharacter(context.identifier());
        if (shift != null) return shift;
        DataReference reference = resolver.resolve(context.identifier());
        return reference == null ? null : new Operand.Reference(reference);
    }

    /**
     * ASKTIME / FORMATTIME の受取域を検査する (設計 79 §6)。
     *
     * <p>CICSは受取域の番地へ決まった形を書く。形の違う項目を受けると、隣の記憶域を
     * 壊すか読めない値を置くので、翻訳時に断る。
     */
    private Statement cicsTimeStatement(CicsBlockParser.TimeSpec spec, Origin origin) {
        DataReference abstime = spec.abstime() == null
                ? null : resolver.resolveName(spec.abstime(), origin);
        if (spec.abstime() != null && abstime == null) {
            return null;
        }
        if (abstime != null && !isAbstimeArea(abstime)) {
            throw new IllegalArgumentException(
                    "ABSTIME must be a PACKED-DECIMAL(15) integer data area (PIC S9(15) COMP-3)");
        }
        if (spec.ask()) {
            return new Statement.CicsAskTime(abstime, origin);
        }
        DataReference date = timeReceiver(spec.date(), spec.dateSeparator() == null ? 8 : 10,
                "FORMATTIME " + spec.dateOrder(), origin);
        DataReference time = timeReceiver(spec.time(), spec.timeSeparator() == null ? 6 : 8,
                "FORMATTIME TIME", origin);
        if ((spec.date() != null && date == null) || (spec.time() != null && time == null)) {
            return null;
        }
        return new Statement.CicsFormatTime(abstime, spec.dateOrder(), date,
                spec.dateSeparator(), time, spec.timeSeparator(), origin);
    }

    private static boolean isAbstimeArea(DataReference reference) {
        DataItem item = reference.item();
        return item.usage() == dev.cobolonjava.runtime.item.Usage.COMP_3
                && item.picture() != null
                && item.picture().isNumeric()
                && item.picture().digits() == 15
                && item.picture().scale() == 0;
    }

    /** 日付・時刻を書く受取域。英数字か、符号なし整数の表示形式で、書く文字数以上の長さ。 */
    private DataReference timeReceiver(String name, int written, String option, Origin origin) {
        if (name == null) {
            return null;
        }
        DataReference receiver = resolver.resolveName(name, origin);
        if (receiver == null) {
            return null;
        }
        DataCategory category = DataCategory.of(receiver);
        DataItem item = receiver.item();
        boolean unsignedDisplayInteger = category == DataCategory.NUMERIC_INTEGER
                && (item.usage() == null || item.usage() == dev.cobolonjava.runtime.item.Usage.DISPLAY)
                && item.picture() != null
                && !item.picture().signPosition().isSigned();
        if (!category.isAlphanumericLike() && !unsignedDisplayInteger) {
            throw new IllegalArgumentException(option
                    + " receiver must be alphanumeric or an unsigned DISPLAY integer");
        }
        if (receiver.constantLength().isEmpty() || receiver.constantLength().getAsInt() < written) {
            throw new IllegalArgumentException(
                    option + " receiver must be at least " + written + " bytes");
        }
        return receiver;
    }

    /** {@code DFHRESP(condition)}をCICS translatorと同じ翻訳時定数へ落とす。 */
    private Operand dfhrespOf(CobolParser.IdentifierContext context, Origin origin) {
        if (context.qualifiedDataName().dataName().size() != 1
                || context.subscripts() == null
                || context.subscripts().subscript().size() != 1
                || context.referenceModifier() != null) {
            report(origin, "DFHRESP requires exactly one unqualified condition name");
            return null;
        }
        CobolParser.SubscriptContext argument = context.subscripts().subscript(0);
        if (argument.qualifiedDataName() == null
                || argument.qualifiedDataName().dataName().size() != 1
                || argument.relativeOffset() != null) {
            report(origin, "DFHRESP requires exactly one unqualified condition name");
            return null;
        }
        String condition = argument.qualifiedDataName().dataName(0).getText();
        try {
            return new Operand.Literal(numberOf(CicsResponseCode.forCondition(condition)));
        } catch (IllegalArgumentException unsupported) {
            report(origin, unsupported.getMessage());
            return null;
        }
    }

    /**
     * {@code LENGTH OF 項目} (暫定判断 P-123)。
     *
     * <p>構文解析は {@code LENGTH OF X} を修飾名として読む。{@code LENGTH} という名前の項目が
     * 無いときだけ特殊レジスタとして扱い、長さが翻訳時に決まる項目の長さの定数にする。
     */
    /**
     * 特殊レジスタ {@code WHEN-COMPILED}。翻訳した日時を {@code MM/DD/YYhh.mm.ss} の 16 文字で
     * 持つ (Enterprise COBOL 言語解説書)。翻訳時に決まるので定数にする。同じ名前の項目が
     * 宣言されていれば、そちらを指す。{@code FUNCTION WHEN-COMPILED} (21 文字) とは別物である。
     */
    private static final String WHEN_COMPILED = java.time.ZonedDateTime.now()
            .format(java.time.format.DateTimeFormatter.ofPattern("MM/dd/yyHH.mm.ss"));

    private Operand shiftCharacter(CobolParser.IdentifierContext context) {
        if (context == null || context.subscripts() != null || context.referenceModifier() != null
                || context.qualifiedDataName().dataName().size() != 1) {
            return null;
        }
        String name = context.qualifiedDataName().dataName(0).getText().toUpperCase(Locale.ROOT);
        int value = switch (name) {
            case "SHIFT-OUT" -> 0x0E;
            case "SHIFT-IN" -> 0x0F;
            default -> -1;
        };
        return value < 0 || !layout.findAll(name).isEmpty() ? null
                : new Operand.Literal(new LiteralValue.Text(
                        String.valueOf(LiteralValue.HEX_PLACEHOLDER), new byte[] {(byte) value}));
    }

    private boolean isWhenCompiled(CobolParser.IdentifierContext context) {
        return context != null
                && context.subscripts() == null
                && context.referenceModifier() == null
                && context.qualifiedDataName().dataName().size() == 1
                && context.qualifiedDataName().dataName(0).getText()
                        .equalsIgnoreCase("WHEN-COMPILED")
                && layout.findAll("WHEN-COMPILED").isEmpty();
    }

    private boolean isLengthOf(CobolParser.IdentifierContext context) {
        // 添字は付いていてよい。表の要素の長さは何番目でも同じである
        return context != null
                && context.referenceModifier() == null
                && context.qualifiedDataName().dataName().size() >= 2
                && context.qualifiedDataName().dataName(0).getText().equalsIgnoreCase("LENGTH")
                && layout.findAll("LENGTH").isEmpty();
    }

    /**
     * {@code ADDRESS OF 項目} (設計 85 §6、暫定判断 P-150)。
     *
     * <p>構文解析は {@code ADDRESS OF X} を修飾名として読む。{@code LENGTH OF} と同じく、{@code ADDRESS} という名前の
     * 項目が無いときだけ特殊レジスタとして扱う。
     */
    private boolean isAddressOf(CobolParser.IdentifierContext context) {
        return context != null
                && context.qualifiedDataName().dataName().size() >= 2
                && context.qualifiedDataName().dataName(0).getText().equalsIgnoreCase("ADDRESS")
                && layout.findAll("ADDRESS").isEmpty();
    }

    /**
     * {@code SET ADDRESS OF 連絡節 TO (POINTER | ADDRESS OF 項目 | NULL)} と {@code SET POINTER TO ADDRESS OF 項目}
     * (設計 85 §6、暫定判断 P-150)。
     *
     * <p>POINTER には記憶域の位置に振った番号を置き、SET ADDRESS OF は連絡節の 01 をその位置の記憶域に結ぶ。
     * 番地を持つのは連絡節の 01 / 77 だけであり、作業場所の項目の番地は変えられない (規格の形)。
     */
    private Statement addressSetOf(CobolParser.SetStatementContext context, Origin origin) {
        CobolParser.IdentifierContext source = context.arithmeticOperand().identifier();
        DataReference addressOf = null;
        DataReference pointer = null;
        if (isAddressOf(source)) {
            addressOf = addressTarget(source, origin);
            if (addressOf == null) {
                return null;
            }
        } else if (source != null) {
            pointer = resolver.resolve(source);
            if (pointer == null) {
                return null;
            }
            if (!pointer.item().isPointer()) {
                report(origin, "SET ADDRESS OF requires a POINTER, ADDRESS OF, or NULL: " + describe(pointer));
                return null;
            }
        } else {
            Operand literal = operandOf(context.arithmeticOperand(), origin);
            boolean isNull = literal instanceof Operand.Literal value
                    && value.value() instanceof LiteralValue.Figure figure
                    && figure.constant() == LiteralValue.FigurativeConstant.NULL;
            if (!isNull) {
                report(origin, "SET ADDRESS OF requires a POINTER, ADDRESS OF, or NULL");
                return null;
            }
        }
        List<DataItem> records = new ArrayList<>();
        List<DataReference> pointers = new ArrayList<>();
        for (CobolParser.IdentifierContext identifier : context.identifier()) {
            if (isAddressOf(identifier)) {
                DataReference target = addressTarget(identifier, origin);
                if (target == null) {
                    return null;
                }
                DataItem item = target.item();
                if (item.record() != item || item.section() != DataSection.LINKAGE) {
                    report(origin, "SET ADDRESS OF requires a level 01 or 77 LINKAGE SECTION item: "
                            + describe(target));
                    return null;
                }
                records.add(item);
            } else {
                DataReference target = resolver.resolve(identifier);
                if (target == null) {
                    return null;
                }
                if (!target.item().isPointer() || addressOf == null) {
                    report(origin, "SET TO ADDRESS OF requires a POINTER receiver: " + describe(target));
                    return null;
                }
                pointers.add(target);
            }
        }
        if (!records.isEmpty() && !pointers.isEmpty()) {
            report(origin, "SET cannot mix ADDRESS OF receivers and POINTER receivers");
            return null;
        }
        return records.isEmpty()
                ? new Statement.SetPointer(List.copyOf(pointers), addressOf, origin)
                : new Statement.SetAddress(List.copyOf(records), pointer, addressOf, origin);
    }

    private DataReference addressTarget(CobolParser.IdentifierContext context, Origin origin) {
        return resolver.resolveSpecialRegister(context);
    }

    private DataReference lengthOfReference(CobolParser.IdentifierContext context, Origin origin) {
        return resolver.resolveLengthOf(context, origin);
    }

    private Operand lengthOfOperand(CobolParser.IdentifierContext context, Origin origin) {
        DataReference reference = lengthOfReference(context, origin);
        if (reference == null) {
            return null;
        }
        if (reference.item().isDynamic()) {
            return new Operand.Function(Intrinsic.BYTE_LENGTH,
                    List.of(new Expression.Value(new Operand.Reference(reference))),
                    Intrinsic.Result.INTEGER, origin);
        }
        if (reference.constantLength().isEmpty()) {
            report(origin, "LENGTH OF requires an item with a fixed length: " + reference.item().name());
            return null;
        }
        if (context.subscripts() == null && hasDependingTable(reference.item())) {
            // OCCURS DEPENDING ON の表を含む項目の長さは、いま何個あるかで決まる。
            // 翻訳時の長さ (いちばん大きい形) を定数で返してはならない。FUNCTION LENGTH と
            // 同じ道で、実行時に数える
            return new Operand.Function(Intrinsic.LENGTH,
                    List.of(new Expression.Value(new Operand.Reference(reference))),
                    Intrinsic.Result.INTEGER, origin);
        }
        // LENGTH OF は PIC 9(9) の整数である。DISPLAY や英数字への転記では 9 桁になる
        int length = reference.constantLength().getAsInt();
        return new Operand.Literal(new LiteralValue.Number(
                ((LiteralValue.Number) numberOf(length)).value(), String.format("%09d", length)));
    }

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

    /** {@code DFHVALUE(cvda)} を CICS translator と同じ翻訳時定数へ落とす (暫定判断 P-130)。 */
    private Operand dfhvalueOf(CobolParser.IdentifierContext context, Origin origin) {
        if (context.qualifiedDataName().dataName().size() != 1
                || context.subscripts().subscript().size() != 1
                || context.referenceModifier() != null
                || context.subscripts().subscript(0).qualifiedDataName() == null
                || context.subscripts().subscript(0).qualifiedDataName().dataName().size() != 1
                || context.subscripts().subscript(0).relativeOffset() != null) {
            report(origin, "DFHVALUE requires exactly one unqualified CVDA name");
            return null;
        }
        String name = context.subscripts().subscript(0).qualifiedDataName().dataName(0).getText();
        try {
            return new Operand.Literal(numberOf(dev.cobolonjava.cics.CicsCvda.forName(name)));
        } catch (IllegalArgumentException unsupported) {
            report(origin, unsupported.getMessage());
            return null;
        }
    }

    private boolean isDfhvalue(CobolParser.IdentifierContext context) {
        return context != null
                && context.subscripts() != null
                && layout.findAll("DFHVALUE").isEmpty()
                && context.qualifiedDataName().dataName(0).getText().equalsIgnoreCase("DFHVALUE");
    }

    private boolean isDfhresp(CobolParser.IdentifierContext context) {
        return context != null
                && context.subscripts() != null
                && layout.findAll("DFHRESP").isEmpty()
                && context.qualifiedDataName().dataName(0).getText()
                        .equalsIgnoreCase("DFHRESP");
    }

    /** {@code GIVING} がない形で受取項目になる被演算子。 */
    private List<Statement.Arithmetic.Target> targetsOf(
            List<CobolParser.RoundedOperandContext> contexts, Origin origin) {
        List<Statement.Arithmetic.Target> targets = new ArrayList<>();
        for (CobolParser.RoundedOperandContext context : contexts) {
            if (context.arithmeticOperand().identifier() == null) {
                report(origin, "a literal cannot receive the result of an arithmetic statement");
                targets.add(null);
                continue;
            }
            DataReference reference = resolver.resolve(context.arithmeticOperand().identifier());
            targets.add(reference == null ? null
                    : new Statement.Arithmetic.Target(reference, context.ROUNDED() != null));
        }
        return targets;
    }

    private List<Statement.Arithmetic.Target> targetsOf(
            List<CobolParser.RoundedTargetContext> contexts) {
        List<Statement.Arithmetic.Target> targets = new ArrayList<>();
        for (CobolParser.RoundedTargetContext context : contexts) {
            DataReference reference = resolver.resolve(context.identifier());
            targets.add(reference == null ? null
                    : new Statement.Arithmetic.Target(reference, context.ROUNDED() != null));
        }
        return targets;
    }

    private Statement moveOf(CobolParser.MoveStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        if (context.CORRESPONDING() != null || context.CORR() != null) {
            return correspondingMoveOf(context, origin);
        }
        Operand source = operandOf(context.moveSource(), origin);
        List<Statement.Move.Target> targets = new ArrayList<>();
        for (CobolParser.IdentifierContext target : context.identifier()) {
            DataReference reference = resolver.resolve(target);
            if (reference == null || source == null) {
                continue;
            }
            Statement.Move.Target checked = checkMove(source, reference, origin);
            if (checked != null) {
                targets.add(checked);
            }
        }
        if (source == null || targets.size() != context.identifier().size()) {
            // 解決できなかった参照と書けない組み合わせは報告済みである。文は組み立てない
            return null;
        }
        return new Statement.Move(source, targets, false, origin);
    }

    /**
     * {@code MOVE CORRESPONDING} を、名前の合う組の数だけの {@code MOVE} へ展開する。
     *
     * <p>展開をここで済ませておけば、コード生成は普通の {@code MOVE} を出すだけでよい。
     * 分類の組み合わせの検査も 1 組ずつ同じ経路を通る。
     */
    private Statement correspondingMoveOf(CobolParser.MoveStatementContext context,
                                          Origin origin) {
        DataReference source = correspondingOperand(context.moveSource(), origin);
        if (source == null) {
            return null;
        }
        List<Statement> moves = new ArrayList<>();
        for (CobolParser.IdentifierContext identifier : context.identifier()) {
            DataReference target = resolver.resolve(identifier);
            if (target == null) {
                return null;
            }
            if (!checkCorrespondingOperand(target, origin)) {
                return null;
            }
            List<Statement> expanded = correspondingMoves(source, target, origin);
            if (expanded == null) {
                return null;
            }
            moves.addAll(expanded);
        }
        return new Statement.Sequence(moves, origin);
    }

    /** 送出側は集団項目でなければならない。定数は書けない。 */
    private DataReference correspondingOperand(CobolParser.MoveSourceContext context,
                                               Origin origin) {
        if (context.identifier() == null) {
            report(origin, "MOVE CORRESPONDING requires a group item, not a literal");
            return null;
        }
        DataReference reference = resolver.resolve(context.identifier());
        if (reference == null) {
            return null;
        }
        return checkCorrespondingOperand(reference, origin) ? reference : null;
    }

    private boolean checkCorrespondingOperand(DataReference reference, Origin origin) {
        if (reference.item().isElementary()) {
            report(origin, "MOVE CORRESPONDING requires a group item: " + describe(reference));
            return false;
        }
        if (reference.refMod() != null) {
            report(origin, "MOVE CORRESPONDING cannot take a reference modification: "
                    + describe(reference));
            return false;
        }
        return true;
    }

    /**
     * 対応する組ごとの {@code MOVE}。
     *
     * <p>添字は<b>集団項目に書かれたものをそのまま引き継ぐ</b>。対応付けの対象から
     * {@code OCCURS} の項目を外してあるので、組になった項目の表の連なりは
     * 集団項目のものと同じである。
     */
    private List<Statement> correspondingMoves(DataReference source, DataReference target,
                                               Origin origin) {
        List<Correspondence.Pair> pairs =
                Correspondence.of(source.item(), target.item());
        if (pairs.isEmpty()) {
            // 組が 1 つも無いのは<b>書き間違いとは限らない</b>。名前が同じでも修飾が
            // 違えば対応しないので、そう書いて「何も移らないこと」を確かめる原文が
            // ある。CCVS85 の NC209A がまさにそれで、原文に
            // 「NOTE NO MOVES SHOULD TAKE PLACE.」と書いてある。
            // 断らずに<b>告げて通す</b> — 何も出さないのが正しい訳である
            warn(origin, "MOVE CORRESPONDING found no corresponding items between "
                    + describe(source) + " and " + describe(target) + "; nothing is moved");
            return List.of();
        }
        List<Statement> moves = new ArrayList<>();
        for (Correspondence.Pair pair : pairs) {
            DataReference from =
                    new DataReference(pair.source(), source.subscripts(), null, origin);
            DataReference to =
                    new DataReference(pair.target(), target.subscripts(), null, origin);
            Operand operand = new Operand.Reference(from);
            Statement.Move.Target checked = checkMove(operand, to, origin);
            if (checked == null) {
                return null;
            }
            moves.add(new Statement.Move(operand, List.of(checked), false, origin));
        }
        return moves;
    }

    /** 分類の組み合わせを検査し、転記の種類を決める。 */
    private Statement.Move.Target checkMove(Operand source, DataReference target, Origin origin) {
        return checkMove(source, target, origin, false);
    }

    /**
     * 分類の組み合わせを検査し、転記の種類を決める。
     *
     * @param allowIndex 受取側が指標名でもよいか。{@code SET 指標名 TO n} だけが許す
     */
    private Statement.Move.Target checkMove(Operand source, DataReference target, Origin origin,
                                            boolean allowIndex) {
        if (target.item().isIndex() && !allowIndex) {
            // 指標名はデータ項目ではない。書き込めるのは SET だけである
            report(origin, "an index name cannot receive a MOVE: " + describe(target));
            return null;
        }
        if (!allowIndex && (target.item().isPointer()
                || (source instanceof Operand.Reference sent && sent.reference().item().isPointer()))) {
            // 基本項目の POINTER は転記の送り側にも受取側にもならない。SET だけが扱う
            report(origin, "a POINTER item cannot be used in a MOVE: " + describe(target));
            return null;
        }
        DataCategory receiver = DataCategory.of(target);
        DataCategory sender = categoryOf(source, receiver);
        boolean unicodeToUtf8 = target.item().isUtf8()
                && (sender == DataCategory.NATIONAL || sender == DataCategory.DBCS);
        if (!unicodeToUtf8 && !MoveRules.isAllowed(sender, receiver)) {
            report(origin, "MOVE to " + describe(target) + " is not allowed: "
                    + MoveRules.reason(sender, receiver));
            return null;
        }
        return new Statement.Move.Target(target, MoveRules.kindOf(sender, receiver));
    }

    /** 送出側の分類。図形定数 {@code ZERO} は受取側に合わせて数値にも文字にもなる。 */
    private static DataCategory categoryOf(Operand source, DataCategory receiver) {
        if (source instanceof Operand.Reference reference) {
            return DataCategory.of(reference.reference());
        }
        if (source instanceof Operand.Function function) {
            // 関数の値は「数値」か「英数字」のどちらかである。編集はしない
            return switch (function.returns()) {
                case INTEGER -> DataCategory.NUMERIC_INTEGER;
                case NUMERIC -> DataCategory.NUMERIC_NONINTEGER;
                case SAME_LENGTH, ONE_CHARACTER, TIMESTAMP, UUID_TEXT, WIDEST, FROM_NATIONAL ->
                        DataCategory.ALPHANUMERIC;
                case NATIONAL -> DataCategory.NATIONAL;
            };
        }
        boolean numericReceiver = receiver.isNumeric() || receiver == DataCategory.NUMERIC_EDITED;
        return DataCategory.of(((Operand.Literal) source).value(), numericReceiver);
    }

    private static String describe(DataReference reference) {
        return reference.item().name() == null ? "FILLER" : reference.item().name();
    }

    private Operand operandOf(CobolParser.MoveSourceContext context, Origin origin) {
        if (context.functionCall() != null) {
            return functionOf(context.functionCall());
        }
        if (context.literal() != null) {
            try {
                return new Operand.Literal(LiteralValue.of(context.literal()));
            } catch (RuntimeException e) {
                report(origin, LiteralValue.invalidLiteral(context.literal().getText(), e));
                return null;
            }
        }
        if (isDfhresp(context.identifier())) {
            return dfhrespOf(context.identifier(), origin);
        }
        if (isDfhvalue(context.identifier())) {
            return dfhvalueOf(context.identifier(), origin);
        }
        if (isLengthOf(context.identifier())) {
            return lengthOfOperand(context.identifier(), origin);
        }
        if (isWhenCompiled(context.identifier())) {
            return new Operand.Literal(new LiteralValue.Text(WHEN_COMPILED));
        }
        Operand shift = shiftCharacter(context.identifier());
        if (shift != null) return shift;
        DataReference reference = resolver.resolve(context.identifier());
        return reference == null ? null : new Operand.Reference(reference);
    }

    // ---- 入出力文 ----

    /**
     * {@code OPEN} を組み立てる (要件 FR-102)。
     *
     * <p>1 つの文で開き方の違うファイルを並べられる。{@code OPEN INPUT A OUTPUT B} は
     * 2 つの独立した開き方であり、まとめて 1 つの状態にはならない。
     */
    /**
     * {@code STOP} を組み立てる (要件 FR-062)。
     *
     * <p>{@code STOP} と定数を書く形は規格の廃要素である。書いた文字を操作員へ見せて
     * <b>返事があるまで待つ</b>と決められているが、返事をする相手のいない実行では
     * 待ちようがない。見せて先へ進む (暫定判断 P-073)。<b>止まらない</b>ので、
     * {@code STOP RUN} とは別の文である。
     */
    private Statement stopOf(CobolParser.StopStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        if (context.literal() == null) {
            return new Statement.Stop(context.RUN() != null, origin);
        }
        try {
            return new Statement.Display(
                    List.of(new Operand.Literal(LiteralValue.of(context.literal()))),
                    true, null, origin);
        } catch (RuntimeException e) {
            report(origin, LiteralValue.invalidLiteral(context.literal().getText(), e));
            return null;
        }
    }

    private Statement openOf(CobolParser.OpenStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        List<Statement.Open.Opened> opened = new ArrayList<>();
        for (CobolParser.OpenPhraseContext phrase : context.openPhrase()) {
            OpenMode mode = modeOf(phrase);
            for (CobolParser.OpenFileContext one : phrase.openFile()) {
                FileDescription file = dataFileOf(one.IDENTIFIER().getText(), "OPEN", origin);
                if (file == null) {
                    return null;
                }
                if (one.REVERSED() != null && mode != OpenMode.INPUT) {
                    report(ReferenceResolver.originOf(one),
                            "REVERSED may be written only with OPEN INPUT");
                    continue;
                }
                // REVERSED は逆から読む。読めるのは磁気テープだけで、ほかの媒体では
                // 実行時に 37 になる (以前は翻訳で断っていた)
                opened.add(new Statement.Open.Opened(file, mode, one.REWIND() != null,
                        fileDebugEntry(file, false, origin), one.REVERSED() != null));
            }
        }
        return new Statement.Open(opened, origin);
    }

    private static OpenMode modeOf(CobolParser.OpenPhraseContext phrase) {
        if (phrase.INPUT() != null) {
            return OpenMode.INPUT;
        }
        if (phrase.OUTPUT() != null) {
            return OpenMode.OUTPUT;
        }
        return phrase.I_O() != null ? OpenMode.IO : OpenMode.EXTEND;
    }

    private Statement closeOf(CobolParser.CloseStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        List<Statement.Close.Closed> closed = new ArrayList<>();
        for (CobolParser.CloseFileContext one : context.closeFile()) {
            FileDescription file = dataFileOf(one.IDENTIFIER().getText(), "CLOSE", origin);
            if (file == null) {
                return null;
            }
            CobolParser.CloseOptionContext option = one.closeOption();
            closed.add(new Statement.Close.Closed(file,
                    option != null && option.LOCK() != null,
                    volumeOf(option),
                    fileDebugEntry(file, false, origin)));
        }
        return new Statement.Close(closed, origin);
    }

    /**
     * {@code CLOSE} に書かれた巻の扱いを読む (要件 FR-102)。
     *
     * <p>{@code REEL} / {@code UNIT} は<b>閉じない</b>。次の巻へ移るだけなので、
     * ファイルは開いたままである。{@code NO REWIND} は閉じるが巻き戻さない。
     */
    private Statement.Close.Volume volumeOf(CobolParser.CloseOptionContext option) {
        if (option == null) {
            return Statement.Close.Volume.NONE;
        }
        if (option.REEL() != null || option.UNIT() != null) {
            return Statement.Close.Volume.REEL;
        }
        return option.REWIND() != null
                ? Statement.Close.Volume.NO_REWIND
                : Statement.Close.Volume.NONE;
    }

    /**
     * {@code READ} を組み立てる (要件 FR-102, FR-103)。
     *
     * <p>{@code INTO} はレコード領域からの転記に展開する。読み込みそのものは領域までで、
     * そこから先は普通の {@code MOVE} と変わらない。
     */
    private Statement readOf(CobolParser.ReadStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        FileDescription file = dataFileOf(context.IDENTIFIER().getText(), "READ", origin);
        if (file == null) {
            return null;
        }
        Statement.Move into = null;
        if (context.into != null) {
            into = areaMove(file, context.into, origin);
            if (into == null) {
                return null;
            }
        }
        boolean next = context.NEXT() != null;
        if (next && file.access() == FileDescription.Access.RANDOM) {
            // 乱アクセスに「次」は無い。読む相手は鍵が決めている
            report(origin, "READ ... NEXT cannot be used with ACCESS MODE IS RANDOM: "
                    + file.name());
            return null;
        }
        // 順アクセスでも NEXT と書いてよい。<b>書いても意味は変わらない</b> —
        // 順アクセスの READ はもともと次のレコードを読む。動的アクセスでだけ、
        // 鍵で読むのか順に読むのかを分ける印になる
        List<Statement> atEnd = context.atEndPhrase() == null
                ? List.of()
                : bodyOf(context.atEndPhrase().branchBody());
        List<Statement> notAtEnd = context.notAtEndPhrase() == null
                ? List.of()
                : listOf(context.notAtEndPhrase().statement());
        int keyIndex = 0;
        if (context.key != null) {
            if (file.organization() != Organization.INDEXED) {
                report(origin, "READ ... KEY requires ORGANIZATION IS INDEXED: " + file.name());
                return null;
            }
            keyIndex = keyIndexOf(file, context.key, origin);
            if (keyIndex < 0) {
                return null;
            }
        }
        Statement.KeyCheck keyCheck = keyCheckOf(context.invalidKeyPhrase(),
                context.notInvalidKeyPhrase(), file, readsByKey(file, next), origin);
        if (keyCheck == null && context.invalidKeyPhrase() != null) {
            return null;
        }
        // listOf は組み立てられなかった文を落とす。誤りは診断として残っている
        return new Statement.Read(file, next, keyIndex, into, atEnd, notAtEnd, keyCheck,
                fileDebugEntry(file, true, origin), origin);
    }

    /**
     * 書かれた項目が、そのファイルの何番目の鍵か (要件 FR-100)。
     *
     * <p>{@code 0} が主鍵、{@code 1} 以降が {@code ALTERNATE RECORD KEY} の書かれた順である。
     *
     * @return 鍵でなければ {@code -1}
     */
    private int keyIndexOf(FileDescription file, CobolParser.IdentifierContext context,
                           Origin origin) {
        DataReference reference = resolver.resolve(context);
        if (reference == null) {
            return -1;
        }
        List<FileDescription.RecordKey> keys = file.keys();
        for (int i = 0; i < keys.size(); i++) {
            if (matchesKey(keys.get(i), reference)) {
                return i;
            }
        }
        report(origin, "not a RECORD KEY or ALTERNATE RECORD KEY of " + file.name() + ": "
                + reference.item().name());
        return -1;
    }

    /**
     * 書かれた項目が鍵を指しているか (要件 FR-101)。
     *
     * <p>鍵そのものでなくてもよい。<b>同じ位置から始まって、鍵より短ければ</b>それは
     * 総称鍵であり、「先頭 n 文字が一致するレコード」を指す。規格がそう決めている。
     * 検査スイートは鍵の前半だけを別名で切り出して {@code START} に書く。
     */
    private static boolean matchesKey(FileDescription.RecordKey key, DataReference written) {
        if (key.reference().item() == written.item()) {
            return true;
        }
        java.util.OptionalInt offset = written.absoluteOffset();
        java.util.OptionalInt length = written.constantLength();
        if (offset.isEmpty() || length.isEmpty()) {
            return false;
        }
        java.util.OptionalInt keyOffset = key.reference().absoluteOffset();
        return keyOffset.isPresent() && keyOffset.getAsInt() == offset.getAsInt()
                && length.getAsInt() <= key.length();
    }

    /** その {@code READ} が鍵で引く形かどうか。動的アクセスでは {@code NEXT} の有無で決まる。 */
    private static boolean readsByKey(FileDescription file, boolean next) {
        return switch (file.access()) {
            case SEQUENTIAL -> false;
            case RANDOM -> true;
            case DYNAMIC -> !next;
        };
    }

    /**
     * {@code WRITE} を組み立てる (要件 FR-102)。
     *
     * <p>書くのに指定するのは<b>レコード名</b>である。どのファイルへ書くのかは、
     * そのレコードがどの {@code FD} の下にあるかで決まる。
     */
    private Statement writeOf(CobolParser.WriteStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        DataItem record = recordOf(context.IDENTIFIER(0).getText(), "WRITE", origin);
        if (record == null) {
            return null;
        }
        traceRecord(record, origin);
        Statement.Move from = null;
        if (context.identifier() != null) {
            from = recordMove(record, context.identifier(), origin);
            if (from == null) {
                return null;
            }
        } else if (context.literal() != null) {
            Operand literal;
            try {
                literal = new Operand.Literal(LiteralValue.of(context.literal()));
            } catch (RuntimeException e) {
                report(origin, LiteralValue.invalidLiteral(context.literal().getText(), e));
                return null;
            }
            DataReference into = new DataReference(record, List.of(), null, origin);
            Statement.Move.Target checked = checkMove(literal, into, origin);
            if (checked == null) {
                return null;
            }
            from = new Statement.Move(literal, List.of(checked), false, origin);
        }
        FileDescription file = files.get(record.fileName());
        if (file.sort()) {
            report(origin, "WRITE cannot be used on a sort-merge file (SD); use RELEASE: "
                    + file.name());
            return null;
        }
        Statement.KeyCheck keyCheck = keyCheckOf(context.invalidKeyPhrase(),
                context.notInvalidKeyPhrase(), file, file.isKeyed(), origin);
        if (keyCheck == null && context.invalidKeyPhrase() != null) {
            return null;
        }
        Statement.Advancing advancing = advancingOf(context.advancingPhrase(), origin);
        if (context.advancingPhrase() != null && advancing == null) {
            return null;
        }
        Statement.PageCheck pageCheck = null;
        if (context.atEndOfPagePhrase() != null || context.notAtEndOfPagePhrase() != null) {
            if (file.linage() == null) {
                // 頁の終わりを決めるのは LINAGE である。書いていなければ、
                // 分岐がいつ通るのかを誰も決めていない
                report(origin, "AT END-OF-PAGE needs a LINAGE clause on " + file.name());
                return null;
            }
            pageCheck = new Statement.PageCheck(
                    bodyOf(context.atEndOfPagePhrase() == null
                            ? null : context.atEndOfPagePhrase().branchBody()),
                    bodyOf(context.notAtEndOfPagePhrase() == null
                            ? null : context.notAtEndOfPagePhrase().branchBody()));
        }
        // WRITE はレコード名を書く。<b>ファイル名を書いたことにはならない</b>ので、
        // ファイル名の見張りは動かない (DB202A の WRITE-TEST-3 は 0 度である)
        return new Statement.Write(file, record, from, keyCheck, advancing, pageCheck,
                List.of(), origin);
    }

    /**
     * {@code ADVANCING 呼び名} の送り (P-076)。{@code C01} は通路 1 で、印字装置の慣わしでは
     * 頁の先頭である。{@code CSP} は行を送らない (重ね印字)。通路 2〜12 がどの行に当たるかは
     * 装置の紙送りの設定 (FCB) で決まり、この処理系はそれを持たない。以前はどの呼び名も
     * 頁の先頭へ送っていたので、黙って違う行へ送らないよう断る。
     */
    private Statement.Advancing channelOf(SpecialNames.FunctionName function, String name,
                                          boolean before, Origin origin) {
        if (function == SpecialNames.FunctionName.C01) {
            return new Statement.Advancing(null, null, true, before);
        }
        if (function == SpecialNames.FunctionName.CSP) {
            return new Statement.Advancing(0, null, false, before);
        }
        if (function.isCarriageControl()) {
            report(origin, "ADVANCING " + name + " (channel " + function.name().substring(1)
                    + ") is not supported yet: the lines of channels 2 to 12 depend on the"
                    + " printer's forms control (P-076)");
            return null;
        }
        report(origin, name + " is not a carriage-control name; ADVANCING needs C01 to C12"
                + " or CSP");
        return null;
    }

    /**
     * {@code WRITE} の行送りを読む (要件 FR-102)。
     *
     * <p>{@code AFTER} は送ってから書き、{@code BEFORE} は書いてから送る。送る量は
     * 書かれた数か、実行時に決まるデータ項目である。
     *
     * @return 書かれていなければ {@code null}。読めなければ診断を残して {@code null}
     */
    private Statement.Advancing advancingOf(CobolParser.AdvancingPhraseContext context,
                                            Origin origin) {
        if (context == null) {
            return null;
        }
        boolean before = context.BEFORE() != null;
        if (context.PAGE() != null) {
            return new Statement.Advancing(null, null, true, before);
        }
        CobolParser.AdvancingLinesContext lines = context.advancingLines();
        if (lines.identifier() != null) {
            String name = lines.identifier().qualifiedDataName().dataName(0).getText();
            SpecialNames.FunctionName function = specialNames.mnemonic(name);
            if (function != null) {
                return channelOf(function, name, before, origin);
            }
            DataReference count = resolver.resolve(lines.identifier());
            return count == null ? null : new Statement.Advancing(null, count, false, before);
        }
        if (lines.NUMBER() == null) {
            // ZERO と綴られていれば 0 行である
            return new Statement.Advancing(0, null, false, before);
        }
        String written = lines.NUMBER().getText();
        try {
            return new Statement.Advancing(Integer.parseInt(written), null, false, before);
        } catch (NumberFormatException e) {
            report(origin, "ADVANCING requires an integer number of lines: " + written);
            return null;
        }
    }

    /**
     * {@code REWRITE} を組み立てる (要件 FR-102)。
     *
     * <p>書き換える相手は文に書かれていない。直前に読んだレコードであり、それを覚えているのは
     * 開いているファイルのほうである。したがってここで作るのは {@code WRITE} と同じ形になる。
     */
    private Statement rewriteOf(CobolParser.RewriteStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        DataItem record = recordOf(context.IDENTIFIER().getText(), "REWRITE", origin);
        if (record == null) {
            return null;
        }
        traceRecord(record, origin);
        Statement.Move from = null;
        if (context.identifier() != null) {
            from = recordMove(record, context.identifier(), origin);
            if (from == null) {
                return null;
            }
        }
        FileDescription file = files.get(record.fileName());
        if (file.sort()) {
            report(origin, "REWRITE cannot be used on a sort-merge file (SD): " + file.name());
            return null;
        }
        Statement.KeyCheck keyCheck = keyCheckOf(context.invalidKeyPhrase(),
                context.notInvalidKeyPhrase(), file, file.isKeyed(), origin);
        if (keyCheck == null && context.invalidKeyPhrase() != null) {
            return null;
        }
        // REWRITE も書くのはレコード名である
        return new Statement.Rewrite(file, record, from, keyCheck, List.of(), origin);
    }

    /**
     * {@code DELETE} を組み立てる (要件 FR-101, FR-102)。
     *
     * <p>消せるのは鍵で引く編成だけである。順編成には「そのレコードだけを消す」場所がない。
     */
    private Statement deleteOf(CobolParser.DeleteStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        FileDescription file = dataFileOf(context.IDENTIFIER().getText(), "DELETE", origin);
        if (file == null) {
            return null;
        }
        if (!file.isKeyed()) {
            report(origin, "DELETE requires a RELATIVE or INDEXED file: " + file.name());
            return null;
        }
        Statement.KeyCheck keyCheck = keyCheckOf(context.invalidKeyPhrase(),
                context.notInvalidKeyPhrase(), file, true, origin);
        if (keyCheck == null && context.invalidKeyPhrase() != null) {
            return null;
        }
        return new Statement.Delete(file, keyCheck, fileDebugEntry(file, false, origin), origin);
    }

    /**
     * {@code START} を組み立てる (要件 FR-101)。
     *
     * <p>鍵を省略すれば、そのファイルの鍵そのものと等しいレコードを探す。
     */
    private Statement startOf(CobolParser.StartStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        FileDescription file = dataFileOf(context.IDENTIFIER().getText(), "START", origin);
        if (file == null) {
            return null;
        }
        if (!file.isKeyed()) {
            report(origin, "START requires a RELATIVE or INDEXED file: " + file.name());
            return null;
        }
        int keyIndex = 0;
        DataReference key = file.organization() == Organization.INDEXED
                ? file.keys().get(0).reference()
                : file.relativeKey();
        if (context.identifier() != null) {
            if (file.organization() == Organization.INDEXED) {
                keyIndex = keyIndexOf(file, context.identifier(), origin);
                if (keyIndex < 0) {
                    return null;
                }
                // 書かれた項目をそのまま渡す。鍵より短ければ総称鍵になる
                key = resolver.resolve(context.identifier());
            } else {
                key = resolver.resolve(context.identifier());
            }
        }
        if (key == null) {
            report(origin, "START needs a key; declare RELATIVE KEY or name one: " + file.name());
            return null;
        }
        KeyRelation relation = KeyRelation.EQUAL;
        if (context.relationalOperator() != null) {
            relation = relationOf(comparisonOf(context.relationalOperator()), origin);
            if (relation == null) {
                return null;
            }
        }
        Statement.KeyCheck keyCheck = keyCheckOf(context.invalidKeyPhrase(),
                context.notInvalidKeyPhrase(), file, true, origin);
        if (keyCheck == null && context.invalidKeyPhrase() != null) {
            return null;
        }
        return new Statement.Start(file, keyIndex, key, relation, keyCheck,
                fileDebugEntry(file, false, origin), origin);
    }

    /** {@code KEY IS} の関係。等しくないものは探せない。範囲の端が決まらないからである。 */
    private KeyRelation relationOf(Condition.Comparison comparison, Origin origin) {
        if (comparison == null) {
            report(origin, "START does not understand this KEY relation");
            return null;
        }
        return switch (comparison) {
            case EQUAL -> KeyRelation.EQUAL;
            case GREATER -> KeyRelation.GREATER;
            case GREATER_OR_EQUAL -> KeyRelation.NOT_LESS;
            case LESS -> KeyRelation.LESS;
            case LESS_OR_EQUAL -> KeyRelation.NOT_GREATER;
            case NOT_EQUAL -> {
                report(origin, "START KEY IS NOT EQUAL does not name a position");
                yield null;
            }
        };
    }

    /**
     * {@code INVALID KEY} と {@code NOT INVALID KEY} (要件 FR-103)。
     *
     * @param keyed その文が鍵で引く形かどうか。そうでなければ書けない
     */
    private Statement.KeyCheck keyCheckOf(CobolParser.InvalidKeyPhraseContext onInvalid,
                                          CobolParser.NotInvalidKeyPhraseContext otherwise,
                                          FileDescription file, boolean keyed, Origin origin) {
        if (onInvalid == null && otherwise == null) {
            return null;
        }
        if (!keyed) {
            // 鍵で引かない文に INVALID KEY を書いても、通ることがない
            report(origin, "INVALID KEY is not allowed here; " + file.name()
                    + " is not accessed by a key");
            return null;
        }
        return new Statement.KeyCheck(
                onInvalid == null ? List.of() : listOf(onInvalid.statement()),
                otherwise == null ? List.of() : listOf(otherwise.statement()));
    }

    /** レコード名から、その {@code FD} 配下のレコード記述を引く。 */
    private DataItem recordOf(String text, String verb, Origin origin) {
        String name = text.toUpperCase(Locale.ROOT);
        for (FileDescription candidate : files.values()) {
            for (DataItem one : candidate.records()) {
                if (name.equals(one.name())) {
                    return one;
                }
            }
        }
        report(origin, verb + " names an item that is not a record of any FD: " + name);
        return null;
    }

    /** {@code READ ... INTO} の転記。送り出すのはレコード領域そのものである。 */
    private Statement.Move areaMove(FileDescription file, CobolParser.IdentifierContext target,
                                    Origin origin) {
        DataReference source = new DataReference(file.area(), List.of(), null, origin);
        DataReference into = resolver.resolve(target);
        if (into == null) {
            return null;
        }
        Statement.Move.Target checked =
                checkMove(new Operand.Reference(source), into, origin);
        return checked == null
                ? null
                : new Statement.Move(new Operand.Reference(source), List.of(checked), false, origin);
    }

    /** {@code WRITE ... FROM} の転記。受け取るのはレコード記述そのものである。 */
    private Statement.Move recordMove(DataItem record, CobolParser.IdentifierContext source,
                                      Origin origin) {
        DataReference from = resolver.resolve(source);
        if (from == null) {
            return null;
        }
        DataReference into = new DataReference(record, List.of(), null, origin);
        Statement.Move.Target checked = checkMove(new Operand.Reference(from), into, origin);
        return checked == null
                ? null
                : new Statement.Move(new Operand.Reference(from), List.of(checked), false, origin);
    }

    // ---- 整列と合併 ----

    /** {@code SORT} を組み立てる (要件 FR-120)。 */
    private Statement sortOf(CobolParser.SortStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        FileDescription work = sortWorkOf(context.IDENTIFIER().getText(), origin);
        if (work == null) {
            return null;
        }
        List<Statement.Sort.SortKeySpec> keys = keysOf(context.sortKeyClause(), work, origin);
        if (keys == null) {
            return null;
        }
        List<FileDescription> using = List.of();
        Statement.Sort.Procedure input = null;
        if (context.sortInput().sortUsing() != null) {
            using = inputFilesOf(context.sortInput().sortUsing(), origin);
            if (using == null) {
                return null;
            }
        } else {
            input = procedureOf(context.sortInput().paragraphName());
        }
        byte[] sequence = sequenceOf(context.sortSequence(), origin);
        if (context.sortSequence() != null && sequence == null) {
            return null;
        }
        return sorted(work, keys, using, input, context.sortOutput(), false, sequence, origin);
    }

    /** {@code MERGE} を組み立てる (要件 FR-121)。入口はファイルに限られる。 */
    private Statement mergeOf(CobolParser.MergeStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        FileDescription work = sortWorkOf(context.IDENTIFIER().getText(), origin);
        if (work == null) {
            return null;
        }
        List<Statement.Sort.SortKeySpec> keys = keysOf(context.sortKeyClause(), work, origin);
        List<FileDescription> using = inputFilesOf(context.sortUsing(), origin);
        if (keys == null || using == null) {
            return null;
        }
        if (using.size() < 2) {
            // 合併するものが 1 つなら、合併ではなく整列である
            report(origin, "MERGE needs at least two USING files");
            return null;
        }
        byte[] sequence = sequenceOf(context.sortSequence(), origin);
        if (context.sortSequence() != null && sequence == null) {
            return null;
        }
        return sorted(work, keys, using, null, context.sortOutput(), true, sequence, origin);
    }

    /**
     * {@code SORT ... SEQUENCE} が指す照合順序 (要件 FR-054, FR-120)。
     *
     * <p>書かれていなければ、<b>プログラムの照合順序</b>に従う。文が指定したものが
     * あれば、そちらが勝つ。規格がそう決めている。
     *
     * @return 既定の並びでよければ {@code null}
     */
    private byte[] sequenceOf(CobolParser.SortSequenceContext context, Origin origin) {
        if (context == null) {
            return specialNames.collatingSequence();
        }
        String name = context.IDENTIFIER().getText();
        byte[] table = specialNames.alphabet(name);
        if (table == null) {
            report(origin, "undefined alphabet-name: " + name.toUpperCase(Locale.ROOT));
            return null;
        }
        // コードページの並びと同じなら、表を持ち回る意味はない
        return Alphabet.isNative(table) ? null : table;
    }

    private Statement sorted(FileDescription work, List<Statement.Sort.SortKeySpec> keys,
                             List<FileDescription> using, Statement.Sort.Procedure input,
                             CobolParser.SortOutputContext output, boolean merge,
                             byte[] sequence, Origin origin) {
        List<FileDescription> giving = List.of();
        Statement.Sort.Procedure procedure = null;
        if (output.GIVING() != null) {
            giving = outputFilesOf(output, origin);
            if (giving == null) {
                return null;
            }
        } else {
            procedure = procedureOf(output.paragraphName());
        }
        return new Statement.Sort(work, keys, using, input, giving, procedure, merge,
                sequence, origin);
    }

    /**
     * 鍵の並び (要件 FR-120)。
     *
     * <p>鍵は<b>整列作業ファイルのレコードの中</b>になければならない。ほかの場所にある項目を
     * 鍵と言われても、並べ替える相手のどこを見ればよいのか決まらない。
     */
    private List<Statement.Sort.SortKeySpec> keysOf(
            List<CobolParser.SortKeyClauseContext> clauses, FileDescription work, Origin origin) {
        List<Statement.Sort.SortKeySpec> keys = new ArrayList<>();
        for (CobolParser.SortKeyClauseContext clause : clauses) {
            boolean ascending = clause.DESCENDING() == null;
            for (CobolParser.IdentifierContext name : clause.identifier()) {
                DataReference key = resolver.resolve(name);
                if (key == null) {
                    return null;
                }
                if (!work.records().contains(key.item().record())) {
                    report(origin, "a sort key must be inside the record of " + work.name()
                            + ": " + key.item().name());
                    return null;
                }
                if (key.constantOffset().isEmpty() || key.constantLength().isEmpty()) {
                    report(origin, "a sort key must have a fixed position and length");
                    return null;
                }
                keys.add(new Statement.Sort.SortKeySpec(key, ascending));
            }
        }
        return keys;
    }

    private List<FileDescription> inputFilesOf(CobolParser.SortUsingContext context,
                                               Origin origin) {
        return dataFilesOf(context.IDENTIFIER(), origin);
    }

    private List<FileDescription> outputFilesOf(CobolParser.SortOutputContext context,
                                                Origin origin) {
        return dataFilesOf(context.IDENTIFIER(), origin);
    }

    /** {@code USING} と {@code GIVING} に並べるのは、整列作業ファイルではない普通のファイルである。 */
    private List<FileDescription> dataFilesOf(
            List<org.antlr.v4.runtime.tree.TerminalNode> names, Origin origin) {
        List<FileDescription> out = new ArrayList<>();
        for (org.antlr.v4.runtime.tree.TerminalNode name : names) {
            FileDescription file = fileOf(name.getText(), origin);
            if (file == null) {
                return null;
            }
            if (file.sort()) {
                report(origin, "USING and GIVING name data files, not the sort work: "
                        + file.name());
                return null;
            }
            out.add(file);
        }
        return out;
    }

    private Statement.Sort.Procedure procedureOf(
            List<CobolParser.ParagraphNameContext> names) {
        String from = procedureNameOf(names.get(0));
        String through = names.size() > 1 ? procedureNameOf(names.get(1)) : null;
        return new Statement.Sort.Procedure(from, through);
    }

    /** {@code RELEASE} を組み立てる (要件 FR-120)。 */
    private Statement releaseOf(CobolParser.ReleaseStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        DataItem record = recordOf(context.IDENTIFIER().getText(), "RELEASE", origin);
        if (record == null) {
            return null;
        }
        traceRecord(record, origin);
        FileDescription work = files.get(record.fileName());
        if (!work.sort()) {
            report(origin, "RELEASE names a record of a sort-merge file (SD): "
                    + record.name());
            return null;
        }
        Statement.Move from = null;
        if (context.identifier() != null) {
            from = recordMove(record, context.identifier(), origin);
            if (from == null) {
                return null;
            }
        }
        return new Statement.Release(work, record, from, origin);
    }

    /** {@code RETURN} を組み立てる (要件 FR-120)。 */
    private Statement returnOf(CobolParser.ReturnStatementContext context) {
        Origin origin = ReferenceResolver.originOf(context);
        FileDescription work = sortWorkOf(context.IDENTIFIER().getText(), origin);
        if (work == null) {
            return null;
        }
        if (context.atEndPhrase() == null) {
            // 整列の出口はいつか尽きる。尽きたときの行き先を書かずに済ませられない
            report(origin, "RETURN requires an AT END phrase");
            return null;
        }
        Statement.Move into = null;
        if (context.identifier() != null) {
            into = areaMove(work, context.identifier(), origin);
            if (into == null) {
                return null;
            }
        }
        return new Statement.Return(work, into, bodyOf(context.atEndPhrase().branchBody()),
                context.notAtEndPhrase() == null
                        ? List.of()
                        : listOf(context.notAtEndPhrase().statement()),
                origin);
    }

    /**
     * 入出力文が名指すファイルを引く。
     *
     * <p>整列作業ファイルは<b>開くことも閉じることもない</b>。データセットではなく作業場所で
     * あり、{@code SORT} の間だけ存在する。
     */
    private FileDescription dataFileOf(String name, String verb, Origin origin) {
        FileDescription file = fileOf(name, origin);
        if (file == null) {
            return null;
        }
        if (file.sort()) {
            report(origin, verb + " cannot be used on a sort-merge file (SD): " + file.name());
            return null;
        }
        return file;
    }

    /** 整列作業ファイルを引く。 */
    private FileDescription sortWorkOf(String name, Origin origin) {
        FileDescription work = fileOf(name, origin);
        if (work == null) {
            return null;
        }
        if (!work.sort()) {
            report(origin, "not a sort-merge file (SD): " + work.name());
            return null;
        }
        return work;
    }

    /** ファイル名を引く。 */
    private FileDescription fileOf(String name, Origin origin) {
        FileDescription file = files.get(name.toUpperCase(Locale.ROOT));
        if (file == null) {
            report(origin, "file is not declared in the FILE-CONTROL paragraph: " + name);
        }
        return file;
    }

    private void report(Origin origin, String message) {
        diagnostics.add(new Diagnostic(origin, message));
    }

    /** 告げるだけで翻訳を続ける診断 (要件 FR-183)。 */
    private void warn(Origin origin, String message) {
        diagnostics.add(Diagnostic.warning(origin, message));
    }
}
