package dev.clipsplatform.schema;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 파서 정의 하나 ({@code schema/parsers/*.json}). 선언형이고, 코드로 장비를 분기하지 않는다 (ADR-0009).
 *
 * <p>모든 분할은 byte 단위로 할 수 있는 형태다 — 구분자 한 바이트, 칸 순서, 키=값 한 쌍.
 * 정규식이 필요한 요소를 넣지 않는다 (AGENTS.md §5.6).
 *
 * @param deviceTypes   선택 키의 장비 종류 (device-type.json의 name)
 * @param formatVersion 선택 키의 포맷 버전
 * @param framing       줄에서 본문을 꺼내는 방법
 * @param framingRequired false면 헤더가 없는 줄도 받아들인다(LEEF처럼 본문 시작을 알아볼 수 있는 경우)
 * @param moduleIdColumn {@code delimited}에서 module 칸의 번호. {@code leef2}는 헤더 eventid를 쓴다
 * @param minFields     이 수보다 칸이 적으면 거절한다 (docs/coding-rules.md §3.1 자원 고갈·잘린 줄)
 * @param limits        줄·칸 상한. 코드가 아니라 콘텐츠로 조정한다
 */
public record ParserDef(
        String id,
        List<String> deviceTypes,
        String formatVersion,
        Framing framing,
        boolean framingRequired,
        BodyKind bodyKind,
        byte delimiter,
        int moduleIdColumn,
        int minFields,
        Limits limits,
        String defaultTimezone,
        Leef leef) {

    public ParserDef {
        // 콘텐츠는 읽은 뒤 바뀌지 않는다. 방어적 복사를 생성자에 두어 불변을
        // 구조로 보장한다 (docs/coding-rules.md §4 Java: 불변을 기본으로 한다).
        deviceTypes = List.copyOf(deviceTypes);
    }

    public enum Framing {
        /** 줄 전체가 본문이다. */
        NONE,
        /** RFC 5424 syslog 헤더를 벗겨낸 MSG가 본문이다. */
        SYSLOG_RFC5424
    }

    public enum BodyKind {
        /** 구분자 한 바이트로 가른 칸 목록. 칸 순서가 원천 fields 순서다. */
        DELIMITED,
        /** LEEF 2.0: 파이프 헤더 + 구분자로 가른 key=value. */
        LEEF2
    }

    /**
     * @param maxLineBytes  줄 하나의 상한
     * @param maxFields     칸 수 상한
     * @param maxFieldBytes 칸 하나의 상한
     */
    public record Limits(int maxLineBytes, int maxFields, int maxFieldBytes) {
    }

    /**
     * LEEF 2.0 전용 설정.
     *
     * @param headerColumns       파이프로 가른 헤더 칸 이름
     * @param pairDelimiter       속성 구분자 기본값(헤더가 지정하면 그 값이 이긴다)
     * @param kvSeparator         키와 값을 가르는 바이트
     * @param moduleIdHeaderColumn module_id를 담은 헤더 칸 이름
     * @param pairDelimiterHeaderColumn 속성 구분자를 지정하는 헤더 칸 이름. 없으면 빈 문자열
     */
    public record Leef(
            List<String> headerColumns,
            byte headerDelimiter,
            byte pairDelimiter,
            byte kvSeparator,
            String moduleIdHeaderColumn,
            String pairDelimiterHeaderColumn) {

    public Leef {
        // 콘텐츠는 읽은 뒤 바뀌지 않는다. 방어적 복사를 생성자에 두어 불변을
        // 구조로 보장한다 (docs/coding-rules.md §4 Java: 불변을 기본으로 한다).
        headerColumns = List.copyOf(headerColumns);
        // 엔진은 이름이 아니라 헤더 칸 번호로 찾는다(작업 A4). 번호를 낼 수 없는 정의는 생성 시점에 막는다.
        if (!headerColumns.contains(moduleIdHeaderColumn)) {
            throw new IllegalStateException("module_id_source 헤더 칸 '" + moduleIdHeaderColumn
                    + "'이 header_columns에 없다");
        }
        if (!pairDelimiterHeaderColumn.isEmpty() && !headerColumns.contains(pairDelimiterHeaderColumn)) {
            throw new IllegalStateException("pair_delimiter_source 헤더 칸 '" + pairDelimiterHeaderColumn
                    + "'이 header_columns에 없다");
        }
    }

        /** module_id를 담은 헤더 칸 번호(0부터). */
        public int moduleIdHeaderIndex() {
            return headerColumns.indexOf(moduleIdHeaderColumn);
        }

        /** 속성 구분자를 지정하는 헤더 칸 번호(0부터). 정의에 없으면 -1. */
        public int pairDelimiterHeaderIndex() {
            return pairDelimiterHeaderColumn.isEmpty() ? -1 : headerColumns.indexOf(pairDelimiterHeaderColumn);
        }
    }

    public static Map<String, ParserDef> loadAll(Path parsersDir) {
        Map<String, ParserDef> loaded = new LinkedHashMap<>();
        try (Stream<Path> files = Files.list(parsersDir)) {
            files.filter(p -> Content.fileNameOf(p).endsWith(".json"))
                    .filter(p -> !Content.fileNameOf(p).equals("parse-rules.json"))
                    .sorted()
                    .forEach(file -> {
                        ParserDef def = read(file);
                        loaded.put(def.id(), def);
                    });
        } catch (IOException e) {
            throw new UncheckedIOException("파서 정의 디렉터리 읽기 실패: " + parsersDir, e);
        }
        return Content.ordered(loaded);
    }

    private static ParserDef read(Path file) {
        JsonNode root = Content.read(file);
        String where = Content.fileNameOf(file);
        String id = Content.requireText(root, "id", where);
        JsonNode select = Content.requireNode(root, "select", where);
        JsonNode body = Content.requireNode(root, "body", where);
        JsonNode limitsNode = Content.requireNode(root, "limits", where);

        JsonNode framingNode = Content.requireNode(root, "framing", where);
        Framing framing = Framing.valueOf(
                Content.requireText(framingNode, "kind", where).toUpperCase(java.util.Locale.ROOT));
        boolean framingRequired = framingNode.path("required").asBoolean(false);
        BodyKind bodyKind = BodyKind.valueOf(
                Content.requireText(body, "kind", where).toUpperCase(java.util.Locale.ROOT));

        Limits limits = new Limits(
                limitsNode.path("max_line_bytes").asInt(),
                limitsNode.path("max_fields").asInt(),
                limitsNode.path("max_field_bytes").asInt());
        if (limits.maxLineBytes() <= 0 || limits.maxFields() <= 0 || limits.maxFieldBytes() <= 0) {
            throw new IllegalStateException(where + ": limits의 세 값은 모두 양수여야 한다");
        }

        Leef leef = null;
        byte delimiter = 0;
        int moduleIdColumn = -1;
        if (bodyKind == BodyKind.DELIMITED) {
            delimiter = singleByte(Content.requireText(body, "delimiter", where), where + " / delimiter");
            moduleIdColumn = Content.requireNode(body, "module_id_column", where).asInt();
        } else {
            leef = new Leef(
                    Content.textList(body, "header_columns"),
                    singleByte(Content.requireText(body, "header_delimiter", where), where + " / header_delimiter"),
                    singleByte(Content.requireText(body, "pair_delimiter", where), where + " / pair_delimiter"),
                    singleByte(Content.requireText(body, "kv_separator", where), where + " / kv_separator"),
                    headerColumnOf(Content.requireText(body, "module_id_source", where), where),
                    Content.textOrEmpty(body, "pair_delimiter_source").isEmpty()
                            ? ""
                            : headerColumnOf(Content.textOrEmpty(body, "pair_delimiter_source"), where));
        }

        return new ParserDef(
                id,
                Content.textList(select, "device_types"),
                Content.requireText(select, "format_version", where),
                framing,
                framingRequired,
                bodyKind,
                delimiter,
                moduleIdColumn,
                Content.requireNode(body, "min_fields", where).asInt(),
                limits,
                root.path("default_timezone").asText("UTC"),
                leef);
    }

    /** 구분자는 byte 단위 분할에 쓰이므로 1바이트여야 한다. */
    private static byte singleByte(String text, String where) {
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (bytes.length != 1) {
            throw new IllegalStateException(where + ": 구분자는 1바이트여야 한다. byte 단위로 가르기 때문이다. 값='" + text + "'");
        }
        return bytes[0];
    }

    private static String headerColumnOf(String source, String where) {
        String prefix = "header:";
        if (!source.startsWith(prefix)) {
            throw new IllegalStateException(where + ": *_source는 'header:<칸 이름>' 꼴이어야 한다. 값='" + source + "'");
        }
        return source.substring(prefix.length());
    }
}
