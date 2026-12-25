package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A5: 장비 고유 칸의 질의 이름이 공통·카테고리 필드나 Journal 헤더 이름과 겹치지 않는다.
 *
 * <p>겹치면 한 레코드에 같은 이름이 둘 나오거나(Lucene이 거절한다) 질의가 컬럼으로 풀려 장비 원래 값을
 * 찾을 수 없다. 규칙({@code dev.<원래 이름>})이 하나라도 빠지면 여기서 실패한다.
 */
class ShadowedNamesTest {

    private static final Set<String> COLLATIONS = Set.of("ci", "cs", "n/a");

    @Test
    @DisplayName("겹치는 장비 칸 이름이 하나도 남지 않는다 — 질의 이름은 규칙대로 dev.<이름>이다")
    void noDeviceQueryNameShadowsModelOrHeader() {
        Registry registry = TestSchema.registry();
        Set<String> reserved = registry.reservedNames();
        List<String> problems = new ArrayList<>();
        for (Registry.ResolvedModule module : registry.resolvedModules()) {
            Set<String> seen = new LinkedHashSet<>();
            for (Registry.ResolvedColumn column : module.columns()) {
                String source = column.source().uniqueName();
                String expected = reserved.contains(source) ? Registry.DEVICE_QUERY_PREFIX + source : source;
                String where = module.moduleKey() + "." + source;
                if (!column.queryName().equals(expected)) {
                    problems.add(where + ": 질의 이름 " + column.queryName() + ", 규칙상 " + expected);
                }
                if (reserved.contains(column.queryName())) {
                    problems.add(where + ": 질의 이름이 예약 이름과 겹친다: " + column.queryName());
                }
                if (!seen.add(column.queryName())) {
                    problems.add(where + ": 모듈 안에서 질의 이름이 겹친다: " + column.queryName());
                }
            }
        }
        assertTrue(problems.isEmpty(), String.join("\n", problems));
    }

    @Test
    @DisplayName("JournalRecord 최상위 필드 이름이 전부 예약 이름에 들어 있다")
    void everyJournalRecordFieldIsReserved() throws IOException {
        Set<String> reserved = TestSchema.registry().reservedNames();
        List<String> names = journalRecordFieldNames();
        assertTrue(names.size() >= 11, "record.proto에서 JournalRecord 필드를 못 읽었다: " + names);
        for (String name : names) {
            // proto의 *_us는 공통 필드(event_time)와 이름이 달라 따로 예약한다. 어느 쪽이든 예약돼 있어야 한다.
            assertTrue(reserved.contains(name), "JournalRecord 필드 '" + name + "'가 예약 이름에 없다. "
                    + "Registry.HEADER_ONLY_NAMES에 더한다");
        }
    }

    @Test
    @DisplayName("커밋된 field-index.json: device 이름은 예약 이름이 아니고, 바뀐 이름엔 source_name이 있다")
    void committedFieldIndexHasNoShadowedDeviceName() {
        Set<String> reserved = TestSchema.registry().reservedNames();
        JsonNode index = Content.read(TestSchema.schemaDir().resolve("model/field-index.json"));
        int renamed = 0;
        for (JsonNode entry : index.path("names")) {
            String name = entry.path("name").asText();
            boolean device = "device".equals(entry.path("kind").asText());
            if (device) {
                assertTrue(!reserved.contains(name), "device 이름이 예약 이름과 같다: " + name);
            }
            if (entry.has("source_name")) {
                renamed++;
                assertTrue(device, "source_name은 device 항목에만 둔다: " + name);
                assertEquals(Registry.DEVICE_QUERY_PREFIX + entry.path("source_name").asText(), name);
            }
            assertTrue(COLLATIONS.contains(entry.path("collation").asText()),
                    "collation이 없거나 값이 이상하다: " + name + " → " + entry.path("collation"));
        }
        assertTrue(renamed > 0, "dev.<이름> 항목이 하나도 없다 — 규칙이 적용되지 않았다");
    }

    @Test
    @DisplayName("collation은 모델의 결정(I3)을 따른다 — 필드별 덮어쓰기와 타입의 정규화")
    void collationFollowsModel() {
        FieldIndex index = FieldIndex.build(TestSchema.registry());
        assertEquals("cs", index.entry("session_id").orElseThrow().collation(), "필드별 덮어쓰기(cs)");
        assertEquals("ci", index.entry("action").orElseThrow().collation(), "string 기본값");
        assertEquals("n/a", index.entry("src_ip").orElseThrow().collation(), "ip는 비교 규칙이 없다");
        FieldIndex.Entry country = index.entry("src_country").orElseThrow();
        assertEquals("cs", country.collation());
        assertEquals("upper_ascii", country.normalize());
        // 별칭은 원 필드의 규칙을 그대로 받는다.
        assertEquals(country.normalize(), index.entry("sip_cc").orElseThrow().normalize());
    }

    private static List<String> journalRecordFieldNames() throws IOException {
        List<String> names = new ArrayList<>();
        boolean inside = false;
        for (String line : Files.readAllLines(TestSchema.specDir().resolve("journal/record.proto"))) {
            String trimmed = line.strip();
            if (trimmed.startsWith("message JournalRecord")) {
                inside = true;
                continue;
            }
            if (!inside) {
                continue;
            }
            if (trimmed.startsWith("}")) {
                break;
            }
            // "<타입> <이름> = <번호>;" 또는 "repeated <타입> <이름> = <번호>;"
            int eq = trimmed.indexOf(" = ");
            if (eq > 0 && trimmed.endsWith(";") && !trimmed.startsWith("//")) {
                String head = trimmed.substring(0, eq);
                names.add(head.substring(head.lastIndexOf(' ') + 1));
            }
        }
        return names;
    }
}
