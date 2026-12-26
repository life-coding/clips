package dev.clipsplatform.app.visibility.report;

// 위젯 결과 → ItemView (규칙은 ItemView 머리 주석 — 화면 WidgetView.tsx tileFor·shape.ts shapeTimeSeries·compute/week.ts rankChanges와 같다).
// 보고서가 그리는 viz는 stat·top_table·line·stacked_bar뿐이다(report.md §4.3 안 A). 계산 칸(derive)은 숫자 타일의 비율만 옮겼다
// (R2 — 차단율 타일, 화면 model.ts applyDerive). 점수·기준선·행 거르기·꼬리표가 있는 위젯과 시계열·표의 derive는 아직 옮기지 않았다 —
// 그 칸만 이유와 함께 실패로 둔다(조용히 다른 숫자를 내지 않게).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 결과 모양 맞추기. 상태가 없다. */
final class ItemShaper {

    private static final String BUCKET = "bucket_start";

    private ItemShaper() {
    }

    static ItemView shape(JsonObject widget, WidgetData data) throws WidgetRunner.UnsupportedWidget {
        JsonObject viz = Js.object(widget, "viz");
        for (String unsupported : List.of("score", "baseline", "row_filter", "tags")) {
            if (viz.has(unsupported)) {
                throw new WidgetRunner.UnsupportedWidget("보고서는 아직 이 그리는 법(" + unsupported + ")을 옮기지 않았다");
            }
        }
        String kind = Js.text(viz, "kind").orElse("");
        if (viz.has("derive") && !"stat".equals(kind)) {
            throw new WidgetRunner.UnsupportedWidget("보고서는 숫자 타일 밖의 계산 칸(derive)을 아직 옮기지 않았다");
        }
        boolean comparing = Js.optionalObject(widget, "source").flatMap(source -> Js.text(source, "compare"))
                .filter("previous_period"::equals).isPresent();
        return switch (kind) {
            case "stat" -> stat(widget, viz, data, comparing);
            // 목록(list)은 칸 목록이 순위 표와 같은 모양이다 — 보고서에서는 같은 표로 그린다(H39 장비 끊긴 시간).
            case "top_table", "list" -> table(viz, data);
            case "line", "stacked_bar" -> series(kind, viz, data);
            default -> throw new WidgetRunner.UnsupportedWidget("보고서는 아직 이 그리는 법(" + kind + ")을 그리지 못한다");
        };
    }

    // ------------------------------------------------------------------ stat

    private static ItemView stat(JsonObject widget, JsonObject viz, WidgetData data, boolean comparing) {
        JsonObject measure = Js.object(viz, "value");
        String column = Js.text(measure, "column").orElseThrow();
        String unit = Js.text(measure, "unit").orElse("count");
        String label = Js.text(measure, "label").orElse(Js.text(widget, "title").orElse(column));
        Optional<JsonObject> rate = Js.optionalObject(measure, "rate");
        long spanMs = data.range().spanMs();
        Optional<JsonObject> derive = Js.optionalObject(viz, "derive");
        Optional<Double> value = read(derived(data.rows(), derive), column, rate, spanMs);
        Optional<Double> previous = data.previous()
                .flatMap(rows -> read(derived(rows, derive), column, rate, spanMs));
        return new ItemView.Stat(label, unit, value, previous, comparing);
    }

    private static List<Map<String, Object>> derived(List<Map<String, Object>> rows, Optional<JsonObject> derive) {
        return derive.isEmpty() ? rows : applyDerive(rows, derive.get());
    }

    /**
     * 화면 model.ts applyDerive(숫자 타일 — timeSeries 거짓): 받은 행을 {@code per} 칸(없으면 하나)으로 묶어 계산한 칸을 만든다.
     * {@code ratio} = Σ분자 ÷ Σ분모 × scale. 분모 합이 0이거나 분모에 맞는 행이 없으면 null(0·무한대로 그리지 않는다). 분자에 맞는
     * 행이 없으면 0. 결과 행 = per 칸 + 계산한 칸, 묶음 순서는 처음 나온 순서. {@code where}는 server가 상수 참조를
     * {@code {column, in}}으로 풀어 준다(ContentBoards) — 풀리지 않은 상수 참조는 맞는 행 없음으로 본다(화면과 같다).
     */
    static List<Map<String, Object>> applyDerive(List<Map<String, Object>> rows, JsonObject derive) {
        List<String> per = Js.texts(derive, "per");
        Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            StringBuilder key = new StringBuilder();
            for (String column : per) {
                key.append(Js.scalar(row.get(column)).toJson()).append('\u0000');
            }
            groups.computeIfAbsent(key.toString(), ignored -> new ArrayList<>()).add(row);
        }
        if (groups.isEmpty() && per.isEmpty()) {
            groups.put("", List.of());
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (List<Map<String, Object>> group : groups.values()) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (String column : per) {
                row.put(column, group.isEmpty() ? null : group.get(0).get(column));
            }
            for (Json item : Js.array(derive, "columns")) {
                if (!(item instanceof JsonObject column)) {
                    continue;
                }
                double scale = column.find("scale").filter(JsonNumber.class::isInstance)
                        .map(number -> ((JsonNumber) number).doubleValue()).orElse(1.0);
                double[] numerator = termSum(group, Js.object(column, "numerator"));
                double[] denominator = termSum(group, Js.object(column, "denominator"));
                // 계약(content.yaml Derive.op)은 ratio 하나뿐이다.
                row.put(Js.text(column, "name").orElseThrow(), denominator[1] == 0 || denominator[0] == 0 ? null
                        : numerator[0] / denominator[0] * scale);
            }
            out.add(row);
        }
        return out;
    }

    /** {합, 맞은 행 수}. */
    private static double[] termSum(List<Map<String, Object>> rows, JsonObject term) {
        String column = Js.text(term, "column").orElseThrow();
        Optional<JsonObject> where = Js.optionalObject(term, "where");
        double sum = 0;
        int matched = 0;
        for (Map<String, Object> row : rows) {
            if (where.isPresent() && !matches(row, where.get())) {
                continue;
            }
            matched++;
            Optional<Double> value = numeric(row.get(column));
            if (value.isPresent()) {
                sum += value.get();
            }
        }
        return new double[] {sum, matched};
    }

    /** 화면 applyRowFilter의 equals·in(수는 수로, 글자는 글자로). 값이 없는 행·풀리지 않은 상수 참조는 맞지 않는다. */
    private static boolean matches(Map<String, Object> row, JsonObject where) {
        if (where.has("const_ref")) {
            return false;
        }
        List<Json> wanted = new ArrayList<>(Js.array(where, "in"));
        where.find("equals").ifPresent(wanted::add);
        if (wanted.isEmpty()) {
            // 화면 applyRowFilter: 비교할 값이 없으면 거르지 않는다.
            return true;
        }
        Object value = row.get(Js.text(where, "column").orElse(""));
        if (value == null) {
            return false;
        }
        return wanted.stream().anyMatch(candidate -> sameScalar(value, Js.value(candidate)));
    }

    private static boolean sameScalar(Object left, Object right) {
        if (right instanceof Number number) {
            return left instanceof Number other && other.doubleValue() == number.doubleValue();
        }
        return right instanceof String text && left instanceof String other && other.equals(text);
    }

    /** 화면 tileFor의 read: 시계열 원천이면 버킷 합, 아니면 첫 행. rate면 값 × 배수 ÷ 구간 초. */
    private static Optional<Double> read(List<Map<String, Object>> rows, String column, Optional<JsonObject> rate,
            long spanMs) {
        Optional<Double> value;
        if (rows.stream().anyMatch(row -> row.containsKey(BUCKET))) {
            double sum = 0;
            boolean any = false;
            for (Map<String, Object> row : rows) {
                Optional<Double> one = numeric(row.get(column));
                if (one.isPresent()) {
                    sum += one.get();
                    any = true;
                }
            }
            value = any ? Optional.of(sum) : Optional.empty();
        } else {
            value = rows.isEmpty() ? Optional.empty() : numeric(rows.get(0).get(column));
        }
        if (rate.isPresent() && value.isPresent()) {
            double multiplier = rate.get().find("multiplier").filter(JsonNumber.class::isInstance)
                    .map(number -> ((JsonNumber) number).doubleValue()).orElse(1.0);
            return spanMs <= 0 ? Optional.empty() : Optional.of(value.get() * multiplier / (spanMs / 1000.0));
        }
        return value;
    }

    // ------------------------------------------------------------------ top_table

    private static ItemView table(JsonObject viz, WidgetData data) {
        List<ItemView.Column> columns = new ArrayList<>();
        for (Json item : Js.array(viz, "columns")) {
            if (item instanceof JsonObject column) {
                String name = Js.text(column, "column").orElseThrow();
                columns.add(new ItemView.Column(name, Js.text(column, "label").orElse(name), Js.text(column, "unit")));
            }
        }
        List<List<Object>> values = new ArrayList<>();
        for (Map<String, Object> row : data.rows()) {
            List<Object> cells = new ArrayList<>();
            for (ItemView.Column column : columns) {
                cells.add(row.get(column.column()));
            }
            values.add(cells);
        }
        Optional<List<Optional<String>>> changes = Optional.empty();
        if (Js.bool(viz, "rank_change").orElse(false) && !columns.isEmpty()) {
            changes = Optional.of(rankChanges(data.rows(), data.previous(), columns.get(0).column()));
        }
        return new ItemView.Table(columns, values, changes, data.truncated());
    }

    /** compute/week.ts rankChanges: 비교 행(같은 정렬)에서 같은 열쇠의 순위. 없으면 신규. 비교 결과가 없으면 모두 빈 값. */
    static List<Optional<String>> rankChanges(List<Map<String, Object>> current,
            Optional<List<Map<String, Object>>> previous, String key) {
        if (previous.isEmpty()) {
            return current.stream().map(row -> Optional.<String>empty()).toList();
        }
        Map<String, Integer> before = new HashMap<>();
        List<Map<String, Object>> old = previous.get();
        for (int at = 0; at < old.size(); at++) {
            Optional<String> id = keyOf(old.get(at).get(key));
            if (id.isPresent()) {
                before.putIfAbsent(id.get(), at);
            }
        }
        List<Optional<String>> out = new ArrayList<>();
        for (int at = 0; at < current.size(); at++) {
            Optional<String> id = keyOf(current.get(at).get(key));
            if (id.isEmpty()) {
                out.add(Optional.empty());
                continue;
            }
            Integer was = before.get(id.get());
            if (was == null) {
                out.add(Optional.of("신규"));
            } else if (was == at) {
                out.add(Optional.of("="));
            } else {
                out.add(Optional.of(was > at ? "↑" + (was - at) : "↓" + (at - was)));
            }
        }
        return out;
    }

    /** compute/rows.ts keyOf: 문자열은 그대로, 그 밖은 JSON 표기. null이면 빈 값. */
    private static Optional<String> keyOf(Object value) {
        if (value == null) {
            return Optional.empty();
        }
        return Optional.of(value instanceof String text ? text : Js.scalar(value).toJson());
    }

    // ------------------------------------------------------------------ line·stacked_bar

    private static ItemView series(String kind, JsonObject viz, WidgetData data) throws WidgetRunner.UnsupportedWidget {
        List<Json> measures = Js.array(viz, "measures");
        if (measures.isEmpty() || !(measures.get(0) instanceof JsonObject measure)) {
            throw new WidgetRunner.UnsupportedWidget("시계열에 값 칸이 없다");
        }
        if (data.interval().isEmpty()) {
            throw new WidgetRunner.UnsupportedWidget("시계열 원천이 아니다");
        }
        String column = Js.text(measure, "column").orElseThrow();
        String unit = Js.text(measure, "unit").orElse("count");
        String label = Js.text(measure, "label").orElse(column);
        Optional<String> seriesColumn = Js.text(viz, "series");
        long step = WidgetQuery.intervalMs(data.interval().get());
        // 화면 shapeTimeSeries: rate면 버킷마다 값 × 배수 ÷ 버킷 초(예: 바이트 합 → bps).
        Optional<Double> rate = Js.optionalObject(measure, "rate").map(object -> object.find("multiplier")
                .filter(JsonNumber.class::isInstance).map(number -> ((JsonNumber) number).doubleValue()).orElse(1.0));
        List<Instant> buckets = WidgetQuery.bucketStarts(data.range(), data.interval().get(), data.zone());
        Map<Long, Integer> index = new HashMap<>();
        for (int i = 0; i < buckets.size(); i++) {
            index.put(buckets.get(i).toEpochMilli(), i);
        }
        // 계열 값(타입을 앞에 붙인 열쇠 — 수와 글자를 섞지 않는다, shape.ts valueKey) → 버킷 합.
        Map<String, Object> seriesValue = new LinkedHashMap<>();
        Map<String, double[]> sums = new LinkedHashMap<>();
        boolean[] filled = new boolean[buckets.size()];
        for (Map<String, Object> row : data.rows()) {
            Integer at = bucketIndex(row.get(BUCKET), index);
            if (at == null) {
                continue;
            }
            filled[at] = true;
            Optional<Double> value = numeric(row.get(column)).map(raw -> rate.isEmpty() ? raw
                    : raw * rate.get() / (step / 1000.0));
            if (value.isEmpty()) {
                continue;
            }
            Object raw = seriesColumn.map(row::get).orElse(null);
            String key = seriesColumn.isEmpty() ? "" : (raw == null ? "null:" : raw.getClass().getSimpleName() + ":" + raw);
            seriesValue.putIfAbsent(key, raw);
            sums.computeIfAbsent(key, ignored -> new double[buckets.size()])[at] += value.get();
        }
        int last = buckets.size() - 1;
        // 아직 끝나지 않은 마지막 버킷에 행이 없으면 0이 아니라 "모른다"(shape.ts openTail).
        boolean openTail = last >= 0 && buckets.get(last).toEpochMilli() + step > data.range().to().toEpochMilli()
                && !filled[last];
        List<ItemView.Line> lines = new ArrayList<>();
        for (Map.Entry<String, double[]> entry : sums.entrySet()) {
            List<Double> values = new ArrayList<>();
            for (int i = 0; i < buckets.size(); i++) {
                values.add(openTail && i == last ? null : entry.getValue()[i]);
            }
            lines.add(new ItemView.Line(seriesValue.get(entry.getKey()), values));
        }
        // 합계가 큰 차례, 같으면 처음 나온 차례(안정 정렬).
        lines.sort((a, b) -> Double.compare(b.total(), a.total()));
        return new ItemView.Series(kind, data.interval().get(), buckets, seriesColumn, label, unit, lines);
    }

    private static Integer bucketIndex(Object bucket, Map<Long, Integer> index) {
        if (!(bucket instanceof String text)) {
            return null;
        }
        try {
            return index.get(Instant.parse(text).toEpochMilli());
        } catch (java.time.format.DateTimeParseException e) {
            // 엔진이 약속한 RFC 3339가 아니면 그 행만 버린다(화면 Date.parse가 NaN을 내 버리는 것과 같다).
            return null;
        }
    }

    /** 수로 읽을 수 있는 값이면 수(화면 numeric — 유한한 수만). */
    static Optional<Double> numeric(Object value) {
        if (value instanceof Number number && Double.isFinite(number.doubleValue())) {
            return Optional.of(number.doubleValue());
        }
        return Optional.empty();
    }
}
