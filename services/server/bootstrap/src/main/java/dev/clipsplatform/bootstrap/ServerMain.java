package dev.clipsplatform.bootstrap;

// 실행 진입점(clips-server). 사용법:
//   clips-server [--config <파일>]                         서버를 띄운다
//   clips-server reset-admin-password [--config <파일>]    최상위 관리자 복구(docs/spec/access.md §4.3.5, AC-R13)
// 설정 키와 환경 변수는 services/server/bootstrap/README.md §2.

import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.iam.IamService;
import dev.clipsplatform.platform.iam.PasswordHasher;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import javax.sql.DataSource;

/** server 프로세스를 띄운다. 종료 신호(SIGTERM·Ctrl+C)를 받으면 정상 종료한다. */
public final class ServerMain {

    private static final System.Logger LOG = System.getLogger(ServerMain.class.getName());

    /** 복구 명령 이름. 제품명을 쓰지 않는다(ADR-0008) — 배포물 이름(clips-server)이 앞에 붙는다. */
    static final String RESET_ADMIN_COMMAND = "reset-admin-password";

    private static final String USAGE = "사용법: clips-server [--config <파일>] | clips-server " + RESET_ADMIN_COMMAND
            + " [--config <파일>]";

    private ServerMain() {
    }

    /**
     * @param args {@code [reset-admin-password] [--config <파일>]}
     * @throws Exception 설정이 틀렸거나 기동하지 못했다. 프로세스는 0이 아닌 코드로 끝난다
     */
    public static void main(String[] args) throws Exception {
        long startedNanos = System.nanoTime();
        boolean reset = args.length > 0 && RESET_ADMIN_COMMAND.equals(args[0]);
        String[] rest = reset ? Arrays.copyOfRange(args, 1, args.length) : args;
        ServerConfig config = ServerConfig.load(configPath(rest), System.getenv());
        if (reset) {
            Path file = resetAdminPassword(config);
            // 비밀번호는 출력하지 않는다 — root만 읽는 파일에만 있다.
            System.out.println("최상위 관리자 1회용 비밀번호를 " + file + "에 썼다. 첫 로그인에서 바꾼다");
            return;
        }
        ServerApplication application = ServerApplication.start(config, List.of(), startedNanos);
        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("server-shutdown").unstarted(() -> {
            LOG.log(System.Logger.Level.INFO, "종료 신호를 받았다. 진행 중인 요청을 기다린 뒤 닫는다");
            application.close();
            stopped.countDown();
        }));
        // HttpServer의 스레드는 데몬이 아니지만, 종료 훅이 끝날 때까지 main이 살아 있게 명시적으로 기다린다.
        stopped.await();
    }

    /**
     * 복구 명령(AC-R13): 최상위 관리자에게 새 1회용 비밀번호를 주고 잠금을 풀고 세션을 끊는다. 감사(주체 system, "로컬 복구").
     *
     * <p>어플라이언스의 root가 실행한다는 전제다 — 파일 권한(0600)과 소유자가 그것을 지킨다. 서버가 떠 있어도 된다:
     * 떠 있는 서버의 세션 캐시는 30초 안에 DB를 다시 읽어 끊긴 세션을 버린다(IamService.REVALIDATE_AFTER).
     *
     * @return 1회용 비밀번호 파일
     * @throws IllegalStateException PostgreSQL이 설정되지 않았다
     */
    static Path resetAdminPassword(ServerConfig config) {
        ServerConfig.DatabaseSettings database = config.database().orElseThrow(() -> new IllegalStateException(
                "PostgreSQL이 설정되지 않았다(" + ServerConfig.DB_URL + ") — 계정 저장소가 없다"));
        DataSource source = ConfigStore.postgres(database, "server-admin");
        IamService iam = IamService.start(source, new AuditLog(source), Clock.systemUTC(),
                new IamService.Settings(config.iam().initialPasswordFile(), PasswordHasher.PRODUCTION_ITERATIONS));
        return iam.recoverSuperadmin();
    }

    private static Optional<Path> configPath(String[] args) {
        if (args.length == 0) {
            return Optional.empty();
        }
        if (args.length == 2 && "--config".equals(args[0])) {
            return Optional.of(Path.of(args[1]));
        }
        throw new IllegalArgumentException(USAGE);
    }
}
