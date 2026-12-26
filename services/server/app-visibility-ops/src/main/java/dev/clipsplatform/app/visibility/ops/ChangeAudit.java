package dev.clipsplatform.app.visibility.ops;

// 수신 설정·장비 변경의 감사 (access.md §4.4.2 "수신 설정"·"장비", AC-R15·AC-N10, 작업 P5 — TODO(H9-후속)을 닫는다).
//
// 변경과 **같은 PostgreSQL 트랜잭션**에 감사 아웃박스를 쓴다(platform-audit TransactionAudit). 감사를 못 쓰면 변경도 되돌아가고
// HTTP는 503이다(AC-D13). 동작은 경로 계약의 x-permission 문자열(ingest:config:write, devices:device:write)이다.
//
// 아웃박스가 없으면(설정 저장소만 있고 감사 조립이 없는 시험) 예전처럼 전용 로거에 남긴다 — AuditLog.logger.

import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.platform.audit.AuditActor;
import dev.clipsplatform.platform.audit.AuditEvent;
import dev.clipsplatform.platform.audit.AuditOutcome;
import dev.clipsplatform.platform.audit.AuditStorageException;
import dev.clipsplatform.platform.audit.Masking;
import dev.clipsplatform.platform.audit.TransactionAudit;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/** 스레드 안전하다(상태 없음, 아웃박스·로거가 스레드 안전). */
final class ChangeAudit {

    /** 수신 설정(리스너·장비 유형). ops-metrics.yaml·device-registry.yaml의 x-permission. */
    static final String INGEST_WRITE = "ingest:config:write";
    /** 장비(등록·수정·삭제·토큰). device-registry.yaml의 x-permission. */
    static final String DEVICE_WRITE = "devices:device:write";

    /**
     * 감사 한 건의 내용.
     *
     * @param action 동작(위 상수)
     * @param resourceType 대상 종류({@code listener}, {@code device_type}, {@code device}, {@code device_token})
     * @param resourceId 대상 ID
     * @param name 사람이 알아보는 이름(지워진 뒤에도 남게 찍어 둔다)
     * @param before 바꾸기 전(만들기면 빈 값)
     * @param after 바꾼 뒤(지우기면 빈 값)
     * @param legacyAction 로거로 남길 때의 옛 동작 이름(운영 로그를 읽는 쪽이 바뀌지 않게)
     */
    record Entry(String action, String resourceType, String resourceId, Optional<String> name, Optional<Json> before,
            Optional<Json> after, String legacyAction) {
    }

    /** 모듈 결과 → 감사 내용. 빈 값이면 바뀐 것이 없다(멱등 삭제의 "없음" 등). */
    @FunctionalInterface
    interface Describe<T> {
        Optional<Entry> describe(T result);
    }

    /** 감쌀 모듈 호출. */
    @FunctionalInterface
    interface Call<R, E extends Exception> {
        R run() throws E;
    }

    /**
     * 누가·어느 요청.
     *
     * @param actor 계정 내부 ID
     * @param sourceIp 출발지 IP. 모르면 빈 값
     */
    record Who(long tenantId, String actor, Optional<String> sourceIp, String requestId) {
    }

    private final Optional<dev.clipsplatform.platform.audit.AuditLog> outbox;
    private final AuditLog logger;
    private final Clock clock;

    ChangeAudit(Optional<dev.clipsplatform.platform.audit.AuditLog> outbox, AuditLog logger, Clock clock) {
        this.outbox = outbox;
        this.logger = logger;
        this.clock = clock;
    }

    /**
     * 모듈 호출을 감사와 함께 한다.
     *
     * @param resultType 모듈 쓰기 틀이 커밋 직전에 넘기는 값의 형(호출하는 공개 메서드의 반환형)
     * @param describe 결과 → 감사 내용
     * @param call 모듈 호출
     * @return 호출의 값
     * @throws AuditStorageException 감사를 못 써서 변경을 되돌렸다 — 호출자가 503으로 바꾼다({@link #unavailable})
     */
    <T, R, E extends Exception> R change(Who who, Class<T> resultType, Describe<T> describe, Call<R, E> call)
            throws E {
        if (outbox.isEmpty()) {
            R value = call.run();
            if (resultType.isInstance(value)) {
                describe.describe(resultType.cast(value)).ifPresent(entry -> logger.record(entry.legacyAction(),
                        entry.resourceType() + "/" + entry.resourceId(), who.actor(), who.requestId(), entry.before(),
                        entry.after()));
            }
            return value;
        }
        dev.clipsplatform.platform.audit.AuditLog log = outbox.get();
        return TransactionAudit.around(resultType, (tx, result) -> {
            Optional<Entry> entry = describe.describe(result);
            if (entry.isPresent()) {
                log.recordInTransaction(tx, event(log.newEventId(), who, entry.get()));
            }
        }, call::run);
    }

    /**
     * 멱등 삭제처럼 "지운 것(없으면 빈 값)"을 돌려주는 모듈 쓰기. 클래스 표기는 형 인자를 담을 수 없어 결과 형을 {@code Optional}로만
     * 확인하고, 안의 값은 {@code valueType}으로 다시 확인한다 — 빈 값이면 바뀐 것이 없어 감사하지 않는다.
     */
    <V, E extends Exception> Optional<V> changeOptional(Who who, Class<V> valueType,
            java.util.function.Function<V, Entry> describe, Call<Optional<V>, E> call) throws E {
        return change(who, Optional.class, removed -> removed.isPresent() && valueType.isInstance(removed.get())
                ? Optional.of(describe.apply(valueType.cast(removed.get()))) : Optional.empty(), call);
    }

    private AuditEvent event(String eventId, Who who, Entry entry) {
        List<String> masked = new ArrayList<>();
        Optional<String> before = entry.before().map(json -> masked(json, masked));
        Optional<String> after = entry.after().map(json -> masked(json, masked));
        Optional<AuditEvent.AuditChange> change = before.isEmpty() && after.isEmpty() ? Optional.empty()
                : Optional.of(new AuditEvent.AuditChange(before, after, masked.stream().distinct().toList()));
        return new AuditEvent(eventId, clock.instant(), new AuditActor(AuditActor.Type.USER, who.actor(), Optional.empty(),
                who.sourceIp(), Optional.empty()), entry.action(),
                Optional.of(entry.resourceType()), Optional.of(entry.resourceId()), entry.name(), who.tenantId(),
                OptionalLong.empty(), AuditOutcome.SUCCESS, Optional.empty(), change, Optional.of(who.requestId()),
                Optional.empty());
    }

    /**
     * 비밀 칸(이름으로 — Masking)을 가린 JSON 글자. 장비 토큰 원문은 애초에 넘기지 않지만, 새 칸이 생겨도 새지 않게 한 번 더 본다.
     *
     * @param masked 가린 칸 이름을 더한다
     */
    private static String masked(Json value, List<String> masked) {
        if (!(value instanceof dev.clipsplatform.data.query.json.JsonObject object)) {
            return value.toJson();
        }
        dev.clipsplatform.data.query.json.JsonObject.Builder out = dev.clipsplatform.data.query.json.JsonObject.builder();
        for (String name : object.names()) {
            if (Masking.secret(name)) {
                masked.add(name);
                out.put(name, Masking.REDACTED);
            } else {
                out.put(name, object.find(name).orElseThrow());
            }
        }
        return out.build().toJson();
    }

    /** 전후 JSON의 {@code name} 칸(대상 이름). 없으면 빈 값. */
    static Optional<String> nameOf(Optional<Json> value) {
        return value.filter(dev.clipsplatform.data.query.json.JsonObject.class::isInstance)
                .flatMap(json -> ((dev.clipsplatform.data.query.json.JsonObject) json).find("name"))
                .filter(dev.clipsplatform.data.query.json.JsonString.class::isInstance)
                .map(json -> ((dev.clipsplatform.data.query.json.JsonString) json).value());
    }

    /** 감사를 못 써 변경을 되돌렸다 → 503(AC-D13, access.md §4.4.3). */
    static ApiResponse unavailable(String requestId) {
        return OpsProblems.problem(OpsProblems.SERVICE_UNAVAILABLE, "감사 기록을 남기지 못해 변경하지 않았다", requestId);
    }
}
