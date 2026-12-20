package dev.clipsplatform.data.query.source;

// AttackSource(코드)가 spec/ir/sources.json(기계가 읽는 원본)·common.schema.json Source와 같은지 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.clipsplatform.data.query.SpecFiles;
import dev.clipsplatform.data.query.fields.FieldDefinition;
import dev.clipsplatform.data.query.ir.SortKey;
import dev.clipsplatform.data.query.ir.Source;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AttackSourceDriftTest {

    private static final JsonObject SOURCES = SpecFiles.readJson("ir/sources.json");
    private static final JsonObject COMMON = SpecFiles.readJson("ir/common.schema.json");

    @Test
    @DisplayName("Source 열거가 common.schema.json Source와 같다")
    void sourceEnum() {
        assertEquals(SpecFiles.enumValues(COMMON, "/$defs/Source/enum"),
                Stream.of(Source.values()).map(Source::wireName).toList());
        assertEquals(SpecFiles.text(COMMON, "/$defs/Source/default"), Source.DEFAULT.wireName());
    }

    @Test
    @DisplayName("필드 이름·순서·타입·collation·filter_only(IR 4.15 — 목록 타입이면 필터에만)가 sources.json attacks.fields와 같다")
    void fields() {
        List<String> expected = new ArrayList<>();
        for (Json item : ((JsonArray) SpecFiles.at(SOURCES, "/sources/attacks/fields")).items()) {
            JsonObject field = (JsonObject) item;
            String collation = field.find("collation").map(v -> ((JsonString) v).value()).orElse("n/a");
            boolean filterOnly = field.find("filter_only").map(v -> ((JsonBool) v).value()).orElse(false);
            expected.add(text(field, "name") + ":" + text(field, "type") + ":" + collation + ":" + filterOnly);
        }
        List<String> actual = new ArrayList<>();
        for (String name : AttackSource.fieldNames()) {
            FieldDefinition definition = AttackSource.REGISTRY.find(name).orElseThrow();
            actual.add(name + ":" + definition.type().wireName() + ":" + definition.collation().wireName() + ":"
                    + definition.list());
        }
        assertEquals(expected, actual);
    }

    @Test
    @DisplayName("원천 카테고리·집계 kind·기본 정렬·단계·상태 enum이 sources.json과 같다")
    void constants() {
        assertEquals(SpecFiles.text(SOURCES, "/sources/attacks/record_category"), AttackSource.RECORD_CATEGORY);
        assertEquals(SpecFiles.enumValues(SOURCES, "/sources/attacks/aggregation_kinds"),
                AttackSource.AGGREGATION_KINDS);
        assertEquals(SpecFiles.text(SOURCES, "/sources/attacks/default_sort/0/field"), SortKey.ATTACKS_DEFAULT.field());
        assertEquals(SpecFiles.text(SOURCES, "/sources/attacks/default_sort/0/order"),
                SortKey.ATTACKS_DEFAULT.order().wireName());
        assertEquals(SpecFiles.text(SOURCES, "/sources/attacks/time/start"), AttackSource.STARTED_AT);
        assertEquals(SpecFiles.text(SOURCES, "/sources/attacks/time/end"), AttackSource.LAST_SEEN);
        assertEquals(SpecFiles.enumValues(SOURCES, "/sources/attacks/fields/7/enum"), AttackSource.PHASE_LABELS);
        assertEquals(List.of(AttackSource.STATE_OPEN, AttackSource.STATE_CLOSED),
                SpecFiles.enumValues(SOURCES, "/sources/attacks/fields/9/enum"));
    }

    private static String text(JsonObject object, String name) {
        return ((JsonString) object.find(name).orElseThrow()).value();
    }
}
