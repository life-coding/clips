package dev.clipsplatform.device.registry;

// 장비 식별 방법 (docs/spec/ingest-config.md §4.2 규칙 1, spec/openapi/device-registry.yaml IdentMode).

import java.util.Optional;

/** 장비를 무엇으로 먼저 찾나. */
public enum IdentMode {
    /** 출발지 IP(HTTP는 토큰)만. 기본값. */
    IP("ip"),
    /** syslog 호스트 이름이 맞고 출발지가 허용 출발지 안이면 이 장비, 아니면 IP로. */
    HOSTNAME_FIRST("hostname_first"),
    /** 로그 헤더의 장비 ID가 맞고 출발지가 허용 출발지 안이면 이 장비, 아니면 IP로. */
    HEADER_ID_FIRST("header_id_first");

    private final String wire;

    IdentMode(String wire) {
        this.wire = wire;
    }

    /** API·DB에 적는 이름. */
    public String wire() {
        return wire;
    }

    /** 이름으로 찾는다. 모르는 이름이면 빈 값. */
    public static Optional<IdentMode> of(String wire) {
        for (IdentMode mode : values()) {
            if (mode.wire.equals(wire)) {
                return Optional.of(mode);
            }
        }
        return Optional.empty();
    }
}
