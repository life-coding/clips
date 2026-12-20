package dev.clipsplatform.data.query.source;

// EntitySource(코드)가 spec/ir/sources.json entities(기계가 읽는 원본)와 같은지 본다. 기본 종류가 저장소 설정과 같은지는
// data-store-clickhouse의 EntityRowsTest가 본다(storage.properties를 읽는 쪽).

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.clipsplatform.data.query.SpecFiles;
import dev.clipsplatform.data.query.fields.FieldDefinition;
import dev.clipsplatform.data.query.ir.SortKey;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class EntitySourceDriftTest {

    private static final JsonObject SOURCES = SpecFiles.readJson("ir/sources.json");

    @Test
    @DisplayName("필드 이름·순서·타입·collation이 sources.json entities.fields와 같다")
    void fields() {
        List<String> expected = new ArrayList<>();
        for (Json item : ((JsonArray) SpecFiles.at(SOURCES, "/sources/entities/fields")).items()) {
            JsonObject field = (JsonObject) item;
            String collation = field.find("collation").map(v -> ((JsonString) v).value()).orElse("n/a");
            expected.add(text(field, "name") + ":" + text(field, "type") + ":" + collation);
        }
        List<String> actual = new ArrayList<>();
        for (String name : EntitySource.fieldNames()) {
            FieldDefinition definition = EntitySource.REGISTRY.find(name).orElseThrow();
            actual.add(name + ":" + definition.type().wireName() + ":" + definition.collation().wireName());
        }
        assertEquals(expected, actual);
    }

    @Test
    @DisplayName("집계 kind·기본 정렬·시간 칸이 sources.json과 같다")
    void constants() {
        assertEquals(SpecFiles.enumValues(SOURCES, "/sources/entities/aggregation_kinds"),
                EntitySource.AGGREGATION_KINDS);
        assertEquals(SpecFiles.text(SOURCES, "/sources/entities/default_sort/0/field"),
                SortKey.ENTITIES_DEFAULT.field());
        assertEquals(SpecFiles.text(SOURCES, "/sources/entities/default_sort/0/order"),
                SortKey.ENTITIES_DEFAULT.order().wireName());
        assertEquals(SpecFiles.text(SOURCES, "/sources/entities/time/start"), EntitySource.FIRST_SEEN);
        assertEquals(SpecFiles.text(SOURCES, "/sources/entities/time/end"), EntitySource.LAST_SEEN);
        assertEquals(SpecFiles.enumValues(SOURCES, "/sources/entities/key"), List.of(EntitySource.DEVICE_TYPE,
                EntitySource.DEVICE_ID, EntitySource.CATEGORY, EntitySource.KIND, EntitySource.VALUE));
    }

    private static String text(JsonObject object, String name) {
        return ((JsonString) object.find(name).orElseThrow()).value();
    }
}
