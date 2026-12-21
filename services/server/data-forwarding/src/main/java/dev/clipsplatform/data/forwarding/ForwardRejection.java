package dev.clipsplatform.data.forwarding;

// 요청 거절 하나 (common.yaml Problem, forwarding.yaml 거절 표). detail·reason은 고정 문장만 — 입력 값을 되돌리지 않는다.

import java.util.List;

/** 거절. 검사 예외다 — 거절은 흐름이다. */
final class ForwardRejection extends Exception {

    private static final long serialVersionUID = 1L;

    /** 칸 하나의 이유(Problem.errors[]). */
    record Item(String pointer, String reason) {
    }

    private final int status;
    private final String type;
    private final String title;
    private final transient List<Item> items;

    ForwardRejection(int status, String type, String title, String detail, List<Item> items) {
        super(detail, null, false, false);
        this.status = status;
        this.type = type;
        this.title = title;
        this.items = List.copyOf(items);
    }

    int status() {
        return status;
    }

    /** {@code urn:problem:} 뒤의 이름(예 {@code data.forwarding.rule-limit}). */
    String type() {
        return type;
    }

    String title() {
        return title;
    }

    List<Item> items() {
        return items;
    }

    static ForwardRejection badRequest(String pointer, String reason) {
        return new ForwardRejection(400, "common.bad-request", "요청 모양이 명세와 다르다", reason,
                List.of(new Item(pointer, reason)));
    }

    static ForwardRejection ruleRejected(String pointer, String reason) {
        return new ForwardRejection(422, "data.forwarding.rule-rejected", "전송 규칙을 받을 수 없다", reason,
                List.of(new Item(pointer, reason)));
    }

    static ForwardRejection unsupportedFilter(String pointer, String reason) {
        return new ForwardRejection(422, "data.forwarding.unsupported-filter", "전송 범위에 쓸 수 없는 조건이다", reason,
                List.of(new Item(pointer, reason)));
    }

    static ForwardRejection ruleLimit(int max) {
        return new ForwardRejection(422, "data.forwarding.rule-limit", "켜진 전송 규칙이 상한에 닿았다",
                "켜진 전송 규칙은 " + max + "개까지다. 다른 규칙을 끄고 다시 한다", List.of());
    }

    static ForwardRejection notFound() {
        return new ForwardRejection(404, "common.not-found", "리소스가 없다", "그런 전송 규칙이 없다", List.of());
    }

    static ForwardRejection forbidden() {
        return new ForwardRejection(403, "common.forbidden", "권한이 없다", "읽기 관리자는 전송 규칙을 바꿀 수 없다", List.of());
    }

    static ForwardRejection conflict(String detail) {
        return new ForwardRejection(409, "common.conflict", "지금 상태와 맞지 않다", detail, List.of());
    }
}
