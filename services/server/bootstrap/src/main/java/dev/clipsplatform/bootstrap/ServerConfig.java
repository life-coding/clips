package dev.clipsplatform.bootstrap;

// server 프로세스 설정. 파일(java.util.Properties 형식) + 환경 변수 덮어쓰기. 키 이름은 ADR-0008(계층·도메인 네임스페이스).
// 키 표와 우선순위는 services/server/bootstrap/README.md §2.

import dev.clipsplatform.app.visibility.ops.OpsSettings;
import dev.clipsplatform.app.visibility.ops.ScrapeTarget;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.platform.internalauth.InternalToken;
import java.net.URI;
import java.net.URISyntaxException;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * 검증을 마친 설정.
 *
 * <p><b>비밀값은 환경 변수로만 받는다.</b> {@value #CLICKHOUSE_PASSWORD_KEY}가 파일에 있으면 시작을 거절한다
 * (docs/coding-rules.md §3.4: 비밀번호가 설정 파일·저장소에 남지 않게). 이 객체를 통째로 로그에 찍어도 비밀값이
 * 나오지 않도록 {@link #toString()}은 비밀값을 담지 않는다.
 *
 * <p>불변이고 스레드 안전하다.
 */
public final class ServerConfig {

    /** 비밀값 키. 환경 변수 {@code DATA_STORE_CLICKHOUSE_PASSWORD}로만 받는다. */
    public static final String CLICKHOUSE_PASSWORD_KEY = "data.store.clickhouse.password";

    static final String HTTP_HOST = "platform.http.host";
    static final String HTTP_PORT = "platform.http.port";
    static final String HTTP_MAX_REQUEST_BYTES = "platform.http.max-request-bytes";
    static final String HTTP_SHUTDOWN_GRACE = "platform.http.shutdown-grace";
    static final String ENGINES = "data.query.engines";
    static final String LUCENE_URL = "data.query.engines.lucene.url";
    static final String LIMIT_MAX_ROWS = "data.query.limits.max-rows";
    static final String LIMIT_MAX_SCANNED_ROWS = "data.query.limits.max-scanned-rows";
    static final String LIMIT_MAX_BYTES = "data.query.limits.max-bytes";
    static final String LIMIT_TIMEOUT = "data.query.limits.timeout";
    static final String LIMIT_MAX_FILTER_DEPTH = "data.query.limits.max-filter-depth";

    /**
     * 내보내기 결과 파일을 둘 디렉터리 (SS-D18).
     *
     * <p>ClickHouse·Journal과 다른 경로여야 한다 — 최대 1 GiB가 동시 실행 수만큼 쌓이므로 저장소가 쓸
     * 디스크를 먹으면 안 되고, 디스크 계획(결정 D5)에서 따로 잡아야 한다.
     */
    static final String EXPORT_DIR = "data.query.export.dir";

    /** 내보내기 기본 경로. 저장소·Journal과 섞이지 않는 자리다. */
    private static final String DEFAULT_EXPORT_DIR = "./data/export";

    /**
     * 보고서 결과 파일 영역(report.md §4.7, 작업 H38). 내보내기와 따로다 — 내보내기는 7일·1 GiB, 보고서는 1년·영역 5 GiB라 정리 규칙이 다르다.
     */
    static final String REPORT_DIR = "data.report.dir";
    private static final String DEFAULT_REPORT_DIR = "./data/report";
    /** 보고서 파일 보관 일수(RP-D7 1년). */
    static final String REPORT_KEEP_DAYS = "data.report.keep-days";
    /** 보고서 영역 전체 상한 바이트(RP-D7 5 GiB). 넘으면 오래된 파일부터 지운다. */
    static final String REPORT_MAX_STORE_BYTES = "data.report.max-store-bytes";
    /** 메일 첨부 합계 상한 바이트(RP-D5 10 MiB, 원본 크기). 넘으면 첨부 없이 링크만. */
    static final String REPORT_ATTACHMENT_MAX_BYTES = "data.report.attachment-max-bytes";
    /**
     * 시스템 시간대(RP-N9·RP-D3 — 설치 때 정한다, 기본 Asia/Seoul). 예약 시각·달력 기간(어제·지난주·지난달)을 이 값으로 센다.
     * IANA 이름만 받는다.
     */
    static final String TIME_ZONE = "platform.time.zone";
    static final String LIMIT_MAX_FILTER_NODES = "data.query.limits.max-filter-nodes";
    /** 설정 백업 보관 디렉터리(operations.md §4.2 /var/lib/clips/backup, 작업 OP2). */
    static final String BACKUP_DIR = "platform.backup.dir";
    private static final String DEFAULT_BACKUP_DIR = "./data/backup";
    /** 장비에 남기는 설정 백업 수(§4.6 "최근 N개" — N은 정해지지 않아 10으로 둔다, 추정). */
    static final String BACKUP_KEEP = "platform.backup.keep";
    static final int DEFAULT_BACKUP_KEEP = 10;
    /** 참고 사본으로 넣을 설정 파일(쉼표 목록, OP-Q7 — 복원하지 않는다). 비밀 파일(/etc/clips/secrets)을 넣지 않는다. */
    static final String BACKUP_REFERENCE_FILES = "platform.backup.reference_files";
    /** 시스템 정보(system.yaml SystemInfo)가 읽는 설치 파일. 비면 그 칸은 null이다(개발 실행). */
    static final String SYSTEM_VERSION_FILE = "platform.system.version_file";
    static final String SYSTEM_PROFILE_FILE = "platform.system.profile_file";
    static final String SYSTEM_JOURNAL_FILE = "platform.system.journal_file";
    static final String SYSTEM_UPGRADE_RESULT_FILE = "platform.system.upgrade_result_file";
    static final String LIMIT_MAX_DSL_LENGTH = "data.query.limits.max-dsl-length";
    static final String OPS_TARGETS = "app.visibility.ops.targets";
    static final String OPS_INTERVAL = "app.visibility.ops.interval";
    static final String OPS_SCRAPE_TIMEOUT = "app.visibility.ops.scrape-timeout";
    static final String OPS_STALE_AFTER = "app.visibility.ops.stale-after";
    static final String OPS_HISTORY = "app.visibility.ops.history";
    static final String OPS_STREAM_MAX_CLIENTS = "app.visibility.ops.stream.max-clients";
    static final String OPS_STREAM_WRITE_TIMEOUT = "app.visibility.ops.stream.write-timeout";
    static final String OPS_LOADGEN_ENABLED = "app.visibility.ops.loadgen.enabled";
    static final String OPS_LOADGEN_URL = "app.visibility.ops.loadgen.url";
    static final String OPS_LOADGEN_TIMEOUT = "app.visibility.ops.loadgen.timeout";
    // 수신 설정(S5·H9). 키 이름은 spec이 정한 것을 그대로 쓴다(ingest-config.yaml "상한", device-registry.yaml).
    static final String HTTP_INTERNAL_PORT = "platform.http.internal_port";
    static final String DB_URL = "platform.db.postgresql.url";
    static final String DB_USER = "platform.db.postgresql.user";
    static final String DB_MAX_CONNECTIONS = "platform.db.postgresql.max_connections";
    static final String MAX_DEVICES = "device.registry.max_devices";
    static final String MAX_LISTENERS = "data.ingest.listeners.max";
    static final String SEED_FILE = "data.ingest.config.seed_file";
    static final String DEVICE_STALE_AFTER = "data.ingest.device_status.stale_after";

    /** 비밀값 키. 환경 변수 {@code PLATFORM_DB_POSTGRESQL_PASSWORD}로만 받는다. */
    public static final String DB_PASSWORD_KEY = "platform.db.postgresql.password";

    /**
     * 알람 채널 비밀 값(SMTP 비밀번호, Webhook 서명 키) 암호화 키(H30, AL-N9). Base64 32바이트. 비밀값이라 환경 변수
     * {@code DATA_ALERTING_SECRET_KEY}로만 받는다. 없으면 프로세스 동안만 쓰는 임시 키다(AlertingAssembly 경고).
     */
    public static final String ALERTING_SECRET_KEY = "data.alerting.secret_key";

    /** 켜진 전송 규칙 상한(FW-D4, 기본 8 — 측정 뒤 조정). */
    static final String FORWARDING_MAX_ENABLED_RULES = "data.forwarding.max_enabled_rules";

    /**
     * forwarder 내부 포트 {@code http://host:port}(forwarding.yaml runForwardPreview servers, 기본 127.0.0.1:9401). 비우면
     * forwarder를 쓰지 않는 구성이다 — 미리 보기·테스트 전송은 503, 전송 상태는 not_configured.
     */
    static final String FORWARDING_FORWARDER_URL = "data.forwarding.forwarder_url";

    /** 콘솔 주소(alerting.yaml AlertNotice.console_url). 없으면 통지 본문의 console_url이 null이다. */
    static final String HTTP_PUBLIC_URL = "platform.http.public_url";

    /**
     * 콘솔 정적 파일(web 빌드 결과) 디렉터리(operations.md §5 T9). 주면 API와 같은 포트·출처로 화면을 내준다 — 설치물은
     * {@code /opt/clips/current/console}. 없으면 내주지 않는다(개발은 vite 개발 서버가 /api를 이 server로 넘긴다).
     */
    static final String HTTP_STATIC_DIR = "platform.http.static_dir";

    /**
     * 개발 편의용 인증 우회(작업 P3). {@code true}면 로그인 없이 모든 경로를 개발용 사용자로 연다. <b>기본은 꺼짐</b>이고,
     * 루프백이 아닌 주소에 바인딩하면서 켜면 기동을 거절한다 — 같은 망의 누구나 모든 것을 하게 되므로.
     */
    static final String IAM_DEVELOPMENT_NO_AUTH = "platform.iam.development_bypass";

    /** 최상위 관리자 1회용 비밀번호 파일(docs/spec/access.md §4.3.5). 설치(D-a)가 {@code /etc/<패키지>/...}로 정한다. */
    static final String IAM_INITIAL_PASSWORD_FILE = "platform.iam.initial_password_file";

    /**
     * 상태를 바꾸는 요청에 받아 줄 {@code Origin}(CSRF, AC-N4). 쉼표로 가른 {@code scheme://host[:port]}. 비우면 요청의
     * {@code Host}와 같은 출처와 {@value #HTTP_PUBLIC_URL}의 출처만 받는다. 개발 콘솔(vite :5175)처럼 다른 출처에서 부를 때 쓴다.
     */
    static final String IAM_ALLOWED_ORIGINS = "platform.iam.allowed_origins";

    /** 1회용 비밀번호 파일 기본 경로. 개발 실행용이다 — 설치는 root 전용 경로로 바꾼다(D-a). */
    private static final String DEFAULT_INITIAL_PASSWORD_FILE = "./data/initial-admin-password";

    /**
     * 감사 본체(ClickHouse {@code audit_event}) 계정 (작업 P4, docs/spec/access.md §4.4.4 "권한"). 비면 {@code data.store.clickhouse.*}의
     * 계정·DB를 쓴다 — 그 계정은 표를 지울 수 있으므로 기동 로그에 경고한다. 계정을 주면 그 계정이 {@code INSERT}·{@code SELECT}
     * 말고 다른 권한을 가졌을 때 기동을 멈춘다(AC-N9).
     */
    static final String AUDIT_CH_DATABASE = "platform.audit.clickhouse.database";
    static final String AUDIT_CH_USER = "platform.audit.clickhouse.user";
    public static final String AUDIT_CH_PASSWORD_KEY = "platform.audit.clickhouse.password";
    /**
     * 앞 판의 감사 관리 계정 키(표 만들기·보관 기간 바꾸기). <b>server는 받지 않는다</b>(FX5) — 그 계정이 있으면 server가 뚫렸을 때 보관
     * 기간을 줄여 감사를 지울 수 있다. 그 일은 root의 clips-audit-upkeep이 하고, 비밀번호는 root 전용 파일에만 있다. 남아 있으면
     * 기동을 거절해 업그레이드가 옮기지 못한 것을 바로 드러낸다.
     */
    private static final List<String> REFUSED_AUDIT_ADMIN_KEYS = List.of("platform.audit.clickhouse.admin_user",
            "platform.audit.clickhouse.admin_password");

    /** 저장소 엔진 설정 접두어. 이 밑의 키는 엔진 모듈이 검증한다(모르는 키를 거절한다). */
    static final String STORE_PREFIX = "data.store.";

    /** bootstrap이 검증하는 접두어. 이 밑의 모르는 키는 오타로 보고 거절한다. */
    private static final List<String> OWN_PREFIXES = List.of("platform.http.", "data.query.", "app.visibility.ops.",
            "platform.db.", "device.registry.", "data.ingest.", "data.alerting.", "platform.iam.", "data.forwarding.",
            "data.report.", "platform.time.", "platform.backup.", "platform.system.", "platform.audit.",
            // 내부 토큰(FX10)은 환경 변수로만 받는다 — 이 밑의 키가 파일에 있으면 모르는 키로 거절한다.
            "platform.internal.");

    private static final Set<String> KNOWN_KEYS = Set.of(HTTP_HOST, HTTP_PORT, HTTP_MAX_REQUEST_BYTES,
            HTTP_SHUTDOWN_GRACE, ENGINES, LUCENE_URL, LIMIT_MAX_ROWS, LIMIT_MAX_SCANNED_ROWS, LIMIT_MAX_BYTES,
            LIMIT_TIMEOUT, LIMIT_MAX_FILTER_DEPTH, LIMIT_MAX_FILTER_NODES, LIMIT_MAX_DSL_LENGTH, OPS_TARGETS,
            OPS_INTERVAL, OPS_SCRAPE_TIMEOUT, OPS_STALE_AFTER, OPS_HISTORY, OPS_STREAM_MAX_CLIENTS,
            OPS_STREAM_WRITE_TIMEOUT, OPS_LOADGEN_ENABLED, OPS_LOADGEN_URL, OPS_LOADGEN_TIMEOUT,
            HTTP_INTERNAL_PORT, DB_URL, DB_USER, DB_PASSWORD_KEY, DB_MAX_CONNECTIONS, MAX_DEVICES, MAX_LISTENERS,
            SEED_FILE, DEVICE_STALE_AFTER, EXPORT_DIR, ALERTING_SECRET_KEY, HTTP_PUBLIC_URL, IAM_DEVELOPMENT_NO_AUTH,
            IAM_INITIAL_PASSWORD_FILE, IAM_ALLOWED_ORIGINS, FORWARDING_MAX_ENABLED_RULES, FORWARDING_FORWARDER_URL,
            REPORT_DIR, REPORT_KEEP_DAYS, REPORT_MAX_STORE_BYTES, REPORT_ATTACHMENT_MAX_BYTES, TIME_ZONE, HTTP_STATIC_DIR,
            BACKUP_DIR, BACKUP_KEEP, BACKUP_REFERENCE_FILES, SYSTEM_VERSION_FILE, SYSTEM_PROFILE_FILE, SYSTEM_JOURNAL_FILE,
            SYSTEM_UPGRADE_RESULT_FILE, AUDIT_CH_DATABASE, AUDIT_CH_USER, AUDIT_CH_PASSWORD_KEY);

    /** spec ingest-config.yaml: server 내부 전용 포트 기본값(루프백 바인드). */
    static final int DEFAULT_INTERNAL_PORT = 8081;

    /**
     * server가 PostgreSQL에 여는 연결 상한. 공유 PostgreSQL의 max_connections(120, deploy/compose)를 여러 흐름이 나눠 쓰고,
     * 설정 API는 관리자 몇 명의 요청과 LISTEN 연결 하나라 이 정도면 충분하다.
     */
    static final int DEFAULT_DB_MAX_CONNECTIONS = 8;

    /** 기본 바인딩은 루프백이다. v0에는 인증이 없다 (H4 결정). */
    static final String DEFAULT_HOST = "127.0.0.1";

    /** web/README.md §6의 예시 주소(`VITE_PROXY_TARGET=http://<clips-server>:8080`)와 맞춘다. */
    static final int DEFAULT_PORT = 8080;

    /**
     * 요청 본문 상한 기본값 1 MiB. 근거: 가장 큰 정상 요청은 IR 직접 전달인데, 필터 노드 상한(1024)과 {@code in}
     * 값 상한(4096, spec/ir)을 꽉 채워도 수백 KB다. DSL은 8192자다.
     */
    static final int DEFAULT_MAX_REQUEST_BYTES = 1 << 20;

    /** 본문 상한을 아무리 올려도 이 값을 넘지 못한다. 요청 하나가 힙을 차지하는 양의 상한이다. */
    static final int MAX_REQUEST_BYTES_CEILING = 64 << 20;

    /**
     * 설정으로 내릴 수 있는 하한 1 MiB. data-query.yaml "요청 본문 상한": 기본값보다 작게 잡으면 정상 요청(최대 IR)이
     * 413이 될 수 있으므로 1 MiB 미만으로 내리지 않는다. 더 낮은 값은 테스트만 {@link #withMaxRequestBytesForTesting}로 쓴다.
     */
    static final int MAX_REQUEST_BYTES_FLOOR = 1 << 20;

    /** 정상 종료 때 진행 중인 요청을 기다리는 시간. 검색 시간 상한(60초)보다 짧게 둔다 — 종료가 우선이다. */
    static final Duration DEFAULT_SHUTDOWN_GRACE = Duration.ofSeconds(10);

    /** 기본 엔진 목록. 첫 번째가 기본 엔진이다. memory는 대조·개발용이라 설정으로만 켠다. */
    static final List<String> DEFAULT_ENGINES = List.of("clickhouse", "lucene");

    /** services/store-lucene/README.md "server 쪽 조립"의 예시 주소. */
    static final String DEFAULT_LUCENE_URL = "http://127.0.0.1:9201";

    /** spec/openapi/data-query.yaml {@code EngineName}. */
    private static final Pattern ENGINE_NAME = Pattern.compile("^[a-z][a-z0-9-]{0,31}$");

    /** 기간 표기: {@code 100ms}, {@code 30s}, {@code 5m}, {@code 1h}, {@code 1d} (data-store-clickhouse와 같은 꼴). */
    private static final Pattern DURATION = Pattern.compile("^(\\d{1,9})(ms|s|m|h|d)$");

    private final HttpSettings http;
    private final List<String> engines;
    private final String luceneUrl;
    private final QueryLimits limits;
    private final Map<String, String> storeProperties;
    private final OpsSettings ops;
    private final Optional<DatabaseSettings> database;
    private final Path exportDir;
    private final AlertingSettings alerting;
    private final IamSettings iam;
    private final ForwardingSettings forwarding;
    private final ReportConfig report;
    private final Optional<Path> staticDir;
    private final BackupConfig backup;
    private final SystemFiles system;
    private final AuditSettings audit;
    private final InternalToken internalToken;

    private ServerConfig(HttpSettings http, List<String> engines, String luceneUrl, QueryLimits limits,
            Map<String, String> storeProperties, OpsSettings ops, Optional<DatabaseSettings> database,
            Path exportDir, AlertingSettings alerting, IamSettings iam, ForwardingSettings forwarding,
            ReportConfig report, Optional<Path> staticDir, BackupConfig backup, SystemFiles system,
            AuditSettings audit, InternalToken internalToken) {
        this.internalToken = java.util.Objects.requireNonNull(internalToken);
        this.audit = audit;
        this.backup = backup;
        this.system = system;
        this.staticDir = staticDir;
        this.report = report;
        this.forwarding = forwarding;
        this.iam = iam;
        this.exportDir = exportDir;
        this.alerting = alerting;
        this.ops = ops;
        this.database = database;
        this.http = http;
        this.engines = List.copyOf(engines);
        this.luceneUrl = luceneUrl;
        this.limits = limits;
        this.storeProperties = Map.copyOf(storeProperties);
    }

    /**
     * 파일과 환경 변수에서 읽는다.
     *
     * @param file 설정 파일(UTF-8, {@code key=value}). 없으면 기본값과 환경 변수만 쓴다
     * @param environment 환경 변수. 보통 {@code System.getenv()}
     * @throws IOException 파일을 읽을 수 없다
     * @throws IllegalArgumentException 값이 틀렸거나, 모르는 키가 있거나, 비밀값이 파일에 있다
     */
    public static ServerConfig load(Optional<Path> file, Map<String, String> environment) throws IOException {
        Map<String, String> fromFile = new LinkedHashMap<>();
        if (file.isPresent()) {
            Properties properties = new Properties();
            try (Reader reader = Files.newBufferedReader(file.get(), StandardCharsets.UTF_8)) {
                properties.load(reader);
            }
            for (String name : properties.stringPropertyNames()) {
                fromFile.put(name, properties.getProperty(name).strip());
            }
        }
        return from(fromFile, environment);
    }

    /**
     * 키-값과 환경 변수에서 만든다.
     *
     * <p>우선순위: 환경 변수 &gt; 파일 &gt; 기본값. 환경 변수 이름은 키를 대문자로 바꾸고 {@code .}·{@code -}를
     * {@code _}로 바꾼 것이다(예: {@code platform.http.port} → {@code PLATFORM_HTTP_PORT}). 덮어쓸 수 있는 키는
     * bootstrap이 아는 키, 파일에 있는 키, 비밀값 키다 — 환경 변수 이름에서 키를 거꾸로 만들면 {@code -}와
     * {@code _}를 가를 수 없어서다.
     *
     * @param fromFile 파일에서 읽은 키-값
     * @param environment 환경 변수
     * @throws IllegalArgumentException 값이 틀렸거나, 모르는 키가 있거나, 비밀값이 파일에 있다
     */
    public static ServerConfig from(Map<String, String> fromFile, Map<String, String> environment) {
        for (String refused : REFUSED_AUDIT_ADMIN_KEYS) {
            if (fromFile.containsKey(refused) || environment.containsKey(envName(refused))) {
                throw new IllegalArgumentException(refused + "(" + envName(refused) + "): 감사 관리 계정은 server에 주지 않는다"
                        + " — 표 만들기·보관 기간은 root의 clips-audit-upkeep이 한다");
            }
        }
        for (String secret : List.of(CLICKHOUSE_PASSWORD_KEY, DB_PASSWORD_KEY, ALERTING_SECRET_KEY, AUDIT_CH_PASSWORD_KEY)) {
            if (fromFile.containsKey(secret)) {
                throw new IllegalArgumentException(secret + "는 설정 파일에 두지 않는다. 환경 변수 " + envName(secret)
                        + "로 넘긴다");
            }
        }
        Set<String> overridable = new LinkedHashSet<>(KNOWN_KEYS);
        overridable.addAll(fromFile.keySet());
        overridable.add(CLICKHOUSE_PASSWORD_KEY);
        overridable.add(DB_PASSWORD_KEY);
        overridable.add(ALERTING_SECRET_KEY);
        overridable.add(AUDIT_CH_PASSWORD_KEY);
        Map<String, String> merged = new TreeMap<>(fromFile);
        for (String key : overridable) {
            String value = environment.get(envName(key));
            if (value != null) {
                merged.put(key, value.strip());
            }
        }
        rejectUnknown(merged);

        HttpSettings http = new HttpSettings(
                merged.getOrDefault(HTTP_HOST, DEFAULT_HOST),
                integer(merged, HTTP_PORT, DEFAULT_PORT, 0, 65_535),
                integer(merged, HTTP_MAX_REQUEST_BYTES, DEFAULT_MAX_REQUEST_BYTES, MAX_REQUEST_BYTES_FLOOR,
                        MAX_REQUEST_BYTES_CEILING),
                duration(merged, HTTP_SHUTDOWN_GRACE, DEFAULT_SHUTDOWN_GRACE));
        QueryLimits defaults = QueryLimits.defaults();
        QueryLimits limits = new QueryLimits(
                longValue(merged, LIMIT_MAX_ROWS, defaults.maxRows()),
                longValue(merged, LIMIT_MAX_SCANNED_ROWS, defaults.maxScannedRows()),
                longValue(merged, LIMIT_MAX_BYTES, defaults.maxBytes()),
                duration(merged, LIMIT_TIMEOUT, defaults.timeout()),
                integer(merged, LIMIT_MAX_FILTER_DEPTH, defaults.maxFilterDepth(), 1, Integer.MAX_VALUE),
                integer(merged, LIMIT_MAX_FILTER_NODES, defaults.maxFilterNodes(), 1, Integer.MAX_VALUE),
                integer(merged, LIMIT_MAX_DSL_LENGTH, defaults.maxDslLength(), 1, Integer.MAX_VALUE));
        Map<String, String> store = new LinkedHashMap<>();
        merged.forEach((key, value) -> {
            if (key.startsWith(STORE_PREFIX)) {
                store.put(key, value);
            }
        });
        return new ServerConfig(http, engines(merged), merged.getOrDefault(LUCENE_URL, DEFAULT_LUCENE_URL),
                limits, store, ops(merged), database(merged),
                Path.of(merged.getOrDefault(EXPORT_DIR, DEFAULT_EXPORT_DIR)), alerting(merged), iam(merged, http),
                forwarding(merged), report(merged), Optional.ofNullable(merged.get(HTTP_STATIC_DIR))
                        .filter(text -> !text.isEmpty()).map(Path::of), backup(merged), system(merged), audit(merged),
                InternalToken.fromEnvironment(environment));
    }

    /**
     * 내부 API 공유 토큰(FX10, common.yaml internalToken). 환경 변수 {@code PLATFORM_INTERNAL_TOKEN}에서만 읽는다 — 없으면 개발 기본값,
     * {@code PLATFORM_INTERNAL_TOKEN_REQUIRED=true}(설치물의 systemd 단위)면 없거나 개발 기본값일 때 {@link #from}이 거절한다.
     */
    public InternalToken internalToken() {
        return internalToken;
    }

    /**
     * 감사 본체 계정(작업 P4). 비밀번호는 환경 변수로만 받는다.
     *
     * @param database 감사 표가 있는 DB. 비면 저장소 DB
     * @param user 일반(쓰기·읽기) 계정. 비면 저장소 계정 — 그러면 지우기를 계정으로 막지 못한다
     * @param password 그 비밀번호. <b>로그에 찍지 않는다</b>
     */
    public record AuditSettings(Optional<String> database, Optional<String> user, Optional<String> password) {

        @Override
        public String toString() {
            return "AuditSettings[database=" + database.orElse("(저장소 DB)") + ", user="
                    + (user.isPresent() ? "(전용 계정)" : "(저장소 계정)") + "]";
        }
    }

    private static AuditSettings audit(Map<String, String> merged) {
        Optional<String> database = nonEmpty(merged, AUDIT_CH_DATABASE);
        database.ifPresent(name -> {
            // DB 이름은 SQL 식별자로 들어간다(값 바인딩이 안 되는 자리) — 허용 목록 꼴만 받는다(coding-rules §3.2).
            if (!name.matches("^[A-Za-z_][A-Za-z0-9_]{0,63}$")) {
                throw new IllegalArgumentException(AUDIT_CH_DATABASE + ": 영문·숫자·밑줄 64자 이내다");
            }
        });
        Optional<String> user = nonEmpty(merged, AUDIT_CH_USER);
        if (user.isEmpty() && nonEmpty(merged, AUDIT_CH_PASSWORD_KEY).isPresent()) {
            throw new IllegalArgumentException(AUDIT_CH_PASSWORD_KEY + "가 있는데 " + AUDIT_CH_USER + "가 없다");
        }
        return new AuditSettings(database, user, nonEmpty(merged, AUDIT_CH_PASSWORD_KEY));
    }

    private static Optional<String> nonEmpty(Map<String, String> merged, String key) {
        return Optional.ofNullable(merged.get(key)).filter(text -> !text.isEmpty());
    }

    /** 감사 본체 계정(작업 P4). */
    public AuditSettings audit() {
        return audit;
    }

    /**
     * 설정 백업(작업 OP2, operations.md §4.6).
     *
     * @param dir 보관 디렉터리
     * @param keep 보관 개수
     * @param referenceFiles 참고 사본 파일
     */
    public record BackupConfig(Path dir, int keep, List<Path> referenceFiles) {
        public BackupConfig {
            referenceFiles = List.copyOf(referenceFiles);
        }
    }

    private static BackupConfig backup(Map<String, String> merged) {
        List<Path> files = new ArrayList<>();
        for (String part : merged.getOrDefault(BACKUP_REFERENCE_FILES, "").split(",", -1)) {
            String text = part.strip();
            if (!text.isEmpty()) {
                if (text.contains("/secrets/") || text.endsWith("/secrets")) {
                    // 비밀 파일은 백업 평문에 나오면 안 된다(OP-N2, §4.6.1 "비밀 파일은 넣지 않는다").
                    throw new IllegalArgumentException(BACKUP_REFERENCE_FILES + ": 비밀 디렉터리의 파일은 넣지 않는다");
                }
                files.add(Path.of(text));
            }
        }
        return new BackupConfig(Path.of(merged.getOrDefault(BACKUP_DIR, DEFAULT_BACKUP_DIR)),
                integer(merged, BACKUP_KEEP, DEFAULT_BACKUP_KEEP, 1, 100), files);
    }

    /** 설정 백업. */
    public BackupConfig backup() {
        return backup;
    }

    /**
     * 시스템 정보가 읽는 설치 파일(clips-install·clips-upgrade가 쓴다). 비면 그 칸은 null이다.
     *
     * @param versionFile 지금 판(releases/&lt;판&gt;/VERSION)
     * @param profileFile 프로파일(/etc/clips/profile)
     * @param journalFile 공유 Journal 설정(/etc/clips/journal.json)
     * @param upgradeResultFile 마지막 업그레이드 결과(/var/lib/clips/upgrade/last-result.json)
     */
    public record SystemFiles(Optional<Path> versionFile, Optional<Path> profileFile, Optional<Path> journalFile,
            Optional<Path> upgradeResultFile) {
    }

    private static SystemFiles system(Map<String, String> merged) {
        return new SystemFiles(optionalPath(merged, SYSTEM_VERSION_FILE), optionalPath(merged, SYSTEM_PROFILE_FILE),
                optionalPath(merged, SYSTEM_JOURNAL_FILE), optionalPath(merged, SYSTEM_UPGRADE_RESULT_FILE));
    }

    private static Optional<Path> optionalPath(Map<String, String> merged, String key) {
        return Optional.ofNullable(merged.get(key)).filter(text -> !text.isEmpty()).map(Path::of);
    }

    /** 시스템 정보 파일. */
    public SystemFiles system() {
        return system;
    }

    /**
     * 보고서 설정(작업 H38).
     *
     * @param dir 결과 파일 영역
     * @param zone 시스템 시간대
     * @param keepDays 파일 보관 일수
     * @param maxStoreBytes 영역 상한
     * @param attachmentMaxBytes 메일 첨부 합계 상한
     */
    public record ReportConfig(Path dir, java.time.ZoneId zone, int keepDays, long maxStoreBytes,
            long attachmentMaxBytes) {
    }

    private static ReportConfig report(Map<String, String> merged) {
        java.time.ZoneId zone;
        String zoneText = merged.getOrDefault(TIME_ZONE, "Asia/Seoul");
        try {
            // 고정 오프셋("+09:00")도 ZoneId로 읽히지만 일광 절약 시간 규칙이 없다 — 지역 이름만 받는다(달력 기간이 틀어지지 않게).
            if (!zoneText.matches("^[A-Za-z_]+(/[A-Za-z0-9_+-]+)*$")) {
                throw new java.time.DateTimeException("지역 이름이 아니다");
            }
            zone = java.time.ZoneId.of(zoneText);
        } catch (java.time.DateTimeException e) {
            throw new IllegalArgumentException(TIME_ZONE + ": IANA 시간대 이름이다(예 Asia/Seoul)", e);
        }
        int keepDays = integer(merged, REPORT_KEEP_DAYS, 365, 1, 3650);
        long maxStore = longValue(merged, REPORT_MAX_STORE_BYTES, 5L << 30);
        long attachment = longValue(merged, REPORT_ATTACHMENT_MAX_BYTES, 10L << 20);
        if (maxStore < (1L << 20)) {
            throw new IllegalArgumentException(REPORT_MAX_STORE_BYTES + ": 1 MiB 이상이다");
        }
        // 첨부는 0(늘 링크만)부터 50 MiB(결과 파일 상한 — RP-N6)까지.
        if (attachment < 0 || attachment > (50L << 20)) {
            throw new IllegalArgumentException(REPORT_ATTACHMENT_MAX_BYTES + ": 0~52428800 밖이다");
        }
        return new ReportConfig(Path.of(merged.getOrDefault(REPORT_DIR, DEFAULT_REPORT_DIR)), zone, keepDays, maxStore,
                attachment);
    }

    /** 보고서(작업 H38). 설정 저장소가 있을 때만 쓴다. */
    public ReportConfig report() {
        return report;
    }

    /** 전송(H32): forwarder 주소는 경로·질의·사용자 정보 없는 http://host:port만 받는다(내부 포트는 루프백 평문 — v0). */
    private static ForwardingSettings forwarding(Map<String, String> merged) {
        int max = integer(merged, FORWARDING_MAX_ENABLED_RULES,
                dev.clipsplatform.data.forwarding.Forwarding.DEFAULT_MAX_ENABLED_RULES, 1,
                dev.clipsplatform.data.forwarding.Forwarding.MAX_ENABLED_RULES_CEILING);
        String text = merged.getOrDefault(FORWARDING_FORWARDER_URL,
                dev.clipsplatform.data.forwarding.Forwarding.DEFAULT_FORWARDER_URL.toString());
        if (text.isEmpty()) {
            return new ForwardingSettings(max, Optional.empty());
        }
        URI url;
        try {
            url = new URI(text);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(FORWARDING_FORWARDER_URL + ": 주소를 읽을 수 없다", e);
        }
        boolean bare = "http".equals(url.getScheme()) && url.getHost() != null && url.getPort() > 0
                && url.getRawUserInfo() == null && (url.getRawPath() == null || url.getRawPath().isEmpty())
                && url.getRawQuery() == null && url.getRawFragment() == null;
        if (!bare) {
            throw new IllegalArgumentException(FORWARDING_FORWARDER_URL + ": http://host:port 꼴이다(경로·질의 없이)");
        }
        return new ForwardingSettings(max, Optional.of(url));
    }

    /**
     * 전송 설정(H32).
     *
     * @param maxEnabledRules 켜진 규칙 상한
     * @param forwarderUrl forwarder 내부 포트. 비면 forwarder를 쓰지 않는다
     */
    public record ForwardingSettings(int maxEnabledRules, Optional<URI> forwarderUrl) {
    }

    /** 전송(H32). 설정 저장소가 있을 때만 쓴다. */
    public ForwardingSettings forwarding() {
        return forwarding;
    }

    /** 알람(H30): 비밀 값 키 모양을 기동 때 본다 — 틀린 키로 뜨면 채널 비밀 값을 저장할 때마다 조용히 엉뚱한 키를 쓴다. */
    private static AlertingSettings alerting(Map<String, String> merged) {
        Optional<String> key = Optional.ofNullable(merged.get(ALERTING_SECRET_KEY)).filter(text -> !text.isEmpty());
        // 키 값은 메시지에 넣지 않는다(SecretBox.of의 메시지도 키를 담지 않는다).
        key.ifPresent(dev.clipsplatform.data.alerting.SecretBox::of);
        Optional<String> publicUrl = Optional.ofNullable(merged.get(HTTP_PUBLIC_URL)).filter(text -> !text.isEmpty())
                .map(text -> text.endsWith("/") ? text.substring(0, text.length() - 1) : text);
        if (publicUrl.isPresent() && !publicUrl.get().matches("^https?://[^\\s]+$")) {
            throw new IllegalArgumentException(HTTP_PUBLIC_URL + ": http:// 또는 https://로 시작하는 주소다");
        }
        return new AlertingSettings(key, publicUrl);
    }

    /**
     * 알람 설정(H30).
     *
     * @param secretKey 채널 비밀 값 암호화 키(Base64 32바이트). <b>로그에 찍지 않는다</b>
     * @param publicUrl 콘솔 주소(끝의 / 없이)
     */
    public record AlertingSettings(Optional<String> secretKey, Optional<String> publicUrl) {

        /** 키를 담지 않는다. */
        @Override
        public String toString() {
            return "AlertingSettings[secretKey=" + (secretKey.isPresent() ? "(설정됨)" : "(임시)") + ", publicUrl="
                    + publicUrl.orElse("-") + "]";
        }
    }

    /** 계정·세션(작업 P3). 우회를 켜고 루프백 밖으로 바인딩하면 거절한다. */
    private static IamSettings iam(Map<String, String> merged, HttpSettings http) {
        boolean bypass = bool(merged, IAM_DEVELOPMENT_NO_AUTH, false);
        if (bypass && !loopback(http.host())) {
            throw new IllegalArgumentException(IAM_DEVELOPMENT_NO_AUTH + "=true는 루프백 바인딩에서만 쓴다 — 지금 "
                    + HTTP_HOST + "=" + http.host());
        }
        String file = merged.getOrDefault(IAM_INITIAL_PASSWORD_FILE, DEFAULT_INITIAL_PASSWORD_FILE);
        if (file.isEmpty()) {
            throw new IllegalArgumentException(IAM_INITIAL_PASSWORD_FILE + ": 비울 수 없다");
        }
        Set<String> origins = new LinkedHashSet<>();
        for (String part : merged.getOrDefault(IAM_ALLOWED_ORIGINS, "").split(",", -1)) {
            String origin = part.strip().toLowerCase(Locale.ROOT);
            if (origin.isEmpty()) {
                continue;
            }
            if (!origin.matches("^https?://[A-Za-z0-9.\\[\\]:-]+$")) {
                throw new IllegalArgumentException(IAM_ALLOWED_ORIGINS + ": scheme://host[:port] 꼴이다(경로 없이)");
            }
            origins.add(origin);
        }
        return new IamSettings(bypass, Path.of(file), List.copyOf(origins));
    }

    /** 이름이 루프백인가. 풀 수 없으면 아니라고 본다(안전한 쪽). */
    private static boolean loopback(String host) {
        try {
            return java.net.InetAddress.getByName(host).isLoopbackAddress();
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 계정·세션 설정(작업 P3, docs/spec/access.md).
     *
     * @param developmentBypass 인증 우회(개발 전용, 기본 꺼짐)
     * @param initialPasswordFile 최상위 관리자 1회용 비밀번호 파일
     * @param allowedOrigins CSRF 검사에서 더 받아 줄 출처(소문자)
     */
    public record IamSettings(boolean developmentBypass, Path initialPasswordFile, List<String> allowedOrigins) {

        public IamSettings {
            allowedOrigins = List.copyOf(allowedOrigins);
        }
    }

    /** 계정·세션 설정. */
    public IamSettings iam() {
        return iam;
    }

    /** 설정 저장소(PostgreSQL)와 수신 설정. URL이 없으면 쓰지 않는다(수신 설정 API가 503이다). */
    private static Optional<DatabaseSettings> database(Map<String, String> merged) {
        String url = merged.getOrDefault(DB_URL, "");
        if (url.isEmpty()) {
            return Optional.empty();
        }
        if (!url.startsWith("jdbc:postgresql://")) {
            throw new IllegalArgumentException(DB_URL + ": jdbc:postgresql://로 시작해야 한다");
        }
        Optional<Path> seed = Optional.ofNullable(merged.get(SEED_FILE)).filter(text -> !text.isEmpty()).map(Path::of);
        Duration staleAfter = duration(merged, DEVICE_STALE_AFTER, Duration.ofSeconds(300));
        if (staleAfter.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalArgumentException(DEVICE_STALE_AFTER + ": 1초 이상이다");
        }
        return Optional.of(new DatabaseSettings(url, merged.getOrDefault(DB_USER, ""),
                Optional.ofNullable(merged.get(DB_PASSWORD_KEY)).filter(text -> !text.isEmpty()),
                integer(merged, DB_MAX_CONNECTIONS, DEFAULT_DB_MAX_CONNECTIONS, 2, 64),
                integer(merged, HTTP_INTERNAL_PORT, DEFAULT_INTERNAL_PORT, 0, 65_535),
                integer(merged, MAX_DEVICES, 10_000, 1, 10_000),
                integer(merged, MAX_LISTENERS, 32, 1, 32), seed, staleAfter));
    }

    /**
     * 설정 저장소와 수신 설정.
     *
     * @param url JDBC URL(접속 정보라 로그에 찍지 않는다)
     * @param user 사용자
     * @param password 비밀번호(환경 변수로만). <b>로그에 찍지 않는다</b>
     * @param maxConnections 동시 연결 상한(LISTEN 연결 하나 포함)
     * @param internalPort {@code /internal/config/*}를 여는 루프백 포트(ingest-config.yaml). 0이면 빈 포트(테스트)
     * @param maxDevices 장비 수 상한(spec 10,000을 넘을 수 없다)
     * @param maxListeners 리스너 수 상한(spec 32를 넘을 수 없다)
     * @param seedFile 첫 기동 씨앗(ingest 설정 파일, IC-D10)
     * @param deviceStaleAfter 장비 수신 상태의 끊김 기준
     */
    public record DatabaseSettings(String url, String user, Optional<String> password, int maxConnections,
            int internalPort, int maxDevices, int maxListeners, Optional<Path> seedFile, Duration deviceStaleAfter) {

        /** 비밀번호·URL을 담지 않는다(설정 객체를 통째로 찍어도 새지 않게). */
        @Override
        public String toString() {
            return "DatabaseSettings[maxConnections=" + maxConnections + ", internalPort=" + internalPort + "]";
        }
    }

    /** 운영 API 설정. 범위 검증은 {@link OpsSettings}가 한다(오류 문장에 키 이름을 붙인다). */
    private static OpsSettings ops(Map<String, String> merged) {
        try {
            return new OpsSettings(
                    ScrapeTarget.parseList(merged.getOrDefault(OPS_TARGETS, OpsSettings.DEFAULT_TARGETS)),
                    duration(merged, OPS_INTERVAL, OpsSettings.DEFAULT_INTERVAL),
                    duration(merged, OPS_SCRAPE_TIMEOUT, OpsSettings.DEFAULT_SCRAPE_TIMEOUT),
                    duration(merged, OPS_STALE_AFTER, OpsSettings.DEFAULT_STALE_AFTER),
                    integer(merged, OPS_HISTORY, OpsSettings.DEFAULT_HISTORY, 1, Integer.MAX_VALUE),
                    integer(merged, OPS_STREAM_MAX_CLIENTS, OpsSettings.DEFAULT_STREAM_MAX_CLIENTS, 1,
                            Integer.MAX_VALUE),
                    OpsSettings.DEFAULT_STREAM_KEEP_ALIVE,
                    duration(merged, OPS_STREAM_WRITE_TIMEOUT, OpsSettings.DEFAULT_STREAM_WRITE_TIMEOUT),
                    bool(merged, OPS_LOADGEN_ENABLED, OpsSettings.DEFAULT_LOADGEN_ENABLED),
                    loadgenUrl(merged),
                    duration(merged, OPS_LOADGEN_TIMEOUT, OpsSettings.DEFAULT_LOADGEN_TIMEOUT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("app.visibility.ops.*: " + e.getMessage(), e);
        }
    }

    /** 빈 값이면 부하 생성 제어를 쓰지 않는다. */
    private static Optional<URI> loadgenUrl(Map<String, String> merged) {
        String text = merged.get(OPS_LOADGEN_URL);
        if (text == null) {
            return Optional.of(OpsSettings.DEFAULT_LOADGEN_URL);
        }
        if (text.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(new URI(text));
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(OPS_LOADGEN_URL + ": 주소를 읽을 수 없다", e);
        }
    }

    /** 키 → 환경 변수 이름. */
    static String envName(String key) {
        return key.toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_');
    }

    public HttpSettings http() {
        return http;
    }

    /**
     * <b>테스트 전용.</b> 본문 상한만 바꾼 사본. 설정 경로({@link #from})는 1 MiB 미만을 거절하므로, 413을 작은 본문으로
     * 보려는 테스트가 이 경로로만 낮춘다. 운영 코드는 부르지 않는다(패키지 밖에서 보이지 않는다).
     *
     * @param maxRequestBytes 1 이상
     */
    ServerConfig withMaxRequestBytesForTesting(int maxRequestBytes) {
        if (maxRequestBytes < 1) {
            throw new IllegalArgumentException("본문 상한은 1 이상이다: " + maxRequestBytes);
        }
        return new ServerConfig(new HttpSettings(http.host(), http.port(), maxRequestBytes, http.shutdownGrace()),
                engines, luceneUrl, limits, storeProperties, ops, database, exportDir, alerting, iam, forwarding, report,
                staticDir, backup, system, audit, internalToken);
    }

    /** 알람(H30). 설정 저장소가 있을 때만 쓴다. */
    public AlertingSettings alerting() {
        return alerting;
    }

    /** 설정 저장소(PostgreSQL)와 수신 설정. 비어 있으면 쓰지 않는다. */
    public Optional<DatabaseSettings> database() {
        return database;
    }

    /** 등록을 시도할 엔진 이름. 순서가 있고 첫 번째가 기본 엔진 후보다. */
    public List<String> engines() {
        return engines;
    }

    /** 원격 Lucene 어댑터 주소. 검증은 엔진 조립이 한다 — 틀려도 그 엔진만 빠진다. */
    public String luceneUrl() {
        return luceneUrl;
    }

    /** 콘솔 정적 파일 디렉터리({@value #HTTP_STATIC_DIR}). 없으면 화면을 내주지 않는다. */
    public Optional<Path> staticDir() {
        return staticDir;
    }

    /**
     * 내보내기 결과 파일을 둘 디렉터리 (SS-D18).
     *
     * <p>기본값은 {@code ./data/export}다. ClickHouse·Journal과 다른 경로를 기본으로 두는 이유는
     * {@link #EXPORT_DIR} 주석에 있다.
     */
    public Path exportDir() {
        return exportDir;
    }

    public QueryLimits limits() {
        return limits;
    }

    /** 운영 API(수집 대상, 주기, SSE, loggen). */
    public OpsSettings ops() {
        return ops;
    }

    /**
     * {@code data.store.*} 키. 비밀값을 담고 있으므로 <b>로그에 찍지 않는다.</b> 엔진 생성 지점에만 넘긴다.
     */
    Map<String, String> storeProperties() {
        return storeProperties;
    }

    /** 비밀값이 비어 있지 않으면 그 값. 실패 이유를 로그에 남기기 전에 가리는 데 쓴다. */
    Optional<String> secretValue() {
        return Optional.ofNullable(storeProperties.get(CLICKHOUSE_PASSWORD_KEY)).filter(value -> !value.isEmpty());
    }

    /** 시작 로그용 요약. 비밀값과 저장소 접속 정보는 담지 않는다. */
    @Override
    public String toString() {
        return "http=" + http.host() + ":" + http.port()
                + ", max-request-bytes=" + http.maxRequestBytes()
                + ", engines=" + engines
                + ", limits=[rows=" + limits.maxRows() + ", scanned=" + limits.maxScannedRows()
                + ", timeout=" + limits.timeout() + "]"
                + ", ops=[targets=" + ops.targets().stream()
                        .map(t -> t.label() + "=" + t.baseUrl().map(URI::toString).orElse("(미구성)")).toList()
                + ", interval=" + ops.interval()
                + ", loadgen=" + (ops.loadgenEnabled()
                        ? ops.loadgenUrl().map(URI::toString).orElse("(미구성)") : "(꺼짐)") + "]"
                + ", postgresql=" + (database.isPresent() ? "구성됨, 내부 포트 " + database.get().internalPort()
                        : "(미구성 — 수신 설정 API 503)")
                + ", iam=" + (iam.developmentBypass() ? "개발 우회(인증 없음)" : "세션 인증")
                + ", console=" + staticDir.map(Path::toString).orElse("(내주지 않음)")
                + ", forwarding=[max-enabled=" + forwarding.maxEnabledRules() + ", forwarder="
                        + forwarding.forwarderUrl().map(URI::toString).orElse("(미구성)") + "]"
                + ", report=[dir=" + report.dir() + ", time-zone=" + report.zone().getId() + "]"
                + ", backup=[dir=" + backup.dir() + ", keep=" + backup.keep() + ", reference-files="
                        + backup.referenceFiles().size() + "]"
                + ", audit=" + audit;
    }

    private static void rejectUnknown(Map<String, String> merged) {
        List<String> unknown = new ArrayList<>();
        for (String key : merged.keySet()) {
            boolean own = OWN_PREFIXES.stream().anyMatch(key::startsWith);
            if (own ? !KNOWN_KEYS.contains(key) : !key.startsWith(STORE_PREFIX)) {
                unknown.add(key);
            }
        }
        if (!unknown.isEmpty()) {
            // 오타가 조용히 기본값이 되지 않게 거절한다. 키 이름만 적고 값은 적지 않는다.
            throw new IllegalArgumentException("모르는 설정 키: " + unknown);
        }
    }

    private static List<String> engines(Map<String, String> merged) {
        String text = merged.get(ENGINES);
        if (text == null) {
            return DEFAULT_ENGINES;
        }
        Set<String> names = new LinkedHashSet<>();
        for (String part : text.split(",", -1)) {
            String name = part.strip();
            if (!ENGINE_NAME.matcher(name).matches()) {
                throw new IllegalArgumentException(ENGINES + ": 엔진 이름은 소문자·숫자·붙임표 32자 이내다");
            }
            if (!names.add(name)) {
                throw new IllegalArgumentException(ENGINES + ": 엔진 이름이 겹친다: " + name);
            }
        }
        return List.copyOf(names);
    }

    /** {@code true}·{@code false}만 받는다. 오타("ture")를 조용히 꺼짐으로 읽으면 켰다고 믿고 헤맨다. */
    private static boolean bool(Map<String, String> merged, String key, boolean fallback) {
        String text = merged.get(key);
        if (text == null) {
            return fallback;
        }
        return switch (text) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(key + ": true 또는 false다");
        };
    }

    private static int integer(Map<String, String> merged, String key, int fallback, int min, int max) {
        long value = longValue(merged, key, fallback);
        if (value < min || value > max) {
            throw new IllegalArgumentException(key + ": " + min + "~" + max + " 밖이다: " + value);
        }
        return (int) value;
    }

    private static long longValue(Map<String, String> merged, String key, long fallback) {
        String text = merged.get(key);
        if (text == null) {
            return fallback;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + ": 정수가 아니다", e);
        }
    }

    private static Duration duration(Map<String, String> merged, String key, Duration fallback) {
        String text = merged.get(key);
        if (text == null) {
            return fallback;
        }
        var matcher = DURATION.matcher(text);
        if (!matcher.matches()) {
            throw new IllegalArgumentException(key + ": 기간은 100ms·30s·5m·1h·1d 꼴이다");
        }
        long amount = Long.parseLong(matcher.group(1));
        return switch (matcher.group(2)) {
            case "ms" -> Duration.ofMillis(amount);
            case "s" -> Duration.ofSeconds(amount);
            case "m" -> Duration.ofMinutes(amount);
            case "h" -> Duration.ofHours(amount);
            default -> Duration.ofDays(amount);
        };
    }

    /**
     * HTTP 바인딩 설정.
     *
     * @param host 바인딩 주소. 기본 루프백
     * @param port 포트. 0이면 빈 포트를 고른다(테스트)
     * @param maxRequestBytes 요청 본문 상한(바이트)
     * @param shutdownGrace 정상 종료 때 진행 중인 요청을 기다리는 시간
     */
    public record HttpSettings(String host, int port, int maxRequestBytes, Duration shutdownGrace) {
    }
}
