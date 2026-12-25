package dev.clipsplatform.platform.report;

// 보고서 문서 모델 (docs/spec/report.md §4.2 #4, §4.10): 제목·머리·조건 + 칸(section)마다 숫자 타일·표·시계열·안내 하나.
//
// 도메인을 모른다 — "상위 공격자"·"롤업" 같은 뜻은 만드는 쪽(제품 앱)이 글자로 넣는다. 그리는 쪽(PdfRenderer·XlsxRenderer)은 이 값만 본다.
// 글자는 장비에서 온 것이 섞인다(공격명·호스트 이름) — 적대적 입력이다. 그리기가 길이를 자르고 제어 문자를 지운다(RP-N4).

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;

/**
 * 보고서 한 부. 불변이다.
 *
 * @param title 제목(머리 큰 글자, PDF 문서 제목)
 * @param headerLines 머리 아래 작은 글자 줄들(기간·시간대·비교 기간·생성 시각·주의)
 * @param conditions xlsx 첫 시트 "조건"의 행(이름 → 값). PDF에는 쓰지 않는다 — 같은 내용이 {@code headerLines}에 있다
 * @param sections 칸들. 차례대로 그린다
 */
public record ReportDocument(String title, List<String> headerLines, List<Fact> conditions, List<Section> sections) {

    public ReportDocument {
        headerLines = List.copyOf(headerLines);
        conditions = List.copyOf(conditions);
        sections = List.copyOf(sections);
    }

    /** 이름 → 값 한 줄. */
    public record Fact(String label, String value) {
    }

    /**
     * 칸 하나(= 보고서 항목 하나).
     *
     * @param title 칸 제목. xlsx 시트 이름도 이것에서 만든다(31자·금지 문자 정리)
     * @param question 칸이 답하는 질문 한 줄. 없으면 빈 글자
     * @param notes 근거 표시(롤업/원본·지연·잘림)
     * @param body 내용
     */
    public record Section(String title, String question, List<String> notes, Body body) {

        public Section {
            notes = List.copyOf(notes);
        }
    }

    /** 칸 내용. */
    public sealed interface Body permits Tiles, Table, TimeChart, Message {
    }

    /** 숫자 타일 묶음(한 줄에 최대 4개). */
    public record Tiles(List<Tile> tiles) implements Body {

        public Tiles {
            tiles = List.copyOf(tiles);
        }
    }

    /**
     * 숫자 타일 하나.
     *
     * @param value 값(없으면 빈 값 — "값 없음"으로 그린다. 0이 아니다)
     * @param valueText 값을 사람이 읽게 쓴 글자(단위 포함)
     * @param previous 비교 기간 값
     * @param comparison 비교 한 줄(예 "지난 기간 1,020 · +17.6%"). 없으면 빈 글자
     */
    public record Tile(String label, OptionalDouble value, String valueText, OptionalDouble previous,
            String comparison) {
    }

    /**
     * 표. 넘치면 쪽을 넘기고 머리 행을 되풀이한다.
     *
     * @param truncated 원천이 상한에 닿아 잘렸다("잘림"을 적는다)
     */
    public record Table(List<Column> columns, List<List<Cell>> rows, boolean truncated) implements Body {

        public Table {
            columns = List.copyOf(columns);
            rows = List.copyOf(rows.stream().map(List::copyOf).toList());
        }
    }

    /**
     * 표 머리 한 칸.
     *
     * @param weight 너비 비율(1 이상). PDF 열 너비와 xlsx 열 너비가 이것을 따른다
     */
    public record Column(String label, boolean numeric, int weight) {
    }

    /**
     * 표 칸 하나. 수·시각이면 xlsx에 그 형식으로 쓰고, 글자는 {@code text} 그대로(수식 주입 방지 후) 쓴다.
     *
     * @param text 사람이 읽는 글자(PDF는 이것만 그린다)
     * @param number 수 값. 수가 아니면 빈 값
     * @param time 시각(시스템 시간대의 벽시계 값). 시각이 아니면 빈 값
     */
    public record Cell(String text, OptionalDouble number, Optional<LocalDateTime> time) {

        public static Cell text(String text) {
            return new Cell(text, OptionalDouble.empty(), Optional.empty());
        }

        public static Cell number(double value, String text) {
            return new Cell(text, OptionalDouble.of(value), Optional.empty());
        }

        public static Cell time(LocalDateTime value, String text) {
            return new Cell(text, OptionalDouble.empty(), Optional.of(value));
        }

        /** 값 없음(빈 칸). */
        public static Cell empty() {
            return text("");
        }
    }

    /**
     * 시계열(선 또는 쌓은 막대). xlsx에는 {@code 시각 | 계열1 | 계열2 …} 표로 쓴다(RP-R13 — 차트를 넣지 않는다).
     *
     * @param kind 그리는 법
     * @param buckets 버킷 시작 시각(시스템 시간대의 벽시계 값)
     * @param bucketLabels 버킷 글자(축 눈금·xlsx 칸 글자)
     * @param series 계열. 값은 버킷 수와 같은 길이이고 {@code null}은 "모른다"(0이 아니다)
     * @param unit 값 단위 글자(예 "건")
     */
    public record TimeChart(ChartKind kind, List<LocalDateTime> buckets, List<String> bucketLabels,
            List<Series> series, String unit) implements Body {

        public TimeChart {
            buckets = List.copyOf(buckets);
            bucketLabels = List.copyOf(bucketLabels);
            series = List.copyOf(series);
            for (Series one : series) {
                if (one.values().size() != buckets.size()) {
                    throw new IllegalArgumentException("계열 값 수가 버킷 수와 다르다: " + one.name());
                }
            }
            if (bucketLabels.size() != buckets.size()) {
                throw new IllegalArgumentException("버킷 글자 수가 버킷 수와 다르다");
            }
        }
    }

    /** 시계열 그리는 법. */
    public enum ChartKind {
        LINE, STACKED_BAR
    }

    /**
     * 계열 하나.
     *
     * @param values 버킷별 값. {@code null}은 모른다(마지막 열린 버킷 등)
     */
    public record Series(String name, List<Double> values) {

        public Series {
            // List.copyOf는 null을 받지 않는다 — "모른다"를 담으려고 수정 불가 목록으로 감싼다.
            values = java.util.Collections.unmodifiableList(new java.util.ArrayList<>(values));
        }
    }

    /** 안내 한 줄(만들지 못한 항목의 이유, 데이터 없음 등). */
    public record Message(String text) implements Body {
    }
}
