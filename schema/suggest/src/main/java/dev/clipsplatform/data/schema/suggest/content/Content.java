package dev.clipsplatform.data.schema.suggest.content;

import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 콘텐츠 JSON 파일을 읽고 쓰는 공용 도우미.
 *
 * <p>콘텐츠는 사람이 손으로 고치는 파일이라 오류 메시지에 파일 경로와 자리를 함께 담는다
 * (docs/coding-rules.md §2: 오류에 맥락을 붙인다).
 */
public final class Content {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 생성 JSON은 사람이 리뷰하는 파일이다. 손으로 쓴 콘텐츠와 같은 모양(2칸 들여쓰기,
     * 콜론 뒤에만 공백)으로 찍어서 diff가 읽기 쉽게 한다.
     */
    private static final DefaultPrettyPrinter PRETTY_PRINTER = prettyPrinter();

    private static DefaultPrettyPrinter prettyPrinter() {
        DefaultIndenter indenter = new DefaultIndenter("  ", "\n");
        DefaultPrettyPrinter printer = new DefaultPrettyPrinter()
                .withSeparators(Separators.createDefaultInstance()
                        .withObjectFieldValueSpacing(Separators.Spacing.AFTER));
        printer.indentObjectsWith(indenter);
        printer.indentArraysWith(indenter);
        return printer;
    }

    private Content() {
    }

    /**
     * 경로의 부모 디렉터리.
     *
     * <p>{@link Path#getParent()}는 루트({@code /})에서 null을 준다. 생성물 경로는 항상
     * {@code schema/} 아래라 그런 일이 없지만, 만약 생긴다면 맥락 없는 NPE 대신 경로가
     * 담긴 오류가 나와야 한다 (docs/coding-rules.md §2.3).
     */
    public static Path parentOf(Path file) {
        Path parent = file.getParent();
        if (parent == null) {
            throw new IllegalArgumentException("부모 디렉터리가 없는 경로에는 쓸 수 없다: " + file);
        }
        return parent;
    }

    /**
     * 경로의 마지막 조각(파일 이름).
     *
     * <p>{@link Path#getFileName()}도 루트에서 null을 준다. {@link #parentOf}와 같은 이유로 막는다.
     */
    public static String fileNameOf(Path file) {
        Path name = file.getFileName();
        if (name == null) {
            throw new IllegalArgumentException("파일 이름이 없는 경로다: " + file);
        }
        return name.toString();
    }

    /** 파일을 JSON 트리로 읽는다. 읽기 실패는 경로를 붙여 다시 던진다. */
    public static JsonNode read(Path file) {
        try {
            return MAPPER.readTree(Files.readString(file));
        } catch (IOException e) {
            throw new UncheckedIOException("콘텐츠 파일 읽기 실패: " + file, e);
        }
    }

    /** JSON 트리를 파일에 쓴다. 들여쓰기 2칸 + 끝 줄바꿈으로 고정해 diff가 안정되게 한다. */
    public static void write(Path file, JsonNode node) {
        try {
            Files.createDirectories(parentOf(file));
            Files.writeString(file, toJsonText(node));
        } catch (IOException e) {
            throw new UncheckedIOException("콘텐츠 파일 쓰기 실패: " + file, e);
        }
    }

    /** 생성한 텍스트를 파일에 쓴다. 디렉터리가 없으면 만든다. */
    public static void writeText(Path file, String text) {
        try {
            Files.createDirectories(parentOf(file));
            Files.writeString(file, text);
        } catch (IOException e) {
            throw new UncheckedIOException("생성물 쓰기 실패: " + file, e);
        }
    }

    /** 파일에 쓸 때와 똑같은 문자열을 만든다. 최신성 검사가 이 문자열을 비교한다. */
    public static String toJsonText(JsonNode node) {
        try {
            return MAPPER.writer(PRETTY_PRINTER).writeValueAsString(node) + "\n";
        } catch (IOException e) {
            throw new UncheckedIOException("JSON 직렬화 실패", e);
        }
    }

    /**
     * 넣은 순서를 지키는 불변 맵을 만든다.
     *
     * <p>{@code Map.copyOf}는 순서를 버린다. 생성물의 줄 순서가 실행마다 달라지면 '재실행해도 같은
     * 결과'(A1 완료 기준)가 깨지므로 콘텐츠에서 읽은 맵에는 이 도우미를 쓴다.
     */
    public static <K, V> Map<K, V> ordered(Map<K, V> source) {
        return java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(source));
    }

    public static ObjectNode newObject() {
        return MAPPER.createObjectNode();
    }

    /** 필수 문자열 칸. 없거나 비면 자리를 적어 실패시킨다. */
    public static String requireText(JsonNode node, String field, String where) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().isEmpty()) {
            throw new IllegalStateException(where + ": 문자열 칸 '" + field + "'이 없다");
        }
        return value.asText();
    }

    public static String textOrEmpty(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? "" : value.asText();
    }

    public static JsonNode requireNode(JsonNode node, String field, String where) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            throw new IllegalStateException(where + ": 칸 '" + field + "'이 없다");
        }
        return value;
    }

    /** {@code from}을 문자열 하나 또는 문자열 배열 어느 쪽으로 적어도 받는다. */
    public static List<String> textList(JsonNode node, String field) {
        JsonNode value = node.get(field);
        List<String> out = new ArrayList<>();
        if (value == null || value.isNull()) {
            return out;
        }
        if (value.isTextual()) {
            out.add(value.asText());
            return out;
        }
        for (JsonNode item : value) {
            out.add(item.asText());
        }
        return out;
    }

    /** {@code $comment}로 시작하는 칸은 사람용 설명이라 데이터로 읽지 않는다. */
    public static boolean isComment(String fieldName) {
        return fieldName.startsWith("$");
    }
}
