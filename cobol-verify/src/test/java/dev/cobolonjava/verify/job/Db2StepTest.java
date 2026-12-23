package dev.cobolonjava.verify.job;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.cobolonjava.job.JobRunner;
import dev.cobolonjava.job.jcl.Jcl;
import dev.cobolonjava.runtime.codepage.CodePages;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** ジョブから Db2 の付属プログラムと EXEC SQL を使う (設計 90 §14、暫定判断 P-205)。データベースは H2 で代える。 */
@Tag("V1")
class Db2StepTest {

    @TempDir
    Path directory;

    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private String url;
    private Connection connection;

    @BeforeEach
    void open() throws SQLException {
        url = "jdbc:h2:mem:" + UUID.randomUUID();
        connection = DriverManager.getConnection(url);
        System.setProperty("cobol.db2.url", url);
        execute("create table emp(id int not null, name varchar(10), code char(3) not null, pay decimal(7,2),"
                + " hired date, rate double precision)");
    }

    @AfterEach
    void close() throws SQLException {
        System.clearProperty("cobol.db2.url");
        connection.close();
    }

    private void execute(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private List<String> rows() throws SQLException {
        List<String> out = new ArrayList<>();
        try (Statement statement = connection.createStatement();
                ResultSet found = statement.executeQuery("select * from emp order by id")) {
            while (found.next()) {
                StringBuilder row = new StringBuilder();
                for (int i = 1; i <= 6; i++) {
                    row.append(i == 1 ? "" : "|").append(found.getString(i));
                }
                out.add(row.toString());
            }
        }
        return out;
    }

    private JobRunner.Result run(String... cards) {
        Jcl.Result parsed = Jcl.read(String.join("\n", cards) + "\n");
        assertTrue(parsed.diagnostics().isEmpty(), () -> parsed.diagnostics().toString());
        output.reset();
        return JobRunner.at(directory.resolve("work"), getClass().getClassLoader(), output)
                .withBase(directory).run(parsed.job());
    }

    /** TSO で付属プログラムを 1 本動かすジョブ。 */
    private int tso(String command, String[] dd, String... sysin) {
        List<String> cards = new ArrayList<>(List.of("//SQL      JOB  (ACCT)", "//S        EXEC PGM=IKJEFT01",
                "//SYSTSPRT DD   SYSOUT=*", "//SYSPRINT DD   SYSOUT=*", "//SYSTSIN  DD   *", " DSN SYSTEM(DB2P)",
                " " + command, " END", "/*"));
        cards.addAll(List.of(dd));
        cards.add("//SYSIN    DD   *");
        cards.addAll(List.of(sysin));
        return run(cards.toArray(String[]::new)).step("S").returnCode();
    }

    private String log() {
        return output.toString(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("DSNTEP2は文を順に行って表を書き、誤りがなければ確定、あれば8で戻す。DSNTIADは問合せを断る")
    void runsSqlScripts() throws SQLException {
        String[] none = {};
        assertEquals(0, tso("RUN PROGRAM(DSNTEP2) PLAN(DSNTEP12) PARMS('/ALIGN(MID)')", none,
                "-- COMMENT ; NOT A STATEMENT",
                "INSERT INTO EMP VALUES (1, 'A;B', 'X01', 12.50,",
                "  DATE '2026-01-02', 1.5);",
                "INSERT INTO EMP VALUES (2, NULL, 'X02', NULL, NULL, NULL);",
                "SELECT ID, NAME, PAY FROM EMP ORDER BY ID;",
                "--#SET TERMINATOR @",
                "DELETE FROM EMP WHERE ID = 99@"), log());
        assertTrue(log().contains("|  1 | A;B  | 12.50 |"), log());
        assertTrue(log().contains("|  2 | ?    |     ? |"), log());
        assertTrue(log().contains("SUCCESSFUL RETRIEVAL OF 2 ROW(S)"), log());
        assertEquals(2, rows().size());

        assertEquals(8, tso("RUN PROGRAM(DSNTIAD) PLAN(DSNTIA12)", none,
                "DELETE FROM EMP;", "DELETE FROM NOWHERE;"), log());
        assertEquals(2, rows().size(), "an error backs out the script");
        assertEquals(0, tso("RUN PROGRAM(DSNTIAD) PLAN(DSNTIA12) PARMS('RC0')", none, "DELETE FROM NOWHERE;"), log());
        assertEquals(8, tso("RUN PROGRAM(DSNTIAD) PLAN(DSNTIA12)", none, "SELECT * FROM EMP;"), log());
    }

    @Test
    @DisplayName("DSNTIAULのレコードとSYSPUNCHのLOAD文を、そのままDSNUTILBへ渡すと元の行に戻る")
    void unloadsAndLoads() throws Exception {
        execute("insert into emp values (1, 'ALICE', 'X01', 12.50, date '2026-01-02', 1.5),"
                + " (-2, null, 'X''2', -0.01, null, null)");
        List<String> before = rows();
        assertEquals(0, tso("RUN PROGRAM(DSNTIAUL) PLAN(DSNTIB12)", new String[] {
            "//SYSREC00 DD   DSN=EMP.DATA,DISP=(NEW,CATLG),SPACE=(TRK,(5,5))",
            "//SYSPUNCH DD   DSN=EMP.LOAD,DISP=(NEW,CATLG),SPACE=(TRK,(5,5))"}, "EMP ORDER BY ID DESC"), log());
        byte[] data = Files.readAllBytes(directory.resolve("EMP.DATA"));
        // INTEGER 4、VARCHAR(10) 12+1、CHAR(3) 3、DECIMAL(7,2) 4+1、DATE 10+1、FLOAT 8+1
        assertEquals(2 * 45, data.length);
        assertArrayEquals(new byte[] {0, 0, 0, 1, 0, 5}, Arrays.copyOf(data, 6));
        assertEquals("ALICE", CodePages.DEFAULT.decode(Arrays.copyOfRange(data, 6, 11)));
        assertArrayEquals(new byte[] {0, 0x01, 0x25, 0x0C, 0}, Arrays.copyOfRange(data, 20, 25).length == 5
                ? new byte[] {data[20], data[21], data[22], data[23], data[24]} : null);
        assertEquals(0x6F, data[45 + 16]);

        String load = "//L JOB\n//L EXEC PGM=DSNUTILB,PARM='DB2P,LOADEMP'\n//SYSPRINT DD SYSOUT=*\n"
                + "//SYSREC00 DD DSN=EMP.DATA,DISP=SHR\n//SYSIN DD DSN=EMP.LOAD,DISP=SHR";
        execute("delete from emp");
        assertEquals(0, run(load.split("\n")).step("L").returnCode(), log());
        assertEquals(before, rows());
        assertTrue(log().contains("NUMBER OF RECORDS=2 FOR TABLE EMP"), log());
    }

    private int utility(String[] dd, String... sysin) {
        List<String> cards = new ArrayList<>(List.of("//LOAD     JOB  (ACCT)",
                "//L        EXEC PGM=DSNUTILB,PARM='DB2P,U'", "//SYSPRINT DD   SYSOUT=*"));
        cards.addAll(List.of(dd));
        cards.add("//SYSIN    DD   *");
        cards.addAll(List.of(sysin));
        return run(cards.toArray(String[]::new)).step("L").returnCode();
    }

    @Test
    @DisplayName("LOADは区切り付きのデータを入れ、入らないレコードをDISCARDDNへ書いて4を返す。空でない表は8")
    void loadsDelimitedRecords() throws SQLException, IOException {
        execute("alter table emp add primary key(id)");
        String[] data = {
            "//SYSDISC  DD   DSN=EMP.DISC,DISP=(NEW,CATLG),SPACE=(TRK,(1,1))",
            "//SYSREC   DD   *",
            "1,\"SMITH, \"\"J\"\"\",A01,100.5,2026-01-02,1E1",
            "2,,A02,,,",
            "X,BAD,A03,1,,",
            "2,DUP,A04,2,,",
            "3,OK,A05"};
        assertEquals(4, utility(data, "LOAD DATA INDDN(SYSREC)".replace("(", " ").replace(")", ""),
                "  DISCARDDN SYSDISC REPLACE LOG NO",
                "  FORMAT DELIMITED COLDEL ',' CHARDEL '\"' DECPT '.'",
                "  INTO TABLE EMP",
                "  (ID INTEGER, NAME CHAR, CODE CHAR, PAY DECIMAL,",
                "   HIRED DATE EXTERNAL, RATE FLOAT)"), log());
        assertEquals(List.of("1|SMITH, \"J\"|A01|100.50|2026-01-02|10.0", "2|null|A02|null|null|null",
                "3|OK|A05|null|null|null"), rows());
        assertEquals("X,BAD,A03,1,,\n2,DUP,A04,2,,\n",
                CodePages.DEFAULT.decode(Files.readAllBytes(directory.resolve("EMP.DISC"))));

        String[] one = {"//SYSREC   DD   *", "0004XYZ 12"};
        String[] fields = {" INTO TABLE EMP (ID POSITION(1:4) INTEGER EXTERNAL,",
            "  CODE POSITION(5) CHAR(3),",
            "  PAY POSITION(*+1) DECIMAL EXTERNAL(2,1) NULLIF CODE='ABC')"};
        assertEquals(8, utility(one, "LOAD DATA", fields[0], fields[1], fields[2]), log());
        assertEquals(3, rows().size());
        assertEquals(0, utility(one, "LOAD DATA RESUME YES", fields[0], fields[1], fields[2]), log());
        assertEquals("4|null|XYZ|1.20|null|null", rows().get(3));

        assertEquals(8, utility(one, "REORG TABLESPACE A.B"), log());
        assertEquals(8, utility(one, "LOAD DATA RESUME YES INTO TABLE EMP WHEN (1)='0' (ID INTEGER)"), log());
    }

    @Test
    @DisplayName("翻訳したEXEC SQLのプログラムがDSNのRUNで動き、正常に終われば確定、異常終了なら戻る")
    void runsCompiledSqlPrograms() throws SQLException {
        String[] program = {
            "       IDENTIFICATION DIVISION.",
            "       PROGRAM-ID. ADDEMP.",
            "       DATA DIVISION.",
            "       WORKING-STORAGE SECTION.",
            "           EXEC SQL INCLUDE SQLCA END-EXEC.",
            "       01  WS-ID PIC S9(9) COMP VALUE 7.",
            "       01  WS-Z PIC 9 VALUE 0.",
            "       PROCEDURE DIVISION.",
            "           EXEC SQL",
            "             INSERT INTO EMP (ID, CODE) VALUES (:WS-ID, 'NEW')",
            "           END-EXEC.",
            "           DISPLAY 'SQLCODE ' SQLCODE.",
            "           GOBACK."};
        List<String> cards = new ArrayList<>(List.of("//SQLPGM   JOB  (ACCT)", "//C        EXEC PGM=IGYCRCTL",
                "//SYSPRINT DD   SYSOUT=*", "//SYSLIN   DD   DSN=&&OBJ,DISP=(NEW,PASS)", "//SYSIN    DD   *"));
        cards.addAll(List.of(program));
        cards.addAll(List.of("/*", "//L        EXEC PGM=IEWL", "//SYSPRINT DD   SYSOUT=*",
                "//SYSLIN   DD   DSN=&&OBJ,DISP=(OLD,DELETE)",
                "//SYSLMOD  DD   DSN=APP.LOAD(ADDEMP),DISP=(NEW,CATLG),SPACE=(TRK,(1,1,1))",
                "//G        EXEC PGM=IKJEFT01", "//STEPLIB  DD   DSN=APP.LOAD,DISP=SHR",
                "//SYSTSPRT DD   SYSOUT=*", "//SYSOUT   DD   SYSOUT=*", "//SYSTSIN  DD   *",
                " DSN SYSTEM(DB2P)", " RUN PROGRAM(ADDEMP) PLAN(P)", " RUN PROGRAM(NOSUCH) PLAN(P)", " END"));
        JobRunner.Result result = run(cards.toArray(String[]::new));
        assertEquals(0, result.step("L").returnCode(), log());
        assertEquals(JobRunner.Status.ABENDED, result.step("G").status(), log());
        assertEquals(List.of("7|null|NEW|null|null|null"), rows());
    }

    @Test
    @DisplayName("接続先を言わなければ12で終わる")
    void needsAConnection() {
        System.clearProperty("cobol.db2.url");
        assertEquals(12, tso("RUN PROGRAM(DSNTEP2) PLAN(P)", new String[] {}, "SELECT 1 FROM EMP;"), log());
        assertTrue(log().contains("NO DB2 CONNECTION"), log());
    }
}
