package dev.clipsplatform.data.ingestconfig;

// 리스너 추가·수정 본문 (spec/openapi/ops-metrics.yaml ListenerSpec, S5: 프로토콜·바인드·포트·TLS 프로필·버퍼만, IC-R1).
// JSON 모양(열거값·범위·길이)은 위 계층이 검사하고 여기서는 값을 받는다. 옛 칸 device_type·format_version은 위 계층이 버린다.

import java.util.Optional;

/**
 * 리스너 설정. 불변이다. 수정은 본문 전체로 바꿔 쓴다.
 *
 * @param name 사람이 붙인 이름. 비면 id와 같다
 * @param protocol {@code udp}·{@code tcp}·{@code tls}·{@code http}
 * @param bind 바인드 주소(기본 {@code 0.0.0.0})
 * @param port 포트
 * @param tlsProfile {@code tls}의 인증서 프로필 이름
 * @param recvBufferBytes UDP {@code SO_RCVBUF}
 * @param enabled {@code false}면 저장만 하고 열지 않는다
 * @param targetInstance 이 리스너를 열 ingest의 instance. 비면 모든 ingest
 */
public record ListenerSpec(Optional<String> name, String protocol, String bind, int port, Optional<String> tlsProfile,
        Optional<Integer> recvBufferBytes, boolean enabled, Optional<String> targetInstance) {

    /** spec ListenerSpec.bind 기본값. */
    public static final String DEFAULT_BIND = "0.0.0.0";
}
