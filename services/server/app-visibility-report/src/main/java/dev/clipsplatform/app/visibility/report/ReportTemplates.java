package dev.clipsplatform.app.visibility.report;

// 보고서 템플릿 = 보고서 콘텐츠 화면(menu.section = report, 지금 report.summary — A25). 화면을 펼치는 일은 data-query의
// ContentBoards가 한다(같은 계층 앱 app-visibility-search를 보지 않는다 — report.md §4.10). 항목 차례는 화면 layout.items 차례다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 템플릿 읽기. 스레드 안전하다(펼치기 함수가 스레드 안전하면). */
final class ReportTemplates {

    /** 화면 하나 펼치기(ContentBoards::board). */
    @FunctionalInterface
    interface Boards {
        Optional<JsonObject> board(String id, long tenantId);
    }

    /**
     * 템플릿 하나.
     *
     * @param version 콘텐츠 팩 판(이력에 남긴다 — RP-D9)
     * @param maxRange 화면 {@code time.max_range}. 넘는 기간은 거절한다(§4.2 #2)
     * @param widgets 펼친 위젯, 화면 차례
     */
    record Template(String id, String title, String version, Optional<Duration> maxRange, List<JsonObject> widgets) {

        Template {
            widgets = List.copyOf(widgets);
        }

        boolean hasItem(String widgetId) {
            return widgets.stream().anyMatch(widget -> Js.text(widget, "id").filter(widgetId::equals).isPresent());
        }
    }

    private final Boards boards;

    ReportTemplates(Boards boards) {
        this.boards = boards;
    }

    /** 보고서 화면이면 템플릿. 없거나 보고서 화면이 아니면 빈 값. */
    Optional<Template> find(String id, long tenantId) {
        Optional<JsonObject> found = boards.board(id, tenantId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        JsonObject board = found.get();
        boolean report = Js.optionalObject(board, "menu").flatMap(menu -> Js.text(menu, "section"))
                .filter("report"::equals).isPresent();
        if (!report) {
            return Optional.empty();
        }
        // content.yaml Board.widgets는 위젯 ID → 위젯 객체다.
        Map<String, JsonObject> byId = new HashMap<>();
        for (Map.Entry<String, Json> entry : Js.optionalObject(board, "widgets").map(JsonObject::members)
                .orElse(Map.of()).entrySet()) {
            if (entry.getValue() instanceof JsonObject widget) {
                byId.put(entry.getKey(), widget);
            }
        }
        List<JsonObject> ordered = new ArrayList<>();
        for (Json item : Js.array(Js.optionalObject(board, "layout").orElse(JsonObject.builder().build()), "items")) {
            if (item instanceof JsonObject slot) {
                Js.text(slot, "widget").map(byId::get).ifPresent(ordered::add);
            }
        }
        Optional<Duration> maxRange = Js.optionalObject(board, "time").flatMap(time -> Js.text(time, "max_range"))
                .map(text -> Duration.ofMillis(WidgetQuery.intervalMs(text)));
        return Optional.of(new Template(id, Js.text(board, "title").orElse(id),
                Js.text(board, "pack_version").orElse("unknown"), maxRange, ordered));
    }
}
