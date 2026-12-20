package dev.clipsplatform.app.visibility.ops;

// 수신 설정 변경·격리분 조회의 감사 이벤트 (ADR-0006, docs/spec/ingest-config.md IC-N6·N13).
//
// 감사 저장소(platform 감사 아웃박스, ADR-0005 표의 platform 스키마)가 아직 없다. 그때까지 전용 로거 이름("audit")으로
// 한 줄 JSON을 남긴다 — 운영에서 이 로거만 따로 모을 수 있다. 저장소가 생기면 이 인터페이스의 구현만 바꾼다
// (TODO(H9-후속): platform 감사 모듈이 생기면 그 아웃박스로 보낸다).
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
