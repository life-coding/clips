package dev.clipsplatform.data.query.memory;

// 기준 구현의 개체 단위 행 계산 (spec/ir/README.md §3.4, S12). 저장소 엔진(F13 상태 표 entity_seen_daily)이 맞춰야 하는 뜻이다.

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.engine.DefaultScope;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.StringEquality;
import dev.clipsplatform.data.query.ir.IpAddress;
import dev.clipsplatform.data.query.ir.TimeField;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.query.source.EntitySource;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;

/**
 * 레코드 목록에서 개체 행을 만든다. 두 단계다 — 저장소와 같은 모양으로:
 * <ol>
 *   <li>만들 때 한 번: 종류({@link EntitySource.Kind})마다 (키, UTC 날)별 건수·처음·마지막 시각(F13 상태 표와 같은 단위)</li>
 *   <li>질의마다: 넓힌 날 범위로 행을 계산한다({@link #rows})</li>
 * </ol>
 *
 * <p>모으는 조건(F13 MV와 같다): 카테고리 비교 키가 종류의 카테고리, 값이 있고 빈 문자열이 아니며 지정되지 않은 주소
 * ({@code 0.0.0.0}·{@code ::})가 아니다. 포트 0은 넣는다(F13 결정). 조치 조건이 있으면 {@code action} 비교 키가 목록 안.
 *
 * <p>행 순서는 키 순(device_type, device_id, 테넌트, site, category, entity_kind, entity_value 코드 포인트)이다 — 기준 구현의
 * tiebreaker(서수)가 곧 이 순서가 되어 저장소 엔진의 tiebreaker(키, §3.4)와 같은 순서를 낸다.
 *
 * <p>불변이므로 스레드 안전하다.
 */
final class MemoryEntities {

    /** IPv4-mapped IPv6의 앞 12바이트({@code ::ffff:}). */
    private static final int MAPPED_PREFIX = 12;
    private static final int IPV6_WORDS = 8;

    /** 키 순으로 정렬한 개체. */
    private final List<Entity> entities;

    private MemoryEntities(List<Entity> entities) {
        this.entities = List.copyOf(entities);
    }

    /**
     * @param records 원천 records의 레코드 전체
     * @param fields 레코드 레지스트리. 카테고리·조치 값의 비교 규칙을 찾는다
     * @param kinds 모으는 종류(저장소 설정 {@code entity.kinds}와 같아야 엔진 대조가 맞는다)
     */
    static MemoryEntities of(List<MemoryRecord> records, FieldRegistry fields, List<EntitySource.Kind> kinds) {
        StringEquality category = StringEquality.of(fields, DefaultScope.CATEGORY);
        StringEquality action = StringEquality.of(fields, EntitySource.ACTION_FIELD);
        Map<Key, Entity> out = new LinkedHashMap<>();
        for (EntitySource.Kind kind : kinds) {
            String categoryKey = category.key(FieldValueType.STRING, kind.category());
            Set<String> actions = new HashSet<>();
            for (String value : kind.actions()) {
                actions.add(action.key(FieldValueType.STRING, value));
            }
            for (MemoryRecord record : records) {
                if (!textKey(record, DefaultScope.CATEGORY, category).filter(categoryKey::equals).isPresent()) {
                    continue;
                }
                if (!actions.isEmpty() && !textKey(record, EntitySource.ACTION_FIELD, action)
                        .filter(actions::contains).isPresent()) {
                    continue;
                }
                OptionalLong time = record.timeMicros(TimeField.EVENT_TIME);
                Optional<Value> value = record.value(kind.field()).flatMap(v -> Value.of(kind.shape(), v));
                if (time.isEmpty() || value.isEmpty()) {
                    continue;
                }
                Key key = Key.of(record, kind, value.get().text());
                out.computeIfAbsent(key, k -> new Entity(k, value.get())).add(time.getAsLong());
            }
        }
        List<Entity> sorted = new ArrayList<>(out.values());
        sorted.sort(Comparator.comparing(Entity::key, Key.ORDER));
        return new MemoryEntities(sorted);
    }

    /**
     * 질의 기간의 개체 행(§3.4 표). 행은 넓힌 날 범위 [⌊from⌋, ⌈to⌉)와 보관 지평 안의 날에 레코드가 있는 개체이고,
     * {@code entity_first_seen}만 기간 시작으로 자르지 않는다(지평 안, ⌈to⌉ 이전의 모든 날).
     *
     * @param range 질의 기간
     * @param horizon 보관 지평의 첫 날({@link EntitySource#horizonDay})
     * @return 필드 이름이 spec/ir/sources.json {@code entities.fields}인 행. 키 순
     */
    List<MemoryRecord> rows(TimeRange range, LocalDate horizon) {
        long toDay = EntitySource.toDay(range.to()).toEpochDay();
        long horizonDay = horizon.toEpochDay();
        long fromDay = Math.max(EntitySource.fromDay(range.from()).toEpochDay(), horizonDay);
        List<MemoryRecord> rows = new ArrayList<>();
        if (fromDay >= toDay) {
            // 기간 전체가 보관 지평 앞이다 — 읽을 날이 없다.
            return List.of();
        }
        for (Entity entity : entities) {
            entity.row(fromDay, toDay, horizonDay).ifPresent(rows::add);
        }
        return List.copyOf(rows);
    }

    /** 문자열 값의 비교 키. 문자열이 아니면 빈 값. */
    private static Optional<String> textKey(MemoryRecord record, String field, StringEquality rule) {
        return record.value(field)
                .filter(value -> value.type() == FieldValueType.STRING)
                .map(value -> rule.key(FieldValueType.STRING, value.stringValue()));
    }

    /**
     * 값 하나: 정규 글자와 타입 칸 값.
     *
     * @param text {@code entity_value}
     * @param ip {@code entity_ip}. IP 모양이 아니면 null
     * @param port {@code entity_port}. 포트 모양이 아니면 null
     */
    private record Value(String text, IpAddress ip, Long port) {

        /** 모양에 맞는 값이 아니거나, 비었거나, 지정되지 않은 주소면 빈 값(저장소 MV의 WHERE와 같다). */
        static Optional<Value> of(EntitySource.Shape shape, MemoryValue value) {
            return switch (shape) {
                case IP -> value.type() == FieldValueType.IP ? ip((IpAddress) value.value()) : Optional.empty();
                case PORT -> integral(value).map(n -> new Value(Long.toString(n), null, n));
                case INTEGER -> integral(value).map(n -> new Value(Long.toString(n), null, null));
                case TEXT -> value.type() == FieldValueType.STRING && !value.stringValue().isEmpty()
                        ? Optional.of(new Value(value.stringValue(), null, null)) : Optional.empty();
            };
        }

        private static Optional<Long> integral(MemoryValue value) {
            return value.type() == FieldValueType.INT32 || value.type() == FieldValueType.INT64
                    ? Optional.of(value.longValue()) : Optional.empty();
        }

        /**
         * IP 값. IPv4-mapped IPv6는 IPv4로 본다 — 저장소는 IPv4를 mapped로 저장하므로 둘은 같은 개체다. 글자는 저장소 MV와 같다:
         * IPv4(와 mapped)는 점 십진, 나머지는 ClickHouse {@code toString(IPv6)}과 같은 RFC 5952 표기.
         */
        private static Optional<Value> ip(IpAddress address) {
            byte[] bytes = address.bytes();
            if (bytes.length == 16 && mapped(bytes)) {
                address = IpAddress.parse(dotted(bytes, MAPPED_PREFIX));
                bytes = address.bytes();
            }
            if (allZero(bytes)) {
                // 0.0.0.0·:: — 주소 없음이지 개체가 아니다(F13).
                return Optional.empty();
            }
            String text = bytes.length == 4 ? dotted(bytes, 0) : ipv6Text(bytes);
            return Optional.of(new Value(text, address, null));
        }
    }

    private static boolean mapped(byte[] bytes) {
        for (int i = 0; i < 10; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return (bytes[10] & 0xff) == 0xff && (bytes[11] & 0xff) == 0xff;
    }

    private static boolean allZero(byte[] bytes) {
        for (byte b : bytes) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static String dotted(byte[] bytes, int offset) {
        return (bytes[offset] & 0xff) + "." + (bytes[offset + 1] & 0xff) + "." + (bytes[offset + 2] & 0xff) + "."
                + (bytes[offset + 3] & 0xff);
    }

    /**
     * ClickHouse {@code formatIPv6}과 같은 글자: 소문자 16진, 앞 0 없음, 가장 긴(같으면 앞의) 0 묶음 두 개 이상을 {@code ::}로
     * (RFC 5952). 앞 여섯 묶음만 0이면 끝 4바이트를 점 십진으로 쓴다({@code ::1.2.3.4}) — ClickHouse가 그렇게 쓴다.
     */
    static String ipv6Text(byte[] bytes) {
        int[] words = new int[IPV6_WORDS];
        for (int i = 0; i < IPV6_WORDS; i++) {
            words[i] = ((bytes[2 * i] & 0xff) << 8) | (bytes[2 * i + 1] & 0xff);
        }
        int bestBase = -1;
        int bestLength = 0;
        for (int i = 0; i < IPV6_WORDS; ) {
            if (words[i] != 0) {
                i++;
                continue;
            }
            int start = i;
            while (i < IPV6_WORDS && words[i] == 0) {
                i++;
            }
            if (i - start > bestLength) {
                bestBase = start;
                bestLength = i - start;
            }
        }
        if (bestLength < 2) {
            bestBase = -1;
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < IPV6_WORDS; i++) {
            if (bestBase >= 0 && i >= bestBase && i < bestBase + bestLength) {
                if (i == bestBase) {
                    out.append(':');
                }
                continue;
            }
            if (i != 0) {
                out.append(':');
            }
            if (i == 6 && bestBase == 0 && bestLength == 6) {
                out.append(dotted(bytes, MAPPED_PREFIX));
                break;
            }
            out.append(Integer.toHexString(words[i]));
        }
        if (bestBase >= 0 && bestBase + bestLength == IPV6_WORDS) {
            out.append(':');
        }
        return out.toString();
    }

    /** 개체 키. 장비 칸이 없는 레코드는 그 자리가 빈 값인 키로 묶는다(정상 레코드에는 늘 있다). */
    private record Key(int tenantId, int siteId, Long deviceType, Long deviceId, String category, String kind,
            String value) {

        static final Comparator<Key> ORDER = Comparator
                .comparing(Key::deviceType, Comparator.nullsFirst(Comparator.<Long>naturalOrder()))
                .thenComparing(Key::deviceId, Comparator.nullsFirst(Comparator.<Long>naturalOrder()))
                .thenComparingInt(Key::tenantId)
                .thenComparingInt(Key::siteId)
                .thenComparing(Key::category, StringEquality::codePointCompare)
                .thenComparing(Key::kind, StringEquality::codePointCompare)
                .thenComparing(Key::value, StringEquality::codePointCompare);

        static Key of(MemoryRecord record, EntitySource.Kind kind, String value) {
            // 카테고리는 레코드 값이 아니라 종류의 카테고리(키 꼴)다 — 저장소도 상수로 넣는다.
            return new Key(record.tenantId(), record.siteId(), number(record, EntitySource.DEVICE_TYPE),
                    number(record, EntitySource.DEVICE_ID), kind.category(), kind.field(), value);
        }

        private static Long number(MemoryRecord record, String field) {
            Optional<MemoryValue> value = record.value(field);
            return value.isPresent() && value.get().value() instanceof Long number ? number : null;
        }
    }

    /** 개체 하나의 날별 상태. 만들 때만 바뀌고 그 뒤로는 읽기만 한다. */
    private static final class Entity {

        private final Key key;
        private final Value value;
        /** epoch 날 → {건수, 처음, 마지막}. */
        private final TreeMap<Long, long[]> days = new TreeMap<>();

        Entity(Key key, Value value) {
            this.key = key;
            this.value = value;
        }

        Key key() {
            return key;
        }

        void add(long eventMicros) {
            long day = Math.floorDiv(eventMicros, 86_400_000_000L);
            long[] state = days.computeIfAbsent(day, d -> new long[] {0, Long.MAX_VALUE, Long.MIN_VALUE});
            state[0]++;
            state[1] = Math.min(state[1], eventMicros);
            state[2] = Math.max(state[2], eventMicros);
        }

        Optional<MemoryRecord> row(long fromDay, long toDay, long horizonDay) {
            long events = 0;
            long last = Long.MIN_VALUE;
            long activeDays = 0;
            long first = Long.MAX_VALUE;
            for (Map.Entry<Long, long[]> entry : days.subMap(horizonDay, true, toDay, false).entrySet()) {
                long[] state = entry.getValue();
                first = Math.min(first, state[1]);
                if (entry.getKey() >= fromDay) {
                    events += state[0];
                    last = Math.max(last, state[2]);
                    activeDays++;
                }
            }
            if (events == 0) {
                // 범위 안 날에 레코드가 없는 개체는 행이 없다(F13 뷰의 HAVING entity_events > 0).
                return Optional.empty();
            }
            Map<String, MemoryValue> fields = new LinkedHashMap<>();
            if (key.deviceType() != null) {
                fields.put(EntitySource.DEVICE_TYPE, new MemoryValue(FieldValueType.INT32, key.deviceType()));
            }
            if (key.deviceId() != null) {
                fields.put(EntitySource.DEVICE_ID, MemoryValue.ofInt64(key.deviceId()));
            }
            fields.put(EntitySource.CATEGORY, MemoryValue.ofString(key.category()));
            fields.put(EntitySource.KIND, MemoryValue.ofString(key.kind()));
            fields.put(EntitySource.VALUE, MemoryValue.ofString(key.value()));
            if (value.ip() != null) {
                fields.put(EntitySource.IP, new MemoryValue(FieldValueType.IP, value.ip()));
            }
            if (value.port() != null) {
                fields.put(EntitySource.PORT, new MemoryValue(FieldValueType.INT32, value.port()));
            }
            fields.put(EntitySource.FIRST_SEEN, new MemoryValue(FieldValueType.TIMESTAMP, first));
            fields.put(EntitySource.LAST_SEEN, new MemoryValue(FieldValueType.TIMESTAMP, last));
            fields.put(EntitySource.EVENTS, MemoryValue.ofInt64(events));
            fields.put(EntitySource.DAYS, new MemoryValue(FieldValueType.INT32, activeDays));
            return Optional.of(new MemoryRecord(key.tenantId(), key.siteId(), fields, Optional.empty()));
        }
    }
}
