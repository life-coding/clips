package dev.clipsplatform.app.visibility.ops;

// 대상 하나를 한 번 수집한 결과. 스냅샷 조립과 리스너 목록이 함께 쓴다.

import dev.clipsplatform.data.query.json.JsonObject;
import java.time.Instant;
import java.util.Optional;

/**
 * 수집 결과 하나.
 *
 * <p>{@code metrics}는 받아서 거른 값이 있으면 담는다 — {@code stale}이어도 담는다(런타임·시각을 알리기 위해).
 * <b>지표 값으로 쓸 수 있는지는 {@link #usable()}로만 판단한다</b>(명세 규칙 1: {@code ok}가 아니면 그 프로세스가
 * 원천인 지표는 모두 {@code null}).
 *
 * @param target 대상
 * @param status 수집 상태
 * @param metrics 거른 {@code ProcessMetrics}. {@code ok}·{@code stale}일 때만 있다
 * @param processCollectedAt 프로세스가 적은 수집 시각
 * @param ageMillis 그 시각부터 지금까지(ms). 음수(시계 차)는 0으로 둔다
 * @param error {@code ok}가 아닐 때 사람이 읽는 이유. 고정 문장이다(외부 입력·주소를 담지 않는다)
 */
record Scrape(ScrapeTarget target, Status status, Optional<JsonObject> metrics, Optional<Instant> processCollectedAt,
        Optional<Long> ageMillis, Optional<String> error) {

    /** ops-metrics.yaml {@code CollectStatus}. */
    enum Status {
        OK("ok"), STALE("stale"), UNREACHABLE("unreachable"), ERROR("error"), NOT_CONFIGURED("not_configured");

        private final String wire;

        Status(String wire) {
            this.wire = wire;
        }

        String wire() {
            return wire;
        }
    }

    /** 지표 값으로 쓸 수 있다({@code ok}). */
    boolean usable() {
        return status == Status.OK && metrics.isPresent();
    }

    static Scrape failed(ScrapeTarget target, Status status, String error) {
        return new Scrape(target, status, Optional.empty(), Optional.empty(), Optional.empty(), Optional.of(error));
    }
}
