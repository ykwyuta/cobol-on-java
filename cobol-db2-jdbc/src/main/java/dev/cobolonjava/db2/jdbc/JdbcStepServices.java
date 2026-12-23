package dev.cobolonjava.db2.jdbc;

import dev.cobolonjava.db2.Db2Execution;
import dev.cobolonjava.db2.Db2ExecutionProfile;
import dev.cobolonjava.db2.Db2TaskRuntime;
import dev.cobolonjava.db2.UnitOfWorkOptions;
import dev.cobolonjava.runtime.interop.CobolRuntime;
import dev.cobolonjava.runtime.interop.CobolSession;
import dev.cobolonjava.runtime.interop.ProgramCatalog;
import dev.cobolonjava.runtime.interop.RuntimeServices;
import dev.cobolonjava.runtime.interop.StepServiceProvider;
import java.time.Duration;
import java.util.Properties;

/**
 * ジョブのステップへ Db2 の接続を渡す (設計 90 §14、暫定判断 P-205)。
 *
 * <p>接続先はシステムプロパティ {@code cobol.db2.url}、{@code cobol.db2.user}、{@code cobol.db2.password} か、
 * 環境変数 {@code COBOL_DB2_URL}、{@code COBOL_DB2_USER}、{@code COBOL_DB2_PASSWORD} で言う。プロパティが勝つ。
 * URL が無ければ何も渡さない。接続するのは最初の SQL のときなので、Db2 を使わないステップは接続しない。
 */
public final class JdbcStepServices implements StepServiceProvider {

    /** 1 つの UOW の期限。バッチは対話より長く動くので、1 日とする。 */
    private static final Duration TIMEOUT = Duration.ofDays(1);

    @Override
    public StepService open() {
        String url = setting("url");
        if (url == null || url.isBlank()) {
            return null;
        }
        Properties properties = new Properties();
        for (String name : new String[] {"user", "password"}) {
            String value = setting(name);
            if (value != null) {
                properties.setProperty(name, value);
            }
        }
        Db2Execution execution = new Db2Execution(() -> new Db2TaskRuntime(
                new UnitOfWorkOptions(Db2ExecutionProfile.DB2_DRIVER_MANAGED_HOLD, TIMEOUT, false, true),
                new DriverManagedUnitOfWorkPort(new DriverManagerDb2NativeConnectionProvider(url, properties)),
                new DriverManagedSqlExecutor()));
        CobolSession session = CobolRuntime.builder(ProgramCatalog.builder().build()).build().openSession();
        execution.bind(session);
        return new StepService() {
            @Override
            public void register(RuntimeServices.Builder services) {
                services.service(Db2Execution.class, execution);
            }

            @Override
            public void programEnded(boolean abended) {
                execution.endProgram(abended);
            }
        };
    }

    private static String setting(String name) {
        String value = System.getProperty("cobol.db2." + name);
        return value != null ? value : System.getenv("COBOL_DB2_" + name.toUpperCase(java.util.Locale.ROOT));
    }
}
