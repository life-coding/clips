package dev.clipsplatform.data.query.dsl;

// 골든 테스트: DSL 문자열 → 기대 IR JSON, 그리고 실패 입력 → 기대 오류(유형·줄·열·이유).
// 골든 파일: src/test/resources/golden/filter, src/test/resources/golden/error

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.fields.StaticFieldRegistry;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IrWriter;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class DslGoldenTest {

    private final DslParser parser =
            new DslParser(StaticFieldRegistry.provisional(), QueryLimits.defaults());

    static Stream<String> successCases() {
        return caseNames("golden/filter", ".dsl");
    }

    static Stream<String> errorCases() {
        return caseNames("golden/error", ".dsl");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("successCases")
    @DisplayName("DSL이 기대한 IR이 된다")
    void producesExpectedIr(String name) throws DslParseException, JsonParseException {
        String dsl = read("golden/filter/" + name + ".dsl");
        Json expected = Json.parse(read("golden/filter/" + name + ".json"));
        Optional<FilterNode> filter = parser.parse(dsl);
        assertTrue(filter.isPresent(), "조건이 나와야 한다: " + dsl);
        assertEquals(expected, IrWriter.write(filter.get()), "DSL: " + dsl);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("errorCases")
    @DisplayName("잘못된 DSL이 기대한 오류가 된다")
    void producesExpectedError(String name) throws JsonParseException {
        String dsl = read("golden/error/" + name + ".dsl");
        JsonObject expected = (JsonObject) Json.parse(read("golden/error/" + name + ".error.json"));
        DslParseException thrown = assertThrows(DslParseException.class, () -> parser.parse(dsl),
                "거절해야 한다: " + dsl);
        DslError error = thrown.errors().get(0);
        assertEquals(text(expected, "type"), thrown.problemType(), "DSL: " + dsl);
        assertEquals(number(expected, "line"), error.line(), "줄 번호. DSL: " + dsl);
        assertEquals(number(expected, "column"), error.column(),
                "열 번호. DSL: " + dsl + " / 실제 이유: " + error.reason());
        assertTrue(error.reason().contains(text(expected, "reason_contains")),
                "이유에 \"" + text(expected, "reason_contains") + "\"가 있어야 한다. 실제: " + error.reason());
    }

    @Test
    @DisplayName("빈 문자열은 조건 없음이다")
    void emptyIsNoFilter() throws DslParseException {
        assertTrue(parser.parse("").isEmpty());
        assertTrue(parser.parse("   \n  ").isEmpty());
    }

    private static String text(JsonObject expected, String name) {
        return ((dev.clipsplatform.data.query.json.JsonString) expected.members().get(name)).value();
    }

    private static int number(JsonObject expected, String name) {
        return (int) ((dev.clipsplatform.data.query.json.JsonNumber) expected.members().get(name)).longValue();
    }

    private static Stream<String> caseNames(String directory, String suffix) {
        try {
            Path path = Path.of(DslGoldenTest.class.getClassLoader().getResource(directory).toURI());
            try (Stream<Path> files = Files.list(path)) {
                List<String> names = new ArrayList<>();
                files.map(file -> file.getFileName().toString())
                        .filter(file -> file.endsWith(suffix))
                        .sorted()
                        .forEach(file -> names.add(file.substring(0, file.length() - suffix.length())));
                return names.stream();
            }
        } catch (IOException | URISyntaxException e) {
            throw new IllegalStateException("골든 파일 목록을 읽을 수 없다: " + directory, e);
        }
    }

    private static String read(String resource) {
        try {
            Path path = Path.of(DslGoldenTest.class.getClassLoader().getResource(resource).toURI());
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("골든 파일을 읽을 수 없다: " + resource, e);
        } catch (URISyntaxException e) {
            throw new IllegalStateException("골든 파일 경로가 잘못됐다: " + resource, e);
        }
    }
}
