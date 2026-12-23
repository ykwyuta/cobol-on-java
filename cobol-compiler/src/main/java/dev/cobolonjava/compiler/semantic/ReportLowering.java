package dev.cobolonjava.compiler.semantic;

import dev.cobolonjava.compiler.parser.Diagnostic;
import dev.cobolonjava.compiler.source.Origin;
import dev.cobolonjava.runtime.decimal.Decimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 報告書の 3 つの文を、普通の文の並びへ落とす (要件 FR-214)。
 *
 * <p>報告書作成機能に専用の実行時機構は持たない。要件 C-4 が言う「プリプロセッサ方式」を
 * 意味解析の段でやっている。落とす先は {@code MOVE} と {@code COMPUTE} と {@code IF} と
 * {@code WRITE} だけであり、どれも外の基準で確かめてある。
 *
 * <h2>行を置く場所の決め方</h2>
 * <p>{@code LINE-COUNTER} は<b>いま頁の何行目まで書いたか</b>を持つ。次の行を置く場所は
 * {@code RW-TGT$} に決め、送る行数を {@code RW-ADV$} に入れて {@code WRITE} する。
 *
 * <ul>
 *   <li>{@code LINE n} — 頁の n 行目。すでに n 行目を過ぎていたら頁を改める</li>
 *   <li>{@code LINE PLUS n} — いまの位置から n 行下。本文の集団は
 *       {@code FIRST DETAIL} より上には置かず、{@code LAST DETAIL} を越えるなら頁を改める</li>
 *   <li>{@code LINE NEXT PAGE} — かならず頁を改める</li>
 * </ul>
 *
 * <h2>改頁は行送りの数に負の値で載せる</h2>
 * <p>{@code WRITE ... AFTER ADVANCING n LINES} の {@code n} を負にすると
 * 「改頁してから {@code -n} 行送る」を表す。既存の {@code ADVANCING PAGE} は
 * {@code -1} であり、そのまま「改頁して 1 行目へ」の意味になる。<b>改頁と行送りを
 * 1 回の書き込みで表せる</b>ので、頁の先頭に余計な空行が出ない。
 */
final class ReportLowering {

    private final ReferenceResolver resolver;
    private final List<Diagnostic> diagnostics;
    /** {@code USE BEFORE REPORTING} の節。集団を置く直前に動かす。 */
    private final java.util.Map<ReportGroup, String[]> before = new java.util.IdentityHashMap<>();

    ReportLowering(ReferenceResolver resolver, List<Diagnostic> diagnostics) {
        this.resolver = resolver;
        this.diagnostics = diagnostics;
    }

    /**
     * {@code USE BEFORE REPORTING} の節を集団へ結ぶ。
     *
     * @return その集団にはもう節があるなら {@code false}
     */
    boolean useBefore(ReportGroup group, String first, String last) {
        return before.putIfAbsent(group, new String[] {first, last}) == null;
    }

    /** {@code SUPPRESS PRINTING}。いま置こうとしている集団 1 回ぶんだけに効く。 */
    Statement suppress(ReportDescription report, Origin origin) {
        return store(report.registers().suppressed(), 1, origin);
    }

    /**
     * {@code INITIATE}。
     *
     * <p>規格は「{@code LINE-COUNTER} を 0 に、{@code PAGE-COUNTER} を 1 にする」と
     * 決めている (RW101A の INIT-TEST-01 / 02 がそこだけを確かめている)。
     */
    Statement initiate(ReportDescription report, Origin origin) {
        ReportDescription.Registers r = report.registers();
        List<Statement> body = new ArrayList<>();
        body.add(store(r.lineCounter(), 0, origin));
        body.add(store(r.pageCounter(), 1, origin));
        body.add(store(r.started(), 0, origin));
        body.add(store(r.eject(), 0, origin));
        body.add(store(r.written(), 0, origin));
        body.add(store(r.nextPage(), 0, origin));
        body.add(store(r.indicate(), 1, origin));
        for (ReportDescription.Sum sum : report.sums()) {
            body.add(store(sum.counter(), 0, origin));
        }
        return new Statement.Sequence(body, origin);
    }

    /**
     * {@code GENERATE}。
     *
     * <p>最初の 1 回だけ、報告書の見出しと頁の見出しを先に置く。2 回目からは制御項目を直前の値と比べ、
     * 変わっていれば、変わったいちばん大きい切れ目まで、小さいほうから脚注を置く。脚注は<b>前の値</b>を
     * 見るので、制御項目を一度戻してから置く。
     *
     * @param group 置く本文。{@code GENERATE 報告書名} (要約報告) なら {@code null}
     */
    Statement generate(ReportDescription report, ReportGroup group,
                       FileDescription file, Origin origin) {
        ReportDescription.Registers r = report.registers();
        List<ReportDescription.Control> controls = report.controls();
        List<Statement> body = new ArrayList<>();

        List<Statement> first = new ArrayList<>();
        first.add(store(r.started(), 1, origin));
        first.addAll(present(report, ReportGroup.Type.REPORT_HEADING, -1, file, origin));
        first.addAll(present(report, ReportGroup.Type.PAGE_HEADING, -1, file, origin));
        first.add(store(r.level(), 0, origin));
        List<Statement> later = new ArrayList<>();
        if (!controls.isEmpty()) {
            later.add(store(r.level(), controls.size(), origin));
            for (int level = controls.size() - 1; level >= 0; level--) {
                if (controls.get(level).item() != null) {
                    later.add(new Statement.If(changed(controls.get(level), origin),
                            List.of(store(r.level(), level, origin)), List.of(), origin));
                }
            }
            List<Statement> footings = new ArrayList<>(swapControls(controls, true, origin));
            for (int level = controls.size() - 1; level >= 0; level--) {
                footings.add(new Statement.If(reached(r, level, origin),
                        controlFooting(report, level, file, origin), List.of(), origin));
            }
            footings.addAll(swapControls(controls, false, origin));
            footings.add(store(r.indicate(), 1, origin));
            later.add(new Statement.If(relation(value(r.level()), Condition.Comparison.LESS,
                    constant(controls.size()), origin), footings, List.of(), origin));
        }
        body.add(new Statement.If(equals(r.started(), 0, origin), first, later, origin));
        for (int level = 0; level < controls.size(); level++) {
            List<Statement> heading =
                    present(report, ReportGroup.Type.CONTROL_HEADING, level, file, origin);
            if (!heading.isEmpty()) {
                body.add(new Statement.If(reached(r, level, origin), heading, List.of(), origin));
            }
        }
        for (ReportDescription.Control control : controls) {
            if (control.item() != null) {
                copy(control.item(), control.saved(), true, body, origin);
            }
        }
        for (ReportDescription.Sum sum : report.sums()) {
            if (sum.upon().isEmpty() || (group != null && sum.upon().contains(group.name()))) {
                for (ReportDescription.SumOperand operand : sum.operands()) {
                    if (operand.item() != null) {
                        accumulate(sum, operand, body, origin);
                    }
                }
            }
        }
        if (group != null) {
            body.addAll(presentGroup(report, group, file, origin));
            body.add(store(r.indicate(), 0, origin));
        }
        return new Statement.Shared("GENERATE " + report.name() + " "
                + (group == null ? -1 : report.groups().indexOf(group)), body, origin);
    }

    /**
     * {@code TERMINATE}。
     *
     * <p>すべての切れ目が起きたものとして脚注を置く。{@code GENERATE} が一度も動いていなければ、
     * 置くものは何も無い。
     */
    Statement terminate(ReportDescription report, FileDescription file, Origin origin) {
        List<ReportDescription.Control> controls = report.controls();
        List<Statement> ending = new ArrayList<>(swapControls(controls, true, origin));
        for (int level = controls.size() - 1; level >= 0; level--) {
            ending.addAll(controlFooting(report, level, file, origin));
        }
        ending.addAll(swapControls(controls, false, origin));
        ending.addAll(present(report, ReportGroup.Type.PAGE_FOOTING, -1, file, origin));
        ending.addAll(present(report, ReportGroup.Type.REPORT_FOOTING, -1, file, origin));
        ending.add(store(report.registers().started(), 0, origin));
        return new Statement.If(equals(report.registers().started(), 1, origin),
                ending, List.of(), origin);
    }

    // ---- 制御の切れ目 ----

    /** 切れ目が {@code level} まで届いたか。番号の小さいほうが大きい切れ目である。 */
    private static Condition reached(ReportDescription.Registers r, int level, Origin origin) {
        return relation(value(r.level()), Condition.Comparison.LESS, constant(level + 1), origin);
    }

    private Condition changed(ReportDescription.Control control, Origin origin) {
        DataReference item = resolver.resolve(control.item());
        if (item == null) {
            return equals(control.saved(), 0, origin);
        }
        return new Condition.Relation(new Expression.Value(new Operand.Reference(item)),
                Condition.Comparison.NOT_EQUAL, value(control.saved()),
                DataCategory.of(item).isNumeric(), origin);
    }

    /**
     * 切れ目の脚注を置き、合計を上へ繰り上げ、この切れ目で戻す数え札を 0 にする。
     */
    private List<Statement> controlFooting(ReportDescription report, int level,
                                           FileDescription file, Origin origin) {
        List<Statement> body = new ArrayList<>(
                present(report, ReportGroup.Type.CONTROL_FOOTING, level, file, origin));
        for (ReportDescription.Sum sum : report.sums()) {
            for (ReportDescription.SumOperand operand : sum.operands()) {
                if (operand.item() != null) {
                    continue;
                }
                ReportDescription.Sum below = report.sums().get(operand.sum());
                ReportGroup owner = report.groups().get(below.group());
                if (owner.type() == ReportGroup.Type.CONTROL_FOOTING && owner.control() == level) {
                    body.add(compute(sum.counter(), plus(value(sum.counter()), value(below.counter())),
                            origin));
                }
            }
        }
        for (ReportDescription.Sum sum : report.sums()) {
            if (sum.reset() == level) {
                body.add(store(sum.counter(), 0, origin));
            }
        }
        return body;
    }

    /** 制御項目を直前の値へ戻す ({@code back})。戻し終えたら、いまの値へ直す。 */
    private List<Statement> swapControls(List<ReportDescription.Control> controls, boolean back,
                                         Origin origin) {
        List<Statement> body = new ArrayList<>();
        for (ReportDescription.Control control : controls) {
            if (control.item() == null) {
                continue;
            }
            if (back) {
                copy(control.item(), control.current(), true, body, origin);
                copy(control.item(), control.saved(), false, body, origin);
            } else {
                copy(control.item(), control.current(), false, body, origin);
            }
        }
        return body;
    }

    private void copy(dev.cobolonjava.compiler.parser.CobolParser.IdentifierContext written, DataItem slot,
                      boolean save, List<Statement> body, Origin origin) {
        DataReference item = resolver.resolve(written);
        if (item == null) {
            return;
        }
        DataReference kept = reference(slot, origin);
        MoveRules.Kind kind = DataCategory.of(item).isNumeric()
                ? MoveRules.Kind.NUMERIC : MoveRules.Kind.ALPHANUMERIC;
        body.add(new Statement.Move(new Operand.Reference(save ? item : kept),
                List.of(new Statement.Move.Target(save ? kept : item, kind)), false, origin));
    }

    private void accumulate(ReportDescription.Sum sum, ReportDescription.SumOperand operand,
                            List<Statement> body, Origin origin) {
        DataReference item = resolver.resolve(operand.item());
        if (item == null) {
            return;
        }
        if (!DataCategory.of(item).isNumeric()) {
            diagnostics.add(new Diagnostic(origin, "SUM requires a numeric item: " + item.item().name()));
            return;
        }
        body.add(compute(sum.counter(), plus(value(sum.counter()),
                new Expression.Value(new Operand.Reference(item))), origin));
    }

    // ---- 集団を置く ----

    /** その種類の集団をすべて置く。{@code control} が負でなければ、その切れ目の集団だけを置く。 */
    private List<Statement> present(ReportDescription report, ReportGroup.Type type, int control,
                                    FileDescription file, Origin origin) {
        List<Statement> body = new ArrayList<>();
        for (ReportGroup group : report.groups()) {
            if (group.type() == type && (control < 0 || group.control() == control)) {
                body.add(new Statement.Shared("GROUP " + report.name() + " " + report.groups().indexOf(group),
                        presentGroup(report, group, file, origin), origin));
            }
        }
        return body;
    }

    /**
     * 集団 1 個を置く。
     *
     * <p>頁を改めるかは、行ごとではなく<b>集団の全体</b>で決める。最後の行が {@code LAST DETAIL}
     * (制御の脚注なら {@code FOOTING}) を越えるなら、最初の行を置く前に頁を改める。
     *
     * <p>{@code USE BEFORE REPORTING} の節があれば、置く前に動かす。節が {@code SUPPRESS PRINTING} を
     * 動かしたら、行も {@code LINE-COUNTER} も {@code NEXT GROUP} も進めない。合計の繰り上げは集団を
     * 置くことではないので、抑えても進む。
     */
    private List<Statement> presentGroup(ReportDescription report, ReportGroup group,
                                         FileDescription file, Origin origin) {
        String[] section = before.get(group);
        if (section == null) {
            return placeGroup(report, group, file, origin);
        }
        DataItem suppressed = report.registers().suppressed();
        return List.of(store(suppressed, 0, origin),
                new Statement.Perform(section[0], section[1], null, null, false, List.of(), List.of(), origin),
                new Statement.If(equals(suppressed, 0, origin),
                        placeGroup(report, group, file, origin), List.of(), origin));
    }

    private List<Statement> placeGroup(ReportDescription report, ReportGroup group,
                                         FileDescription file, Origin origin) {
        ReportDescription.Registers r = report.registers();
        boolean breaks = group.type().isBody() || group.type() == ReportGroup.Type.REPORT_FOOTING;
        List<Statement> body = new ArrayList<>();
        if (!group.lines().isEmpty()) {
            ReportGroup.Placement placement = group.lines().get(0).placement();
            List<Statement> aim = aim(report, group, placement, origin);
            body.addAll(aim);
            if (breaks) {
                body.add(store(r.turn(), 0, origin));
                if (group.type().isBody()) {
                    body.add(new Statement.If(equals(r.nextPage(), 1, origin),
                            List.of(store(r.turn(), 1, origin), store(r.nextPage(), 0, origin)),
                            List.of(), origin));
                }
                body.addAll(crowded(report, group, placement, origin));
                List<Statement> turn = new ArrayList<>(group.type().isBody()
                        ? breakPage(report, file, origin) : newPage(report, origin));
                turn.addAll(aim);
                body.add(new Statement.If(equals(r.turn(), 1, origin), turn, List.of(), origin));
            }
            boolean head = true;
            for (ReportGroup.ReportLine line : group.lines()) {
                if (!head) {
                    body.add(compute(r.target(), following(line.placement(), value(r.target())), origin));
                }
                head = false;
                body.addAll(presentLine(report, line, file, origin));
            }
        }
        if (group.nextGroup() != null) {
            body.addAll(nextGroup(report, group, origin));
        }
        return body;
    }

    /** {@code NEXT GROUP}。次の集団を置く位置だけを動かし、紙にはまだ何も書かない。 */
    private List<Statement> nextGroup(ReportDescription report, ReportGroup group, Origin origin) {
        ReportDescription.Registers r = report.registers();
        int n = group.nextGroup().n();
        return switch (group.nextGroup().kind()) {
            case ABSOLUTE -> List.of(new Statement.If(
                    relation(value(r.lineCounter()), Condition.Comparison.LESS, constant(n), origin),
                    List.of(store(r.lineCounter(), n, origin)), List.of(), origin));
            case RELATIVE -> List.of(compute(r.lineCounter(),
                    plus(value(r.lineCounter()), constant(n)), origin));
            // 報告書の見出しは、それだけで 1 枚になる
            case NEXT_PAGE, ABSOLUTE_NEXT_PAGE -> group.type() == ReportGroup.Type.REPORT_HEADING
                    ? newPage(report, origin) : List.of(store(r.nextPage(), 1, origin));
        };
    }

    private List<Statement> presentLine(ReportDescription report, ReportGroup.ReportLine line,
                                        FileDescription file, Origin origin) {
        ReportDescription.Registers r = report.registers();
        List<Statement> body = new ArrayList<>();
        // LINE-COUNTER は、置いている行の番号である。欄の SOURCE からも読める
        body.add(compute(r.lineCounter(), value(r.target()), origin));

        // 送る行数。改頁が要るなら負の値にして、1 回の書き込みで済ませる
        body.add(new Statement.If(equals(r.eject(), 1, origin),
                List.of(compute(r.advance(), negated(value(r.target())), origin),
                        store(r.eject(), 0, origin),
                        compute(r.written(), value(r.target()), origin)),
                List.of(compute(r.advance(), minus(value(r.target()), value(r.written())), origin),
                        // 書いた行へは戻れない。すぐ下の行へ置く
                        new Statement.If(relation(value(r.advance()), Condition.Comparison.LESS,
                                constant(1), origin), List.of(store(r.advance(), 1, origin)),
                                List.of(), origin),
                        compute(r.written(), plus(value(r.written()), value(r.advance())), origin)),
                origin));

        DataItem record = itemNamed(line.recordName(), origin);
        if (record == null) {
            return body;
        }
        body.add(blank(record, origin));
        for (ReportGroup.ReportField field : line.fields()) {
            Statement move = fill(field, origin);
            if (move != null) {
                body.add(field.indicate()
                        ? new Statement.If(equals(r.indicate(), 1, origin), List.of(move), List.of(), origin)
                        : move);
            }
        }
        body.add(new Statement.Write(file, record, null, null,
                new Statement.Advancing(null, reference(r.advance(), origin), false, false),
                null, origin));
        return body;
    }

    /** 集団の最初の行を置く行を {@code RW-TGT$} に決める。 */
    private List<Statement> aim(ReportDescription report, ReportGroup group,
                                ReportGroup.Placement placement, Origin origin) {
        ReportDescription.Registers r = report.registers();
        ReportDescription.PageShape page = report.page();
        Expression below = plus(value(r.lineCounter()), constant(Math.max(1, placement.n())));
        if (!page.paged()) {
            // PAGE 句が無ければ頁の区切りも無い。すでに過ぎた行を指していたら、すぐ下へ置く
            if (placement.kind() == ReportGroup.Placement.Kind.RELATIVE) {
                return List.of(compute(r.target(), below, origin));
            }
            return List.of(compute(r.target(), plus(value(r.lineCounter()), constant(1)), origin),
                    new Statement.If(relation(value(r.target()), Condition.Comparison.LESS,
                            constant(placement.n()), origin),
                            List.of(store(r.target(), placement.n(), origin)), List.of(), origin));
        }
        if (placement.kind() == ReportGroup.Placement.Kind.ABSOLUTE
                || placement.kind() == ReportGroup.Placement.Kind.ABSOLUTE_NEXT_PAGE) {
            return List.of(store(r.target(), placement.n(), origin));
        }
        boolean relative = placement.kind() == ReportGroup.Placement.Kind.RELATIVE;
        return switch (group.type()) {
            case REPORT_HEADING, PAGE_HEADING -> relative
                    ? atLeast(r, page.heading() - 1, placement.n(), origin)
                    : List.of(store(r.target(), page.heading(), origin));
            case PAGE_FOOTING -> relative
                    ? atLeast(r, page.footing(), placement.n(), origin)
                    : List.of(store(r.target(), page.footing() + 1, origin));
            case REPORT_FOOTING -> List.of(relative ? compute(r.target(), below, origin)
                    : store(r.target(), page.heading(), origin));
            // 本文は FIRST DETAIL より上には置かない
            case DETAIL, CONTROL_HEADING, CONTROL_FOOTING -> relative
                    ? List.of(new Statement.If(relation(value(r.lineCounter()), Condition.Comparison.LESS,
                            constant(page.firstDetail()), origin),
                            List.of(store(r.target(), page.firstDetail(), origin)),
                            List.of(compute(r.target(), below, origin)), origin))
                    : List.of(store(r.target(), page.firstDetail(), origin));
        };
    }

    /** {@code LINE-COUNTER} と {@code floor} の大きいほうから {@code n} 行下。 */
    private static List<Statement> atLeast(ReportDescription.Registers r, int floor, int n, Origin origin) {
        return List.of(compute(r.target(), plus(value(r.lineCounter()), constant(n)), origin),
                new Statement.If(relation(value(r.target()), Condition.Comparison.LESS,
                        constant(floor + n), origin),
                        List.of(store(r.target(), floor + n, origin)), List.of(), origin));
    }

    /** いまの頁に集団が収まらなければ {@code RW-TRN$} を立てる。 */
    private static List<Statement> crowded(ReportDescription report, ReportGroup group,
                                           ReportGroup.Placement placement, Origin origin) {
        ReportDescription.Registers r = report.registers();
        ReportDescription.PageShape page = report.page();
        if (!page.paged()) {
            return List.of();
        }
        List<Statement> turn = List.of(store(r.turn(), 1, origin));
        List<Statement> body = new ArrayList<>();
        switch (placement.kind()) {
            case NEXT_PAGE, ABSOLUTE_NEXT_PAGE -> body.addAll(turn);
            // その行をすでに書いてしまっているなら、次の頁の同じ行へ
            case ABSOLUTE -> body.add(new Statement.If(relation(value(r.lineCounter()),
                    Condition.Comparison.GREATER_OR_EQUAL, constant(placement.n()), origin),
                    turn, List.of(), origin));
            case RELATIVE -> { }
        }
        if (group.type().isBody()) {
            Expression last = value(r.target());
            for (ReportGroup.ReportLine line : group.lines().subList(1, group.lines().size())) {
                last = following(line.placement(), last);
            }
            body.add(compute(r.last(), last, origin));
            int limit = group.type() == ReportGroup.Type.CONTROL_FOOTING ? page.footing() : page.lastDetail();
            body.add(new Statement.If(relation(value(r.last()), Condition.Comparison.GREATER,
                    constant(limit), origin), turn, List.of(), origin));
        }
        return body;
    }

    /** 集団の 2 行目からの行。 */
    private static Expression following(ReportGroup.Placement placement, Expression previous) {
        return switch (placement.kind()) {
            case ABSOLUTE, ABSOLUTE_NEXT_PAGE -> constant(placement.n());
            case RELATIVE -> plus(previous, constant(placement.n()));
            case NEXT_PAGE -> plus(previous, constant(1));
        };
    }

    /**
     * 頁を改める。
     *
     * <p>脚注を置き、数え札を進め、見出しを置く。脚注も見出しも頁に固定された行なので、
     * ここから<b>また頁を改めることは無い</b>。だから入れ子にならない。
     */
    private List<Statement> breakPage(ReportDescription report, FileDescription file,
                                      Origin origin) {
        List<Statement> body = new ArrayList<>();
        body.addAll(present(report, ReportGroup.Type.PAGE_FOOTING, -1, file, origin));
        body.addAll(newPage(report, origin));
        body.add(store(report.registers().indicate(), 1, origin));
        body.addAll(present(report, ReportGroup.Type.PAGE_HEADING, -1, file, origin));
        return List.of(new Statement.Shared("PAGE " + report.name(), body, origin));
    }

    /** 次の書き込みを新しい頁から始める。 */
    private static List<Statement> newPage(ReportDescription report, Origin origin) {
        ReportDescription.Registers r = report.registers();
        return List.of(compute(r.pageCounter(), plus(value(r.pageCounter()), constant(1)), origin),
                store(r.lineCounter(), 0, origin),
                store(r.eject(), 1, origin));
    }

    // ---- 行の中身 ----

    /** 行の姿を空白で埋める。書かれていない桁は空白でなければならない。 */
    private Statement blank(DataItem record, Origin origin) {
        Operand spaces = new Operand.Literal(
                new LiteralValue.Figure(LiteralValue.FigurativeConstant.SPACE));
        DataReference target = new DataReference(record, List.of(), null, origin);
        return new Statement.Move(spaces,
                List.of(new Statement.Move.Target(target, MoveRules.Kind.ALPHANUMERIC)),
                false, origin);
    }

    /**
     * 欄へ値を入れる。
     *
     * <p>行の姿はファイル節のレコード領域なので、{@code VALUE} では初期化されない
     * (書くたびに空白で埋め直してもいる)。定数の欄も、置くたびに入れる。
     */
    private Statement fill(ReportGroup.ReportField field, Origin origin) {
        DataItem slot = itemNamed(field.slotName(), field.origin());
        if (slot == null) {
            return null;
        }
        DataReference target = new DataReference(slot, List.of(), null, field.origin());
        DataCategory receiver = DataCategory.of(target);
        Operand source;
        DataCategory sender;
        if (field.counter() != null) {
            source = new Operand.Reference(reference(field.counter(), field.origin()));
            sender = DataCategory.of(((Operand.Reference) source).reference());
        } else if (field.source() != null) {
            DataReference read = resolver.resolve(field.source());
            if (read == null) {
                return null;
            }
            source = new Operand.Reference(read);
            sender = DataCategory.of(read);
        } else {
            source = new Operand.Literal(field.value());
            sender = DataCategory.of(field.value(),
                    receiver.isNumeric() || receiver == DataCategory.NUMERIC_EDITED);
        }
        MoveRules.Kind kind = MoveRules.kindOf(sender, receiver);
        return new Statement.Move(source,
                List.of(new Statement.Move.Target(target, kind)), false, field.origin());
    }

    // ---- 組み立ての小物 ----

    private DataItem itemNamed(String name, Origin origin) {
        DataReference reference = resolver.resolveName(name, origin);
        return reference == null ? null : reference.item();
    }

    private static DataReference reference(DataItem item, Origin origin) {
        return new DataReference(item, List.of(), null, origin);
    }

    private static Expression value(DataItem item) {
        return new Expression.Value(
                new Operand.Reference(new DataReference(item, List.of(), null, null)));
    }

    private static Expression constant(int n) {
        return new Expression.Value(new Operand.Literal(
                new LiteralValue.Number(Decimal.of(n, 0))));
    }

    private static Expression plus(Expression left, Expression right) {
        return new Expression.Binary(Expression.Operator.ADD, left, right);
    }

    private static Expression minus(Expression left, Expression right) {
        return new Expression.Binary(Expression.Operator.SUBTRACT, left, right);
    }

    private static Expression negated(Expression inner) {
        return new Expression.Negate(inner);
    }

    private static Statement store(DataItem item, int n, Origin origin) {
        return compute(item, constant(n), origin);
    }

    private static Statement compute(DataItem item, Expression value, Origin origin) {
        return new Statement.Compute(value,
                List.of(new Statement.Arithmetic.Target(reference(item, origin), false)),
                null, origin);
    }

    private static Condition equals(DataItem item, int n, Origin origin) {
        return relation(value(item), Condition.Comparison.EQUAL, constant(n), origin);
    }

    private static Condition relation(Expression left, Condition.Comparison comparison,
                                      Expression right, Origin origin) {
        return new Condition.Relation(left, comparison, right, true, origin);
    }
}
