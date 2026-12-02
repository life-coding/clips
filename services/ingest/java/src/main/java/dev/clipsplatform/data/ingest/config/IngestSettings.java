package dev.clipsplatform.data.ingest.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code data.ingest.*} 설정 값. 키 이름·기본값·범위는 Go 구현({@code internal/config})과 같다 — 같은 설정 파일로 두
 * 구현을 띄워 비교한다(E1). 기본값은 spec/openapi/ingest.yaml "상한" 표와 docs/architecture.md §4.1.
 *
 * @param metricsAddr           {@code GET /internal/metrics}를 여는 주소(host:port). 기본 루프백만
 * @param httpMaxRequestBytes   압축 푼 뒤 본문 상한. 넘으면 413
 * @param httpMaxLines          요청당 줄 수 상한. 넘으면 413
 * @param httpMaxLineBytes      NDJSON 줄 하나의 상한. 넘으면 그 줄만 line_too_long
 * @param syslogMaxMessageBytes Syslog 메시지 하나(UDP 데이터그램, TCP 프레임)의 상한. 넘으면 세고 버린다
 * @param tcpMaxConnections     리스너 하나의 동시 연결 상한
 * @param tcpIdleTimeout        이 시간 동안 아무것도 안 오면 연결을 닫는다(slowloris 방지)
 * @param udpRecvBufferBytes    SO_RCVBUF 기본값
 * @param maxRawBytes           JournalRecord.raw 상한 (segment-format.md §7)
 * @param parseWorkers          파싱 스레드 수. 0이면 CPU 수
 * @param queueBatches          파싱·append 큐 길이(배치 수). 꽉 차면 수신이 멈춘다(역압)
 * @param batchMaxLines         UDP·TCP 배치 하나의 줄 수 상한
 * @param shutdownTimeout       정상 종료를 기다리는 상한
 * @param listenersMax          프로세스 하나의 리스너 수 상한(설정 파일 + {@code /internal/listeners}로 연 것 합산). 장비
 *                              트래픽을 받는 소켓이라 상한 없이 열지 않는다 (ops-metrics.yaml {@code /internal/listeners})
 */
public record IngestSettings(
        String metricsAddr,
        long httpMaxRequestBytes,
        int httpMaxLines,
        int httpMaxLineBytes,
        int syslogMaxMessageBytes,
        int tcpMaxConnections,
        Duration tcpIdleTimeout,
        int udpRecvBufferBytes,
        int maxRawBytes,
        int parseWorkers,
        int queueBatches,
        int batchMaxLines,
        Duration shutdownTimeout,
        int listenersMax) {

    public static final String PREFIX = "data.ingest.";
    public static final String KEY_METRICS_ADDR = PREFIX + "metrics_addr";
    public static final String KEY_HTTP_MAX_REQUEST_BYTES = PREFIX + "http.max_request_bytes";
    public static final String KEY_HTTP_MAX_LINES = PREFIX + "http.max_lines";
    public static final String KEY_HTTP_MAX_LINE_BYTES = PREFIX + "http.max_line_bytes";
    public static final String KEY_SYSLOG_MAX_MESSAGE_BYTES = PREFIX + "syslog.max_message_bytes";
    public static final String KEY_TCP_MAX_CONNECTIONS = PREFIX + "tcp.max_connections";
    public static final String KEY_TCP_IDLE_TIMEOUT = PREFIX + "tcp.idle_timeout";
    public static final String KEY_UDP_RECV_BUFFER_BYTES = PREFIX + "udp.recv_buffer_bytes";
    public static final String KEY_MAX_RAW_BYTES = PREFIX + "max_raw_bytes";
    public static final String KEY_PARSE_WORKERS = PREFIX + "parse_workers";
    public static final String KEY_QUEUE_BATCHES = PREFIX + "queue_batches";
    public static final String KEY_BATCH_MAX_LINES = PREFIX + "batch_max_lines";
    public static final String KEY_SHUTDOWN_TIMEOUT = PREFIX + "shutdown_timeout";
    public static final String KEY_LISTENERS_MAX = PREFIX + "listeners.max";

    /**
     * 지표·내부 API 기본 주소. ingest-go(9101)와 같은 호스트에 함께 띄워도 겹치지 않게 9102다
     * (ops-metrics.yaml "프로세스 구분과 지표 포트").
     */
    public static final String DEFAULT_METRICS_ADDR = "127.0.0.1:9102";

    private static final Set<String> KNOWN = Set.of(KEY_METRICS_ADDR, KEY_HTTP_MAX_REQUEST_BYTES, KEY_HTTP_MAX_LINES,
            KEY_HTTP_MAX_LINE_BYTES, KEY_SYSLOG_MAX_MESSAGE_BYTES, KEY_TCP_MAX_CONNECTIONS, KEY_TCP_IDLE_TIMEOUT,
            KEY_UDP_RECV_BUFFER_BYTES, KEY_MAX_RAW_BYTES, KEY_PARSE_WORKERS, KEY_QUEUE_BATCHES, KEY_BATCH_MAX_LINES,
            KEY_SHUTDOWN_TIMEOUT, KEY_LISTENERS_MAX);

    /** 기본값. */
    public static IngestSettings defaults() {
        return new IngestSettings(DEFAULT_METRICS_ADDR, 8L << 20, 10_000, 256 << 10, 65536, 1024,
                Duration.ofMinutes(5), 8 << 20, 256 << 10, 0, 64, 512, Duration.ofSeconds(10), 32);
    }

    /**
     * 평평한 설정 맵에서 읽는다. {@code data.ingest.} 밑의 모르는 키는 오류다(오타를 조용히 넘기지 않는다).
     *
     * @throws IllegalArgumentException 모르는 키나 범위 밖 값. 잘못된 키를 모두 모아 알린다
     */
    public static IngestSettings from(Map<String, String> raw) {
        for (String k : raw.keySet()) {
            if (k.startsWith(PREFIX) && !KNOWN.contains(k)) {
                throw new IllegalArgumentException("모르는 설정 키 " + k);
            }
        }
        IngestSettings d = defaults();
        List<String> errs = new ArrayList<>();
        Reader r = new Reader(raw, errs);
        IngestSettings s = new IngestSettings(
                raw.getOrDefault(KEY_METRICS_ADDR, d.metricsAddr),
                r.num(KEY_HTTP_MAX_REQUEST_BYTES, d.httpMaxRequestBytes, 1, 1L << 30),
                (int) r.num(KEY_HTTP_MAX_LINES, d.httpMaxLines, 1, 1_000_000),
                (int) r.num(KEY_HTTP_MAX_LINE_BYTES, d.httpMaxLineBytes, 1, 16 << 20),
                // RFC 5426 §3.2: 480 이상을 받아야 한다.
                (int) r.num(KEY_SYSLOG_MAX_MESSAGE_BYTES, d.syslogMaxMessageBytes, 480, 1 << 20),
                (int) r.num(KEY_TCP_MAX_CONNECTIONS, d.tcpMaxConnections, 1, 1_000_000),
                r.dur(KEY_TCP_IDLE_TIMEOUT, d.tcpIdleTimeout),
                (int) r.num(KEY_UDP_RECV_BUFFER_BYTES, d.udpRecvBufferBytes, 0, 1 << 30),
                // record 상한 1MiB 안에서 (segment-format.md §7).
                (int) r.num(KEY_MAX_RAW_BYTES, d.maxRawBytes, 1024, 512 << 10),
                (int) r.num(KEY_PARSE_WORKERS, d.parseWorkers, 0, 1024),
                (int) r.num(KEY_QUEUE_BATCHES, d.queueBatches, 1, 1_000_000),
                (int) r.num(KEY_BATCH_MAX_LINES, d.batchMaxLines, 1, 1_000_000),
                r.dur(KEY_SHUTDOWN_TIMEOUT, d.shutdownTimeout),
                (int) r.num(KEY_LISTENERS_MAX, d.listenersMax, 1, 1024));
        if (!errs.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", errs));
        }
        return s;
    }

    private record Reader(Map<String, String> raw, List<String> errs) {
        long num(String key, long def, long min, long max) {
            String v = raw.get(key);
            if (v == null) {
                return def;
            }
            try {
                long n = parseBytes(v);
                if (n >= min && n <= max) {
                    return n;
                }
            } catch (IllegalArgumentException e) {
                // 아래에서 키 이름과 함께 알린다.
            }
            errs.add("%s=\"%s\": %d~%d 범위의 정수(바이트 단위 접미어 허용)여야 한다".formatted(key, v, min, max));
            return def;
        }

        Duration dur(String key, Duration def) {
            String v = raw.get(key);
            if (v == null) {
                return def;
            }
            try {
                Duration d = parseDuration(v);
                if (!d.isNegative() && !d.isZero()) {
                    return d;
                }
            } catch (IllegalArgumentException e) {
                // 아래에서 키 이름과 함께 알린다.
            }
            errs.add("%s=\"%s\": 양의 기간이어야 한다".formatted(key, v));
            return def;
        }
    }

    /** 정수 또는 KiB·MiB·GiB 접미어. */
    static long parseBytes(String v) {
        long mul = 1;
        String s = v;
        if (s.endsWith("KiB")) {
            mul = 1L << 10;
        } else if (s.endsWith("MiB")) {
            mul = 1L << 20;
        } else if (s.endsWith("GiB")) {
            mul = 1L << 30;
        }
        if (mul != 1) {
            s = s.substring(0, s.length() - 3);
        }
        long n = Long.parseLong(s.strip());
        if (n < 0 || n > Long.MAX_VALUE / mul) {
            throw new IllegalArgumentException("범위를 넘는다");
        }
        return n * mul;
    }

    /** Go 기간 문자열({@code 200ms}, {@code 5m}, {@code 1h30m}). 단위: h, m, s, ms, us, ns. */
    static Duration parseDuration(String v) {
        if (v.isEmpty()) {
            throw new IllegalArgumentException("빈 기간");
        }
        Duration total = Duration.ZERO;
        int i = 0;
        while (i < v.length()) {
            int start = i;
            while (i < v.length() && (Character.isDigit(v.charAt(i)) || v.charAt(i) == '.')) {
                i++;
            }
            if (start == i) {
                throw new IllegalArgumentException("숫자가 와야 한다");
            }
            double n = Double.parseDouble(v.substring(start, i));
            int u = i;
            while (i < v.length() && Character.isLetter(v.charAt(i))) {
                i++;
            }
            long nanosPer = switch (v.substring(u, i)) {
                case "h" -> 3_600_000_000_000L;
                case "m" -> 60_000_000_000L;
                case "s" -> 1_000_000_000L;
                case "ms" -> 1_000_000L;
                case "us", "µs" -> 1_000L;
                case "ns" -> 1L;
                default -> throw new IllegalArgumentException("모르는 단위");
            };
            total = total.plusNanos(Math.round(n * nanosPer));
        }
        return total;
    }
}
