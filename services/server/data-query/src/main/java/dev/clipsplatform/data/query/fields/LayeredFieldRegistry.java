package dev.clipsplatform.data.query.fields;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 빌드 필드 목록에 실행 중 등록한 사용자 로그 유형의 장비 고유 칸을 더한 목록(H13). 스레드 안전하다.
 *
 * <p>규칙:
 * <ul>
 *   <li>빌드 목록에 있는 이름은 빌드 정의가 앞선다. 같은 이름의 장비 고유 칸이면 모듈 목록에 사용자 모듈을 더한다</li>
 *   <li>사용자 칸은 장비 고유 필드다(별칭 없음, 비교 규칙은 값 타입의 기본값 — ingest 컴파일러와 같다)</li>
 *   <li>공급원의 {@link RuntimeFieldSource#version()}이 바뀔 때만 목록을 다시 만든다</li>
 *   <li>범위 필터 {@code module_id}에 사용자 모듈 코드를 받는다(빌드 사전에는 없다)</li>
 * </ul>
 */
public final class LayeredFieldRegistry implements FieldRegistry {

    private final FieldRegistry base;
    private final RuntimeFieldSource source;
    private final AtomicReference<Layer> layer = new AtomicReference<>();

    public LayeredFieldRegistry(FieldRegistry base, RuntimeFieldSource source) {
        this.base = Objects.requireNonNull(base, "base");
        this.source = Objects.requireNonNull(source, "source");
    }

    @Override
    public Optional<FieldDefinition> find(String nameOrAlias) {
        Layer current = current();
        FieldDefinition merged = current.merged.get(nameOrAlias);
        if (merged != null) {
            return Optional.of(merged);
        }
        Optional<FieldDefinition> fromBase = base.find(nameOrAlias);
        return fromBase.isPresent() ? fromBase : Optional.ofNullable(current.added.get(nameOrAlias));
    }

    @Override
    public List<FieldDefinition> all() {
        return current().all;
    }

    @Override
    public Optional<Integer> schemaVersion() {
        return base.schemaVersion();
    }

    @Override
    public FieldScope scope(Optional<String> category, Optional<Long> deviceType, Optional<Long> moduleId)
            throws FieldScopeException {
        if (moduleId.isPresent()) {
            FieldScope.ModuleRef user = current().modules.get(moduleId.get());
            if (user != null) {
                return base.scope(category, deviceType, Optional.empty()).withModules(List.of(user));
            }
        }
        return base.scope(category, deviceType, moduleId);
    }

    private Layer current() {
        long version = source.version();
        Layer known = layer.get();
        if (known != null && known.version == version) {
            return known;
        }
        Layer built = build(version, source.deviceFields());
        layer.set(built);
        return built;
    }

    /** 실행 중 칸 목록에서 정의를 만든다. 같은 이름의 칸이 여러 모듈에 있으면 하나로 묶고 타입·모듈을 모은다. */
    private Layer build(long version, List<RuntimeDeviceField> fields) {
        Map<String, Set<FieldType>> types = new LinkedHashMap<>();
        Map<String, Set<String>> modules = new LinkedHashMap<>();
        Map<Long, FieldScope.ModuleRef> refs = new HashMap<>();
        for (RuntimeDeviceField field : fields) {
            types.computeIfAbsent(field.name(), k -> new LinkedHashSet<>()).add(field.type());
            modules.computeIfAbsent(field.name(), k -> new LinkedHashSet<>()).add(field.moduleKey());
            refs.put(field.moduleId(), new FieldScope.ModuleRef(field.moduleKey(), field.category()));
        }
        Map<String, FieldDefinition> merged = new HashMap<>();
        Map<String, FieldDefinition> added = new HashMap<>();
        for (Map.Entry<String, Set<FieldType>> entry : types.entrySet()) {
            String name = entry.getKey();
            Optional<FieldDefinition> known = base.find(name);
            if (known.isPresent()) {
                FieldDefinition b = known.get();
                if (b.tier() == FieldTier.DEVICE && b.name().equals(name)) {
                    List<FieldType> t = new ArrayList<>(b.types());
                    entry.getValue().stream().filter(x -> !t.contains(x)).forEach(t::add);
                    List<String> m = new ArrayList<>(b.modules());
                    modules.get(name).stream().filter(x -> !m.contains(x)).forEach(m::add);
                    merged.put(name, new FieldDefinition(b.name(), t, b.tier(), b.categories(), b.fieldId(),
                            b.aliases(), m, b.collation(), b.normalize(), b.searchable(), b.aggregatable(),
                            b.description(), b.labelDictionary()));
                }
                // 공통·카테고리 이름이나 별칭과 같은 사용자 칸은 ingest가 dev.<이름>으로 내므로 여기 오지 않는다.
                continue;
            }
            added.put(name, new FieldDefinition(name, List.copyOf(entry.getValue()), FieldTier.DEVICE, List.of(),
                    Optional.empty(), List.of(), List.copyOf(modules.get(name)), Collation.NOT_APPLICABLE,
                    Optional.empty(), true, true, Optional.of("사용자 등록 로그 유형의 장비 고유 필드"), Optional.empty()));
        }
        List<FieldDefinition> all = new ArrayList<>();
        for (FieldDefinition field : base.all()) {
            all.add(merged.getOrDefault(field.name(), field));
        }
        all.addAll(added.values());
        all.sort((left, right) -> left.name().compareTo(right.name()));
        return new Layer(version, Collections.unmodifiableMap(merged), Collections.unmodifiableMap(added),
                List.copyOf(all), Collections.unmodifiableMap(refs));
    }

    private record Layer(long version, Map<String, FieldDefinition> merged, Map<String, FieldDefinition> added,
            List<FieldDefinition> all, Map<Long, FieldScope.ModuleRef> modules) {
    }
}
