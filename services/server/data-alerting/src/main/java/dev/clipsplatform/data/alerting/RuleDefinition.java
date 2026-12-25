package dev.clipsplatform.data.alerting;

// 룰 하나의 "적용 값" — 기본 룰은 콘텐츠 + 덮어쓰기, 사용자 룰은 저장한 본문 (alerting.yaml AlertRule, alerting.md §4.3.1).
// 발동 처리(묶기·억제·통지 채널)와 API 응답이 같은 값을 본다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 룰의 적용 값. 불변이다.
 *
 * @param id 룰 ID(기본 룰은 콘텐츠 ID, 사용자 룰은 {@code user.<번호>})
 * @param builtin 기본 룰(콘텐츠)인가
 * @param kind 종류
 * @param kindReasons 사용자 룰이 주기 룰이 된 이유(AL-D22)
 * @param ruleVersion 룰 판
 * @param title 제목
 * @param help 한 줄 도움말(기본 룰)
 * @param description 설명(사용자 룰)
 * @param appliesTo {@code "*"} 또는 장비 유형 이름 배열(그대로 둔다)
 * @param scope 대상 종류
 * @param filter IR 필터
 * @param threshold 건수 임계
 * @param groupBy 묶음 키 필드
 * @param clearFilter 조건 해소 필터(AL-D24)
 * @param aggregation IR 집계(주기 룰)
 * @param condition 집계 비교
 * @param evaluateEvery 주기 룰 평가 간격
 * @param health 장애 판정 참조(기본 룰 health)
 * @param caution 주의 질문(기본 로그 룰만 — S30, CF-D13). 사용자 룰은 v0에 없다(alerting.yaml AlertRuleSpec)
 * @param suppress 억제 창 표기
 * @param severity 심각도
 * @param autoResolve 조건 해소 때 자동 해결(AL-D20 — 장애 룰만 뜻이 있다)
 * @param channels 화면 알림에 더해 보낼 채널
 * @param enabled 켜짐
 * @param override 기본 룰에 덮어쓴 칸(alerting.yaml AlertRuleOverride). 사용자 룰은 빈 값
 * @param defaults 기본 룰의 콘텐츠 값(alerting.yaml AlertRuleDefaults, FC1 — 덮어쓰기 전). 화면이 칸 하나만 되돌릴 때 쓴다.
 *     사용자 룰은 빈 값(되돌릴 기본값이 없다)
 * @param audit 만든·고친 사람과 시각(사용자 룰·덮어쓴 기본 룰)
 */
record RuleDefinition(
        String id,
        boolean builtin,
        Wire.RuleKind kind,
        List<String> kindReasons,
        int ruleVersion,
        String title,
        Optional<String> help,
        Optional<String> description,
        Json appliesTo,
        String scope,
        Optional<JsonObject> filter,
        Optional<Threshold> threshold,
        List<String> groupBy,
        Optional<JsonObject> clearFilter,
        Optional<JsonObject> aggregation,
        Optional<JsonObject> condition,
        Optional<String> evaluateEvery,
        Optional<JsonObject> health,
        Optional<Caution> caution,
        String suppress,
        Wire.Severity severity,
        boolean autoResolve,
        List<String> channels,
        boolean enabled,
        Optional<JsonObject> override,
        Optional<JsonObject> defaults,
        AuditStamp audit) {

    RuleDefinition {
        kindReasons = List.copyOf(kindReasons);
        groupBy = List.copyOf(groupBy);
        channels = List.copyOf(channels);
    }

    /** 건수 임계(alert-rule.schema.json Threshold). */
    record Threshold(String window, long countGte) {

        JsonObject toJson() {
            return JsonObject.builder().put("window", window).put("count_gte", countGte).build();
        }
    }

    /**
     * 주의 질문(alert-rule.schema.json {@code Caution}). 생성기(V33)가 필드·자리표시를 이미 봤다.
     *
     * @param filter 근거 범위 안에서 셀 로그(IR 필터)
     * @param text 문구 틀 — 자리표시 {@code {count}}
     * @param countGte 보일 조건(이 건수 이상일 때만 문장을 준다)
     */
    record Caution(JsonObject filter, String text, long countGte) {
    }

    /** 만든·고친 기록. 기본 룰은 덮어쓴 적이 없으면 모두 빈 값이다. */
    record AuditStamp(Optional<Instant> createdAt, Optional<String> createdBy, Optional<Instant> updatedAt,
            Optional<String> updatedBy) {

        static final AuditStamp NONE = new AuditStamp(Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty());
    }

    /** 억제 창(AL-D6). */
    Duration suppressWindow() {
        return Durations.of(suppress);
    }

    /** 통지 실패 알람인가 — 화면으로만 보낸다(alerting.yaml "통지": 같은 채널로 실패를 알리면 또 실패한다). */
    boolean consoleOnly() {
        // 보고서 알람도 화면으로만 — 메일로 메일 실패를 알리면 또 실패하고, 생성 실패는 소유자 메일이 따로 간다(RP-D10).
        return NOTIFY_FAILURE_RULE.equals(id) || REPORT_FAILURE_RULE.equals(id) || REPORT_DELIVERY_FAILURE_RULE.equals(id);
    }

    /** 통지 실패 장애 알람의 룰 ID(alerting.md §4.4.1 #6, AL-R14). */
    static final String NOTIFY_FAILURE_RULE = "sys.notify_failure";

    /** 보고서 생성·발송 실패 시스템 알람의 룰 ID(RP-D10, H38). 콘텐츠 룰 파일은 schema/content/alerts가 낸다(A 후속). */
    static final String REPORT_FAILURE_RULE = "sys.report_failure";
    static final String REPORT_DELIVERY_FAILURE_RULE = "sys.report_delivery_failure";

    /**
     * API 응답 모양(alerting.yaml AlertRule).
     *
     * @param status 룰 적재 상태(AlertRuleStatus)
     */
    JsonObject toJson(JsonObject status) {
        return JsonObject.builder()
                .put("id", id)
                .put("origin", builtin ? "builtin" : "user")
                .put("kind", kind.wire())
                .put("kind_reasons", Fields.textArray(kindReasons))
                .put("rule_version", ruleVersion)
                .put("title", title)
                .put("help", Fields.nullableText(help))
                .put("description", Fields.nullableText(description))
                .put("applies_to", appliesTo)
                .put("scope", scope)
                .put("filter", Fields.nullable(filter))
                .put("threshold", threshold.isPresent() ? threshold.get().toJson() : Json.ofNull())
                .put("group_by", Fields.textArray(groupBy))
                .put("clear_filter", Fields.nullable(clearFilter))
                .put("aggregation", Fields.nullable(aggregation))
                .put("condition", Fields.nullable(condition))
                .put("evaluate_every", Fields.nullableText(evaluateEvery))
                .put("health", Fields.nullable(health))
                .put("suppress", suppress)
                .put("severity", severity.wire())
                .put("auto_resolve", autoResolve)
                .put("channels", Fields.textArray(channels))
                .put("enabled", enabled)
                .put("override", Fields.nullable(override))
                .put("defaults", Fields.nullable(defaults))
                .put("status", status)
                .put("created_at", Fields.nullableText(audit.createdAt().map(Instant::toString)))
                .put("created_by", Fields.nullableText(audit.createdBy()))
                .put("updated_at", Fields.nullableText(audit.updatedAt().map(Instant::toString)))
                .put("updated_by", Fields.nullableText(audit.updatedBy()))
                .build();
    }
}
