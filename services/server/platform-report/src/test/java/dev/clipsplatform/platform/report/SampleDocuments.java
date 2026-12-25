package dev.clipsplatform.platform.report;

// 그리기 테스트가 함께 쓰는 문서. 장비 문자열 자리에 적대적 값(수식·제어 문자·양방향 제어·이모지·아주 긴 글자)을 넣는다.

import dev.clipsplatform.platform.report.ReportDocument.Cell;
import dev.clipsplatform.platform.report.ReportDocument.ChartKind;
import dev.clipsplatform.platform.report.ReportDocument.Column;
import dev.clipsplatform.platform.report.ReportDocument.Fact;
import dev.clipsplatform.platform.report.ReportDocument.Message;
import dev.clipsplatform.platform.report.ReportDocument.Section;
import dev.clipsplatform.platform.report.ReportDocument.Series;
import dev.clipsplatform.platform.report.ReportDocument.Table;
import dev.clipsplatform.platform.report.ReportDocument.Tile;
import dev.clipsplatform.platform.report.ReportDocument.Tiles;
import dev.clipsplatform.platform.report.ReportDocument.TimeChart;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalDouble;

final class SampleDocuments {

    /** 수식 주입 문자열(CSV injection 표본). */
    static final String FORMULA = "=HYPERLINK(\"http://attacker.invalid\",\"클릭\")";
    /** 글꼴에 없는 글자(이모지)가 든 공격명. */
    static final String EMOJI_NAME = "공격🔥이름";
    /** 양방향 제어 문자로 글자 차례를 뒤집으려는 값. */
    static final String BIDI = "evil‮fdp.exe";

    private SampleDocuments() {
    }

    static ReportDocument summary(int tableRows) {
        List<List<Cell>> rows = new ArrayList<>();
        rows.add(List.of(Cell.text(FORMULA), Cell.text("KR"), Cell.number(1234, "1,234"), Cell.text("신규")));
        rows.add(List.of(Cell.text(EMOJI_NAME), Cell.text("-cmd|' /C calc'!A0"), Cell.number(99, "99"), Cell.text("↑2")));
        rows.add(List.of(Cell.text(BIDI), Cell.text("@SUM(1+1)"), Cell.number(7, "7"), Cell.text("=")));
        rows.add(List.of(Cell.text("줄\r\n바꿈\t탭"), Cell.text("+1"), Cell.number(3, "3"), Cell.text("↓1")));
        rows.add(List.of(Cell.text("가".repeat(5000)), Cell.text("US"), Cell.number(1, "1"), Cell.text("")));
        for (int i = rows.size(); i < tableRows; i++) {
            rows.add(List.of(Cell.text("10.0.0." + (i % 250)), Cell.text("JP"), Cell.number(i, String.valueOf(i)),
                    Cell.text("")));
        }
        List<LocalDateTime> buckets = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        List<Double> allow = new ArrayList<>();
        List<Double> deny = new ArrayList<>();
        for (int d = 0; d < 7; d++) {
            LocalDateTime at = LocalDateTime.of(2026, 12, 21 + d, 0, 0);
            buckets.add(at);
            labels.add(at.toLocalDate().toString());
            allow.add(100.0 + d * 10);
            deny.add(d == 6 ? null : 20.0 + d);
        }
        return new ReportDocument("보안 요약 — 주간", List.of("기간 2026-12-21 ~ 2026-12-27 (Asia/Seoul)", "비교 기간 2026-12-14 ~ 2026-12-20"),
                List.of(new Fact("기간", "2026-12-21 00:00 ~ 2026-12-28 00:00"), new Fact("시간대", "Asia/Seoul"),
                        new Fact("주의", FORMULA)),
                List.of(new Section("핵심 숫자", "이 기간에 얼마나 막았나?", List.of("롤업(1시간·1일)"),
                                new Tiles(List.of(new Tile("차단", OptionalDouble.of(1200), "1,200건", OptionalDouble.of(1000),
                                        "지난 기간 1,000 · +20.0%"), new Tile("위협 탐지", OptionalDouble.empty(), "값 없음",
                                        OptionalDouble.empty(), "비교 불가")))),
                        new Section("상위 공격자", "누가 반복해서 공격하나?", List.of("원본"),
                                new Table(List.of(new Column("출발지", false, 3), new Column("국가", false, 1),
                                        new Column("건수", true, 1), new Column("변화", false, 1)), rows, false)),
                        new Section("이벤트 추이", "언제 늘었나?", List.of(), new TimeChart(ChartKind.STACKED_BAR, buckets, labels,
                                List.of(new Series("허용", allow), new Series("차단", deny)), "건")),
                        new Section("장비별 날마다 로그 수", "", List.of(), new TimeChart(ChartKind.LINE, buckets, labels,
                                List.of(new Series("fw-01", allow), new Series(EMOJI_NAME, deny)), "건")),
                        new Section("존별 DDoS 통계", "", List.of(), new Message("이 항목을 만들지 못했다 — 질의 시간 초과"))));
    }
}
