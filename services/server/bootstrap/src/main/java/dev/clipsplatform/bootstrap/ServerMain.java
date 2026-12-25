package dev.clipsplatform.bootstrap;

// 실행 진입점(clips-server). 사용법:
//   clips-server [--config <파일>]                                       서버를 띄운다
//   clips-server reset-admin-password [--config <파일>]                  최상위 관리자 복구(docs/spec/access.md §4.3.5, AC-R13)
//   clips-server backup create --out <파일> [--config <파일>]            설정 백업(백업 암호는 표준 입력 첫 줄, OP-R13 clips-backup)
//   clips-server backup internal --out <파일> [--config <파일>]          업그레이드 전 내부 백업(장비 키, operations.md §4.6.3)
//   clips-server record-upgrade --from <판> --to <판> --outcome <결과> [--reason <한 줄>] [--config <파일>]
//                                                                        업그레이드·되돌림 결과를 감사에 남긴다(OP-R8, 주체 system)
// 설정 키와 환경 변수는 services/server/bootstrap/README.md §2. 명령들은 root가 비밀 파일을 환경 변수로 넘겨 부른다(deploy/install).

import dev.clipsplatform.data.alerting.SecretBox;
import dev.clipsplatform.platform.audit.AuditActor;
import dev.clipsplatform.platform.audit.AuditEvent;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.audit.AuditOutcome;
import dev.clipsplatform.platform.backup.BackupInfo;
import dev.clipsplatform.platform.backup.Backups;
import dev.clipsplatform.platform.iam.IamService;
import dev.clipsplatform.platform.iam.PasswordHasher;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/** server 프로세스를 띄운다. 종료 신호(SIGTERM·Ctrl+C)를 받으면 정상 종료한다. */
public final class ServerMain {

    private static final System.Logger LOG = System.getLogger(ServerMain.class.getName());

    /** 복구 명령 이름. 제품명을 쓰지 않는다(ADR-0008) — 배포물 이름(clips-server)이 앞에 붙는다. */
    static final String RESET_ADMIN_COMMAND = "reset-admin-password";
    static final String BACKUP_COMMAND = "backup";
    static final String RECORD_UPGRADE_COMMAND = "record-upgrade";

    /** 명령 감사의 주체(사람이 아니라 장비 명령). */
    static final String BACKUP_ACTOR = "clips-backup";
    static final String UPGRADE_ACTOR = "clips-upgrade";

    private static final Set<String> UPGRADE_OUTCOMES = Set.of("succeeded", "rolled_back", "failed");
    private static final Pattern REASON = Pattern.compile("^[^\\p{Cntrl}]{0,512}$");

    private static final String USAGE = "사용법: clips-server [--config <파일>] | clips-server " + RESET_ADMIN_COMMAND
            + " [--config <파일>] | clips-server " + BACKUP_COMMAND + " create|internal --out <파일> [--config <파일>]"
            + " | clips-server " + RECORD_UPGRADE_COMMAND + " --from <판> --to <판> --outcome succeeded|rolled_back|failed"
            + " [--reason <한 줄>] [--config <파일>]";

    private ServerMain() {
    }

    /**
     * @param args 위 사용법
     * @throws Exception 설정이 틀렸거나 기동하지 못했다. 프로세스는 0이 아닌 코드로 끝난다
     */
    public static void main(String[] args) throws Exception {
        long startedNanos = System.nanoTime();
        String command = args.length > 0 && !args[0].startsWith("--") ? args[0] : "";
        switch (command) {
            case "" -> serve(options(args, 0, Set.of("--config")), startedNanos);
            case RESET_ADMIN_COMMAND -> {
                Map<String, String> options = options(args, 1, Set.of("--config"));
                Path file = resetAdminPassword(load(options));
                // 비밀번호는 출력하지 않는다 — root만 읽는 파일에만 있다.
                System.out.println("최상위 관리자 1회용 비밀번호를 " + file + "에 썼다. 첫 로그인에서 바꾼다");
            }
            case BACKUP_COMMAND -> backup(args);
            case RECORD_UPGRADE_COMMAND -> recordUpgrade(load(options(args, 1,
                    Set.of("--config", "--from", "--to", "--outcome", "--reason"))), options(args, 1,
                    Set.of("--config", "--from", "--to", "--outcome", "--reason")));
            default -> throw new IllegalArgumentException(USAGE);
        }
    }

    private static void serve(Map<String, String> options, long startedNanos) throws Exception {
        ServerApplication application = ServerApplication.start(load(options), List.of(), startedNanos);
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
        DataSource source = ConfigStore.postgres(database(config), "server-admin");
        IamService iam = IamService.start(source, new AuditLog(source), Clock.systemUTC(),
                new IamService.Settings(config.iam().initialPasswordFile(), PasswordHasher.PRODUCTION_ITERATIONS));
        return iam.recoverSuperadmin();
    }

    /**
     * 설정 백업 명령. 떠 있는 server와 같은 DB·같은 장비 키를 쓴다(server가 한 번은 떠서 이관을 마쳤어야 한다). 백업 암호는 표준 입력의
     * 첫 줄로만 받는다 — 명령 인자(ps로 보인다)·환경 변수로 받지 않는다.
     */
    private static void backup(String[] args) throws IOException {
        String sub = args.length > 1 ? args[1] : "";
        Map<String, String> options = options(args, 2, Set.of("--config", "--out"));
        Path out = Optional.ofNullable(options.get("--out")).map(Path::of)
                .orElseThrow(() -> new IllegalArgumentException(USAGE));
        ServerConfig config = load(options);
        Clock clock = Clock.systemUTC();
        String key = config.alerting().secretKey().orElseThrow(() -> new IllegalStateException(
                ServerConfig.ALERTING_SECRET_KEY + "가 없다 — 채널·전송 비밀 값을 풀 수 없어 백업을 만들지 않는다"));
        SecretBox secrets = SecretBox.of(key);
        DataSource source = ConfigStore.postgres(database(config), "server-backup");
        Backups backups = BackupAssembly.open(source, config, secrets, clock);
        switch (sub) {
            case "create" -> {
                String typed = readPasswordLine();
                BackupInfo info = backups.createTo(out, typed, Backups.Actor.system(BACKUP_ACTOR));
                System.out.println("설정 백업을 만들었다: " + out + " (ID " + info.id() + ", " + info.sizeBytes() + "바이트)");
            }
            case "internal" -> {
                byte[] deviceKey = Base64.getDecoder().decode(key.strip());
                try {
                    backups.createInternal(out, deviceKey, Backups.Actor.system(UPGRADE_ACTOR));
                } finally {
                    java.util.Arrays.fill(deviceKey, (byte) 0);
                }
                System.out.println("업그레이드 전 내부 백업을 만들었다: " + out);
            }
            default -> throw new IllegalArgumentException(USAGE);
        }
    }

    private static String readPasswordLine() throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line = in.readLine();
        if (line == null) {
            throw new IllegalArgumentException("백업 암호를 표준 입력 첫 줄로 준다");
        }
        return line;
    }

    /** 업그레이드·되돌림 결과 감사(OP-R8). 값은 명령(clips-upgrade)이 준다 — 무늬 밖이면 거절한다. */
    static void recordUpgrade(ServerConfig config, Map<String, String> options) {
        String from = required(options, "--from");
        String to = required(options, "--to");
        String outcome = required(options, "--outcome");
        String reason = options.getOrDefault("--reason", "");
        if (!BackupAssembly.VERSION.matcher(from).matches() || !BackupAssembly.VERSION.matcher(to).matches()
                || !UPGRADE_OUTCOMES.contains(outcome) || !REASON.matcher(reason).matches()) {
            throw new IllegalArgumentException(USAGE);
        }
        DataSource source = ConfigStore.postgres(database(config), "server-upgrade");
        AuditLog audit = new AuditLog(source);
        Map<String, String> detail = new LinkedHashMap<>();
        detail.put("from_version", from);
        detail.put("to_version", to);
        detail.put("outcome", outcome);
        detail.put("reason", reason);
        StringBuilder json = new StringBuilder("{");
        detail.forEach((name, value) -> json.append(json.length() > 1 ? "," : "").append('"').append(name)
                .append("\":\"").append(value.replace("\\", "\\\\").replace("\"", "\\\"")).append('"'));
        json.append('}');
        audit.record(new AuditEvent(audit.newEventId(), Instant.now(), AuditActor.system(UPGRADE_ACTOR),
                "platform:system:upgrade", Optional.of("release"), Optional.of(to), Optional.empty(), 0,
                OptionalLong.empty(), outcome.equals("succeeded") ? AuditOutcome.SUCCESS : AuditOutcome.FAILURE,
                outcome.equals("succeeded") ? Optional.empty() : Optional.of(reason.isEmpty() ? outcome : reason),
                Optional.of(new AuditEvent.AuditChange(Optional.empty(), Optional.of(json.toString()), List.of())),
                Optional.empty(), Optional.empty()));
        System.out.println("업그레이드 결과를 감사에 남겼다: " + from + " → " + to + " " + outcome);
    }

    private static String required(Map<String, String> options, String name) {
        String value = options.get(name);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException(USAGE);
        }
        return value;
    }

    private static ServerConfig.DatabaseSettings database(ServerConfig config) {
        return config.database().orElseThrow(() -> new IllegalStateException(
                "PostgreSQL이 설정되지 않았다(" + ServerConfig.DB_URL + ") — 설정 저장소가 없다"));
    }

    private static ServerConfig load(Map<String, String> options) throws IOException {
        return ServerConfig.load(Optional.ofNullable(options.get("--config")).map(Path::of), System.getenv());
    }

    /** {@code --이름 값} 쌍. 모르는 이름·짝 없는 값·같은 이름 두 번은 사용법 오류. */
    static Map<String, String> options(String[] args, int from, Set<String> allowed) {
        Map<String, String> options = new LinkedHashMap<>();
        for (int i = from; i < args.length; i += 2) {
            if (!allowed.contains(args[i]) || i + 1 >= args.length || options.put(args[i], args[i + 1]) != null) {
                throw new IllegalArgumentException(USAGE);
            }
        }
        return options;
    }
}
