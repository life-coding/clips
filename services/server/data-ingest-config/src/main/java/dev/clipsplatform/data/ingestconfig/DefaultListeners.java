package dev.clipsplatform.data.ingestconfig;

// 첫 기동 기본 리스너 (docs/spec/ingest-config.md §2 시나리오 1행, IC-R1·IC-R2, 작업 H26 결정 1·2·3·5).
//
// 어플라이언스는 "꽂고 장비에서 514로 보내면 들어온다"가 기대 동작이라 빈 DB로 처음 뜰 때 syslog 리스너를 넣는다. 리스너가
// 장비 유형을 갖지 않으므로(IC-R1) 포트로 장비를 가를 일이 없어 기본 셋이면 된다. 관리자는 바꾸고 지울 수 있고, 지운 것은
// 되살아나지 않는다 — 넣는 때가 "첫 기동 한 번"(ConfigRevisions.initialize의 부트스트랩 표시)이기 때문이다.

import java.util.List;
import java.util.Optional;

/** 기본 리스너 목록. 상태가 없다. */
final class DefaultListeners {

    /**
     * TLS 기본 리스너의 인증서 프로필 자리. spec은 {@code tls}에 {@code tls_profile}을 요구하지만(ops-metrics.yaml 422)
     * 인증서 관리는 단계 2(IC-D9)라 실제 프로필이 없다. 꺼 둔 채로 정의만 하므로 ingest는 이 이름을 찾지 않는다.
     */
    static final String TLS_PROFILE = "default";

    /**
     * 기본 리스너: syslog UDP 514(켬, 보안 장비 기본값), TCP 514(켬, 유실 없는 전송), TLS 6514(끔, RFC 5425 IANA
     * {@code syslog-tls} — 인증서 없이 켤 수 없다). UDP·TCP 514는 유일성 키에 protocol이 있어 함께 둘 수 있다.
     */
    static final List<SeedFile.SeedListener> ALL = List.of(
            listener("udp-514", "syslog UDP", "udp", 514, Optional.empty(), true),
            listener("tcp-514", "syslog TCP", "tcp", 514, Optional.empty(), true),
            listener("tls-6514", "syslog TLS", "tls", 6514, Optional.of(TLS_PROFILE), false));

    private DefaultListeners() {
    }

    private static SeedFile.SeedListener listener(String id, String name, String protocol, int port,
            Optional<String> tlsProfile, boolean enabled) {
        return new SeedFile.SeedListener(id, new ListenerSpec(Optional.of(name), protocol, ListenerSpec.DEFAULT_BIND,
                port, tlsProfile, Optional.empty(), enabled, Optional.empty()));
    }
}
