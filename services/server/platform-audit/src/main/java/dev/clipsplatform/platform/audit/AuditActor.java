package dev.clipsplatform.platform.audit;

import java.util.Optional;

/**
 * 누가 했나 (ADR-0006 §결정 1 who).
 *
 * @param type 주체 종류
 * @param id 주체 ID
 * @param onBehalfOf 위임한 사용자. {@link Type#AI_DELEGATE}면 채운다 — AI가 누구 권한으로 했는지 모르면
 *        추적이 끊긴다(ADR-0003 §결정 6)
 * @param sourceIp 출발지 IP
 * @param authMethod 인증 수단
 */
public record AuditActor(
        Type type,
        String id,
        Optional<String> onBehalfOf,
        Optional<String> sourceIp,
        Optional<String> authMethod) {

    /** 주체 종류 (audit.yaml {@code AuditActorType}). */
    public enum Type {
        USER("user"),
        API_CLIENT("api_client"),
        /** 사람이 아니라 시스템이 한 일(스케줄, 복구 등). */
        SYSTEM("system"),
        /** 사용자 권한을 위임받은 AI. {@code onBehalfOf}가 있어야 한다. */
        AI_DELEGATE("ai_delegate");

        private final String wire;

        Type(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        public static Type of(String wire) {
            for (Type type : values()) {
                if (type.wire.equals(wire)) {
                    return type;
                }
            }
            throw new IllegalArgumentException("모르는 주체 종류: " + wire);
        }
    }

    public AuditActor {
        if (type == null || id == null || id.isBlank()) {
            throw new IllegalArgumentException("주체에는 종류와 ID가 있어야 한다");
        }
        if (onBehalfOf == null || sourceIp == null || authMethod == null) {
            throw new IllegalArgumentException("Optional 칸은 null이 아니라 빈 값이어야 한다");
        }
        if (type == Type.AI_DELEGATE && onBehalfOf.isEmpty()) {
            // 위임한 사람을 모르면 "AI가 했다"까지만 남아 추적이 끊긴다. 받지 않는다.
            throw new IllegalArgumentException("AI 위임에는 위임한 사용자가 있어야 한다");
        }
    }

    /** 시스템이 한 일. */
    public static AuditActor system(String id) {
        return new AuditActor(Type.SYSTEM, id, Optional.empty(), Optional.empty(), Optional.empty());
    }

    /** 사용자가 한 일. */
    public static AuditActor user(String id) {
        return new AuditActor(Type.USER, id, Optional.empty(), Optional.empty(), Optional.empty());
    }
}
