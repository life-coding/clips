package dev.clipsplatform.app.visibility.ops;

// 운영 API 설정. 키 이름과 읽기는 조립 모듈(bootstrap ServerConfig)이 하고, 여기서는 값의 범위만 검증한다.

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * 검증을 마친 운영 API 설정. 불변이다.
 *
 * @param targets 지표를 모을 프로세스(server 자신은 빼고). 비어 있으면 server 자신만 모은다
 * @param interval 수집 주기. 스냅샷의 {@code window_seconds}가 된다
 * @param scrapeTimeout 한 번의 수집에서 대상 하나를 기다리는 시간. 주기보다 길 수 없다 — 수집이 밀리지 않게
 * @param staleAfter 대상이 내준 {@code collected_at}이 이보다 오래되면 {@code stale}이다
 * @param history 링버퍼에 남기는 스냅샷 수
 * @param streamMaxClients SSE 동시 연결 상한
 * @param streamKeepAlive 데이터가 없을 때 주석 줄을 보내는 간격(명세 15초)
 * @param streamWriteTimeout SSE 쓰기 하나가 이보다 오래 막히면 그 연결을 끊는다(느린 클라이언트)
 * @param loadgenEnabled 부하 생성 경로({@code /api/v1/ops/loadgen})를 등록하는가. 개발 전용이다(IC-R20) — 켜면 관리
 *     API에 닿는 누구나 임의 주소로 트래픽을 보내게 할 수 있다. 꺼져 있으면 경로가 없다(404)
 * @param loadgenUrl loggen 제어 API {@code http://host:port}. 비면 부하 생성 제어를 쓰지 않는다
 * @param loadgenTimeout loggen 요청 하나의 시간 상한
 * @param listenersTimeout 리스너 추가·중지를 ingest에 위임하는 요청 하나의 시간 상한(S4)
 */
public record OpsSettings(List<ScrapeTarget> targets, Duration interval, Duration scrapeTimeout,
        Duration staleAfter, int history, int streamMaxClients, Duration streamKeepAlive,
        Duration streamWriteTimeout, boolean loadgenEnabled, Optional<URI> loadgenUrl, Duration loadgenTimeout,
        Duration listenersTimeout) {

    /** 명세(ops-metrics.yaml 수집 구조)의 pull 주기. */
    public static final Duration DEFAULT_INTERVAL = Duration.ofSeconds(1);

    /** 주기 안에 끝나도록 주기보다 짧게 둔다. 루프백 응답은 수 ms다. */
    public static final Duration DEFAULT_SCRAPE_TIMEOUT = Duration.ofMillis(800);

    /** 주기(1초)의 다섯 배. 한두 번 늦은 계산은 넘기고, 멈춘 계산 루프는 잡는다. */
    public static final Duration DEFAULT_STALE_AFTER = Duration.ofSeconds(5);

    /** 화면의 "최근 5분"(ops-metrics.yaml)을 1초 주기로 담는 수. */
    public static final int DEFAULT_HISTORY = 300;

    /** PoC 콘솔 몇 개와 bench로 충분하다. 연결 하나가 가상 스레드 하나를 쓴다. */
    public static final int DEFAULT_STREAM_MAX_CLIENTS = 16;

    /** 명세(ops-metrics.yaml {@code /api/v1/ops/pipeline/stream})의 keep-alive 간격. */
    public static final Duration DEFAULT_STREAM_KEEP_ALIVE = Duration.ofSeconds(15);

    /** 스냅샷 하나가 수 KB이므로 정상 클라이언트의 쓰기는 ms 단위다. 10초 막히면 읽지 않는 클라이언트다. */
    public static final Duration DEFAULT_STREAM_WRITE_TIMEOUT = Duration.ofSeconds(10);

    /** tools/README.md "제어 API"의 예시 주소. */
    public static final URI DEFAULT_LOADGEN_URL = URI.create("http://127.0.0.1:9900");

    /** 제어 명령은 즉시 돌아온다(명세: start는 즉시 돌아온다). 정지는 전송 마무리를 기다릴 수 있어 넉넉히 둔다. */
    public static final Duration DEFAULT_LOADGEN_TIMEOUT = Duration.ofSeconds(5);

    /**
     * 추가는 바인드까지(수 ms), 중지는 이미 읽은 메시지를 Journal로 넘길 때까지 기다린다(ops-metrics.yaml
     * {@code deleteIngestListener}). 그 넘김은 배치 하나의 쓰기라 초 단위를 넘지 않는다. 화면 버튼 하나가 기다리는 시간이다.
     */
    public static final Duration DEFAULT_LISTENERS_TIMEOUT = Duration.ofSeconds(10);

    /** 기본 대상: ingest(D1·E1 기본 지표 포트)와 store-lucene(G1 기본 포트). */
    public static final String DEFAULT_TARGETS = "ingest=http://127.0.0.1:9101,store-lucene=http://127.0.0.1:9201";

    static final Duration MIN_INTERVAL = Duration.ofMillis(100);
    static final Duration MAX_INTERVAL = Duration.ofSeconds(60);
    static final int MAX_HISTORY = 86_400;
    static final int MAX_STREAM_CLIENTS = 1024;

    public OpsSettings {
        targets = List.copyOf(targets);
        within("interval", interval, MIN_INTERVAL, MAX_INTERVAL);
        within("scrape-timeout", scrapeTimeout, Duration.ofMillis(10), interval);
        within("stale-after", staleAfter, interval, Duration.ofHours(1));
        if (history < 1 || history > MAX_HISTORY) {
            throw new IllegalArgumentException("history: 1~" + MAX_HISTORY + " 밖이다: " + history);
        }
        if (streamMaxClients < 1 || streamMaxClients > MAX_STREAM_CLIENTS) {
            throw new IllegalArgumentException("stream.max-clients: 1~" + MAX_STREAM_CLIENTS + " 밖이다: "
                    + streamMaxClients);
        }
        within("stream keep-alive", streamKeepAlive, Duration.ofMillis(10), Duration.ofMinutes(5));
        within("stream.write-timeout", streamWriteTimeout, Duration.ofMillis(10), Duration.ofMinutes(5));
        loadgenUrl.ifPresent(ScrapeTarget::checkBaseUrl);
        within("loadgen.timeout", loadgenTimeout, Duration.ofMillis(10), Duration.ofMinutes(5));
        within("listeners.timeout", listenersTimeout, Duration.ofMillis(10), Duration.ofMinutes(5));
    }

    /** 제품 기본값: 부하 생성 경로를 등록하지 않는다(IC-R20). */
    public static final boolean DEFAULT_LOADGEN_ENABLED = false;

    /** 기본값. 대상과 loggen 주소도 기본값이고, 부하 생성 경로는 꺼져 있다. */
    public static OpsSettings defaults() {
        return new OpsSettings(ScrapeTarget.parseList(DEFAULT_TARGETS), DEFAULT_INTERVAL, DEFAULT_SCRAPE_TIMEOUT,
                DEFAULT_STALE_AFTER, DEFAULT_HISTORY, DEFAULT_STREAM_MAX_CLIENTS, DEFAULT_STREAM_KEEP_ALIVE,
                DEFAULT_STREAM_WRITE_TIMEOUT, DEFAULT_LOADGEN_ENABLED, Optional.of(DEFAULT_LOADGEN_URL), DEFAULT_LOADGEN_TIMEOUT,
                DEFAULT_LISTENERS_TIMEOUT);
    }

    private static void within(String name, Duration value, Duration min, Duration max) {
        if (value.compareTo(min) < 0 || value.compareTo(max) > 0) {
            throw new IllegalArgumentException(name + ": " + min + "~" + max + " 밖이다: " + value);
        }
    }
}
