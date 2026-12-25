package dev.clipsplatform.data.schema.suggest;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 크기·깊이 상한을 건 JSON 읽기와, 바이트 단위로 같은 결과를 내는 JSON 쓰기.
 *
 * <p>읽기: 원천 파일은 적대적 입력으로 본다(docs/coding-rules.md §3.1 역직렬화 폭탄). 파일 크기를 먼저 보고,
 * 파서에 중첩 깊이·문자열 길이·숫자 길이 상한을 건다.
 * <p>쓰기: 2칸 들여쓰기, 줄바꿈 {@code \n} 고정, 끝 줄바꿈 — 플랫폼과 상관없이 같은 바이트가 나온다(결정성).
 */
public final class BoundedJson {

    /** 원천 JSON의 중첩은 4단(모듈 → fields → 칸 → 값)이다. 넉넉히 32단. */
    private static final int MAX_DEPTH = 32;
    /** 문자열 값 하나의 상한. 칸 설명이 가장 길어 수백 자다. */
    private static final int MAX_STRING_CHARS = 64 * 1024;
    private static final int MAX_NUMBER_CHARS = 64;

    private static final ObjectMapper MAPPER = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(MAX_DEPTH)
                    .maxStringLength(MAX_STRING_CHARS)
                    .maxNumberLength(MAX_NUMBER_CHARS)
                    .build())
            .build());

    private static final DefaultPrettyPrinter PRETTY = prettyPrinter();

    private BoundedJson() {
    }

    private static DefaultPrettyPrinter prettyPrinter() {
        DefaultIndenter indenter = new DefaultIndenter("  ", "\n");
        DefaultPrettyPrinter printer = new DefaultPrettyPrinter()
                .withSeparators(Separators.createDefaultInstance()
                        .withObjectFieldValueSpacing(Separators.Spacing.AFTER));
        printer.indentObjectsWith(indenter);
        printer.indentArraysWith(indenter);
        return printer;
    }

    /**
     * 파일을 읽는다.
     *
     * @throws IllegalStateException 파일이 상한보다 크거나 JSON이 깨졌거나 깊이·길이 상한을 넘을 때
     */
    public static JsonNode read(Path file, long maxBytes) {
        try {
            long size = Files.size(file);
            if (size > maxBytes) {
                throw new IllegalStateException(file + ": 크기 " + size + "바이트가 상한 " + maxBytes + "바이트를 넘는다");
            }
            return parse(Files.readAllBytes(file), file.toString());
        } catch (IOException e) {
            throw new UncheckedIOException("JSON 파일 읽기 실패: " + file, e);
        }
    }

    public static JsonNode parse(byte[] bytes, String where) {
        try {
            JsonNode node = MAPPER.readTree(bytes);
            if (node == null || !node.isObject()) {
                throw new IllegalStateException(where + ": 최상위가 JSON 객체가 아니다");
            }
            return node;
        } catch (IOException e) {
            // Jackson의 상한 초과(StreamConstraintsException)도 여기로 온다. 메시지에 입력 내용이 섞일 수 있어
            // 원인은 cause로만 넘긴다.
            throw new IllegalStateException(where + ": JSON 해석 실패(형식 오류 또는 깊이·길이 상한 초과)", e);
        }
    }

    /** 빈 JSON 객체(쓰기용). 매퍼 자체는 내놓지 않는다 — 상한 설정을 밖에서 바꾸지 못하게(공유 정적 상태). */
    public static com.fasterxml.jackson.databind.node.ObjectNode newObject() {
        return MAPPER.createObjectNode();
    }

    /** 결정적인 JSON 텍스트. 객체 키 순서는 넣은 순서 그대로다. */
    public static String write(JsonNode node) {
        try {
            return MAPPER.writer(PRETTY).writeValueAsString(node) + "\n";
        } catch (IOException e) {
            throw new UncheckedIOException("JSON 직렬화 실패", e);
        }
    }
}
