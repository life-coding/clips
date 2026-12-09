package dev.clipsplatform.data.query.memory;

// 기준 구현의 공격 단위 행 계산 (spec/ir/README.md §3.3, S8·S9). 저장소 엔진(ClickHouse 상태 표·뷰)이 맞춰야 하는 뜻이다.

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.engine.DefaultScope;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.StringEquality;
import dev.clipsplatform.data.query.ir.TimeField;
import dev.clipsplatform.data.query.source.AttackSource;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * 레코드 목록에서 공격 행을 만든다.
 *
 * <p>규칙(README §3.3 표):
 * <ul>
 *   <li>원천 레코드 = 카테고리 {@code ddos}이고 {@code attack_id}가 빈 값이 아닌 문자열. 키 = 테넌트·site·{@code device_type}·
 *       {@code device_id}·{@code attack_id}(글자 그대로, {@code cs})</li>
 *   <li>기간으로 자르지 않는다 — 행 값은 공격 전체의 값이다. 기간 겹침은 질의 때 본다</li>
 *   <li>{@code attack_peak_rate} = max(원천 {@code rate}, 연결된 탐지 레코드의 {@code threat_rate})(S9). 연결 = 카테고리 {@code threat},
 *       같은 테넌트·site·장비, {@code threat_attack_id} = {@code attack_id}. 탐지 레코드는 이 칸에만 쓰이고 행을 만들지 않는다</li>
 * </ul>
 *
 * <p>행 순서는 키 순(device_type, device_id, 테넌트, site, attack_id 코드 포인트)이다 — 기준 구현의 tiebreaker(서수)가 곧 키
 * 순서가 되어 저장소 엔진의 tiebreaker(키, §3.3 "검색")와 같은 순서를 낸다.
 */
final class MemoryAttacks {

    private MemoryAttacks() {
    }

    /**
     * @param records 원천 records의 레코드 전체
     * @param fields 레코드 레지스트리. 카테고리 값의 비교 규칙({@code ci})을 찾는다
     * @return 공격 행. 필드 이름은 spec/ir/sources.json {@code attacks.fields}
     */
    static List<MemoryRecord> derive(List<MemoryRecord> records, FieldRegistry fields) {
        StringEquality category = StringEquality.of(fields, DefaultScope.CATEGORY);
        String sourceKey = category.key(FieldValueType.STRING, AttackSource.RECORD_CATEGORY);
        String linkedKey = category.key(FieldValueType.STRING, AttackSource.LINKED_CATEGORY);
        Map<Key, Attack> attacks = new LinkedHashMap<>();
        for (MemoryRecord record : records) {
            if (!inCategory(record, category, sourceKey)) {
                continue;
            }
            Optional<String> attackId = text(record, AttackSource.RECORD_ATTACK_ID);
            OptionalLong time = record.timeMicros(TimeField.EVENT_TIME);
            if (attackId.isEmpty() || time.isEmpty()) {
                continue;
            }
            attacks.computeIfAbsent(Key.of(record, attackId.get()), Attack::new).add(record, time.getAsLong());
        }
        for (MemoryRecord record : records) {
            if (!inCategory(record, category, linkedKey)) {
                continue;
            }
            Optional<String> attackId = text(record, AttackSource.LINKED_ATTACK_ID);
            if (attackId.isEmpty()) {
                continue;
            }
            Attack attack = attacks.get(Key.of(record, attackId.get()));
            if (attack != null) {
                // 연결된 레코드의 시각은 보지 않는다 — 공격 구간 밖이어도 센다(S9 "시간").
                integer(record, AttackSource.LINKED_RATE).ifPresent(attack::offerRate);
            }
        }
        List<Attack> sorted = new ArrayList<>(attacks.values());
        sorted.sort(Comparator.comparing(Attack::key, Key.ORDER));
        List<MemoryRecord> rows = new ArrayList<>(sorted.size());
        for (Attack attack : sorted) {
            rows.add(attack.row());
        }
        return List.copyOf(rows);
    }

    private static boolean inCategory(MemoryRecord record, StringEquality rule, String key) {
        Optional<MemoryValue> value = record.value(DefaultScope.CATEGORY);
        return value.isPresent() && value.get().type() == FieldValueType.STRING
                && rule.key(FieldValueType.STRING, value.get().stringValue()).equals(key);
    }

    /** 빈 값이 아닌 문자열. 저장소 MV의 {@code attack_id != ''}와 같다. */
    private static Optional<String> text(MemoryRecord record, String field) {
        return record.value(field)
                .filter(value -> value.type() == FieldValueType.STRING)
                .map(MemoryValue::stringValue)
                .filter(value -> !value.isEmpty());
    }

    /** 정수 값. 속도 칸은 int64다(레지스트리). 다른 타입이 들어 있으면 최고치에 넣지 않는다. */
    private static OptionalLong integer(MemoryRecord record, String field) {
        Optional<MemoryValue> value = record.value(field);
        if (value.isEmpty() || (value.get().type() != FieldValueType.INT64
                && value.get().type() != FieldValueType.INT32)) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(value.get().longValue());
    }

    /**
     * 공격 키. 장비 칸이 없는 레코드는 그 자리가 빈 값인 키로 묶는다(저장소는 헤더 기본값 0 — 정상 레코드에는 늘 있다).
     */
    private record Key(int tenantId, int siteId, Long deviceType, Long deviceId, String attackId) {

        static final Comparator<Key> ORDER = Comparator
                .comparing(Key::deviceType, Comparator.nullsFirst(Comparator.<Long>naturalOrder()))
                .thenComparing(Key::deviceId, Comparator.nullsFirst(Comparator.<Long>naturalOrder()))
                .thenComparingInt(Key::tenantId)
                .thenComparingInt(Key::siteId)
                .thenComparing(Key::attackId, StringEquality::codePointCompare);

        static Key of(MemoryRecord record, String attackId) {
            return new Key(record.tenantId(), record.siteId(), number(record, AttackSource.DEVICE_TYPE),
                    number(record, AttackSource.DEVICE_ID), attackId);
        }

        private static Long number(MemoryRecord record, String field) {
            Optional<MemoryValue> value = record.value(field);
            return value.isPresent() && value.get().value() instanceof Long number ? number : null;
        }
    }

    /** 공격 하나의 누적 상태. 만드는 동안만 산다. */
    private static final class Attack {

        private final Key key;
        private long started = Long.MAX_VALUE;
        private long lastSeen = Long.MIN_VALUE;
        private String zone;
        private Long peakRate;
        private final boolean[] phases = new boolean[AttackSource.PHASE_LABELS.size()];
        private long events;

        Attack(Key key) {
            this.key = key;
        }

        Key key() {
            return key;
        }

        void add(MemoryRecord record, long eventMicros) {
            events++;
            started = Math.min(started, eventMicros);
            lastSeen = Math.max(lastSeen, eventMicros);
            record.value(AttackSource.RECORD_ZONE)
                    .filter(value -> value.type() == FieldValueType.STRING)
                    .map(MemoryValue::stringValue)
                    // 코드 포인트 최대(저장소의 String max = 바이트 순서). 보통 공격의 존은 하나다.
                    .filter(value -> zone == null || StringEquality.codePointCompare(value, zone) > 0)
                    .ifPresent(value -> zone = value);
            integer(record, AttackSource.RECORD_RATE).ifPresent(this::offerRate);
            record.value(AttackSource.RECORD_PHASE)
                    .filter(value -> value.type() == FieldValueType.STRING)
                    // 라벨과 정확히 같은 값만 센다(README §3.3 표) — 저장소 transform과 같다.
                    .map(value -> AttackSource.PHASE_LABELS.indexOf(value.stringValue()))
                    .filter(index -> index >= 0)
                    .ifPresent(index -> phases[index] = true);
        }

        void offerRate(long rate) {
            if (peakRate == null || rate > peakRate) {
                peakRate = rate;
            }
        }

        MemoryRecord row() {
            Map<String, MemoryValue> fields = new LinkedHashMap<>();
            if (key.deviceType() != null) {
                fields.put(AttackSource.DEVICE_TYPE, new MemoryValue(FieldValueType.INT32, key.deviceType()));
            }
            if (key.deviceId() != null) {
                fields.put(AttackSource.DEVICE_ID, MemoryValue.ofInt64(key.deviceId()));
            }
            fields.put(AttackSource.ATTACK_ID, MemoryValue.ofString(key.attackId()));
            if (zone != null) {
                fields.put(AttackSource.ZONE, MemoryValue.ofString(zone));
            }
            fields.put(AttackSource.STARTED_AT, new MemoryValue(FieldValueType.TIMESTAMP, started));
            fields.put(AttackSource.LAST_SEEN, new MemoryValue(FieldValueType.TIMESTAMP, lastSeen));
            if (peakRate != null) {
                fields.put(AttackSource.PEAK_RATE, MemoryValue.ofInt64(peakRate));
            }
            List<String> seen = new ArrayList<>();
            for (int i = 0; i < phases.length; i++) {
                if (phases[i]) {
                    seen.add(AttackSource.PHASE_LABELS.get(i));
                }
            }
            fields.put(AttackSource.PHASES, MemoryValue.ofStringList(seen));
            fields.put(AttackSource.PHASE_COUNT, new MemoryValue(FieldValueType.INT32, (long) seen.size()));
            boolean closed = phases[AttackSource.PHASE_LABELS.indexOf(AttackSource.CLOSED_PHASE)];
            fields.put(AttackSource.STATE,
                    MemoryValue.ofString(closed ? AttackSource.STATE_CLOSED : AttackSource.STATE_OPEN));
            fields.put(AttackSource.EVENTS, MemoryValue.ofInt64(events));
            return new MemoryRecord(key.tenantId(), key.siteId(), fields, Optional.empty());
        }
    }
}
