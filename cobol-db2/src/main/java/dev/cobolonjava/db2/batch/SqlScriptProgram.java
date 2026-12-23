package dev.cobolonjava.db2.batch;

import dev.cobolonjava.db2.SqlColumn;
import dev.cobolonjava.db2.SqlOutcome;
import dev.cobolonjava.db2.SqlRowSink;
import dev.cobolonjava.runtime.interop.StepFiles;
import dev.cobolonjava.runtime.program.ProgramContext;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code DSNTEP2} / {@code DSNTEP4} / {@code DSNTIAD} — {@code SYSIN} の SQL を順に行う (暫定判断 P-205)。
 *
 * <p>誤りがあっても次の文へ進み、復帰コードは大きいほうを残す。誤りが 1 つでもあれば終わりに戻し、無ければ
 * 確定する。{@code DSNTIAD} は問合せを受けない。
 */
final class SqlScriptProgram extends Db2BatchProgram {

    /** 見出しを付け直す間隔。幅はこの行数ごとに決めるので、結果を全部溜めない。 */
    private static final int PAGE = 50;
    /** 1 列に使う幅の上限。 */
    private static final int WIDEST = 120;
    /** これだけ誤りが続けば止める。{@code --#SET MAXERRORS} で変えられる。 */
    private static final int MAX_ERRORS = 10;
    private static final Pattern TERMINATOR = Pattern.compile("SQLTERM\\((.)\\)");

    private final boolean queries;

    SqlScriptProgram(String name) {
        super(name);
        queries = !name.equals("DSNTIAD");
    }

    @Override
    int run(ProgramContext context, String parm) {
        Matcher written = TERMINATOR.matcher(parm.toUpperCase(Locale.ROOT));
        boolean ignoreErrors = parm.toUpperCase(Locale.ROOT).matches("(.*[\\s,/])?RC0([\\s,].*)?");
        int highest = 0;
        int errors = 0;
        int allowed = MAX_ERRORS;
        for (SqlScript.Statement statement : SqlScript.split(statements(context),
                written.find() ? parm.charAt(written.start(1)) : ';')) {
            int limit = number(statement, "ROWS_FETCH", number(statement, "ROWS_OUT", -1));
            allowed = number(statement, "MAXERRORS", allowed);
            StepFiles.print(context, "***INPUT STATEMENT:");
            StepFiles.print(context, " " + statement.text());
            int code = one(context, statement.text(), limit);
            if (code >= ERROR) {
                errors++;
            }
            highest = Math.max(highest, code);
            if (code == SEVERE || errors > allowed && allowed >= 0) {
                StepFiles.print(context, "PROCESSING STOPS BECAUSE OF THE ERROR ABOVE");
                break;
            }
        }
        if (errors > 0) {
            rollback();
        } else {
            commit();
        }
        return ignoreErrors ? 0 : highest;
    }

    private static int number(SqlScript.Statement statement, String name, int otherwise) {
        String value = statement.settings().get(name);
        return value == null || !value.matches("-?\\d{1,9}") ? otherwise : Integer.parseInt(value);
    }

    private int one(ProgramContext context, String text, int limit) {
        String verb = text.split("\\s+", 2)[0].toUpperCase(Locale.ROOT);
        if (verb.equals("COMMIT") || verb.equals("ROLLBACK")) {
            if (verb.equals("COMMIT")) {
                commit();
            } else {
                rollback();
            }
            StepFiles.print(context, "RESULT OF SQL STATEMENT: " + verb + " SUCCESSFUL");
            return 0;
        }
        boolean query = verb.equals("SELECT") || verb.equals("WITH") || verb.equals("VALUES") || verb.startsWith("(");
        if (query && !queries) {
            StepFiles.print(context, "DSNTIAD DOES NOT RUN QUERIES");
            return ERROR;
        }
        Table table = new Table(context, limit);
        SqlOutcome outcome = sql(text, table);
        table.flush();
        if (failed(outcome)) {
            StepFiles.print(context, "SQLERROR ON " + verb + " COMMAND, " + describe(outcome));
        } else if (query) {
            StepFiles.print(context, "SUCCESSFUL RETRIEVAL OF " + table.count + " ROW(S)");
        } else {
            StepFiles.print(context, "RESULT OF SQL STATEMENT: " + verb + " SUCCESSFUL, " + describe(outcome)
                    + (outcome.rowCount() < 0 ? "" : ", " + outcome.rowCount() + " ROW(S)"));
        }
        return returnCode(outcome);
    }

    /** 問合せの結果を、罫線で囲んだ表にする。 */
    private static final class Table implements SqlRowSink {
        private final ProgramContext context;
        private final int limit;
        private List<SqlColumn> columns = List.of();
        private final List<List<String>> held = new ArrayList<>();
        private long count;

        Table(ProgramContext context, int limit) {
            this.context = context;
            this.limit = limit;
        }

        @Override
        public void columns(List<SqlColumn> found) {
            columns = found;
        }

        @Override
        public void row(List<Object> values) {
            if (limit >= 0 && count >= limit) {
                return;
            }
            count++;
            held.add(values.stream().map(SqlScriptProgram::shown).toList());
            if (held.size() == PAGE) {
                flush();
            }
        }

        void flush() {
            if (columns.isEmpty() || held.isEmpty() && count > 0) {
                return;
            }
            int[] widths = new int[columns.size()];
            StringBuilder rule = new StringBuilder("      +");
            StringBuilder heading = new StringBuilder("      |");
            for (int i = 0; i < widths.length; i++) {
                widths[i] = Math.max(1, columns.get(i).name().length());
                for (List<String> row : held) {
                    widths[i] = Math.min(WIDEST, Math.max(widths[i], row.get(i).length()));
                }
                rule.append("-".repeat(widths[i] + 2)).append('+');
                heading.append(' ').append(padded(columns.get(i).name(), widths[i], false)).append(" |");
            }
            StepFiles.print(context, rule.toString());
            StepFiles.print(context, heading.toString());
            StepFiles.print(context, rule.toString());
            long number = count - held.size();
            for (List<String> row : held) {
                StringBuilder line = new StringBuilder(String.format("%5d_|", ++number));
                for (int i = 0; i < widths.length; i++) {
                    SqlColumn column = columns.get(i);
                    boolean right = column.isInteger() || column.sqlType() == SqlColumn.DECIMAL
                            || column.sqlType() == SqlColumn.FLOAT;
                    line.append(' ').append(padded(row.get(i), widths[i], right)).append(" |");
                }
                StepFiles.print(context, line.toString());
            }
            StepFiles.print(context, rule.toString());
            held.clear();
        }

        private static String padded(String text, int width, boolean right) {
            String cut = text.length() > width ? text.substring(0, width) : text;
            String blanks = " ".repeat(width - cut.length());
            return right ? blanks + cut : cut + blanks;
        }
    }

    /** NULL は {@code ?} と書く。 */
    private static String shown(Object value) {
        return switch (value) {
            case null -> "?";
            case BigDecimal decimal -> decimal.toPlainString();
            case byte[] bytes -> HexFormat.of().withUpperCase().formatHex(bytes);
            default -> value.toString().stripTrailing();
        };
    }
}
