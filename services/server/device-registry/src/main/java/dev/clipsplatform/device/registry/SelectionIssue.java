package dev.clipsplatform.device.registry;

// 유효 목록 하나의 겹침·상한 문제 (docs/spec/ingest-config.md v3 §4.12 R5 (a)~(f), IC-R31·IC-N17).
// 규칙은 data 계층(data-ingest-config SelectionRules)에 있고 ingest(D9)와 같다. 장비 계층은 결과만 받아 거절로 바꾼다.

import java.util.Objects;

/**
 * 문제 하나. 불변이다.
 *
 * @param kind 상한(422)인가 겹침(409)인가
 * @param rule R5의 어느 규칙인가({@code a}~{@code f})
 * @param reason 사람이 읽는 이유 — 겹친 유형·종류 칸 값. 값은 조작될 수 있는 글자라 제어 문자를 지운 것이다
 */
public record SelectionIssue(Kind kind, char rule, String reason) {

    /** 문제 종류. */
    public enum Kind {
        /** IC-N17 상한(유효 목록 32, 형식 칸 8, 붙인 수). */
        LIMIT,
        /** §4.12 R5 겹침. */
        OVERLAP
    }

    public SelectionIssue {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(reason, "reason");
    }

    /** 앞에 어느 목록인지(장비·장비 유형)를 붙인 같은 문제. */
    public SelectionIssue in(String where) {
        return new SelectionIssue(kind, rule, where + ": " + reason);
    }
}
