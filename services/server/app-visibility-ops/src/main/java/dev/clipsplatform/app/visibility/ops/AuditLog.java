package dev.clipsplatform.app.visibility.ops;

// 수신 설정 변경·격리분 조회의 감사 이벤트 (ADR-0006, docs/spec/ingest-config.md IC-N6·N13).
//
// 리스너·장비·장비 유형 변경은 P5부터 감사 아웃박스에 변경과 같은 트랜잭션으로 들어간다(ChangeAudit). 이 로거(이름 "audit", 한 줄 JSON)에
// 남는 것은 MVP 감사 대상이 아닌 것들이다 — 격리분 조회·재처리, 실시간 원본 스트림, 시험 로그 보내기(access.md §4.4.2 "MVP에서 남기지
// 않는 것"), 그리고 로그 유형 변경(LogTypeEndpoints — 작업 J44가 고치는 중이라 그 작업 뒤에 ChangeAudit으로 옮긴다).
//
// 넣지 않는 것: 토큰 원문(발급 응답 하나 외에는 어디에도 없다), 격리 원본 로그(IC-N13 "원본 내용은 감사에 넣지 않는다").

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.time.Clock;
import java.util.Optional;

/** 감사 이벤트 기록. 구현은 스레드 안전해야 한다. */
interface AuditLog {

    /**
     * 이벤트 하나.
     *
     * @param action 동작(예 {@code device.create}, {@code ingest.quarantine.read})
     * @param target 대상(예 {@code device/12})
     * @param actor 주체(인증이 생기기 전에는 개발 주체)
     * @param requestId 요청 추적 ID(common.yaml §4: 감사가 이 값으로 요청을 잇는다)
     * @param before 바꾸기 전(만들기면 빈 값)
     * @param after 바꾼 뒤(지우기면 빈 값)
     */
    void record(String action, String target, String actor, String requestId, Optional<Json> before,
            Optional<Json> after);

    /** 전용 로거에 한 줄 JSON으로 남긴다. */
    static AuditLog logger(Clock clock) {
        System.Logger log = System.getLogger("audit");
        return (action, target, actor, requestId, before, after) -> {
            JsonObject.Builder event = JsonObject.builder()
                    .put("at", clock.instant().toString())
                    .put("action", action)
                    .put("target", target)
                    .put("actor", actor)
                    .put("request_id", requestId);
            before.ifPresent(value -> event.put("before", value));
            after.ifPresent(value -> event.put("after", value));
            // JSON 직렬화가 줄바꿈·제어 문자를 이스케이프하므로 한 줄이다(로그 위조 방지, docs/coding-rules.md §3.2).
            log.log(System.Logger.Level.INFO, event.build().toJson());
        };
    }
}
