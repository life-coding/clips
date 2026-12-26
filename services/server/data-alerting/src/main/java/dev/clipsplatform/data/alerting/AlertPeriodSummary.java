package dev.clipsplatform.data.alerting;

// 기간 알람 요약(alerting.yaml summarizeAlerts·AlertPeriodSummary, FX12): 보안 요약 보고서의 "기간에 생긴·해결한·끝에 남은 알람과
// 평균 처리 시간". 화면(GET /api/v1/alerts/summary)과 server 보고서(PDF·Excel)가 같은 계산을 써서 같은 숫자를 낸다(RP-R12).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.time.Instant;
import java.util.OptionalDouble;

/**
 * 기간 {@code [from, to)}의 알람 요약. 불변이다.
 *
 * @param raised 기간에 새로 생긴 알람({@code first_at ∈ [from, to)})
 * @param resolved 기간에 해결된 알람({@code resolved_at ∈ [from, to)})
 * @param openAtEnd 기간 끝에 남은 알람({@code first_at < to}이고 지금 열려 있거나 {@code to} 뒤에 해결됐다)
 * @param meanResolveSeconds {@code resolved}의 평균 처리 시간(발생 → 해결, 초). 해결된 알람이 없으면 빈 값
 */
public record AlertPeriodSummary(Instant from, Instant to, long raised, long resolved, long openAtEnd,
        OptionalDouble meanResolveSeconds) {

    public AlertPeriodSummary {
        if (!to.isAfter(from)) {
            throw new IllegalArgumentException("기간 끝이 시작보다 앞이거나 같다");
        }
        if (raised < 0 || resolved < 0 || openAtEnd < 0) {
            throw new IllegalArgumentException("건수는 0 이상이다");
        }
    }

    /** API 응답 모양(alerting.yaml AlertPeriodSummary). 칸 이름이 콘텐츠 원천 alert_summary의 결과 칸이다. */
    public JsonObject toJson() {
        return JsonObject.builder().put("from", AlertRows.time(from)).put("to", AlertRows.time(to)).put("raised", raised)
                .put("resolved", resolved).put("open_at_end", openAtEnd)
                .put("mean_resolve_seconds", meanResolveSeconds.isPresent()
                        ? Json.of(meanResolveSeconds.getAsDouble()) : Json.ofNull())
                .build();
    }
}
