package dev.clipsplatform.data.query.memory;

// 기준 구현이 들고 있는 레코드 하나. 테스트와 다른 흐름(F·G)의 기준 데이터로 쓴다.

import dev.clipsplatform.data.query.ir.TimeField;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * 메모리 레코드 하나.
 *
 * <p>테넌트와 사이트를 <b>레코드가</b> 들고 있다. 질의가 아니라 레코드 쪽에 있어야 실행 계층이 주입한
 * 테넌트로 걸러낼 수 있다 (ADR-0002).
 *
 * <p>값이 없는 필드는 맵에 넣지 않는다. Journal 레코드와 같은 규칙이고
 * ({@code spec/journal/README.md} §2), 그래서 {@code exists}의 뜻이 "맵에 있는가"가 된다
 * (spec/ir/README.md §3.3).
 *
 * @param tenantId 데이터 격리 단위
 * @param siteId 사이트
 * @param fields 필드 이름 → 값. 로그 레코드에는 {@code event_time}이 있다(빌더가 넣는다). 공격 행에는 없다
 * @param raw 원본 바이트. 보관하지 않으면 빈 값
 */
public record MemoryRecord(int tenantId, int siteId, Map<String, MemoryValue> fields, Optional<byte[]> raw) {

    public MemoryRecord {
        // event_time을 여기서 요구하지 않는다: 기준 구현이 만드는 공격 행(원천 attacks, MemoryAttacks)에는 그 칸이 없다.
        // 로그 레코드는 빌더가 늘 넣고, 시간 축 값이 없는 레코드는 그 축의 범위에 들어가지 않는다(timeMicros).
        fields = Map.copyOf(fields);
    }

    public static Builder builder(int tenantId, int siteId, Instant eventTime) {
        return new Builder(tenantId, siteId, eventTime);
    }

    /** 그 시간 축의 값. 없으면 빈 값이고, 그 레코드는 그 축의 시간 범위에 들어가지 않는다. */
    public OptionalLong timeMicros(TimeField field) {
        MemoryValue value = fields.get(field.wireName());
        return value == null ? OptionalLong.empty() : OptionalLong.of(value.longValue());
    }

    /** 값이 있으면 돌려준다. 없으면 빈 값이고, 그 필드에 대한 모든 비교는 거짓이다 (§3.1). */
    public Optional<MemoryValue> value(String field) {
        return Optional.ofNullable(fields.get(field));
    }

    /** 테스트 데이터를 읽기 쉽게 만들기 위한 빌더. 제품 경로(데이터 경로)에서는 쓰지 않는다. */
    public static final class Builder {

        private final int tenantId;
        private final int siteId;
        private final Map<String, MemoryValue> fields = new LinkedHashMap<>();
        private Optional<byte[]> raw = Optional.empty();

        private Builder(int tenantId, int siteId, Instant eventTime) {
            this.tenantId = tenantId;
            this.siteId = siteId;
            fields.put(TimeField.EVENT_TIME.wireName(), MemoryValue.ofTimestamp(eventTime));
        }

        public Builder recvTime(Instant recvTime) {
            return put(TimeField.RECV_TIME.wireName(), MemoryValue.ofTimestamp(recvTime));
        }

        public Builder string(String field, String value) {
            return put(field, MemoryValue.ofString(value));
        }

        public Builder int64(String field, long value) {
            return put(field, MemoryValue.ofInt64(value));
        }

        public Builder ip(String field, String value) {
            return put(field, MemoryValue.ofIp(value));
        }

        public Builder country(String field, String value) {
            return put(field, MemoryValue.ofCountry(value));
        }

        public Builder timestamp(String field, Instant value) {
            return put(field, MemoryValue.ofTimestamp(value));
        }

        public Builder put(String field, MemoryValue value) {
            fields.put(field, value);
            return this;
        }

        public Builder raw(byte[] bytes) {
            this.raw = Optional.of(bytes.clone());
            return this;
        }

        public MemoryRecord build() {
            return new MemoryRecord(tenantId, siteId, fields, raw);
        }
    }
}
