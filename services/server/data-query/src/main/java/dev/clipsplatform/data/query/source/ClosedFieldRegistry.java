package dev.clipsplatform.data.query.source;

// 원천(attacks·entities)의 닫힌 필드 이름 공간을 FieldRegistry로 내놓는다. 원천마다 같은 모양이라 한 곳에 둔다.

import dev.clipsplatform.data.query.fields.Collation;
import dev.clipsplatform.data.query.fields.FieldDefinition;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.FieldScope;
import dev.clipsplatform.data.query.fields.FieldTier;
import dev.clipsplatform.data.query.fields.FieldType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 원천 하나의 필드 목록(spec/ir/sources.json 순서). 별칭이 없고 범위(카테고리·모듈)를 모른다 — 원천 행의 모든 칸은 모든 행에 있다.
 *
 * <p>불변이므로 스레드 안전하다.
 */
final class ClosedFieldRegistry implements FieldRegistry {

    private final Map<String, FieldDefinition> fields;

    private ClosedFieldRegistry(Map<String, FieldDefinition> fields) {
        this.fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
    }

    /** sources.json 순서의 필드 이름. */
    List<String> names() {
        return List.copyOf(fields.keySet());
    }

    @Override
    public Optional<FieldDefinition> find(String nameOrAlias) {
        return Optional.ofNullable(fields.get(nameOrAlias));
    }

    @Override
    public List<FieldDefinition> all() {
        List<FieldDefinition> all = new ArrayList<>(fields.values());
        all.sort(Comparator.comparing(FieldDefinition::name));
        return List.copyOf(all);
    }

    @Override
    public Optional<Integer> schemaVersion() {
        // 이 목록은 스키마 레지스트리가 아니라 IR 계약(sources.json)이 소유한다.
        return Optional.empty();
    }

    @Override
    public FieldScope scope(Optional<String> category, Optional<Long> deviceType, Optional<Long> moduleId) {
        return FieldScope.everything();
    }

    /** sources.json 순서대로 칸을 더한다. */
    static final class Builder {

        private final Map<String, FieldDefinition> fields = new LinkedHashMap<>();

        Builder add(String name, FieldType type, Collation collation, String description) {
            // 공통 계층으로 둔다: 원천 행의 모든 칸은 모든 행에 있고 범위(카테고리·모듈)가 없다.
            fields.put(name, new FieldDefinition(name, List.of(type), FieldTier.COMMON, List.of(), Optional.empty(),
                    List.of(), List.of(), collation, Optional.empty(), true, true, Optional.of(description),
                    Optional.empty()));
            return this;
        }

        ClosedFieldRegistry build() {
            return new ClosedFieldRegistry(fields);
        }
    }
}
