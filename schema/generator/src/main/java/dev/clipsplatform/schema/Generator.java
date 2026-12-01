package dev.clipsplatform.schema;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 생성물을 만든다. 파일에 바로 쓰지 않고 '경로 → 내용'으로 먼저 만들어서,
 * 최신성 검사(테스트)가 같은 결과를 커밋된 파일과 비교할 수 있게 한다.
 *
 * <p>생성물의 목록과 쓰는 방법은 schema/README.md에 있다.
 */
public final class Generator {

    private final Registry registry;

    public Generator(Registry registry) {
        this.registry = registry;
    }

    /**
     * 생성물 전체. 키는 절대 경로다.
     *
     * <p>순서는 결정적이다. 같은 콘텐츠로 두 번 돌리면 같은 내용이 나온다
     * (A1 완료 기준: field_id 할당이 결정적이다).
     */
    public Map<Path, String> files() {
        Path schemaDir = registry.schemaDir();
        Map<Path, String> files = new LinkedHashMap<>();

        // 할당 대장은 생성물이면서 다음 실행의 입력이다. 그래서 커밋한다.
        files.put(schemaDir.resolve("model/field-ids.json"),
                Content.toJsonText(registry.fieldIds().toJson()));
        files.put(schemaDir.resolve("dictionaries/module-id.json"),
                Content.toJsonText(registry.moduleIds().toJson(registry.source())));
        files.put(schemaDir.resolve("model/field-index.json"),
                Content.toJsonText(fieldIndex()));

        Path goDir = schemaDir.resolve("gen/go");
        new GoEmitter(registry).emit().forEach((name, body) -> files.put(goDir.resolve(name), body));

        // 생성 Java는 별도 모듈(:schema:model)의 소스다. 생성기 의존성(Jackson)을 쓰는 쪽에
        // 끌고 가지 않기 위해서다 (schema/gen/java/build.gradle.kts).
        Path javaDir = schemaDir.resolve("gen/java/src/main/java");
        new JavaEmitter(registry).emit().forEach((name, body) -> files.put(javaDir.resolve(name), body));

        return files;
    }

    /** 생성물을 디스크에 쓴다. */
    public void write() {
        files().forEach(Content::writeText);
    }

    /**
     * 질의에서 쓸 수 있는 이름 전체의 색인.
     *
     * <p>IR의 좌변은 이 이름 공간을 쓴다(spec/ir/README.md §6). 엔진(F·G)과 DSL 파서(H)가
     * "이 이름이 존재하는가"(규칙 4.6)와 "리터럴 타입이 맞는가"(4.3)를 판단하는 근거다.
     *
     * <p>같은 이름이 카테고리 필드와 장비 고유 필드에 동시에 있을 수 있다. 레코드의 카테고리가
     * 어느 쪽인지를 정하므로 충돌이 아니다. 대신 타입이 여러 개면 모두 적어 둔다.
     */
    private ObjectNode fieldIndex() {
        ObjectNode root = Content.newObject();
        root.put("$comment", "질의에서 쓸 수 있는 이름 색인. 생성물이다 — 손으로 고치지 않는다. "
                + "kind: common(공통 필드) | category(카테고리 필드) | alias(별칭) | device(장비 고유 필드). "
                + "device 이름은 PoC 10개 모듈에서 매핑되지 않고 남은 칸이다. types가 둘 이상이면 "
                + "모듈마다 타입이 달라서 질의 검증은 그중 하나와 맞으면 통과시켜야 한다.");
        root.put("version", 1);
        root.put("schema_version", registry.schemaVersion());

        Map<String, Entry> index = new TreeMap<>();
        for (ModelField field : registry.model().commonFields()) {
            index.computeIfAbsent(field.name(), name -> new Entry("common")).types.add(field.type().wireName());
        }
        for (Model.CategoryDef category : registry.model().categories()) {
            for (ModelField field : category.fields()) {
                Entry entry = index.computeIfAbsent(field.name(), name -> new Entry("category"));
                entry.types.add(field.type().wireName());
                entry.categories.add(category.name());
            }
        }
        for (Registry.ResolvedModule module : registry.resolvedModules()) {
            for (Registry.ResolvedColumn column : module.columns()) {
                if (column.mapped()) {
                    continue;
                }
                Entry entry = index.computeIfAbsent(column.source().uniqueName(), name -> new Entry("device"));
                entry.types.add(column.type().wireName());
                entry.modules.add(module.moduleKey());
            }
        }
        registry.model().aliases().forEach((alias, target) -> {
            Entry entry = index.computeIfAbsent(alias, name -> new Entry("alias"));
            entry.aliasOf = target;
            Entry targetEntry = index.get(target);
            if (targetEntry != null) {
                entry.types.addAll(targetEntry.types);
            }
        });

        ArrayNode names = root.putArray("names");
        index.forEach((name, entry) -> {
            ObjectNode node = names.addObject();
            node.put("name", name);
            node.put("kind", entry.kind);
            if (!entry.aliasOf.isEmpty()) {
                node.put("alias_of", entry.aliasOf);
            }
            ArrayNode types = node.putArray("types");
            entry.types.forEach(types::add);
            if (!entry.categories.isEmpty()) {
                ArrayNode categories = node.putArray("categories");
                entry.categories.forEach(categories::add);
            }
            if (!entry.modules.isEmpty()) {
                ArrayNode modules = node.putArray("modules");
                entry.modules.forEach(modules::add);
            }
        });
        return root;
    }

    /** 색인을 만드는 동안만 쓰는 가변 모음. 밖으로 새지 않는다. */
    private static final class Entry {
        private final String kind;
        private final Set<String> types = new LinkedHashSet<>();
        private final Set<String> categories = new LinkedHashSet<>();
        private final Set<String> modules = new LinkedHashSet<>();
        private String aliasOf = "";

        private Entry(String kind) {
            this.kind = kind;
        }
    }
}
