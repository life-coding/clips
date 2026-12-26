package dev.clipsplatform.platform.job;

import java.util.Optional;

/**
 * 작업에 무언가를 한 주체 — 만든 사람, 취소한 사람 (감사 actor, ADR-0006 §결정 1 who).
 *
 * <p><b>왜 만든 사람과 따로 두나:</b> 취소는 만든 사람이 아니어도 할 수 있는 일이고(시스템이 끊긴 작업을 정리한다),
 * 감사에는 "실제로 한 사람"이 남아야 한다. 출발지 IP도 요청 때만 안다 — 작업 표에는 두지 않는다.
 *
 * @param id 주체 ID. 사람이면 계정 내부 ID(Principal.userId), 시스템이면 {@code system} 또는 {@code system:<이름>}
 * @param system 사람이 아니라 시스템이 했나
 * @param sourceIp 출발지 IP. 시스템이거나 모르면 빈 값
 */
public record JobActor(String id, boolean system, Optional<String> sourceIp) {

    /** 시스템 주체 ID의 앞부분. 계정 내부 ID는 무작위 접두어라 이 값과 겹치지 않는다(platform-iam Secrets.id). */
    public static final String SYSTEM = "system";

    public JobActor {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("주체 ID가 비었다");
        }
        java.util.Objects.requireNonNull(sourceIp, "sourceIp");
    }

    /** 사람이 했다. */
    public static JobActor user(String id, Optional<String> sourceIp) {
        return new JobActor(id, false, sourceIp);
    }

    /** 시스템이 했다(주기 룰, 예약 보고서, 끊긴 작업 정리). */
    public static JobActor system(String id) {
        return new JobActor(id, true, Optional.empty());
    }

    /**
     * 작업 표의 {@code created_by}에서 주체를 되살린다(출발지 IP는 없다). 끝남 감사처럼 요청이 없는 자리에서 쓴다.
     *
     * @param createdBy 만든 주체 ID
     */
    public static JobActor ofCreator(String createdBy) {
        return isSystem(createdBy) ? system(createdBy) : user(createdBy, Optional.empty());
    }

    /** 시스템이 만든 작업인가 — 사람이 보거나 취소할 수 없다(주기 룰 작업을 멈추면 모든 주기 알람이 멈춘다). */
    public static boolean isSystem(String createdBy) {
        return SYSTEM.equals(createdBy) || createdBy.startsWith(SYSTEM + ":");
    }
}
