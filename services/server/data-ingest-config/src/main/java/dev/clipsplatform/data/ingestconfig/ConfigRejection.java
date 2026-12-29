package dev.clipsplatform.data.ingestconfig;

// 수신 설정이 요청을 거절한 이유. 문제 유형 URN·상태코드로 바꾸는 일은 HTTP를 아는 위 계층이 한다
// (등록부: spec/openapi/common.yaml §1).

import java.util.List;
import java.util.Optional;

/** 거절. 메시지는 고정 문장이고 입력 값을 담지 않는다 — 응답 {@code detail}에 그대로 쓴다. */
public final class ConfigRejection extends Exception {

    private static final long serialVersionUID = 1L;

    /** 거절 종류. */
    public enum Kind {
        /** 400 {@code common.bad-request}. */
        INVALID,
        /** 404 {@code common.not-found}. */
        NOT_FOUND,
        /** 409 {@code data.ops.listener-port-in-use}. */
        LISTENER_PORT_IN_USE,
        /** 422 {@code data.ingest.listener-rejected}. */
        LISTENER_REJECTED,
        /** 409 {@code data.ingest.device-type-name-conflict}. */
        DEVICE_TYPE_NAME_CONFLICT,
        /** 409 {@code data.ingest.device-type-builtin}. */
        DEVICE_TYPE_BUILTIN,
        /** 409 {@code data.ingest.device-type-retired}. */
        DEVICE_TYPE_RETIRED,
        /** 409 {@code data.ingest.device-type-in-use}. */
        DEVICE_TYPE_IN_USE,
        /** 422 {@code data.ingest.device-type-rejected}. */
        DEVICE_TYPE_REJECTED,
        /** 409 {@code common.conflict}: 초안 revision 충돌, 진행 중인 적용, 이미 활성, 후보에 이미 로그 유형. */
        CONFLICT,
        /** 422 {@code data.ingest.mapping-invalid}: 매핑에 error 수준 문제가 있다. 항목마다 위치. */
        MAPPING_INVALID,
        /** 422 {@code device.registry.unknown-reference}(S33): 장비 유형 목록·붙일 곳의 모르는 로그 유형·장비 유형·장비. */
        UNKNOWN_REFERENCE,
        /** 422 {@code device.registry.limit-exceeded}(S33): 목록 상한(IC-N17). */
        LIMIT_EXCEEDED,
        /** 409 {@code data.ingest.selection-conflict}(S33): 영향받는 유효 목록의 겹침(ingest-config.md §4.12 R5). 항목마다 어긋난 곳. */
        SELECTION_CONFLICT
    }

    /**
     * 위치가 있는 세부 이유(common.yaml ProblemItem).
     *
     * @param pointer 요청 본문 안의 위치
     * @param reason 이유
     */
    public record Item(Optional<String> pointer, String reason) {

        static Item at(String pointer, String reason) {
            return new Item(Optional.of(pointer), reason);
        }
    }

    private final Kind kind;
    private final transient List<Item> items;

    ConfigRejection(Kind kind, String detail, List<Item> items) {
        super(detail, null, false, false);
        this.kind = kind;
        this.items = List.copyOf(items);
    }

    ConfigRejection(Kind kind, String detail) {
        this(kind, detail, List.of());
    }

    public Kind kind() {
        return kind;
    }

    public List<Item> items() {
        return items;
    }
}
