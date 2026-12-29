package dev.clipsplatform.device.registry;

// 장비 대장이 요청을 거절한 이유 (spec/openapi/device-registry.yaml info.description "검사 규칙과 오류").
// 문제 유형 URN과 상태코드로 바꾸는 일은 HTTP를 아는 위 계층이 한다.

import java.util.List;
import java.util.Optional;

/**
 * 거절. 메시지({@link #getMessage()})는 고정 문장이고 입력 값을 담지 않는다 — 응답 {@code detail}에 그대로 쓴다.
 */
public final class RegistryRejection extends Exception {

    private static final long serialVersionUID = 1L;

    /** 거절 종류. 각 값의 문제 유형은 spec/openapi/common.yaml §1 등록부다. */
    public enum Kind {
        /** 400 {@code common.bad-request}: 값 모양(IP·CIDR·이름·글자). */
        INVALID,
        /** 404 {@code common.not-found}. */
        NOT_FOUND,
        /** 409 {@code device.registry.name-conflict}. */
        NAME_CONFLICT,
        /** 409 {@code device.registry.key-conflict}: 항목마다 위치와 가진 장비. */
        KEY_CONFLICT,
        /** 409 {@code device.registry.deleted}. */
        DELETED,
        /** 422 {@code device.registry.too-many-keys}. */
        TOO_MANY_KEYS,
        /** 422 {@code device.registry.ident-mode-incomplete}. */
        IDENT_MODE_INCOMPLETE,
        /** 422 {@code device.registry.unknown-reference}: 항목마다 칸 이름. */
        UNKNOWN_REFERENCE,
        /** 422 {@code device.registry.limit-exceeded}. */
        LIMIT_EXCEEDED,
        /** 409 {@code data.ingest.selection-conflict}(S33): 유효 목록의 겹침(ingest-config.md §4.12 R5). 항목마다 어긋난 곳. */
        SELECTION_CONFLICT
    }

    /**
     * 위치가 있는 세부 이유(common.yaml ProblemItem).
     *
     * @param pointer 요청 본문 안의 위치(RFC 6901)
     * @param field 칸 이름
     * @param reason 사람이 읽는 이유. 입력 값을 담지 않는다(키 충돌은 가진 장비의 번호만)
     */
    public record Item(Optional<String> pointer, Optional<String> field, String reason) {

        static Item at(String pointer, String reason) {
            return new Item(Optional.of(pointer), Optional.empty(), reason);
        }

        static Item field(String field, String reason) {
            return new Item(Optional.empty(), Optional.of(field), reason);
        }
    }

    private final Kind kind;
    private final transient List<Item> items;

    RegistryRejection(Kind kind, String detail, List<Item> items) {
        super(detail, null, false, false);
        this.kind = kind;
        this.items = List.copyOf(items);
    }

    RegistryRejection(Kind kind, String detail) {
        this(kind, detail, List.of());
    }

    public Kind kind() {
        return kind;
    }

    public List<Item> items() {
        return items;
    }
}
