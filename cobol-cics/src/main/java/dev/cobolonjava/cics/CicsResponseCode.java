package dev.cobolonjava.cics;

import java.util.Locale;
import java.util.Objects;

/** 初期対応するCICS conditionのDFHRESP数値。 */
public final class CicsResponseCode {

    public static final int NORMAL = 0;
    /**
     * file control の condition。数は CICS TS 6.x「Response codes of EXEC CICS commands」の表による
     * (暫定判断 P-131)。
     */
    public static final int FILENOTFOUND = 12;
    public static final int NOTFND = 13;
    public static final int DUPREC = 14;
    /** 代替索引の経路で読み、同じ代替鍵の record がまだある (暫定判断 P-203)。 */
    public static final int DUPKEY = 15;
    public static final int INVREQ = 16;
    public static final int IOERR = 17;
    public static final int NOSPACE = 18;
    /**
     * browse が file の終わりを越えた。数は CICS TS 6.x の READNEXT の文書による (暫定判断 P-136)。
     * AEIx の abend の並び (AEIS NOTOPEN 19、AEIT ENDFILE、AEIU ILLOGIC 21) とも合う。
     */
    public static final int ENDFILE = 20;
    public static final int ILLOGIC = 21;
    public static final int NOTAUTH = 70;
    /** 受取域が送られたデータより短い (GET CONTAINER)。 */
    public static final int LENGERR = 22;
    public static final int PGMIDERR = 27;
    /**
     * 一時記憶・一時データの condition (暫定判断 P-137)。QIDERR は 6.x の表、QZERO は READQ TD の頁、
     * ITEMERR は READQ TS の頁の数による。
     */
    public static final int QZERO = 23;
    public static final int ITEMERR = 26;
    public static final int QIDERR = 44;
    /**
     * 間隔制御の condition (暫定判断 P-138)。TRANSIDERR は 6.x の表、ENDDATA と ENVDEFERR は RETRIEVE の頁の数による。
     */
    public static final int TRANSIDERR = 28;
    public static final int ENDDATA = 29;
    public static final int ENVDEFERR = 56;
    /** START の TERMID の端末が定義されていない。数は START の頁による (設計 83 §5)。 */
    public static final int TERMIDERR = 11;
    /** 非同期 API の condition (暫定判断 P-140)。数は FETCH ANY / RUN TRANSID の頁による。 */
    public static final int NOTFINISHED = 113;
    public static final int DISABLED = 84;
    /** RECEIVE MAPで送られたfieldが無い。 */
    public static final int MAPFAIL = 36;
    /** ENQの資源を他のtaskが持っていて、待たない指定だった。 */
    public static final int ENQBUSY = 55;
    /** 名前のcontainerがchannelに無い。 */
    public static final int CONTAINERERR = 110;
    /** 名前のchannelが無い。 */
    public static final int CHANNELERR = 122;
    /**
     * SYSID が自 region でも定義した遠隔の system でもない。数は READ / WRITE / START の頁による (設計 85 §4.1)。
     */
    public static final int SYSIDERR = 53;
    /** NOSUSPEND で、record が他の task に持たれている。数は READ / DELETE の頁による (設計 85 §4.2)。 */
    public static final int RECORDBUSY = 101;
    /** 区画外の一時データのキューが閉じている。数は WRITEQ TD / READQ TD の頁による (設計 85 §7.1)。 */
    public static final int NOTOPEN = 19;
    /** generalized ERROR handlerをcondition tableで識別する内部key。EIBRESP値ではない。 */
    static final int ERROR_HANDLER_KEY = Integer.MIN_VALUE;

    private CicsResponseCode() {
    }

    /** 現在保証するcondition名をCICS translatorのDFHRESP値へ変換する。 */
    public static int forCondition(String conditionName) {
        String normalized = Objects.requireNonNull(conditionName, "conditionName")
                .strip().toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "NORMAL" -> NORMAL;
            case "FILENOTFOUND" -> FILENOTFOUND;
            case "NOTFND" -> NOTFND;
            case "DUPREC" -> DUPREC;
            case "INVREQ" -> INVREQ;
            case "IOERR" -> IOERR;
            case "NOSPACE" -> NOSPACE;
            case "ENDFILE" -> ENDFILE;
            case "ILLOGIC" -> ILLOGIC;
            case "NOTAUTH" -> NOTAUTH;
            case "LENGERR" -> LENGERR;
            case "PGMIDERR" -> PGMIDERR;
            case "MAPFAIL" -> MAPFAIL;
            case "QZERO" -> QZERO;
            case "ITEMERR" -> ITEMERR;
            case "QIDERR" -> QIDERR;
            case "TRANSIDERR" -> TRANSIDERR;
            case "ENDDATA" -> ENDDATA;
            case "ENVDEFERR" -> ENVDEFERR;
            case "TERMIDERR" -> TERMIDERR;
            case "NOTFINISHED" -> NOTFINISHED;
            case "DISABLED" -> DISABLED;
            case "ENQBUSY" -> ENQBUSY;
            case "CONTAINERERR" -> CONTAINERERR;
            case "CHANNELERR" -> CHANNELERR;
            case "SYSIDERR" -> SYSIDERR;
            case "RECORDBUSY" -> RECORDBUSY;
            case "NOTOPEN" -> NOTOPEN;
            default -> {
                Integer value = OTHER_CONDITIONS.get(normalized);
                if (value == null) {
                    throw new IllegalArgumentException("unsupported CICS condition name: " + normalized);
                }
                yield value;
            }
        };
    }

    /** この処理系の命令は返さないが、HANDLE CONDITION や DFHRESP に書かれうる condition。Zeus と同じ表である。 */
    private static final java.util.Map<String, Integer> OTHER_CONDITIONS = java.util.Map.ofEntries(
            java.util.Map.entry("RDATT", 2),
            java.util.Map.entry("WRBRK", 3),
            java.util.Map.entry("EOF", 4),
            java.util.Map.entry("EODS", 5),
            java.util.Map.entry("EOC", 6),
            java.util.Map.entry("INBFMH", 7),
            java.util.Map.entry("ENDINPT", 8),
            java.util.Map.entry("NONVAL", 9),
            java.util.Map.entry("NOSTART", 10),
            java.util.Map.entry("DSIDERR", 12),
            java.util.Map.entry("DUPKEY", 15),
            java.util.Map.entry("SIGNAL", 24),
            java.util.Map.entry("QBUSY", 25),
            java.util.Map.entry("INVTSREQ", 30),
            java.util.Map.entry("EXPIRED", 31),
            java.util.Map.entry("RETPAGE", 32),
            java.util.Map.entry("RTEFAIL", 33),
            java.util.Map.entry("RTESOME", 34),
            java.util.Map.entry("TSIOERR", 35),
            java.util.Map.entry("INVERRTERM", 37),
            java.util.Map.entry("INVMPSZ", 38),
            java.util.Map.entry("IGREQID", 39),
            java.util.Map.entry("OVERFLOW", 40),
            java.util.Map.entry("INVLDC", 41),
            java.util.Map.entry("NOSTG", 42),
            java.util.Map.entry("JIDERR", 43),
            java.util.Map.entry("NOJBUFSP", 45),
            java.util.Map.entry("DSSTAT", 46),
            java.util.Map.entry("SELNERR", 47),
            java.util.Map.entry("FUNCERR", 48),
            java.util.Map.entry("UNEXPIN", 49),
            java.util.Map.entry("NOPASSBKRD", 50),
            java.util.Map.entry("NOPASSBKWR", 51),
            java.util.Map.entry("SEGIDERR", 52),
            java.util.Map.entry("ISCINVREQ", 54),
            java.util.Map.entry("IGREQCD", 57),
            java.util.Map.entry("SESSIONERR", 58),
            java.util.Map.entry("SYSBUSY", 59),
            java.util.Map.entry("SESSBUSY", 60),
            java.util.Map.entry("NOTALLOC", 61),
            java.util.Map.entry("CBIDERR", 62),
            java.util.Map.entry("INVEXITREQ", 63),
            java.util.Map.entry("INVPARTNSET", 64),
            java.util.Map.entry("INVPARTN", 65),
            java.util.Map.entry("PARTNFAIL", 66),
            java.util.Map.entry("USERIDERR", 69),
            java.util.Map.entry("VOLIDERR", 71),
            java.util.Map.entry("SUPPRESSED", 72),
            java.util.Map.entry("RESIDERR", 75),
            java.util.Map.entry("NOSPOOL", 80),
            java.util.Map.entry("TERMERR", 81),
            java.util.Map.entry("ROLLEDBACK", 82),
            java.util.Map.entry("END", 83),
            java.util.Map.entry("ALLOCERR", 85),
            java.util.Map.entry("STRELERR", 86),
            java.util.Map.entry("OPENERR", 87),
            java.util.Map.entry("SPOLBUSY", 88),
            java.util.Map.entry("SPOLERR", 89),
            java.util.Map.entry("NODEIDERR", 90),
            java.util.Map.entry("TASKIDERR", 91),
            java.util.Map.entry("TCIDERR", 92),
            java.util.Map.entry("DSNNOTFOUND", 93),
            java.util.Map.entry("LOADING", 94),
            java.util.Map.entry("MODELIDERR", 95),
            java.util.Map.entry("OUTDESCRERR", 96),
            java.util.Map.entry("PARTNERIDERR", 97),
            java.util.Map.entry("PROFILEIDERR", 98),
            java.util.Map.entry("NETNAMEIDERR", 99),
            java.util.Map.entry("LOCKED", 100),
            java.util.Map.entry("UOWNOTFOUND", 102),
            java.util.Map.entry("UOWLNOTFOUND", 103),
            java.util.Map.entry("LINKABEND", 104),
            java.util.Map.entry("CHANGED", 105),
            java.util.Map.entry("PROCESSBUSY", 106),
            java.util.Map.entry("ACTIVITYBUSY", 107),
            java.util.Map.entry("PROCESSERR", 108),
            java.util.Map.entry("ACTIVITYERR", 109),
            java.util.Map.entry("EVENTERR", 111),
            java.util.Map.entry("TOKENERR", 112),
            java.util.Map.entry("POOLERR", 114),
            java.util.Map.entry("TIMERERR", 115),
            java.util.Map.entry("SYMBOLERR", 116),
            java.util.Map.entry("TEMPLATERR", 117),
            java.util.Map.entry("NOTSUPERUSER", 118),
            java.util.Map.entry("CSDERR", 119),
            java.util.Map.entry("DUPRES", 120),
            java.util.Map.entry("RESUNAVAIL", 121),
            java.util.Map.entry("CCSIDERR", 123),
            java.util.Map.entry("TIMEDOUT", 124),
            java.util.Map.entry("CODEPAGEERR", 125),
            java.util.Map.entry("INCOMPLETE", 126),
            java.util.Map.entry("APPNOTFOUND", 127),
            java.util.Map.entry("BUSY", 128));

    /**
     * 処置の無い condition で task が終わるときの abend code (暫定判断 P-201)。
     *
     * <p>code は condition の数の順に並ぶ。1〜26 が AEIA〜AEIZ、27〜36 が AEI0〜AEI9、37〜62 が AEYA〜AEYZ、
     * 63〜72 が AEY0〜AEY9、73〜98 が AEXA〜AEXZ である。その先は確かめていないので空を返す。
     */
    static java.util.Optional<String> abendCode(int response) {
        if (response < 1 || response > 98) {
            return java.util.Optional.empty();
        }
        String code;
        if (response <= 26) {
            code = "AEI" + (char) ('A' + response - 1);
        } else if (response <= 36) {
            code = "AEI" + (char) ('0' + response - 27);
        } else if (response <= 62) {
            code = "AEY" + (char) ('A' + response - 37);
        } else if (response <= 72) {
            code = "AEY" + (char) ('0' + response - 63);
        } else {
            code = "AEX" + (char) ('A' + response - 73);
        }
        return java.util.Optional.of(code);
    }

    /** HANDLE/IGNORE CONDITIONで初期対応するcondition table keyへ変換する。 */
    public static int handlerKey(String conditionName) {
        String normalized = Objects.requireNonNull(conditionName, "conditionName")
                .strip().toUpperCase(Locale.ROOT);
        return "ERROR".equals(normalized) ? ERROR_HANDLER_KEY : forCondition(normalized);
    }
}
