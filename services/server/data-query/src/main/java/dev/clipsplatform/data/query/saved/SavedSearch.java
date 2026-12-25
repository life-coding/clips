package dev.clipsplatform.data.query.saved;

// 저장된 검색 한 건 (작업 J42, spec/openapi/data-query.yaml SavedSearch). 표는 db/data-query/V1__saved_search.sql.

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;

/**
 * 저장된 검색. 불변이다.
 *
 * @param id 서버가 만든 ID
 * @param tenantId 테넌트(세션의 주체에서 온다, ADR-0002)
 * @param ownerUserId 만든 계정 ID
 * @param ownerDisplayName 만들 때의 표시 이름
 * @param name 이름(앞뒤 공백 없음, 1~128자)
 * @param visibility 개인·공유
 * @param dsl 검색 조건
 * @param time 기간
 * @param columns 결과 표 열. 빈 값 = 프리셋 기본 열
 * @param viewState 화면 상태 글(서버는 해석하지 않는다)
 * @param createdAt 만든 시각
 * @param updatedAt 고친 시각
 */
public record SavedSearch(UUID id, long tenantId, String ownerUserId, String ownerDisplayName, String name,
        Visibility visibility, String dsl, Time time, Optional<List<String>> columns, Optional<String> viewState,
        Instant createdAt, Instant updatedAt) {

    public SavedSearch {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(visibility, "visibility");
        Objects.requireNonNull(time, "time");
        columns = columns.map(List::copyOf);
        Objects.requireNonNull(viewState, "viewState");
    }

    /** 보이는 범위 (계약 {@code visibility}). */
    public enum Visibility {
        PRIVATE("private"),
        SHARED("shared");

        private final String wire;

        Visibility(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        /** @return 모르는 이름이면 빈 값 */
        public static Optional<Visibility> of(String wire) {
            for (Visibility value : values()) {
                if (value.wire.equals(wire)) {
                    return Optional.of(value);
                }
            }
            return Optional.empty();
        }
    }

    /**
     * 기간 (계약 {@code SavedSearchTime}): 상대 또는 절대 하나.
     *
     * @param relativeSeconds 상대 기간(초). 있으면 {@code from}·{@code to}는 빈 값
     * @param from 절대 기간 시작
     * @param to 절대 기간 끝
     */
    public record Time(OptionalInt relativeSeconds, Optional<Instant> from, Optional<Instant> to) {

        public Time {
            if (relativeSeconds.isPresent() == (from.isPresent() || to.isPresent()) || from.isPresent() != to.isPresent()) {
                throw new IllegalArgumentException("기간은 상대 또는 절대 하나다");
            }
        }

        public static Time relative(int seconds) {
            return new Time(OptionalInt.of(seconds), Optional.empty(), Optional.empty());
        }

        public static Time absolute(Instant from, Instant to) {
            return new Time(OptionalInt.empty(), Optional.of(from), Optional.of(to));
        }
    }
}
