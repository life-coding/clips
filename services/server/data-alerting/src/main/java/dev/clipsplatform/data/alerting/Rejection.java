package dev.clipsplatform.data.alerting;

// 요청을 받을 수 없다 — API가 RFC 9457 문제 본문으로 바꾼다(common.yaml Problem, 문제 유형 등록부).
// detail·reason에는 고정 문장만 담고 입력 값을 되돌리지 않는다(로그·화면 위조 방지, docs/coding-rules.md §3.2).

import java.util.List;

/** 거절. 검사 예외라 서비스가 던지는 길을 호출자가 놓치지 않는다. */
final class Rejection extends Exception {

    private static final long serialVersionUID = 1L;

    /** 위치가 있는 세부 오류(common.yaml ProblemItem). */
    record Item(String pointer, String reason) {
    }

    private final int status;
    private final String type;
    private final String title;
    private final transient List<Item> items;

    Rejection(int status, String type, String title, String detail, List<Item> items) {
        super(detail, null, false, false);
        this.status = status;
        this.type = type;
        this.title = title;
        this.items = List.copyOf(items);
    }

    int status() {
        return status;
    }

    /** {@code urn:problem:} 뒤의 이름. */
    String type() {
        return type;
    }

    String title() {
        return title;
    }

    List<Item> items() {
        return items;
    }

    static Rejection badRequest(String detail) {
        return new Rejection(400, "common.bad-request", "요청 모양이 명세와 다르다", detail, List.of());
    }

    static Rejection badRequest(String pointer, String reason) {
        return new Rejection(400, "common.bad-request", "요청 모양이 명세와 다르다", reason,
                List.of(new Item(pointer, reason)));
    }

    static Rejection forbidden() {
        return new Rejection(403, "common.forbidden", "권한이 없다", "읽기 관리자는 바꿀 수 없다", List.of());
    }

    static Rejection notFound(String detail) {
        return new Rejection(404, "common.not-found", "리소스가 없다", detail, List.of());
    }

    static Rejection conflict(String type, String title, String detail) {
        return new Rejection(409, type, title, detail, List.of());
    }

    static Rejection ruleRejected(String pointer, String reason) {
        return new Rejection(422, "data.alerting.rule-rejected", "룰을 저장할 수 없다", reason,
                List.of(new Item(pointer, reason)));
    }

    static Rejection channelRejected(String pointer, String reason) {
        return new Rejection(422, "data.alerting.channel-rejected", "채널을 저장할 수 없다", reason,
                List.of(new Item(pointer, reason)));
    }
}
