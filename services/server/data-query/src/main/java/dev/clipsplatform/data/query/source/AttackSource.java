package dev.clipsplatform.data.query.source;

// 원천 attacks(공격 단위 행)의 필드 목록. 기계가 읽는 원본은 spec/ir/sources.json이고, 이 클래스는 그 목록을 코드로
// 옮긴 것이다 — 어긋나면 AttackSourceDriftTest가 실패한다. 뜻은 spec/ir/README.md §3.3.

import dev.clipsplatform.data.query.fields.Collation;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.FieldType;
import java.util.List;

/**
 * 원천 {@code attacks}의 이름 공간(spec/ir/README.md §3.3, §4 4.12).
 *
 * <p>레코드 필드·별칭·장비 칸은 이 원천에서 쓸 수 없다 — 이 목록이 닫힌 이름 공간이다. 그래서 {@link FieldRegistry}로
 * 내놓아 검증기({@code QueryValidator})·기준 구현이 레코드 레지스트리 대신 이것을 쓰게 한다.
 *
 * <p>이 클래스는 <b>장비 중립</b>이다(ADR-0009): 원천 카테고리({@code ddos})·연결 카테고리({@code threat})와 필드 이름만 안다.
 *
 * <p>불변이므로 스레드 안전하다.
 */
public final class AttackSource {

    /**
     * 원천 레코드의 카테고리. spec/ir/sources.json {@code attacks.record_category}에서 읽는다(AN-K3 — 장비 지식을 코드에 두지 않는다,
     * H39). 지금 값은 {@code ddos}다.
     */
    public static final String RECORD_CATEGORY = SourceDefaults.attackRecordCategory();
    /** 연결된 탐지 레코드의 카테고리(README §3.3 "연결된 탐지 레코드", S9). */
    public static final String LINKED_CATEGORY = "threat";

    // 원천 레코드에서 읽는 필드(레코드 레지스트리 이름).
    /** 공격 ID(레코드·행 같은 이름). */
    public static final String RECORD_ATTACK_ID = "attack_id";
    /** 공격 단계(레코드). */
    public static final String RECORD_PHASE = "attack_phase";
    /** 공격 속도(레코드). */
    public static final String RECORD_RATE = "rate";
    /** 존(레코드·행 같은 이름). */
    public static final String RECORD_ZONE = "zone";
    /** 연결 키(탐지 레코드). */
    public static final String LINKED_ATTACK_ID = "threat_attack_id";
    /** 연결된 속도(탐지 레코드). */
    public static final String LINKED_RATE = "threat_rate";

    // 행의 필드(sources.json attacks.fields).
    public static final String DEVICE_TYPE = "device_type";
    public static final String DEVICE_ID = "device_id";
    public static final String ATTACK_ID = "attack_id";
    public static final String ZONE = "zone";
    public static final String STARTED_AT = "attack_started_at";
    public static final String LAST_SEEN = "attack_last_seen";
    public static final String PEAK_RATE = "attack_peak_rate";
    public static final String PHASES = "attack_phases";
    public static final String PHASE_COUNT = "attack_phase_count";
    public static final String STATE = "attack_state";
    public static final String EVENTS = "attack_events";

    /** 단계 라벨. 이 순서가 {@code attack_phases}의 순서다(sources.json enum, 저장소 비트 1·2·4·8). */
    public static final List<String> PHASE_LABELS = List.of("start", "continue", "end", "unknown");
    /** 이 단계를 봤으면 끝난 공격이다. */
    public static final String CLOSED_PHASE = "end";
    public static final String STATE_OPEN = "open";
    public static final String STATE_CLOSED = "closed";

    /**
     * 이 원천이 받는 집계 kind(sources.json {@code aggregation_kinds}). {@code time_series}는 S13 계약(버킷 = 시작 시각)이지만
     * 실행은 H 후속이라 {@code QueryValidator}가 아직 거절한다.
     */
    public static final List<String> AGGREGATION_KINDS = List.of("count", "distinct_count", "top_n", "group_by", "time_series");

    /** 필드 정의(sources.json 순서). */
    private static final ClosedFieldRegistry FIELDS = new ClosedFieldRegistry.Builder()
            .add(DEVICE_TYPE, FieldType.INT32, Collation.NOT_APPLICABLE, "장비 유형 코드. 키의 일부")
            .add(DEVICE_ID, FieldType.INT64, Collation.NOT_APPLICABLE, "장비 ID. 키의 일부")
            .add(ATTACK_ID, FieldType.STRING, Collation.CASE_SENSITIVE, "공격 식별자. 키의 일부")
            .add(ZONE, FieldType.STRING, Collation.CASE_INSENSITIVE, "방어 존")
            .add(STARTED_AT, FieldType.TIMESTAMP, Collation.NOT_APPLICABLE, "처음 발생 시각")
            .add(LAST_SEEN, FieldType.TIMESTAMP, Collation.NOT_APPLICABLE, "마지막 발생 시각")
            .add(PEAK_RATE, FieldType.INT64, Collation.NOT_APPLICABLE, "최고 공격 속도")
            .add(PHASES, FieldType.STRING_LIST, Collation.CASE_INSENSITIVE, "본 단계 목록")
            .add(PHASE_COUNT, FieldType.INT32, Collation.NOT_APPLICABLE, "본 단계 수")
            .add(STATE, FieldType.STRING, Collation.CASE_INSENSITIVE, "open 또는 closed")
            .add(EVENTS, FieldType.INT64, Collation.NOT_APPLICABLE, "이 공격의 레코드 수")
            .build();

    /** 이 원천의 필드 레지스트리. 별칭이 없고 범위 필터를 모른다(모든 필드가 한 행에 있다). */
    public static final FieldRegistry REGISTRY = FIELDS;

    private AttackSource() {
    }

    /** sources.json 순서의 필드 이름. */
    public static List<String> fieldNames() {
        return FIELDS.names();
    }
}
