package dev.clipsplatform.app.visibility.ops;

// 한 번의 수집 결과: 화면으로 나갈 PipelineSnapshot과, 그것을 만든 대상별 결과(리스너 목록이 다시 쓴다).

import dev.clipsplatform.data.query.json.JsonObject;
import java.time.Instant;
import java.util.List;

/**
 * 스냅샷 하나. 불변이다.
 *
 * <p>JSON 문자열을 만들어 둔다. 같은 스냅샷을 GET과 모든 SSE 연결이 내보내므로 연결마다 직렬화하지 않는다.
 *
 * @param sequence 수집 순번. 1부터 늘어난다. SSE가 "새 스냅샷이 있는가"를 이것으로 판단한다
 * @param collectedAt 스냅샷을 만든 시각(밀리초로 자른 값). SSE {@code id}가 이것의 epoch 밀리초다
 * @param body {@code PipelineSnapshot}
 * @param json {@code body}의 JSON 표기(한 줄)
 * @param scrapes 대상별 수집 결과. server 자신이 첫 번째다
 */
record CollectedSnapshot(long sequence, Instant collectedAt, JsonObject body, String json, List<Scrape> scrapes) {

    CollectedSnapshot {
        scrapes = List.copyOf(scrapes);
    }
}
