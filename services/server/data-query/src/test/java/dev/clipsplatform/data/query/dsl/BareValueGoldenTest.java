package dev.clipsplatform.data.query.dsl;

// 맨 값(spec/dsl/README.md §11, J42)이 spec의 표·골든과 같은지 본다. 같은 골든을 Go(spec/verify)·web 목 서버도 돌린다 —
// 세 구현이 같은 입력에 같은 필드·같은 IR을 내야 화면의 "다음 필드에서 찾음" 알약이 서버 결과와 어긋나지 않는다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.SpecFiles;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.IrWriter;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class BareValueGoldenTest {

    private static final FieldRegistry FIELDS = SchemaFieldRegistry.load();
    private final DslParser parser = new DslParser(FIELDS, QueryLimits.defaults());

    private static JsonObject golden() {
        try {
            return (JsonObject) Json.parse(SpecFiles.read("dsl/examples/bare-values.golden.json"));
        } catch (JsonParseException e) {
            throw new IllegalStateException("골든을 읽을 수 없다", e);
        }
    }

    static Stream<JsonObject> classifyCases() {
        return array(golden(), "classify").stream().map(JsonObject.class::cast);
    }

    static Stream<JsonObject> parseCases() {
        return array(golden(), "parse").stream().map(JsonObject.class::cast);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("classifyCases")
    @DisplayName("값 모양이 골든과 같다")
    void classifiesLikeGolden(JsonObject c) {
        assertEquals(text(c, "shape"), BareValueRules.classify(text(c, "value")).wire(), text(c, "value"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("parseCases")
    @DisplayName("DSL → IR·bare_values·오류가 골든과 같다")
    void parsesLikeGolden(JsonObject c) throws DslParseException {
        String dsl = text(c, "dsl");
        Optional<Json> error = c.find("error");
        if (error.isPresent()) {
            JsonObject expected = (JsonObject) error.get();
            DslParseException thrown = assertThrows(DslParseException.class, () -> parser.parseDetailed(dsl), dsl);
            assertEquals(text(expected, "type"), thrown.problemType(), dsl);
            assertEquals(number(expected, "line"), thrown.errors().get(0).line(), dsl);
            assertEquals(number(expected, "column"), thrown.errors().get(0).column(),
                    dsl + " / 이유: " + thrown.errors().get(0).reason());
            return;
        }
        DslParser.Parsed parsed = parser.parseDetailed(dsl);
        assertTrue(parsed.filter().isPresent(), dsl);
        assertEquals(canonical(c.find("filter").orElseThrow()), canonical(IrWriter.write(parsed.filter().get())), dsl);
        List<Json> expectedBare = array(c, "bare_values");
        assertEquals(expectedBare.size(), parsed.bareValues().size(), dsl);
        for (int i = 0; i < expectedBare.size(); i++) {
            JsonObject want = (JsonObject) expectedBare.get(i);
            DslParser.BareValue got = parsed.bareValues().get(i);
            assertEquals(text(want, "value"), got.value(), dsl);
            assertEquals(text(want, "shape"), got.shape().wire(), dsl);
            assertEquals(number(want, "line"), got.line(), dsl);
            assertEquals(number(want, "column"), got.column(), dsl);
            assertEquals(number(want, "length"), got.length(), dsl);
            assertEquals(array(want, "fields").stream().map(f -> ((JsonString) f).value()).toList(), got.fields(), dsl);
        }
    }

    @Test
    @DisplayName("규칙 표가 spec/dsl/bare-values.json과 같다(순서·필드·match·문구)")
    void rulesMatchSpecTable() throws JsonParseException {
        JsonObject table = (JsonObject) Json.parse(SpecFiles.read("dsl/bare-values.json"));
        assertEquals(BareValueRules.MAX_VALUE_LENGTH, number(table, "max_value_length"));
        List<Json> shapes = array(table, "shapes");
        BareValueRules.Shape[] ours = BareValueRules.Shape.values();
        assertEquals(shapes.size(), ours.length);
        for (int i = 0; i < ours.length; i++) {
            JsonObject spec = (JsonObject) shapes.get(i);
            assertEquals(text(spec, "shape"), ours[i].wire());
            assertEquals(text(spec, "label"), ours[i].label());
            assertEquals(spec.find("reason").map(r -> ((JsonString) r).value()).orElse(""), ours[i].reason());
            List<String> specFields = new ArrayList<>();
            for (Json f : array(spec, "fields")) {
                JsonObject field = (JsonObject) f;
                specFields.add(text(field, "field") + ":" + text(field, "match"));
            }
            assertEquals(specFields, ours[i].candidates().stream()
                    .map(c -> c.field() + ":" + c.match().name().toLowerCase(java.util.Locale.ROOT)).toList(),
                    ours[i].wire());
        }
    }

    @Test
    @DisplayName("후보 필드가 필드 목록에 없으면 건너뛰고, 하나도 없으면 거절한다")
    void skipsMissingFieldsAndRejectsWhenNoneLeft() throws DslParseException {
        FieldRegistry onlySrc = new FieldRegistry() {
            @Override
            public Optional<dev.clipsplatform.data.query.fields.FieldDefinition> find(String name) {
                return "src_ip".equals(name) || "action".equals(name) ? FIELDS.find(name) : Optional.empty();
            }

            @Override
            public List<dev.clipsplatform.data.query.fields.FieldDefinition> all() {
                return FIELDS.all().stream().filter(f -> f.name().equals("src_ip") || f.name().equals("action")).toList();
            }

            @Override
            public Optional<Integer> schemaVersion() {
                return FIELDS.schemaVersion();
            }

            @Override
            public dev.clipsplatform.data.query.fields.FieldScope scope(Optional<String> category,
                    Optional<Long> deviceType, Optional<Long> moduleId) {
                throw new UnsupportedOperationException("이 테스트는 범위를 쓰지 않는다");
            }
        };
        DslParser narrow = new DslParser(onlySrc, QueryLimits.defaults());
        DslParser.Parsed parsed = narrow.parseDetailed("10.1.2.3");
        assertEquals(List.of("src_ip"), parsed.bareValues().get(0).fields());
        assertEquals("eq", ((JsonString) IrWriter.write(parsed.filter().get()).members().get("op")).value(),
                "필드 하나면 or로 감싸지 않는다");
        DslParseException thrown = assertThrows(DslParseException.class, () -> narrow.parseDetailed("example.com"));
        assertTrue(thrown.errors().get(0).reason().contains("도메인"), thrown.errors().get(0).reason());
    }

    @Test
    @DisplayName("맨 값도 노드 수 상한에 센다")
    void bareValuesCountTowardNodeLimit() {
        StringBuilder dsl = new StringBuilder("10.0.0.1");
        for (int i = 2; i < 250; i++) {
            dsl.append(" OR 10.0.0.").append(i);
        }
        DslParseException thrown = assertThrows(DslParseException.class, () -> parser.parseDetailed(dsl.toString()));
        assertEquals("urn:problem:data.query.query-too-complex", thrown.problemType());
    }

    @Test
    @DisplayName("대역 끝 주소는 호스트 비트를 채우고 IPv6는 RFC 5952로 쓴다")
    void cidrBounds() {
        assertEquals("10.0.0.0", BareValueRules.cidrBounds("10.9.8.7/8")[0].text());
        assertEquals("10.255.255.255", BareValueRules.cidrBounds("10.9.8.7/8")[1].text());
        assertEquals("0.0.0.0", BareValueRules.cidrBounds("0.0.0.0/0")[0].text());
        assertEquals("255.255.255.255", BareValueRules.cidrBounds("0.0.0.0/0")[1].text());
        assertEquals("1.2.3.4", BareValueRules.cidrBounds("1.2.3.4/32")[1].text());
        assertEquals("2001:db8::", BareValueRules.cidrBounds("2001:DB8::/32")[0].text());
        assertEquals("2001:db8::1", BareValueRules.cidrBounds("2001:db8::1/128")[0].text());
        assertEquals("::", BareValueRules.cidrBounds("::/0")[0].text());
        assertEquals("1:0:0:1::", BareValueRules.cidrBounds("1:0:0:1:0:0:0:0/128")[0].text(), "가장 긴 0 묶음");
        assertEquals("1::1:0:0:1:1", BareValueRules.cidrBounds("1:0:0:1:0:0:1:1/128")[0].text(), "길이가 같으면 앞쪽");
        assertEquals("1:2:3:4:5:6:0:8", BareValueRules.cidrBounds("1:2:3:4:5:6:0:8/128")[0].text(), "0 묶음 하나는 줄이지 않는다");
    }

    /** 스키마 기본값과 같은 칸을 지운다 — 골든은 정규형, IrWriter는 판에 따라 기본값을 쓸 수도 있다. */
    private static Json canonical(Json json) {
        if (json instanceof JsonObject object) {
            Map<String, Json> out = new LinkedHashMap<>();
            for (Map.Entry<String, Json> e : object.members().entrySet()) {
                if (isDefault(e.getKey(), e.getValue())) {
                    continue;
                }
                out.put(e.getKey(), canonical(e.getValue()));
            }
            return new JsonObject(out);
        }
        if (json instanceof JsonArray array) {
            return new JsonArray(array.items().stream().map(BareValueGoldenTest::canonical).toList());
        }
        return json;
    }

    private static boolean isDefault(String name, Json value) {
        if (!(value instanceof JsonBool bool)) {
            return false;
        }
        return switch (name) {
            case "case_sensitive", "include_to" -> !bool.value();
            case "include_from" -> bool.value();
            default -> false;
        };
    }

    private static List<Json> array(JsonObject object, String name) {
        return ((JsonArray) object.members().get(name)).items();
    }

    private static String text(JsonObject object, String name) {
        return ((JsonString) object.members().get(name)).value();
    }

    private static int number(JsonObject object, String name) {
        return (int) ((JsonNumber) object.members().get(name)).longValue();
    }
}
