package dev.clipsplatform.data.query.catalog;

// 표시용 사전을 생성물 그대로 들고 있는지, 버전 태그가 버전·스키마 버전에서 나오는지 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.fields.FieldDefinition;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.schema.SchemaResources;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DisplayDictionariesTest {

    private static final String DICTIONARIES = SearchPresetsTest.DICTIONARIES;

    @Test
    @DisplayName("사전을 생성물 순서로 들고, 항목은 생성물 그대로다")
    void keepsContentAsIs() throws Exception {
        DisplayDictionaries dictionaries = DisplayDictionaries.of(DICTIONARIES);
        assertEquals(List.of("device_type", "module_id", "level"),
                dictionaries.all().stream().map(DisplayDictionary::name).toList());
        DisplayDictionary modules = dictionaries.find("module_id").orElseThrow();
        assertEquals(3, modules.entryCount());
        JsonObject source = (JsonObject) Json.parse(DICTIONARIES);
        Json expected = ((JsonObject) ((dev.clipsplatform.data.query.json.JsonArray) source.find("dictionaries")
                .orElseThrow()).get(1)).find("entries").orElseThrow();
        assertEquals(expected.toJson(), modules.entries().toJson());
        assertTrue(modules.entry(30).isPresent());
        assertTrue(modules.entry(31).isEmpty());
        DisplayDictionary level = dictionaries.find("level").orElseThrow();
        assertEquals(DisplayDictionary.KEY_STRING, level.keyType());
        assertTrue(level.description().isEmpty());
        assertTrue(dictionaries.find("nope").isEmpty());
    }

    @Test
    @DisplayName("태그는 사전 버전·스키마 버전이 바뀌면 달라지고, 같은 내용이면 같다")
    void tags() {
        DisplayDictionaries base = DisplayDictionaries.of(DICTIONARIES);
        DisplayDictionaries same = DisplayDictionaries.of(DICTIONARIES);
        DisplayDictionaries bumped = DisplayDictionaries.of(DICTIONARIES.replace(
                "\"name\":\"module_id\",\"version\":1", "\"name\":\"module_id\",\"version\":2"));
        DisplayDictionaries newSchema = DisplayDictionaries.of(DICTIONARIES.replace(
                "\"schema_version\":3", "\"schema_version\":4"));
        assertEquals(base.listTag(), same.listTag());
        assertNotEquals(base.listTag(), bumped.listTag());
        assertNotEquals(base.listTag(), newSchema.listTag());

        DisplayDictionary modules = base.find("module_id").orElseThrow();
        DisplayDictionary devices = base.find("device_type").orElseThrow();
        assertNotEquals(base.tagOf(modules), base.tagOf(devices));
        assertNotEquals(base.tagOf(modules), bumped.tagOf(bumped.find("module_id").orElseThrow()));
        // module_id 사전의 version은 사람이 올리지 않는다(A3). 스키마가 바뀌면 태그가 달라져야 한다.
        assertNotEquals(base.tagOf(modules), newSchema.tagOf(newSchema.find("module_id").orElseThrow()));
        // 다른 사전의 버전은 이 사전의 태그를 바꾸지 않는다.
        assertEquals(base.tagOf(devices), bumped.tagOf(bumped.find("device_type").orElseThrow()));
        assertTrue(base.listTag().length() <= 254 && base.tagOf(modules).length() <= 254, "ETag 상한(256)");
    }

    @Test
    @DisplayName("모양이 spec Dictionary와 다르면 만들 때 실패한다")
    void rejectsBrokenContent() {
        List<String> broken = List.of(
                DICTIONARIES.replace("\"key_type\":\"string\"", "\"key_type\":\"uuid\""),
                DICTIONARIES.replace("{\"code\":\"hi\"", "{\"code\":5"),
                DICTIONARIES.replace("{\"code\":2,\"label\":\"DEV_B\"", "{\"code\":1,\"label\":\"DEV_B\""),
                DICTIONARIES.replace("\"label\":\"high\"", "\"label\":\"high\",\"colour\":\"red\""),
                DICTIONARIES.replace("\"name\":\"level\"", "\"name\":\"Level\""),
                DICTIONARIES.replace("\"name\":\"level\"", "\"name\":\"module_id\""));
        for (String content : broken) {
            assertNotEquals(DICTIONARIES, content, "치환이 일어나지 않았다 — 테스트가 낡았다");
            assertThrows(IllegalStateException.class, () -> DisplayDictionaries.of(content), content);
        }
    }

    @Test
    @DisplayName("실제 생성물: 모든 사전을 읽고, 필드의 label_dictionary가 모두 목록에 있다")
    void generated() throws IOException {
        DisplayDictionaries dictionaries = DisplayDictionaries.load();
        assertTrue(!dictionaries.all().isEmpty());
        assertEquals(dictionaries.all().size(), countGeneratedDictionaries());
        for (FieldDefinition field : SchemaFieldRegistry.load().all()) {
            field.labelDictionary().ifPresent(name -> assertTrue(dictionaries.find(name).isPresent(),
                    field.name() + "의 label_dictionary " + name + "이(가) 사전 목록에 없다"));
        }
    }

    private static int countGeneratedDictionaries() throws IOException {
        try (InputStream in = SchemaResources.open(SchemaResources.DISPLAY_DICTIONARIES)) {
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject root = (JsonObject) Json.parse(text);
            return ((dev.clipsplatform.data.query.json.JsonArray) root.find("dictionaries").orElseThrow()).size();
        } catch (dev.clipsplatform.data.query.json.JsonParseException e) {
            throw new IllegalStateException(e);
        }
    }
}
