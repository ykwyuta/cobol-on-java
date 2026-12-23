package dev.cobolonjava.compiler.codegen;

import dev.cobolonjava.compiler.semantic.DataItem;
import dev.cobolonjava.compiler.semantic.DataLayout;
import dev.cobolonjava.compiler.semantic.ProcedureBuilder;
import dev.cobolonjava.compiler.source.Origin;
import dev.cobolonjava.source.SourceNotes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Java へ戻す中間クラスに載せる、COBOL の名前と原文 (設計 92)。
 *
 * <p>段落・データ項目・定数・局所変数には<b>クラスファイルの中の名前</b>として載せる。
 * 名前で表せない原文は、文の印と {@link SourceNotes} で運ぶ。
 */
public final class CobolJavaNames {

    /** Java の定数名に使う文字数。長い文字定数の全文は宣言の側に残る。 */
    private static final int MAX_CONSTANT_NAME = 40;

    /** 翻訳した原文。{@code texts} のキーは診断に使うファイル名で、コピー句も含む。 */
    public record Sources(Map<String, String> texts, boolean fixedFormat) {
    }

    private record Place(String file, int line) {

        static Place of(Origin origin) {
            return origin == null ? null : new Place(origin.fileName(), origin.line());
        }
    }

    private final List<ProcedureBuilder.Paragraph> source;
    private final List<String> paragraphs;
    private final DataLayout layout;
    private final CobolListing listing;
    private final Map<String, Integer> occurrences = new HashMap<>();
    private final Set<String> dataNames = new HashSet<>();
    private final Map<DataItem, String> data = new HashMap<>();
    private final Set<String> declaredFields = new HashSet<>();
    private final Set<String> constants = new HashSet<>();
    private final List<Origin> marks = new ArrayList<>();
    private final Deque<Place> enclosing = new ArrayDeque<>();
    private Place previous;

    CobolJavaNames(List<ProcedureBuilder.Paragraph> paragraphs, DataLayout layout, Sources sources) {
        source = paragraphs;
        this.layout = layout;
        listing = new CobolListing(sources.texts(), sources.fixedFormat());
        Set<String> names = new HashSet<>();
        this.paragraphs = paragraphs.stream().map(paragraph ->
                unique(paragraphName(paragraph.name()), names)).toList();
        paragraphs.forEach(paragraph -> listing.start(paragraph.origin()));
        for (DataItem item : items()) {
            listing.item(item.origin());
            item.conditionNames().forEach(condition -> listing.item(condition.origin()));
            if (item.name() != null) {
                occurrences.merge(identifierPart(item.name()), 1, Integer::sum);
            }
        }
    }

    String paragraph(int index) {
        return paragraphs.get(index);
    }

    /** 項目の名前。同じ名前がほかに無ければ、修飾を付けない。 */
    String item(DataItem item) {
        return data.computeIfAbsent(item, key -> {
            String simple = identifierPart(key.name());
            if (occurrences.getOrDefault(simple, 0) <= 1) {
                return unique(simple, dataNames);
            }
            ArrayDeque<String> qualified = new ArrayDeque<>();
            for (DataItem part = key; part != null; part = part.parent()) {
                if (part.name() != null) {
                    qualified.addFirst(identifierPart(part.name()));
                }
            }
            return unique(String.join("$", qualified), dataNames);
        });
    }

    boolean declareField(String name) {
        return declaredFields.add(name);
    }

    /** 定数の名前。中身から作るので、使う側を見れば値が分かる。 */
    String constant(String kind, String value) {
        StringBuilder name = new StringBuilder(kind);
        boolean gap = true;
        for (int i = 0; i < value.length() && name.length() < MAX_CONSTANT_NAME; i++) {
            char c = value.charAt(i);
            boolean part = c < 0x80 ? Character.isLetterOrDigit(c) : Character.isLetter(c);
            if (part) {
                name.append(gap ? "_" : "").append(c);
            }
            gap = !part;
        }
        if (name.length() == kind.length() && !value.isEmpty()) {
            // 記号だけの値は文字の名前で表す。同じ字の並びなら、その数も添える
            String character = Character.getName(value.charAt(0));
            boolean same = value.chars().allMatch(c -> c == value.charAt(0));
            if (character != null && same) {
                name.append('_').append(character.replaceAll("[^A-Za-z0-9]+", "_"));
                if (value.length() > 1) {
                    name.append("_X").append(value.length());
                }
            }
        }
        return unique(name.toString(), constants);
    }

    /** 段落を組み立て始める。段落の見出しと同じ行の文は、見出しの原文に含まれる。 */
    void enterParagraph(Origin origin) {
        enclosing.clear();
        previous = Place.of(origin);
    }

    /**
     * 文の印の番号。印の要らない文では {@code -1}。
     *
     * <p>意味解析は 1 つの文をいくつもの文へ展開する ({@code EVALUATE} は {@code IF} の入れ子に
     * なる)。囲む文や直前の文と同じ行から来たものは、原文をもう出してある。
     */
    int mark(Origin origin) {
        Place place = Place.of(origin);
        if (place == null || place.equals(previous) || enclosing.contains(place)) {
            return -1;
        }
        previous = place;
        listing.start(origin);
        marks.add(origin);
        return marks.size() - 1;
    }

    void enter(Origin origin) {
        enclosing.push(origin == null ? new Place("", 0) : Place.of(origin));
    }

    void leave() {
        enclosing.pop();
    }

    /** 組み立てが終わってから作る。原文の区切りは、すべての文が出そろうまで決まらない。 */
    SourceNotes notes() {
        List<SourceNotes.Member> methods = new ArrayList<>();
        List<String> numbers = new ArrayList<>();
        Set<Place> shown = new LinkedHashSet<>();
        for (int i = 0; i < source.size(); i++) {
            Origin origin = source.get(i).origin();
            numbers.add("PARAGRAPH_" + paragraphs.get(i));
            methods.add(new SourceNotes.Member(List.of("paragraph$" + paragraphs.get(i)),
                    shown.add(Place.of(origin)) ? listing.textAt(origin) : List.of()));
        }
        List<SourceNotes.Member> blocks = new ArrayList<>();
        for (DataItem item : items()) {
            List<String> names = item.name() == null ? List.of()
                    : List.of("OFFSET_" + item(item), "LENGTH_" + item(item));
            blocks.add(new SourceNotes.Member(names, textOnce(item.origin(), shown)));
            item.conditionNames().forEach(condition -> blocks.add(
                    new SourceNotes.Member(List.of(), textOnce(condition.origin(), shown))));
        }
        blocks.add(new SourceNotes.Member(numbers, List.of()));
        return new SourceNotes(header(), marks.stream().map(listing::textAt).toList(), methods, blocks);
    }

    private List<String> textOnce(Origin origin, Set<Place> shown) {
        return origin != null && shown.add(Place.of(origin)) ? listing.textAt(origin) : List.of();
    }

    /** 見出し部は、このプログラムで最初に始まるものの手前にある。 */
    private List<String> header() {
        List<Origin> starts = new ArrayList<>();
        items().forEach(item -> starts.add(item.origin()));
        source.forEach(paragraph -> starts.add(paragraph.origin()));
        for (Origin origin : starts) {
            List<String> header = origin == null ? List.of() : listing.header(origin);
            if (!header.isEmpty()) {
                return header;
            }
        }
        return List.of();
    }

    private List<DataItem> items() {
        List<DataItem> all = new ArrayList<>();
        if (layout != null) {
            layout.records().forEach(record -> collect(record, all));
        }
        return all;
    }

    private static void collect(DataItem item, List<DataItem> into) {
        into.add(item);
        item.children().forEach(child -> collect(child, into));
    }

    private static String paragraphName(String name) {
        if (name == null) {
            return "START";
        }
        if (name.startsWith(ProcedureBuilder.ENTRY_PARAGRAPH)) {
            return "ENTRY$" + identifierPart(name.substring(ProcedureBuilder.ENTRY_PARAGRAPH.length()));
        }
        return identifierPart(name);
    }

    private static String identifierPart(String name) {
        StringBuilder out = new StringBuilder();
        name.chars().forEach(c -> out.append(
                c == '_' || c < 0x80 && Character.isLetterOrDigit(c) || c >= 0x80 && Character.isLetter(c)
                        ? (char) c : '_'));
        return out.toString();
    }

    private static String unique(String stem, Set<String> names) {
        String name = stem;
        for (int suffix = 2; !names.add(name); suffix++) {
            name = stem + "$" + suffix;
        }
        return name;
    }
}
