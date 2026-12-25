package dev.clipsplatform.data.alerting;

// spec/openapi/alerting.yaml의 열거 값. 저장 표의 칸 값도 같은 글자다(V1__alerting.sql 머리 주석).

import java.util.Optional;

/** 계약의 열거 값들. 상태가 없다. */
final class Wire {

    private Wire() {
    }

    /** OCSF severity_id 1~6의 이름(AL-D5). 순위는 재통지(AL-D23)와 목록 정렬(AL-R6)에 쓴다. */
    enum Severity {
        INFORMATIONAL("informational"), LOW("low"), MEDIUM("medium"), HIGH("high"), CRITICAL("critical"),
        FATAL("fatal");

        private final String wire;

        Severity(String wire) {
            this.wire = wire;
        }

        String wire() {
            return wire;
        }

        /** OCSF severity_id(1~6). */
        int rank() {
            return ordinal() + 1;
        }

        static Optional<Severity> of(String wire) {
            for (Severity value : values()) {
                if (value.wire.equals(wire)) {
                    return Optional.of(value);
                }
            }
            return Optional.empty();
        }
    }

    /** 룰 종류(AL-R7·AL-D17·AL-D22). */
    enum RuleKind {
        REALTIME("realtime"), PERIODIC("periodic"), HEALTH("health");

        private final String wire;

        RuleKind(String wire) {
            this.wire = wire;
        }

        String wire() {
            return wire;
        }

        static Optional<RuleKind> of(String wire) {
            for (RuleKind value : values()) {
                if (value.wire.equals(wire)) {
                    return Optional.of(value);
                }
            }
            return Optional.empty();
        }
    }

    /** 처리 상태(사람) — alerting.yaml "상태 모델". */
    enum HandlingState {
        NEW("new"), ACKNOWLEDGED("acknowledged"), ASSIGNED("assigned"), RESOLVED("resolved");

        private final String wire;

        HandlingState(String wire) {
            this.wire = wire;
        }

        String wire() {
            return wire;
        }

        static Optional<HandlingState> of(String wire) {
            for (HandlingState value : values()) {
                if (value.wire.equals(wire)) {
                    return Optional.of(value);
                }
            }
            return Optional.empty();
        }
    }

    /** 해결 사유(§4.5). {@code auto}는 사람이 고르지 못한다. */
    static final java.util.Set<String> HUMAN_RESOLUTIONS = java.util.Set.of("fixed", "false_positive", "planned",
            "other");

    static final String RESOLUTION_AUTO = "auto";

    static final String CONDITION_ACTIVE = "active";
    static final String CONDITION_CLEARED = "cleared";

    /** 대상 종류(alert-rule.schema.json AlertScopeType). {@code report}는 보고서 생성·발송 실패 알람(H38, RP-D10)의 대상이다. */
    static final java.util.Set<String> SCOPE_TYPES = java.util.Set.of("tenant", "site", "device", "listener",
            "process", "log_type", "channel", "report");

    /** 사용자 룰이 고를 수 있는 대상(위협 룰). */
    static final java.util.Set<String> USER_SCOPES = java.util.Set.of("tenant", "site", "device");
}
