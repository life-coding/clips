package dev.clipsplatform.schema.suggest;

import dev.clipsplatform.data.schema.suggest.BoundedJson;
import dev.clipsplatform.data.schema.suggest.InputLimits;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * 사람이 확정한 매핑({@code schema/model/mappings/<모듈>.json})을 정답 데이터로 읽은 것 (작업 A7 산출물 3).
 *
 * <p>대조에 필요한 것만 읽는다: 카테고리, class_uid·activity_id, 칸 → 대상 필드. 상수 줄(const)은 칸이 없어 빼고,
 * 펼치기(expand) 블록이 쓰는 칸은 도구가 펼치기를 제안하지 않으므로 대조에서 뺀다.
 *
 * @param module           모듈 키
 * @param category         카테고리
 * @param classUid         ocsf.class_uid
 * @param activityId       ocsf.activity_id가 고정값이면 그 값. 사전(dict)이면 비어 있다
 * @param targetsByColumn  칸 이름 → 그 칸이 채우는 대상 필드들(한 칸이 둘을 채우기도 한다: attackname → rule, signature)
 * @param expandColumns    펼치기 블록이 읽는 칸
 */
record ConfirmedMapping(String module, String category, int classUid, Optional<Integer> activityId,
                        Map<String, Set<String>> targetsByColumn, Set<String> expandColumns) {

    ConfirmedMapping {
        targetsByColumn = Collections.unmodifiableMap(new LinkedHashMap<>(targetsByColumn));
        expandColumns = Collections.unmodifiableSet(new LinkedHashSet<>(expandColumns));
    }

    /**
     * 디렉터리의 {@code *.json}을 모두 읽는다. 결과 키는 모듈 키이고 이름 순이다.
     * 파일 이름이 아니라 파일 안의 {@code module} 값을 키로 쓴다 — 이 값으로 경로를 만들지 않는다.
     */
    static Map<String, ConfirmedMapping> loadAll(Path mappingsDir) {
        Map<String, ConfirmedMapping> out = new TreeMap<>();
        if (!Files.isDirectory(mappingsDir)) {
            return out;
        }
        List<Path> files;
        try (Stream<Path> listing = Files.list(mappingsDir)) {
            files = listing.filter(p -> String.valueOf(p.getFileName()).endsWith(".json"))
                    .sorted()
                    .limit(InputLimits.MAX_MODULES + 1L)
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("확정 매핑 디렉터리 읽기 실패: " + mappingsDir, e);
        }
        if (files.size() > InputLimits.MAX_MODULES) {
            throw new IllegalStateException(mappingsDir + ": 매핑 파일이 상한 " + InputLimits.MAX_MODULES + "개를 넘는다");
        }
        for (Path file : files) {
            ConfirmedMapping mapping = read(BoundedJson.read(file, InputLimits.MAX_MAPPING_BYTES), file.toString());
            out.put(mapping.module(), mapping);
        }
        return out;
    }

    static ConfirmedMapping read(JsonNode root, String where) {
        String module = root.path("module").asText("");
        if (module.isEmpty()) {
            throw new IllegalStateException(where + ": module이 없다");
        }
        JsonNode activity = root.path("ocsf").path("activity_id");
        Map<String, Set<String>> targets = new LinkedHashMap<>();
        for (String section : List.of("common", "category_fields")) {
            for (JsonNode line : root.path(section)) {
                String target = line.path("target").asText("");
                for (String column : fromColumns(line.path("from"))) {
                    targets.computeIfAbsent(column, c -> new LinkedHashSet<>()).add(target);
                }
            }
        }
        Set<String> expand = new LinkedHashSet<>();
        for (JsonNode row : root.path("expand").path("rows")) {
            row.path("from").forEach(value -> expand.add(value.asText()));
        }
        return new ConfirmedMapping(module, root.path("category").asText(""), root.path("ocsf").path("class_uid").asInt(0),
                activity.isInt() ? Optional.of(activity.asInt()) : Optional.empty(), targets, expand);
    }

    private static List<String> fromColumns(JsonNode from) {
        List<String> out = new ArrayList<>();
        if (from.isTextual()) {
            out.add(from.asText());
        } else if (from.isArray()) {
            from.forEach(item -> out.add(item.asText()));
        }
        return out;
    }
}
