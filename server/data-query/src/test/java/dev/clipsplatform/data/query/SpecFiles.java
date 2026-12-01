package dev.clipsplatform.data.query;

// 테스트가 spec/의 원본을 읽는 길. 경로는 build.gradle.kts가 시스템 속성으로 넘긴다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/** spec/ 디렉터리의 파일을 읽는다. 구현이 명세와 어긋나는지 보는 테스트가 쓴다. */
public final class SpecFiles {

    /** build.gradle.kts가 넘기는 spec 디렉터리 경로. */
    private static final String SPEC_DIR_PROPERTY = "spec.dir";

    private SpecFiles() {
    }

    public static Path dir() {
        String value = System.getProperty(SPEC_DIR_PROPERTY);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "시스템 속성 " + SPEC_DIR_PROPERTY + "가 없다. build.gradle.kts를 확인한다");
        }
        return Path.of(value);
    }

    public static String read(String relativePath) {
        try {
            return Files.readString(dir().resolve(relativePath), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("spec 파일을 읽을 수 없다: " + relativePath, e);
        }
    }

    public static JsonObject readJson(String relativePath) {
        try {
            Json value = Json.parse(read(relativePath));
            if (value instanceof JsonObject object) {
                return object;
            }
            throw new IllegalStateException("객체가 아니다: " + relativePath);
        } catch (JsonParseException e) {
            throw new IllegalStateException("JSON이 아니다: " + relativePath, e);
        }
    }

    /** spec/ir/examples 아래의 예제 파일 경로. */
    public static Stream<Path> examples(String kind) {
        Path directory = dir().resolve("ir/examples").resolve(kind);
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(path -> path.getFileName().toString().endsWith(".json")).sorted().toList()
                    .stream();
        } catch (IOException e) {
            throw new UncheckedIOException("예제 디렉터리를 읽을 수 없다: " + directory, e);
        }
    }

    /** {@code /a/b/c} 형식의 JSON Pointer로 값을 집는다. */
    public static Json at(JsonObject root, String pointer) {
        Json current = root;
        for (String segment : pointer.split("/")) {
            if (segment.isEmpty()) {
                continue;
            }
            String name = segment.replace("~1", "/").replace("~0", "~");
            if (current instanceof JsonArray array) {
                current = array.get(Integer.parseInt(name));
                continue;
            }
            if (!(current instanceof JsonObject object)) {
                throw new IllegalStateException("객체가 아니다: " + pointer);
            }
            current = object.find(name).orElseThrow(
                    () -> new IllegalStateException("명세에 없는 위치다: " + pointer));
        }
        return current;
    }

    /** 스키마의 {@code enum} 값 목록. */
    public static List<String> enumValues(JsonObject root, String pointer) {
        Json value = at(root, pointer);
        if (!(value instanceof JsonArray array)) {
            throw new IllegalStateException("enum이 배열이 아니다: " + pointer);
        }
        List<String> values = new ArrayList<>(array.size());
        for (Json item : array.items()) {
            values.add(((JsonString) item).value());
        }
        return values;
    }

    /** 스키마의 정수 제약값 ({@code maxItems}, {@code maxLength} 등). */
    public static long number(JsonObject root, String pointer) {
        Json value = at(root, pointer);
        if (!(value instanceof JsonNumber number) || !number.integral()) {
            throw new IllegalStateException("정수가 아니다: " + pointer);
        }
        return number.longValue();
    }

    /** 스키마의 문자열 제약값 ({@code pattern} 등). */
    public static String text(JsonObject root, String pointer) {
        return ((JsonString) at(root, pointer)).value();
    }
}
