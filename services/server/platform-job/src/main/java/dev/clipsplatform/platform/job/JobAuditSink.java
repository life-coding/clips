package dev.clipsplatform.platform.job;

import java.sql.Connection;

/**
 * 작업에 생긴 일을 감사로 남기는 자리 (ADR-0007 §결정 7).
 *
 * <p><b>왜 인터페이스인가:</b> ADR-0006(감사로그) 구현은 {@code platform-audit}이고 아직 없다. 둘을 순서로
 * 묶으면 작업 실행이 감사를 기다린다. 그래서 자리만 정하고 {@link #none()}을 기본으로 꽂는다 —
 * {@code platform-audit}이 서면 조립(bootstrap)에서 바꿔 끼운다.
 *
 * <p><b>왜 연결을 받나:</b> 쓰기 감사는 <b>변경과 같은 트랜잭션</b>이어야 한다(ADR-0006 §결정 3 — 트랜잭션
 * 아웃박스). 작업 생성·취소는 상태를 바꾸는 일이므로 그 트랜잭션 안에서 아웃박스에 넣어야 "작업은 생겼는데
 * 감사는 없다"가 생기지 않는다.
 */
public interface JobAuditSink {

    /** 감사에 남길 일. */
    enum Event {

        /** 작업을 만들었다. */
        CREATED("platform:job:create"),

        /** 취소를 요청했다. */
        CANCELLED("platform:job:cancel"),

        /** 작업이 끝났다(성공·부분 성공·실패 모두). */
        FINISHED("platform:job:finish");

        private final String action;

        Event(String action) {
            this.action = action;
        }

        /**
         * 감사 이벤트의 동작 문자열.
         *
         * <p>권한 문자열과 <b>같은 형식</b>이다(ADR-0003 {@code <도메인>:<리소스>:<동작>}). 같은 형식을 쓰는
         * 이유는 권한을 검사한 그 문자열로 감사가 남아야 둘이 어긋날 수 없기 때문이다.
         */
        public String action() {
            return action;
        }
    }

    /**
     * 감사 이벤트를 남긴다.
     *
     * @param tx 상태를 바꾸는 그 트랜잭션. 같은 트랜잭션이어야 유실이 없다
     * @param event 무슨 일
     * @param job 대상 작업
     * @param actor 이 일을 한 주체. 만들기는 만든 사람, 취소는 취소한 사람, 끝남은 만든 사람(요청한 사람이 "누가 했나"의 답이다)
     */
    void record(Connection tx, Event event, Job job, JobActor actor);

    /**
     * 작업을 만들었다 — 작업 입력과 함께 받는다. 종류에 따라 감사 내용이 다른 구현(내보내기 요청은 "무엇을 내보냈나"를 남긴다 —
     * access.md AC-D18)이 덮어쓴다. 기본은 {@link Event#CREATED}다.
     *
     * @param paramsJson 작업 입력(JSON). platform-job은 뜻을 모른다
     */
    default void recordCreated(Connection tx, Job job, JobActor actor, String paramsJson) {
        record(tx, Event.CREATED, job, actor);
    }

    /**
     * 아무것도 하지 않는 구현.
     *
     * <p>{@code platform-audit}이 서기 전까지의 기본값이다. <b>조용히 버리는 것이 맞는 이유:</b> 감사가 없다고
     * 작업 실행을 막으면 단계 1에서 내보내기를 쓸 수 없다. 다만 이것이 기본으로 운영에 나가면 안 되므로,
     * 조립하는 쪽(bootstrap)이 어떤 구현을 꽂았는지 기동 로그에 적는다.
     */
    static JobAuditSink none() {
        return (tx, event, job, actor) -> {
            // 일부러 비워 둔다. 위 주석 참고.
        };
    }
}
