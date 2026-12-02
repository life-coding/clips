package dev.clipsplatform.data.lucene;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * store-lucene 프로세스 설정. 키는 {@code data.journal.*}(Journal 위치, journal 흐름과 같은 이름)와
 * {@code data.store.lucene.*}다(ADR-0008: 설정 키에 제품명을 쓰지 않는다).
 *
 * @param journalPrimary Journal primary 루트 ({@code data.journal.primary_root}, 필수)
 * @param journalSpill Journal spill 루트 ({@code data.journal.spill_root}, 선택)
 * @param indexDir 색인 디렉터리 ({@code data.store.lucene.index_dir}, 필수)
 * @param bind 조회 API 바인딩 주소 ({@code data.store.lucene.bind}, 기본 127.0.0.1 — remote-query.yaml "보안")
 * @param port 조회 API 포트 ({@code data.store.lucene.port}, 기본 9201 — remote-query.yaml servers)
 * @param retention 보관 기간 ({@code data.store.lucene.retention}, ISO-8601 기간, 기본 30일)
 * @param refreshInterval 근실시간 새로 고침 주기 ({@code data.store.lucene.refresh_interval}, 기본 1초)
 * @param queryThreads 조회 요청 처리 스레드 수 ({@code data.store.lucene.query_threads}, 기본 16)
 */
record StoreLuceneConfig(
        Path journalPrimary,
        Optional<Path> journalSpill,
        Path indexDir,
        InetAddress bind,
        int port,
        Duration retention,
        Duration refreshInterval,
        int queryThreads) {

    static final int DEFAULT_PORT = 9201;

    /**
     * 기본 보관 기간. 구체값은 F 흐름이 정한다(store-writer.md §6.3). docs/architecture.md §5.1의 범위(7~30일) 중
     * 긴 쪽으로 둔다 — PoC 측정 중에 데이터가 먼저 지워지지 않게.
     */
    static final Duration DEFAULT_RETENTION = Duration.ofDays(30);

    /** Lucene·Elasticsearch의 흔한 기본값. 검색 가능 지연과 새로 고침 비용 사이의 출발점이다(I1에서 잰다). */
    static final Duration DEFAULT_REFRESH = Duration.ofSeconds(1);

    static final int DEFAULT_QUERY_THREADS = 16;

    private static final Set<String> KEYS = Set.of("data.journal.primary_root", "data.journal.spill_root",
            "data.store.lucene.index_dir", "data.store.lucene.bind", "data.store.lucene.port",
            "data.store.lucene.retention", "data.store.lucene.refresh_interval", "data.store.lucene.query_threads");

    /**
     * {@code --키=값} 인자를 읽는다.
     *
     * @throws IllegalArgumentException 모르는 키, 빠진 필수 키, 형식이 틀린 값
     */
    static StoreLuceneConfig parse(String[] args) {
        Map<String, String> values = new HashMap<>();
        for (String arg : args) {
            int eq = arg.indexOf('=');
            if (!arg.startsWith("--") || eq < 0) {
                throw new IllegalArgumentException("인자는 --키=값 형식이다");
            }
            String key = arg.substring(2, eq);
            if (!KEYS.contains(key)) {
                throw new IllegalArgumentException("모르는 설정 키: " + key);
            }
            values.put(key, arg.substring(eq + 1));
        }
        try {
            return new StoreLuceneConfig(
                    Path.of(required(values, "data.journal.primary_root")),
                    Optional.ofNullable(values.get("data.journal.spill_root")).map(Path::of),
                    Path.of(required(values, "data.store.lucene.index_dir")),
                    InetAddress.getByName(values.getOrDefault("data.store.lucene.bind", "127.0.0.1")),
                    intValue(values, "data.store.lucene.port", DEFAULT_PORT, 0, 65535),
                    duration(values, "data.store.lucene.retention", DEFAULT_RETENTION),
                    duration(values, "data.store.lucene.refresh_interval", DEFAULT_REFRESH),
                    intValue(values, "data.store.lucene.query_threads", DEFAULT_QUERY_THREADS, 1, 1024));
        } catch (UnknownHostException e) {
            // 주소 표기가 틀렸거나 이름을 해석하지 못했다. 루프백 여부는 해석한 주소로 판정한다(StoreLuceneMain).
            throw new IllegalArgumentException("data.store.lucene.bind는 IP 주소다", e);
        }
    }

    private static String required(Map<String, String> values, String key) {
        String value = values.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("필수 설정이 없다: " + key);
        }
        return value;
    }

    private static int intValue(Map<String, String> values, String key, int fallback, int min, int max) {
        String text = values.get(key);
        if (text == null) {
            return fallback;
        }
        try {
            int value = Integer.parseInt(text);
            if (value < min || value > max) {
                throw new IllegalArgumentException(key + "는 " + min + "~" + max + "다");
            }
            return value;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + "는 정수다", e);
        }
    }

    private static Duration duration(Map<String, String> values, String key, Duration fallback) {
        String text = values.get(key);
        if (text == null) {
            return fallback;
        }
        try {
            Duration value = Duration.parse(text);
            if (value.isNegative() || value.isZero()) {
                throw new IllegalArgumentException(key + "는 양수다");
            }
            return value;
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(key + "는 ISO-8601 기간이다(예: P30D, PT1S)", e);
        }
    }
}
