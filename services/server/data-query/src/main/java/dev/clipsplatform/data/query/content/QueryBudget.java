package dev.clipsplatform.data.query.content;

// 위젯 질의 예산과 보조 질의 잇기 검사 (작업 H17). 규칙: spec/content/README.md §4.21(순서·깊이)·§4.28(질의 예산, SC2-N1·N2),
// 생성기 검사 V21·V22·V28의 server 쪽 방어선.
//
// 왜 server도 보는가: 생성기가 V21~V28을 아직 보지 않는다(A17b 전). 예산을 넘는 위젯이 팩에 들어가면 화면 하나가 질의를
// 위젯마다 넘게 보내 동시 8개 줄(SC-N4)을 막고, 기준선 점 상한(SC2-N1)을 넘으면 한 질의가 수만 점을 읽는다. 콘텐츠는 빌드
// 산출물이라 어긋나면 H16 상한 검사처럼 기동 때 실패한다 — 화면에서 조용히 느려지는 것보다 낫다.

import static dev.clipsplatform.data.query.content.ContentJson.array;
import static dev.clipsplatform.data.query.content.ContentJson.object;
import static dev.clipsplatform.data.query.content.ContentJson.optionalNumber;
import static dev.clipsplatform.data.query.content.ContentJson.optionalText;
import static dev.clipsplatform.data.query.content.ContentJson.text;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 위젯 질의 예산 검사. 상태가 없어 스레드 안전하다. 기동 때만 부른다. */
final class QueryBudget {

    /** README §4.28: 위젯 하나의 질의 수 상한(SC2-N2, V28). */
    static final int MAX_QUERIES = 3;

    /** widget.schema.json {@code StatsSource.inputs.maxItems}. */
    static final int MAX_INPUTS = 2;

    /** README §4.21: 보조 질의 의존 깊이(V21). 앞 결과를 기다리는 왕복이 2번을 넘지 않게 한다. */
    static final int MAX_DEPTH = 2;

    /** README §4.28: 기준선 계열 × 점 상한(SC2-N1, V22). */
    static final long MAX_BASELINE_CELLS = 20_000;

    /** README §4.28: 화면에 {@code time.max_range}가 없을 때의 최대 기간(30일). */
    static final long DEFAULT_MAX_RANGE_HOURS = 30 * 24;

    /** widget.schema.json {@code Baseline.weeks} 기본값(SC2-D2). */
    static final long DEFAULT_WEEKS = 4;

    /** 위젯 안에서 원천 자신을 가리키는 이름(common.schema.json {@code QueryId}). */
    static final String MAIN = "main";

    private static final long HOURS_PER_WEEK = 7 * 24;
    private static final Pattern RELATIVE_RANGE = Pattern.compile("^([1-9][0-9]{0,2})([mhd])$");

    private QueryBudget() {
    }

    /**
     * 위젯 하나를 본다.
     *
     * @param widget 위젯 원천
     * @param maxRange 놓인 화면의 {@code time.max_range}(README §3.2). 없으면 30일
     * @throws IllegalStateException 보조 질의 ID가 겹치거나 {@code main}이다, {@code then}·{@code time.anchor}가 없는 질의나
     *     자기를 가리킨다, 의존이 순환하거나 깊이가 2를 넘는다, 질의 수가 3을 넘는다, 기준선 위젯에 보조 질의가 있다,
     *     {@code last_week}와 {@code compare: previous_period}가 함께 있다, 기준선 계열 × 점이 20,000을 넘는다
     */
    static void check(JsonObject widget, Optional<String> maxRange, String where) {
        JsonObject source = object(widget.find("source").orElse(null), where + ".source");
        if (optionalText(source, "kind").filter("alerts"::equals).isPresent()) {
            // §4.35: 알람 원천은 룰마다 요청 하나다. 보조 질의·비교·기준선이 없다(V10).
            int rules = source.find("rule_ids").filter(JsonArray.class::isInstance)
                    .map(a -> ((JsonArray) a).items().size()).orElse(0);
            if (Math.max(1, rules) > MAX_QUERIES) {
                throw new IllegalStateException(where + ": 알람 요청이 " + rules + "개다 — 위젯 하나에 " + MAX_QUERIES
                        + "개까지(룰마다 하나, README §4.28·§4.35)");
            }
            return;
        }
        Map<String, JsonObject> queries = queries(source, where);
        requireAcyclic(queries, where);

        Optional<JsonObject> baseline = widget.find("viz").filter(JsonObject.class::isInstance)
                .flatMap(viz -> ((JsonObject) viz).find("baseline")).filter(JsonObject.class::isInstance)
                .map(JsonObject.class::cast);
        boolean compare = optionalText(source, "compare").filter("previous_period"::equals).isPresent();
        boolean lastWeek = baseline.map(b -> b.find("last_week").filter(JsonBool.class::isInstance)
                .map(v -> ((JsonBool) v).value()).orElse(true)).orElse(false);
        int inputs = queries.size() - 1;
        int count = 1 + inputs + (compare ? 1 : 0) + (baseline.isPresent() ? 1 : 0) + (lastWeek ? 1 : 0);
        if (count > MAX_QUERIES) {
            throw new IllegalStateException(where + ": 질의가 " + count + "개다 — 위젯 하나에 " + MAX_QUERIES
                    + "개까지(원천 + 보조 + 비교 + 기준선·지난주, README §4.28)");
        }
        if (baseline.isPresent() && inputs > 0) {
            throw new IllegalStateException(where + ": 기준선 위젯에 보조 질의를 두지 않는다(README §4.28)");
        }
        if (lastWeek && compare) {
            throw new IllegalStateException(where + ": baseline.last_week와 compare: previous_period를 함께 쓰지 않는다");
        }
        if (baseline.isPresent()) {
            long cells = baselineSeries(source) * baselinePoints(baseline.get(), maxRange, where);
            if (cells > MAX_BASELINE_CELLS) {
                throw new IllegalStateException(where + ": 기준선 계열 × 점이 " + cells + " — 상한 " + MAX_BASELINE_CELLS
                        + "(SC2-N1, README §4.28)");
            }
        }
    }

    /** {@code main} = 원천, 그다음 보조 질의(원래 순서). */
    private static Map<String, JsonObject> queries(JsonObject source, String where) {
        Map<String, JsonObject> out = new LinkedHashMap<>();
        out.put(MAIN, source);
        if (source.find("inputs").isEmpty()) {
            return out;
        }
        List<Json> inputs = array(source, "inputs", where + ".source");
        if (inputs.isEmpty() || inputs.size() > MAX_INPUTS) {
            throw new IllegalStateException(where + ": 보조 질의는 1~" + MAX_INPUTS + "개다: " + inputs.size());
        }
        for (Json json : inputs) {
            JsonObject input = object(json, where + ".source.inputs");
            String id = text(input, "id", where + ".source.inputs");
            if (out.containsKey(id)) {
                throw new IllegalStateException(where + ": 보조 질의 ID가 겹치거나 main이다: " + id);
            }
            out.put(id, input);
        }
        return out;
    }

    /** 질의마다 기다리는 질의({@code then[].input}, {@code time.anchor.input}). */
    private static Set<String> dependencies(JsonObject query, String what) {
        Set<String> out = new LinkedHashSet<>();
        if (query.find("then").isPresent()) {
            for (Json json : array(query, "then", what)) {
                out.add(text(object(json, what + ".then"), "input", what + ".then"));
            }
        }
        query.find("time").filter(JsonObject.class::isInstance)
                .flatMap(time -> ((JsonObject) time).find("anchor")).filter(JsonObject.class::isInstance)
                .ifPresent(anchor -> out.add(text((JsonObject) anchor, "input", what + ".time.anchor")));
        return out;
    }

    private static void requireAcyclic(Map<String, JsonObject> queries, String where) {
        Map<String, Set<String>> edges = new HashMap<>();
        for (Map.Entry<String, JsonObject> query : queries.entrySet()) {
            String what = where + " 질의 " + query.getKey();
            Set<String> needs = dependencies(query.getValue(), what);
            for (String need : needs) {
                if (!queries.containsKey(need) || need.equals(query.getKey())) {
                    throw new IllegalStateException(what + ": 없는 질의이거나 자기를 가리킨다: " + need);
                }
            }
            edges.put(query.getKey(), needs);
        }
        for (String id : queries.keySet()) {
            int depth = depth(id, edges, new ArrayList<>(), where);
            if (depth > MAX_DEPTH) {
                throw new IllegalStateException(where + ": 질의 " + id + "의 의존 깊이가 " + depth + " — "
                        + MAX_DEPTH + "까지(README §4.21)");
            }
        }
    }

    /** 가장 긴 의존 사슬의 간선 수. 질의가 셋 이하라 재귀가 얕다. */
    private static int depth(String id, Map<String, Set<String>> edges, List<String> path, String where) {
        if (path.contains(id)) {
            throw new IllegalStateException(where + ": 질의 의존이 순환한다: " + path + " → " + id);
        }
        path.add(id);
        int deepest = 0;
        for (String next : edges.get(id)) {
            deepest = Math.max(deepest, 1 + depth(next, edges, path, where));
        }
        path.remove(path.size() - 1);
        return deepest;
    }

    /** README §4.28: 계열 = 원천 {@code time_series.limit}(없으면 1). */
    private static long baselineSeries(JsonObject source) {
        return source.find("aggregation").filter(JsonObject.class::isInstance).map(JsonObject.class::cast)
                .filter(aggregation -> optionalText(aggregation, "kind").filter("time_series"::equals).isPresent())
                .flatMap(aggregation -> optionalNumber(aggregation, "limit")).orElse(1L);
    }

    /** README §4.28: 점 = (weeks − 1) × 168 + ⌈최대 기간⌉ₕ. */
    private static long baselinePoints(JsonObject baseline, Optional<String> maxRange, String where) {
        long weeks = optionalNumber(baseline, "weeks").orElse(DEFAULT_WEEKS);
        long hours = maxRange.map(range -> ceilHours(range, where)).orElse(DEFAULT_MAX_RANGE_HOURS);
        return (weeks - 1) * HOURS_PER_WEEK + hours;
    }

    /** common.schema.json {@code RelativeRange}({@code <양수><m|h|d>})를 올림한 시간 수로. */
    static long ceilHours(String range, String where) {
        Matcher matcher = RELATIVE_RANGE.matcher(range);
        if (!matcher.matches()) {
            throw new IllegalStateException(where + ": 상대 기간 모양이 다르다: " + range);
        }
        long amount = Long.parseLong(matcher.group(1));
        return switch (matcher.group(2)) {
            case "m" -> (amount + 59) / 60;
            case "h" -> amount;
            default -> amount * 24;
        };
    }
}
