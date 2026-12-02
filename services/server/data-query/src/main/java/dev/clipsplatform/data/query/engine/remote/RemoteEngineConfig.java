package dev.clipsplatform.data.query.engine.remote;

import java.net.URI;
import java.time.Duration;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 원격 어댑터 하나의 설정.
 *
 * @param name 엔진 이름({@code QueryEngine.name()}). 요청의 {@code engine}으로 고르는 값이라 원격이 응답하지
 *     않아도 있어야 하므로 설정에서 정한다(remote-query.yaml {@code GET /internal/query/engine})
 * @param baseUri 저장소 프로세스의 주소. 예: {@code http://127.0.0.1:9201}. v0는 루프백이다
 * @param connectTimeout 연결 시간 상한
 * @param timeoutGrace T.2: 어댑터 쪽 마감 = {@code ctx.timeout()} + 이 값. 원격이 먼저 시간 초과를 알릴 여유다
 * @param probeTimeout {@code GET /internal/query/engine} 한 번의 시간 상한
 * @param probeInterval 엔진 정보를 다시 묻는 주기. {@code available()}은 요청마다 불리므로 매번 묻지 않는다
 */
public record RemoteEngineConfig(
        String name,
        URI baseUri,
        Duration connectTimeout,
        Duration timeoutGrace,
        Duration probeTimeout,
        Duration probeInterval) {

    /** remote-query.yaml T.2: 여유 기본값 1초. */
    public static final Duration DEFAULT_TIMEOUT_GRACE = Duration.ofSeconds(1);

    /** 루프백 연결이 이보다 오래 걸리면 상대가 살아 있지 않은 것이다. */
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(2);

    public static final Duration DEFAULT_PROBE_TIMEOUT = Duration.ofSeconds(2);

    /** "수 초 주기로 부를 수 있다"(remote-query.yaml). 엔진이 죽은 뒤 알아채는 지연의 상한이기도 하다. */
    public static final Duration DEFAULT_PROBE_INTERVAL = Duration.ofSeconds(2);

    /** spec/openapi/data-query.yaml {@code EngineName}. */
    private static final Pattern ENGINE_NAME = Pattern.compile("^[a-z][a-z0-9-]{0,31}$");

    public RemoteEngineConfig {
        Objects.requireNonNull(baseUri, "baseUri");
        if (!ENGINE_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("엔진 이름 규칙에 맞지 않는다: " + name);
        }
        if (!"http".equals(baseUri.getScheme()) && !"https".equals(baseUri.getScheme())) {
            throw new IllegalArgumentException("baseUri는 http 또는 https다");
        }
        requirePositive(connectTimeout, "connectTimeout");
        requirePositive(probeTimeout, "probeTimeout");
        requirePositive(probeInterval, "probeInterval");
        if (timeoutGrace.isNegative()) {
            throw new IllegalArgumentException("timeoutGrace는 음수일 수 없다");
        }
    }

    /** 기본값을 채운 설정. */
    public static RemoteEngineConfig of(String name, URI baseUri) {
        return new RemoteEngineConfig(name, baseUri, DEFAULT_CONNECT_TIMEOUT, DEFAULT_TIMEOUT_GRACE,
                DEFAULT_PROBE_TIMEOUT, DEFAULT_PROBE_INTERVAL);
    }

    private static void requirePositive(Duration value, String name) {
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + "는 양수여야 한다");
        }
    }
}
