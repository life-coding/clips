package dev.clipsplatform.app.visibility.search;

// 첫 바이트 뒤에 서버 쪽 실패로 끊은 응답의 수 (S4, ops-metrics.yaml QueryMetrics.stream_aborted_total).
// 클라이언트는 그런 실패를 problem으로 받지 못하므로(연결만 끊긴다) 서버가 세어 운영 화면에 알린다.

import java.util.Collection;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * 끊긴 스트림 수. 전체와 엔진별 몫을 센다. 스레드 안전하다(요청마다 가상 스레드가 부른다).
 *
 * <p>세는 것: {@link ResponseAbortedException#serverFailure()}가 참인 것만. 클라이언트가 먼저 끊은 경우(출력 실패)는
 * 세지 않는다 — 명세가 "서버 쪽 실패만"이라고 정했다. 첫 바이트 전 거절은 오류 본문으로 나가므로 이 예외가 되지 않는다.
 */
public final class StreamAbortCounter {

    private final LongAdder total = new LongAdder();
    private final Map<String, LongAdder> byEngine = new ConcurrentHashMap<>();

    /**
     * @param engines 등록된 엔진 이름. 한 번도 끊긴 적 없는 엔진도 0으로 보이게 미리 둔다(모르는 값이 아니라 0이다)
     */
    public StreamAbortCounter(Collection<String> engines) {
        for (String engine : engines) {
            byEngine.put(engine, new LongAdder());
        }
    }

    /**
     * 끊긴 응답 하나를 센다. 서버 쪽 실패가 아니면 아무것도 하지 않는다.
     *
     * @param aborted 바인딩이 받은 예외
     */
    public void record(ResponseAbortedException aborted) {
        if (!aborted.serverFailure()) {
            return;
        }
        total.increment();
        // 엔진을 고르기 전(검색이 아닌 경로)에는 엔진 몫이 없다. 등록되지 않은 이름은 늘리지 않는다 — 요청 값으로
        // 표가 커지지 않게(엔진 이름은 등록부에서 확인한 뒤에만 여기 온다).
        aborted.engine().map(byEngine::get).ifPresent(LongAdder::increment);
    }

    /** 전체 누적 수. */
    public long total() {
        return total.sum();
    }

    /** 엔진 이름 → 누적 수. 이름 순이다. */
    public Map<String, Long> byEngine() {
        Map<String, Long> out = new TreeMap<>();
        byEngine.forEach((engine, count) -> out.put(engine, count.sum()));
        return out;
    }
}
