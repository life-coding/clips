package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * IR 원천 목록 {@code spec/ir/sources.json}(작업 S8)을 콘텐츠 검사가 쓰는 모양으로 읽는다 (작업 A14).
 *
 * <p>{@code records}(기본 원천)의 필드는 레지스트리가 소유하므로 이 파일에 없다. 여기에는 그 밖의 원천(지금은
 * {@code attacks})의 닫힌 필드 목록과 쓸 수 있는 집계 종류가 있다. 목록을 생성기에 다시 적지 않는 이유: 엔진·검증기·생성기가
 * 한 파일을 함께 읽어야 이름이 어긋나지 않는다(spec/ir/README.md §3.3, AGENTS.md §5.4 계약 우선).
 */
final class IrSources {

    /** 기본 원천 이름(spec/ir common.schema.json {@code Source}). 이 원천의 필드는 레지스트리에 있다. */
    static final String RECORDS = "records";

    /** {@code schema/} 옆 {@code spec/} 안의 위치. 저장소 배치(루트에 schema·spec)가 정한다. */
    static final String FILE = "ir/sources.json";

    /** 원천 하나: 필드 이름 → 타입(원래 순서), 집계 종류. */
    record Source(String name, Map<String, String> fields, Set<String> aggregationKinds) {
        /** 타입 하나를 목록으로 — 레지스트리 필드 색인의 {@code types}와 같은 모양으로 맞춘다. */
        List<String> types(String field) {
            String t = fields.get(field);
            return t == null ? List.of() : List.of(t);
        }
    }

    private final Map<String, Source> sources;
    private final Path file;

    private IrSources(Map<String, Source> sources, Path file) {
        this.sources = sources;
        this.file = file;
    }

    /**
     * 스키마 디렉터리 옆의 {@code spec/ir/sources.json}을 읽는다. 파일이 없으면 빈 목록이다 — 그러면 {@code records}
     * 밖의 원천을 쓰는 콘텐츠가 {@link #require}에서 거절된다(조용히 레코드로 읽지 않는다).
     */
    static IrSources forSchemaDir(Path schemaDir) {
        Path f = schemaDir.toAbsolutePath().normalize().resolveSibling("spec").resolve(FILE);
        return Files.isRegularFile(f) ? parse(Content.read(f), f) : new IrSources(Map.of(), f);
    }

    /** 트리에서 읽는다. 모양이 틀리면 {@link IllegalStateException}. */
    static IrSources parse(JsonNode root, Path file) {
        Map<String, Source> out = new LinkedHashMap<>();
        String where = String.valueOf(file);
        for (Map.Entry<String, JsonNode> e : Content.requireNode(root, "sources", where).properties()) {
            String sWhere = where + " / sources." + e.getKey();
            Map<String, String> fields = new LinkedHashMap<>();
            for (JsonNode f : Content.requireNode(e.getValue(), "fields", sWhere)) {
                String name = Content.requireText(f, "name", sWhere + " / fields");
                if (fields.put(name, Content.requireText(f, "type", sWhere + " / fields / " + name)) != null) {
                    throw new IllegalStateException(sWhere + ": 필드 '" + name + "'이 두 번 나온다");
                }
            }
            Set<String> kinds = new LinkedHashSet<>();
            e.getValue().path("aggregation_kinds").forEach(k -> kinds.add(k.asText()));
            out.put(e.getKey(), new Source(e.getKey(), fields, kinds));
        }
        return new IrSources(out, file);
    }

    Optional<Source> source(String name) {
        return Optional.ofNullable(sources.get(name));
    }

    /** {@code records} 밖의 모든 원천(파일 순서). 개체 사전의 필드가 원천 칸일 수 있어서 쓴다(README §4.19, V19). */
    List<Source> all() {
        return List.copyOf(sources.values());
    }

    /** 원천 하나. 없으면 {@code where}를 담은 {@link IllegalStateException}. */
    Source require(String name, String where) {
        return source(name).orElseThrow(() -> new IllegalStateException(where + ": " + file
                + "에 없는 원천 '" + name + "'. 있는 원천: " + RECORDS + ", " + sources.keySet() + "(V3)"));
    }
}
