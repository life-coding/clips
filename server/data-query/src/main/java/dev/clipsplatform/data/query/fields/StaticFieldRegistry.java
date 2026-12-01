package dev.clipsplatform.data.query.fields;

// A1(공통 모델) 병합 전까지 쓰는 임시 필드 목록.
// 출처: spec/ir/README.md §6의 표와 spec/ir/examples/의 예제가 실제로 쓰는 필드뿐이다.
// A1이 병합되면 이 클래스를 스키마 레지스트리 연결로 교체한다. 목록을 다른 곳에 복사하지 않는다.

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 고정 목록 기반 {@link FieldRegistry}. 불변이므로 스레드 안전하다.
 *
 * <p><b>이 목록은 임시값이다.</b> 필드 이름과 타입은 A 흐름(A1, {@code schema/model})이 소유한다
 * (spec/ir/README.md §6). H1은 A1 병합 전에 서야 하므로, 예제가 쓰는 필드만 담은 목록을 한 곳에 둔다.
 *
 * <p>미결정과의 관계:
 * <ul>
 *   <li>I4 — {@code url}·{@code session_id}는 A1 목록에 아직 없다. 공통·카테고리로 올라갈 수도 있으므로
 *       여기서는 가장 좁은 쪽인 <b>장비 고유 필드</b>로 둔다. A1이 올리면 계층만 바뀐다</li>
 *   <li>I5 — {@code action}·{@code proto}·{@code category}의 값이 코드값인지 라벨인지는 A1이 정한다.
 *       예제가 문자열({@code "deny"})을 쓰므로 {@code string}으로 둔다. 코드값으로 확정되면
 *       {@code int64}로 바꾸고 예제의 리터럴 타입도 함께 바뀐다</li>
 * </ul>
 */
public final class StaticFieldRegistry implements FieldRegistry {

    /** A1 전의 임시 목록이라 콘텐츠 버전이 없다. 0이 아니라 "모른다"다 (spec/openapi/common.yaml §6). */
    private static final Optional<Integer> NO_SCHEMA_VERSION = Optional.empty();

    private static final StaticFieldRegistry PROVISIONAL = new StaticFieldRegistry(provisionalFields());

    private final Map<String, FieldDefinition> byName;
    private final List<FieldDefinition> ordered;

    public StaticFieldRegistry(List<FieldDefinition> fields) {
        Map<String, FieldDefinition> index = new LinkedHashMap<>();
        for (FieldDefinition field : fields) {
            put(index, field.name(), field);
            for (String alias : field.aliases()) {
                put(index, alias, field);
            }
        }
        this.byName = Collections.unmodifiableMap(index);
        List<FieldDefinition> sorted = new ArrayList<>(fields);
        sorted.sort((left, right) -> left.name().compareTo(right.name()));
        this.ordered = List.copyOf(sorted);
    }

    /** A1 병합 전까지 쓰는 목록. */
    public static StaticFieldRegistry provisional() {
        return PROVISIONAL;
    }

    @Override
    public Optional<FieldDefinition> find(String nameOrAlias) {
        return Optional.ofNullable(byName.get(nameOrAlias));
    }

    @Override
    public List<FieldDefinition> all() {
        return ordered;
    }

    @Override
    public Optional<Integer> schemaVersion() {
        return NO_SCHEMA_VERSION;
    }

    private static void put(Map<String, FieldDefinition> index, String name, FieldDefinition field) {
        FieldDefinition previous = index.put(name, field);
        if (previous != null) {
            throw new IllegalArgumentException(
                    "필드 이름·별칭이 겹친다: " + name + " (" + previous.name() + ", " + field.name() + ")");
        }
    }

    private static List<FieldDefinition> provisionalFields() {
        List<FieldDefinition> fields = new ArrayList<>();
        // 공통 필드 후보 (spec/ir/README.md §6 첫 줄). 시간 축 두 개는 time_range.field의 값과 같은 이름이다.
        fields.add(FieldDefinition.common("event_time", FieldType.TIMESTAMP));
        fields.add(FieldDefinition.common("recv_time", FieldType.TIMESTAMP));
        fields.add(FieldDefinition.common("device_id", FieldType.INT64));
        fields.add(FieldDefinition.common("device_type", FieldType.INT64));
        fields.add(FieldDefinition.common("module_id", FieldType.INT64));
        fields.add(FieldDefinition.common("category", FieldType.STRING));
        fields.add(FieldDefinition.common("action", FieldType.STRING));
        fields.add(FieldDefinition.common("severity", FieldType.INT64));
        fields.add(FieldDefinition.common("src_ip", FieldType.IP));
        fields.add(FieldDefinition.common("src_port", FieldType.INT64));
        fields.add(FieldDefinition.common("src_country", FieldType.COUNTRY));
        fields.add(FieldDefinition.common("dst_ip", FieldType.IP));
        fields.add(FieldDefinition.common("dst_port", FieldType.INT64));
        fields.add(FieldDefinition.common("proto", FieldType.STRING));
        fields.add(FieldDefinition.common("user", FieldType.STRING));
        fields.add(FieldDefinition.common("rule", FieldType.STRING));
        fields.add(FieldDefinition.common("bytes", FieldType.INT64));
        fields.add(FieldDefinition.common("pkts", FieldType.INT64));
        // 카테고리 필드.
        fields.add(FieldDefinition.category("policy", FieldType.STRING, "traffic"));
        fields.add(FieldDefinition.category("signature", FieldType.STRING, "threat"));
        // 미결정 I4. A1이 올리기 전까지 장비 고유 필드로 둔다.
        fields.add(FieldDefinition.device("url", FieldType.STRING));
        fields.add(FieldDefinition.device("session_id", FieldType.STRING));
        return fields;
    }
}
