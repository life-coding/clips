package dev.clipsplatform.data.query.ir;

import java.util.Optional;

/**
 * 질의가 읽는 행의 종류 (spec/ir/common.schema.json {@code Source}, S8).
 *
 * <p>생략하면 {@link #RECORDS}다 — S8 이전 질의의 뜻이 그대로 남는다. 원천마다 필드 이름 공간·집계·시간 뜻이
 * 다르다(spec/ir/README.md §3.3). 엔진이 못 하는 원천은 {@code Capabilities.sources}에 없고, 위 계층이 실행 전에
 * 거절한다(§4 4.14).
 */
public enum Source {

    /** 로그 레코드(Journal 레코드 하나 = 행 하나)와 그 롤업. */
    RECORDS("records"),
    /** 공격 단위 행(공격 하나 = 행 하나). 필드는 spec/ir/sources.json {@code attacks}. */
    ATTACKS("attacks"),
    /**
     * 개체 단위 행(S12, spec/ir/README.md §3.4). 필드는 spec/ir/sources.json {@code entities}. 아직 어느 엔진도 알리지 않아
     * 실행 전에 4.14로 거절된다 — 실행은 H 후속.
     */
    ENTITIES("entities");

    /** 기본값. spec/ir/common.schema.json {@code Source.default}. */
    public static final Source DEFAULT = RECORDS;

    private final String wireName;

    Source(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    /**
     * 선 IR 이름으로 찾는다.
     *
     * @return 모르는 이름이면 빈 값
     */
    public static Optional<Source> fromWireName(String wireName) {
        for (Source source : values()) {
            if (source.wireName.equals(wireName)) {
                return Optional.of(source);
            }
        }
        return Optional.empty();
    }
}
