package dev.clipsplatform.device.registry;

// 로그 유형 목록의 한 항목 (spec/openapi/device-registry.yaml LogTypeListEntry, docs/spec/ingest-config.md v3 §4.11).
// 목록을 푸는 규칙은 data 계층 한 곳(data-ingest-config LogTypeLists)에 있다 — 장비 계층은 푼 결과만 받는다(ADR-0001).

import java.util.Objects;
import java.util.Optional;

/**
 * 유효 목록·장비 유형 목록의 항목 하나. 불변이다.
 *
 * @param logTypeId 로그 유형 ID. 기본 제공 묶음은 그 묶음의 대표 파서 id, 사용자 유형은 log-onboarding.yaml {@code LogTypeId}
 * @param displayName 화면 이름. 모르면 빈 값
 * @param origin {@link Origin}
 * @param via {@link Via}
 * @param kinds 이 유형이 가진 로그 종류(모듈) 수. 사용자 유형은 1
 */
public record LogTypeEntry(String logTypeId, Optional<String> displayName, Origin origin, Via via, int kinds) {

    /** spec {@code origin}. */
    public enum Origin {
        /** 기본 제공 묶음(콘텐츠, 읽기만). */
        BUILTIN("builtin"),
        /** 화면에서 만든 유형. */
        CUSTOM("custom");

        private final String wire;

        Origin(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    /** spec {@code via}: 이 항목이 목록에 들어온 길. */
    public enum Via {
        /** 장비 유형의 기본 제공 묶음. */
        CONTENT("content"),
        /** 장비 유형에 붙인 것. */
        DEVICE_TYPE("device_type"),
        /** 그 장비에만 붙인 것. */
        DEVICE("device");

        private final String wire;

        Via(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    public LogTypeEntry {
        Objects.requireNonNull(logTypeId, "logTypeId");
        Objects.requireNonNull(displayName, "displayName");
        Objects.requireNonNull(origin, "origin");
        Objects.requireNonNull(via, "via");
        if (kinds < 0) {
            throw new IllegalArgumentException("종류 수는 0 이상이다: " + kinds);
        }
    }

    /** 같은 항목을 다른 길로 들어온 것으로. 장비 유형 목록을 장비의 유효 목록에 옮길 때는 길이 그대로다. */
    public LogTypeEntry via(Via other) {
        return new LogTypeEntry(logTypeId, displayName, origin, other, kinds);
    }
}
