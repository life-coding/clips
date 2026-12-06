package dev.clipsplatform.bootstrap;

// server 프로세스 설정. 파일(java.util.Properties 형식) + 환경 변수 덮어쓰기. 키 이름은 ADR-0008(계층·도메인 네임스페이스).
// 키 표와 우선순위는 services/server/bootstrap/README.md §2.

import dev.clipsplatform.app.visibility.ops.OpsSettings;
import dev.clipsplatform.app.visibility.ops.ScrapeTarget;
import dev.clipsplatform.data.query.QueryLimits;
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
    static final String LIMIT_MAX_FILTER_NODES = "data.query.limits.max-filter-nodes";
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
    static final String OPS_LISTENERS_TIMEOUT = "app.visibility.ops.listeners.timeout";

    /** 저장소 엔진 설정 접두어. 이 밑의 키는 엔진 모듈이 검증한다(모르는 키를 거절한다). */
    static final String STORE_PREFIX = "data.store.";

    /** bootstrap이 검증하는 접두어. 이 밑의 모르는 키는 오타로 보고 거절한다. */
    private static final List<String> OWN_PREFIXES = List.of("platform.http.", "data.query.", "app.visibility.ops.");

    private static final Set<String> KNOWN_KEYS = Set.of(HTTP_HOST, HTTP_PORT, HTTP_MAX_REQUEST_BYTES,
            HTTP_SHUTDOWN_GRACE, ENGINES, LUCENE_URL, LIMIT_MAX_ROWS, LIMIT_MAX_SCANNED_ROWS, LIMIT_MAX_BYTES,
            LIMIT_TIMEOUT, LIMIT_MAX_FILTER_DEPTH, LIMIT_MAX_FILTER_NODES, LIMIT_MAX_DSL_LENGTH, OPS_TARGETS,
            OPS_INTERVAL, OPS_SCRAPE_TIMEOUT, OPS_STALE_AFTER, OPS_HISTORY, OPS_STREAM_MAX_CLIENTS,
            OPS_STREAM_WRITE_TIMEOUT, OPS_LOADGEN_ENABLED, OPS_LOADGEN_URL, OPS_LOADGEN_TIMEOUT, OPS_LISTENERS_TIMEOUT);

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

    private ServerConfig(HttpSettings http, List<String> engines, String luceneUrl, QueryLimits limits,
            Map<String, String> storeProperties, OpsSettings ops) {
        this.ops = ops;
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
        if (fromFile.containsKey(CLICKHOUSE_PASSWORD_KEY)) {
            throw new IllegalArgumentException(CLICKHOUSE_PASSWORD_KEY + "는 설정 파일에 두지 않는다. 환경 변수 "
                    + envName(CLICKHOUSE_PASSWORD_KEY) + "로 넘긴다");
        }
        Set<String> overridable = new LinkedHashSet<>(KNOWN_KEYS);
        overridable.addAll(fromFile.keySet());
        overridable.add(CLICKHOUSE_PASSWORD_KEY);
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
                limits, store, ops(merged));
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
                    duration(merged, OPS_LOADGEN_TIMEOUT, OpsSettings.DEFAULT_LOADGEN_TIMEOUT),
                    duration(merged, OPS_LISTENERS_TIMEOUT, OpsSettings.DEFAULT_LISTENERS_TIMEOUT));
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
                engines, luceneUrl, limits, storeProperties, ops);
    }

    /** 등록을 시도할 엔진 이름. 순서가 있고 첫 번째가 기본 엔진 후보다. */
    public List<String> engines() {
        return engines;
    }

    /** 원격 Lucene 어댑터 주소. 검증은 엔진 조립이 한다 — 틀려도 그 엔진만 빠진다. */
    public String luceneUrl() {
        return luceneUrl;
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
                        ? ops.loadgenUrl().map(URI::toString).orElse("(미구성)") : "(꺼짐)") + "]";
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
