package dev.clipsplatform.app.visibility.report;

// 위젯 결과를 보고서 칸 모양으로 맞춘 것(화면 WidgetView·shape.ts·compute/week.ts의 보고서 몫 — 숫자를 정하는 단계).
// 글자 서식(천 단위·시각)은 아직 하지 않는다 — 골든(RP-D2)이 이 단계의 숫자를 웹과 대조한다. 서식은 ReportBuilder가 한다.
//
// 규칙(웹과 같다):
// - stat: 첫 행의 value.column 값(시계열 원천이면 버킷 합), rate가 있으면 값 × 배수 ÷ 기간 초. 비교 값은 같은 규칙으로 비교 행에서.
//   derive(비율)가 있으면 받은 행에 먼저 적용한다(model.ts applyDerive — 분모 0이면 값 없음).
// - top_table: 받은 행 순서 그대로, 칸 = viz.columns. rank_change면 첫 칸을 열쇠로 비교 행 순위와 견준다(↑n·↓n·=·신규, compute/week.ts).
// - line·stacked_bar: 버킷 = [from, to)를 간격으로 자른 시작 시각(UTC 내림), 빈 버킷은 0, 끝나지 않은 마지막 버킷에 행이 없으면 null.
//   값 칸에 rate가 있으면 버킷마다 값 × 배수 ÷ 버킷 초(shape.ts).
//   계열 = viz.series 칸 값마다(없으면 하나) — 다른 묶음 칸(예 action)은 합친다. 계열 순서는 합계가 큰 차례(화면은 색 표 차례라
//   다를 수 있다 — 숫자는 같다). "기타" 접기는 그리기(PDF)가 한다.

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** 칸 하나의 숫자. */
sealed interface ItemView {

    /**
     * 숫자 타일.
     *
     * @param value 값. 없으면 빈 값(0이 아니다)
     * @param previous 비교 기간 값. 비교하지 않거나 실패했으면 빈 값
     * @param comparing 위젯이 비교하는가({@code compare: previous_period})
     */
    record Stat(String label, String unit, Optional<Double> value, Optional<Double> previous, boolean comparing)
            implements ItemView {
    }

    /** 표 머리 한 칸. {@code unit}이 없으면 글자 칸이다. */
    record Column(String column, String label, Optional<String> unit) {

        boolean numeric() {
            return unit.isPresent() && !"text".equals(unit.get()) && !"timestamp".equals(unit.get());
        }
    }

    /**
     * 표.
     *
     * @param values 행마다 칸 값(결과 값 그대로 — 사전 이름 풀기는 그리기 전에 한다)
     * @param rankChanges 행마다 순위 변화 글자({@code 신규}·{@code =}·{@code ↑n}·{@code ↓n}). 순위 변화를 보지 않으면 빈 값,
     *     비교 결과가 없으면 칸마다 빈 값
     */
    record Table(List<Column> columns, List<List<Object>> values, Optional<List<Optional<String>>> rankChanges,
            boolean truncated) implements ItemView {

        public Table {
            columns = List.copyOf(columns);
            values = List.copyOf(values.stream()
                    .map(row -> java.util.Collections.unmodifiableList(new java.util.ArrayList<>(row))).toList());
        }
    }

    /** 시계열 계열 하나. {@code value}는 계열 칸의 원래 값(계열이 하나면 null). 값 null은 "모른다". */
    record Line(Object value, List<Double> values) {

        public Line {
            values = java.util.Collections.unmodifiableList(new java.util.ArrayList<>(values));
        }

        double total() {
            return values.stream().filter(java.util.Objects::nonNull).mapToDouble(Double::doubleValue).sum();
        }
    }

    /**
     * 시계열.
     *
     * @param kind {@code line} 또는 {@code stacked_bar}
     * @param seriesColumn 계열 칸 이름. 계열이 하나면 빈 값
     * @param measureLabel 값 이름(범례·xlsx 머리)
     */
    record Series(String kind, String interval, List<Instant> buckets, Optional<String> seriesColumn,
            String measureLabel, String unit, List<Line> lines) implements ItemView {

        public Series {
            buckets = List.copyOf(buckets);
            lines = List.copyOf(lines);
        }
    }
}
