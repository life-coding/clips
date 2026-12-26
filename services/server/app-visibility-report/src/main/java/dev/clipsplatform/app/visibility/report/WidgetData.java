package dev.clipsplatform.app.visibility.report;

// 위젯 하나를 질의한 결과(화면 useWidgetData.ts WidgetData의 보고서 몫): 지금 기간 행, 비교 기간 행, 쓴 간격, 잘림·롤업 표시.
// 행은 칸 이름 → 값(문자열·수·참거짓·null) — 통계 결과 표(columns + rows)를 화면 statsRows와 같은 모양으로 푼 것이다.

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 위젯 결과. 불변이다.
 *
 * @param rows 지금 기간 행
 * @param previous 비교 기간 행. 비교하지 않거나 비교 질의가 실패했으면 빈 값(화면 "비교 불가")
 * @param interval 쓴 시계열 간격. 시계열이 아니면 빈 값
 * @param range 질의한 기간
 * @param truncated 실행 계층이 상한에서 잘랐다
 * @param rollupInterval 롤업에서 왔으면 그 단위(예 {@code 1h}). 원본이면 빈 값
 * @param zone 시계열 버킷의 원점 시간대(질의에 넣은 것과 같다 — 빈 버킷 채우기가 같은 경계를 쓴다)
 */
record WidgetData(List<Map<String, Object>> rows, Optional<List<Map<String, Object>>> previous,
        Optional<String> interval, WidgetQuery.Range range, boolean truncated, Optional<String> rollupInterval,
        java.time.ZoneId zone) {

    WidgetData {
        rows = List.copyOf(rows);
    }

    /** 통계 질의 한 번의 결과. */
    record StatsResult(List<String> columns, List<List<Object>> rows, boolean truncated, Optional<String> rollupInterval) {

        StatsResult {
            columns = List.copyOf(columns);
            rows = rows.stream().map(row -> java.util.Collections.unmodifiableList(new java.util.ArrayList<>(row))).toList();
        }

        /** 칸 이름 → 값 행(화면 statsRows). 칸 수가 모자란 행은 있는 칸까지만 담는다. */
        List<Map<String, Object>> records() {
            return rows.stream().map(row -> {
                Map<String, Object> record = new java.util.LinkedHashMap<>();
                for (int i = 0; i < columns.size() && i < row.size(); i++) {
                    record.put(columns.get(i), row.get(i));
                }
                return java.util.Collections.unmodifiableMap(record);
            }).toList();
        }
    }
}
