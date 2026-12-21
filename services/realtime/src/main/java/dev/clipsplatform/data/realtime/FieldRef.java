package dev.clipsplatform.data.realtime;

// 룰이 가리키는 필드 하나 — 이름(또는 OCSF 별칭)을 schema 생성물(FieldIds)로 풀어 field_id·타입·비교 규칙을 붙인다(ADR-0009:
// 필드 이름을 이 모듈에 복사하지 않는다). 장비 고유 필드(Parsers 칸 표)는 1차 범위 밖이라 풀지 않는다(R1 PR "남은 문제").

import dev.clipsplatform.data.journal.JournalRecordView;
import dev.clipsplatform.data.schema.FieldIds;
import java.util.Optional;

/**
 * 필드 참조. 불변이다.
 *
 * @param id field_id
 * @param name 룰에 적힌 이름(발동의 group_values.field에 그대로 쓴다)
 * @param type 표준 타입
 * @param header 값이 레코드 헤더에 있는가(event_time·recv_time·tenant_id·site_id·device_id·device_type·module_id)
 * @param caseInsensitive 문자열 비교 키를 소문자로 접는가(collation {@code ci}, §3.13)
 * @param upperAscii 저장 전 정규화가 {@code upper_ascii}인가(리터럴에도 같은 정규화를 한다)
 */
record FieldRef(int id, String name, FieldIds.FieldType type, boolean header, boolean caseInsensitive,
        boolean upperAscii) {

    /** 공통·카테고리 필드 이름으로 찾는다. 모르는 이름이면 빈 값. 룰 적재 때만 부른다. */
    static Optional<FieldRef> resolve(String name) {
        Optional<Integer> id = FieldIds.idByName(name);
        if (id.isEmpty()) {
            return Optional.empty();
        }
        return FieldIds.metaById(id.get()).map(meta -> new FieldRef(meta.id(), name, meta.type(), meta.inHeader(),
                collation(meta).equals("ci"), "upper_ascii".equals(meta.normalize())));
    }

    /** §3.13: 레지스트리의 collation이 {@code n/a}인 문자열 필드는 타입 기본값을 쓴다. */
    private static String collation(FieldIds.FieldMeta meta) {
        return "n/a".equals(meta.collation()) ? meta.type().defaultCollation() : meta.collation();
    }

    boolean isText() {
        return type == FieldIds.FieldType.STRING || type == FieldIds.FieldType.STRING_LIST
                || type == FieldIds.FieldType.COUNTRY;
    }

    boolean isInteger() {
        return type == FieldIds.FieldType.INT32 || type == FieldIds.FieldType.INT64
                || type == FieldIds.FieldType.INT64_LIST;
    }

    boolean isList() {
        return type == FieldIds.FieldType.STRING_LIST || type == FieldIds.FieldType.INT64_LIST;
    }

    /** 문자열 비교 키의 접기(§3.13). */
    TextView.Fold keyFold() {
        return caseInsensitive ? TextView.Fold.LOWER : TextView.Fold.NONE;
    }

    /**
     * 헤더 칸 값. {@link #header()}가 참일 때만 부른다. 시각은 epoch 마이크로초다.
     *
     * @throws IllegalStateException 헤더 필드가 아니다(프로그래머 실수)
     */
    long headerValue(JournalRecordView record) {
        return switch (id) {
            case FieldIds.EVENT_TIME -> record.eventTimeUs();
            case FieldIds.RECV_TIME -> record.recvTimeUs();
            case FieldIds.TENANT_ID -> Integer.toUnsignedLong(record.tenantId());
            case FieldIds.SITE_ID -> Integer.toUnsignedLong(record.siteId());
            case FieldIds.DEVICE_ID -> record.deviceId();
            case FieldIds.DEVICE_TYPE -> Integer.toUnsignedLong(record.deviceType());
            case FieldIds.MODULE_ID -> Integer.toUnsignedLong(record.moduleId());
            default -> throw new IllegalStateException("헤더 필드가 아니다: " + id);
        };
    }
}
