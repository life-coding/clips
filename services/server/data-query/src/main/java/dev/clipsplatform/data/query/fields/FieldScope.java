package dev.clipsplatform.data.query.fields;

// GET /api/v1/logs/fields의 범위 필터(category·module_id·device_type)를 푼 결과.
// 필터를 "장비 이름"이 아니라 데이터(모듈 키·카테고리 이름)로만 표현한다 (ADR-0009).

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 필드 목록을 좁히는 범위. 불변이므로 스레드 안전하다.
 *
 * <p>조건을 둘 이상 주면 <b>교집합</b>이다. 조건 하나의 뜻:
 * <ul>
 *   <li>카테고리 {@code c}: 공통 필드 + {@code c}의 카테고리 필드</li>
 *   <li>모듈 집합 {@code M}(모듈 하나, 또는 장비 유형이 내는 모듈 전부): 공통 필드 + 어느 모듈 {@code m ∈ M}에 대해
 *       {@code m}의 카테고리 필드이거나 {@code m}에 실제로 있는 장비 고유 칸. 즉 모듈마다의 범위의 합집합이다</li>
 * </ul>
 */
public final class FieldScope {

    private static final FieldScope EVERYTHING = new FieldScope(Optional.empty(), List.of());

    private final Optional<String> category;
    private final List<List<ModuleRef>> moduleSets;

    private FieldScope(Optional<String> category, List<List<ModuleRef>> moduleSets) {
        this.category = category;
        this.moduleSets = moduleSets;
    }

    /** 좁히지 않는 범위. */
    public static FieldScope everything() {
        return EVERYTHING;
    }

    /** 카테고리 조건을 더한다(교집합). */
    public FieldScope withCategory(String name) {
        if (category.isPresent() && !category.get().equals(name)) {
            // 서로 다른 두 카테고리의 교집합은 공통 필드뿐이다. 이 클래스는 카테고리를 하나만 들므로
            // 호출자가 그런 조합을 만들지 않는다(쿼리 파라미터 category는 하나다).
            throw new IllegalStateException("카테고리 조건은 하나다");
        }
        return new FieldScope(Optional.of(name), moduleSets);
    }

    /**
     * 모듈 집합 조건을 더한다(교집합).
     *
     * @param modules 이 조건을 만족시키는 모듈들. 비어 있으면 공통 필드만 남는다
     */
    public FieldScope withModules(List<ModuleRef> modules) {
        List<List<ModuleRef>> sets = new ArrayList<>(moduleSets);
        sets.add(List.copyOf(modules));
        return new FieldScope(category, List.copyOf(sets));
    }

    /** 이 범위에 드는 필드인가. */
    public boolean contains(FieldDefinition field) {
        if (field.tier() == FieldTier.COMMON) {
            return true;
        }
        if (category.isPresent()
                && !(field.tier() == FieldTier.CATEGORY && field.categories().contains(category.get()))) {
            return false;
        }
        for (List<ModuleRef> modules : moduleSets) {
            if (!inAnyModule(field, modules)) {
                return false;
            }
        }
        return true;
    }

    private static boolean inAnyModule(FieldDefinition field, List<ModuleRef> modules) {
        for (ModuleRef module : modules) {
            if (field.tier() == FieldTier.CATEGORY && field.categories().contains(module.category())) {
                return true;
            }
            // 장비 고유 칸. modules는 장비 고유 필드에만 있다 — 공통·카테고리와 이름이 겹치던 칸은 A5부터
            // dev.<원래 이름>이라는 별도 필드라서, 카테고리 필드가 다른 카테고리 모듈의 범위에 섞이지 않는다.
            if (field.modules().contains(module.key())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 범위 계산에 필요한 모듈 정보.
     *
     * @param key 원천 모듈 키(field-index.json의 {@code modules} 값과 같은 공간)
     * @param category 그 모듈의 카테고리
     */
    public record ModuleRef(String key, String category) {
    }
}
