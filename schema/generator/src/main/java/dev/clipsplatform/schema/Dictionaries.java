package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * 코드값 사전 모음 ({@code schema/dictionaries/*.json}). 장비 코드 → 공통 모델 값으로 바꾼다
 * (ADR-0009 콘텐츠 표: 코드값 사전).
 *
 * <p>{@code device-type.json}과 {@code module-id.json}은 코드 → 장비·모듈 사전이라 모양이 달라서
 * {@link DeviceTypes}, {@link ModuleIdLedger}가 따로 읽는다.
 * {@code display.json}은 표시용 사전 목록이라 {@link DisplayDictionaries}가 읽는다.
 */
public final class Dictionaries {

    private static final List<String> OTHER_SHAPED_FILES = List.of("device-type.json", "module-id.json", "display.json", "action-ocsf.json");

    private final Map<String, Table> tables;

    private Dictionaries(Map<String, Table> tables) {
        // 순서를 지키는 불변 Map이다. Map.copyOf는 반복 순서를 보장하지 않고
        // JVM 실행마다 섞어서 생성물 순서가 흔들린다(결정성이 깨진다).
        this.tables = Collections.unmodifiableMap(new LinkedHashMap<>(tables));
    }

    public static Dictionaries load(Path dictionariesDir) {
        Map<String, Table> loaded = new LinkedHashMap<>();
        try (Stream<Path> files = Files.list(dictionariesDir)) {
            files.filter(p -> Content.fileNameOf(p).endsWith(".json"))
                    .filter(p -> !OTHER_SHAPED_FILES.contains(Content.fileNameOf(p)))
                    .sorted()
                    .forEach(file -> readTables(file, loaded));
        } catch (IOException e) {
            throw new UncheckedIOException("사전 디렉터리 읽기 실패: " + dictionariesDir, e);
        }
        return new Dictionaries(Content.ordered(loaded));
    }

    private static void readTables(Path file, Map<String, Table> into) {
        JsonNode root = Content.read(file);
        String targetField = Content.requireText(root, "target_field", file.toString());
        JsonNode tablesNode = Content.requireNode(root, "tables", file.toString());
        tablesNode.fieldNames().forEachRemaining(tableName -> {
            if (Content.isComment(tableName)) {
                return;
            }
            JsonNode tableNode = tablesNode.get(tableName);
            String where = Content.fileNameOf(file) + " / 표 '" + tableName + "'";
            Map<String, String> values = new LinkedHashMap<>();
            JsonNode valuesNode = Content.requireNode(tableNode, "values", where);
            boolean caseInsensitive = tableNode.path("case_insensitive").asBoolean(false);
            valuesNode.fieldNames().forEachRemaining(key -> {
                if (Content.isComment(key)) {
                    return;
                }
                if (caseInsensitive && !key.equals(key.toUpperCase(java.util.Locale.ROOT))) {
                    // 엔진은 입력을 대문자로 올려 찾는다. 소문자가 섞인 키는 어떤 입력과도 맞지 않아 그 코드가 늘
                    // raw.<칸>으로 떨어진다(A12 aips_pkt_dir 'Inbound' 사례, D5에서 고침).
                    throw new IllegalStateException(where + ": case_insensitive 사전의 키 '" + key
                            + "'은 대문자로 적어야 한다(찾을 때 입력을 대문자로 올린다)");
                }
                values.put(key, valuesNode.get(key).asText());
            });
            Table previous = into.put(tableName, new Table(
                    tableName,
                    targetField,
                    Content.requireText(tableNode, "key_type", where),
                    caseInsensitive,
                    Content.ordered(values),
                    Content.textOrEmpty(tableNode, "source")));
            if (previous != null) {
                throw new IllegalStateException("사전 표 이름이 겹친다: '" + tableName + "' (" + where + ")");
            }
        });
    }

    /**
     * 생성기가 만든 파생 사전 표(작업 A6, {@link OcsfClassification})를 콘텐츠 표 뒤에 붙인 사본.
     *
     * @throws IllegalStateException 이름이 콘텐츠 표와 겹칠 때
     */
    Dictionaries withDerived(Map<String, Table> derived) {
        Map<String, Table> merged = new LinkedHashMap<>(tables);
        derived.forEach((name, table) -> {
            if (merged.putIfAbsent(name, table) != null) {
                throw new IllegalStateException("파생 사전 이름 '" + name + "'이 콘텐츠 사전과 겹친다");
            }
        });
        return new Dictionaries(merged);
    }

    public Optional<Table> table(String name) {
        return Optional.ofNullable(tables.get(name));
    }

    /** 이름 순서가 고정된 표 목록. 생성 코드의 출력 순서를 결정적으로 만든다. */
    public Map<String, Table> tables() {
        return tables;
    }

    /**
     * 코드값 사전 하나.
     *
     * @param keyType         {@code int64} | {@code string}. 키를 어떻게 비교할지 정한다
     * @param caseInsensitive 문자열 키를 대소문자 무시로 찾는가. 찾을 때는 키를 대문자로 올려 비교한다
     * @param values          키 → 공통 모델 값(문자열로 담고, 대상 필드 타입이 숫자면 생성 시 변환한다)
     * @param source          이 표의 근거. 원천 description을 그대로 적어 둔다
     */
    public record Table(
            String name,
            String targetField,
            String keyType,
            boolean caseInsensitive,
            Map<String, String> values,
            String source) {

    public Table {
        // 콘텐츠는 읽은 뒤 바뀌지 않는다. 방어적 복사를 생성자에 두어 불변을
        // 구조로 보장한다 (docs/coding-rules.md §4 Java: 불변을 기본으로 한다).
        // 생성물의 행 순서가 이 Map의 반복 순서다. Map.copyOf는 순서를 보장하지 않으므로
        // 쓰지 않는다 (결정성: A1 완료 기준).
        values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

        /** 키를 찾는다. 없으면 빈 값 — 호출자가 FLAG_PARSE_PARTIAL을 세우고 원래 값을 보존한다. */
        public Optional<String> lookup(String rawKey) {
            if (caseInsensitive) {
                return Optional.ofNullable(values.get(rawKey.toUpperCase(java.util.Locale.ROOT)));
            }
            return Optional.ofNullable(values.get(rawKey));
        }
    }
}
