package dev.clipsplatform.schema;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * 질의에서 쓸 수 있는 이름 전체의 색인 ({@code schema/model/field-index.json}).
 *
 * <p>IR의 좌변은 이 이름 공간을 쓴다(spec/ir/README.md §6). 엔진(F·G)과 DSL 파서(H)가
 * "이 이름이 존재하는가"(규칙 4.6)와 "리터럴 타입이 맞는가"(4.3)를 판단하는 근거다.
 * 검색 프리셋 검증({@link SearchPresets})도 같은 색인으로 "그 범위에서 쓸 수 있는 이름"을 정한다.
 *
 * <p>같은 이름이 카테고리 필드와 장비 고유 필드에 동시에 있을 수 있다. 레코드의 카테고리가
 * 어느 쪽인지를 정하므로 충돌이 아니다. 대신 타입이 여러 개면 모두 적어 둔다.
 *
 * <p>**H2가 이 파일을 읽는다.** 키는 더하기만 하고 기존 키의 이름·의미는 바꾸지 않는다.
 */
public final class FieldIndex {

    /** 이름 → 항목. 이름 사전순이다(출력 순서가 결정적이어야 한다). */
    private final Map<String, Entry> entries;

    private FieldIndex(Map<String, Entry> entries) {
        this.entries = Collections.unmodifiableMap(new LinkedHashMap<>(entries));
    }

    /** 레지스트리에서 색인을 만든다. */
    public static FieldIndex build(Registry registry) {
        Map<String, Builder> index = new TreeMap<>();
        for (ModelField field : registry.model().commonFields()) {
            Builder entry = index.computeIfAbsent(field.name(), name -> new Builder(Kind.COMMON));
            entry.types.add(field.type().wireName());
            entry.describe(field.description(), "");
            entry.labelDictionary(field.dictionary());
        }
        for (Model.CategoryDef category : registry.model().categories()) {
            for (ModelField field : category.fields()) {
                Builder entry = index.computeIfAbsent(field.name(), name -> new Builder(Kind.CATEGORY));
                entry.types.add(field.type().wireName());
                entry.categories.add(category.name());
                entry.describe(field.description(), "");
                entry.labelDictionary(field.dictionary());
            }
        }
        for (Registry.ResolvedModule module : registry.resolvedModules()) {
            for (Registry.ResolvedColumn column : module.columns()) {
                if (column.mapped()) {
                    continue;
                }
                Builder entry = index.computeIfAbsent(column.source().uniqueName(), name -> new Builder(Kind.DEVICE));
                entry.types.add(column.type().wireName());
                entry.modules.add(module.moduleKey());
                if (entry.kind == Kind.DEVICE) {
                    // 같은 이름의 칸이 모듈마다 설명이 조금씩 다르다(51개 이름). registry.json의 모듈 순서로
                    // 처음 비지 않은 값을 쓴다 — 순서가 고정이라 결과가 결정적이다.
                    entry.describe(column.source().displayName(), column.source().description());
                }
            }
        }
        registry.model().aliases().forEach((alias, target) -> {
            Builder entry = index.computeIfAbsent(alias, name -> new Builder(Kind.ALIAS));
            entry.aliasOf = target;
            Builder targetEntry = index.get(target);
            if (targetEntry != null) {
                entry.types.addAll(targetEntry.types);
            }
        });

        Map<String, Entry> built = new LinkedHashMap<>();
        index.forEach((name, b) -> built.put(name, b.build(name)));
        return new FieldIndex(built);
    }

    public Optional<Entry> entry(String name) {
        return Optional.ofNullable(entries.get(name));
    }

    /** 이름 사전순. */
    public Map<String, Entry> entries() {
        return entries;
    }

    /** {@code field-index.json}의 내용. */
    public ObjectNode toJson(int schemaVersion) {
        ObjectNode root = Content.newObject();
        root.put("$comment", "질의에서 쓸 수 있는 이름 색인. 생성물이다 — 손으로 고치지 않는다. "
                + "kind: common(공통 필드) | category(카테고리 필드) | alias(별칭) | device(장비 고유 필드). "
                + "device 이름은 PoC 10개 모듈에서 매핑되지 않고 남은 칸이다. types가 둘 이상이면 "
                + "모듈마다 타입이 달라서 질의 검증은 그중 하나와 맞으면 통과시켜야 한다. "
                + "description은 화면 툴팁용 설명(공통·카테고리는 모델의 description, 장비 고유는 원천의 "
                + "displayName — description), label_dictionary는 코드값 → 라벨 사전 이름(gen/json/dictionaries.json)이다. "
                + "둘 다 없으면 키를 두지 않는다. 별칭에는 두지 않는다 — 원 필드의 것을 쓴다.");
        root.put("version", 1);
        root.put("schema_version", schemaVersion);

        ArrayNode names = root.putArray("names");
        entries.forEach((name, entry) -> {
            ObjectNode node = names.addObject();
            node.put("name", name);
            node.put("kind", entry.kind().wireName());
            if (!entry.aliasOf().isEmpty()) {
                node.put("alias_of", entry.aliasOf());
            }
            ArrayNode types = node.putArray("types");
            entry.types().forEach(types::add);
            if (!entry.categories().isEmpty()) {
                ArrayNode categories = node.putArray("categories");
                entry.categories().forEach(categories::add);
            }
            if (!entry.modules().isEmpty()) {
                ArrayNode modules = node.putArray("modules");
                entry.modules().forEach(modules::add);
            }
            // A3에서 더한 키. 기존 키 뒤에 둔다.
            if (!entry.description().isEmpty()) {
                node.put("description", entry.description());
            }
            if (!entry.labelDictionary().isEmpty()) {
                node.put("label_dictionary", entry.labelDictionary());
            }
        });
        return root;
    }

    /** 색인 항목의 종류. {@code wireName}이 파일의 {@code kind} 값이다. */
    public enum Kind {
        COMMON("common"),
        CATEGORY("category"),
        ALIAS("alias"),
        DEVICE("device");

        private final String wireName;

        Kind(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }
    }

    /**
     * 색인 항목 하나.
     *
     * @param aliasOf         별칭이면 원 필드 이름, 아니면 빈 문자열
     * @param categories      카테고리 필드면 그 카테고리들
     * @param modules         장비 고유 필드면 그 이름이 남아 있는 모듈 키들(registry.json 순서)
     * @param description     화면용 설명. 없으면 빈 문자열
     * @param labelDictionary 코드값 → 라벨 사전 이름. 없으면 빈 문자열
     */
    public record Entry(
            String name,
            Kind kind,
            String aliasOf,
            List<String> types,
            List<String> categories,
            List<String> modules,
            String description,
            String labelDictionary) {

        public Entry {
            types = List.copyOf(types);
            categories = List.copyOf(categories);
            modules = List.copyOf(modules);
        }
    }

    /** 색인을 만드는 동안만 쓰는 가변 모음. 밖으로 새지 않는다. */
    private static final class Builder {
        private final Kind kind;
        private final Set<String> types = new LinkedHashSet<>();
        private final Set<String> categories = new LinkedHashSet<>();
        private final Set<String> modules = new LinkedHashSet<>();
        private String aliasOf = "";
        private String displayName = "";
        private String detail = "";
        private String labelDictionary = "";

        private Builder(Kind kind) {
            this.kind = kind;
        }

        /** 처음 비지 않은 값만 남긴다. 뒤에 오는 값이 앞의 값을 덮지 않는다. */
        void describe(String newDisplayName, String newDetail) {
            if (displayName.isEmpty()) {
                displayName = newDisplayName.strip();
            }
            if (detail.isEmpty()) {
                detail = newDetail.strip();
            }
        }

        void labelDictionary(String dictionary) {
            if (labelDictionary.isEmpty()) {
                labelDictionary = dictionary;
            }
        }

        Entry build(String name) {
            String description;
            if (detail.isEmpty() || detail.equals(displayName)) {
                description = displayName;
            } else if (displayName.isEmpty()) {
                description = detail;
            } else {
                description = displayName + " — " + detail;
            }
            return new Entry(name, kind, aliasOf, List.copyOf(types), List.copyOf(categories),
                    List.copyOf(modules), description, labelDictionary);
        }
    }
}
