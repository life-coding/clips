package dev.clipsplatform.data.ingestconfig.mapping;

// 제안·미리보기용 형식 감지와 필드 분리. J5 목 서버(web/mock-server/src/onboarding/parse.ts)와 같은 규칙·같은 필드 이름이다
// (CSV col_N, CEF 헤더 cef.*, LEEF 헤더 leef.*, JSON 점 경로) — 화면이 이미 이 이름을 안다.
//
// 데이터 경로가 아니다(관리자가 고른 샘플 수십 건). 그래도 원본은 적대적 입력이라 칸 수·길이·깊이에 상한을 둔다
// (docs/coding-rules.md §3.1). 실제 저장은 ingest가 byte 단위로 가른다 — 미리보기와 다를 수 있는 점은 H11.md 남은 문제다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 형식 감지·분리. 상태가 없다. */
public final class SampleParser {

    /** 필드 수 상한(spec MappingDocument.fields.maxItems). */
    static final int MAX_FIELDS = 512;
    /** JSON 중첩 상한. */
    private static final int MAX_JSON_DEPTH = 8;
    /** 키 길이 상한(목과 같다). */
    private static final int MAX_KEY = 64;

    private SampleParser() {
    }

    /**
     * 감지 결과.
     *
     * @param format 형식
     * @param confidence 확신도
     */
    public record Detection(String format, double confidence) {
    }

    /** syslog 머리({@code <PRI>} + 시각 + 호스트) 뒤의 본문. 없으면 원본 그대로. */
    static String syslogBody(String raw) {
        if (!raw.startsWith("<")) {
            return raw;
        }
        int close = raw.indexOf('>');
        if (close < 0 || close > 5) {
            return raw;
        }
        for (String marker : List.of("CEF:", "LEEF:", "{")) {
            int at = raw.indexOf(marker, close);
            if (at >= 0) {
                return raw.substring(at);
            }
        }
        // kv: <PRI>Mmm dd hh:mm:ss host 다음부터 — 공백으로 가른 앞 네 덩어리를 건너뛴다.
        List<String> parts = new ArrayList<>();
        for (String part : raw.substring(close + 1).split(" ", -1)) {
            if (!part.isEmpty()) {
                parts.add(part);
            }
        }
        return parts.size() <= 4 ? "" : String.join(" ", parts.subList(4, parts.size()));
    }

    /** 형식을 감지한다. */
    public static Detection detect(String raw) {
        String body = syslogBody(clip(raw)).stripLeading();
        if (body.startsWith("CEF:")) {
            return new Detection("cef", 0.98);
        }
        if (body.startsWith("LEEF:")) {
            return new Detection("leef", 0.98);
        }
        if (body.startsWith("{") && json(body).isPresent()) {
            return new Detection("json", 0.95);
        }
        if (kv(body, " ", "=").size() >= 3) {
            return new Detection("kv", 0.8);
        }
        if (csv(body, ',').size() >= 3) {
            return new Detection("csv", 0.6);
        }
        return new Detection("unknown", 0.2);
    }

    /**
     * 형식대로 가른다.
     *
     * @return 원본 필드 이름 → 값(나온 순서). 가를 수 없으면 빈 값(미리보기의 failed)
     */
    public static Optional<Map<String, String>> parse(String raw, String format, MappingDocument.FormatOptions options) {
        String body = syslogBody(clip(raw)).stripLeading();
        switch (format) {
            case "cef":
                return body.startsWith("CEF:") ? cef(body) : Optional.empty();
            case "leef":
                return body.startsWith("LEEF:") ? leef(body) : Optional.empty();
            case "json":
                return json(body);
            case "kv": {
                Map<String, String> fields = kv(body, options.kvPairSeparator().orElse(" "),
                        options.kvValueSeparator().orElse("="));
                return fields.isEmpty() ? Optional.empty() : Optional.of(fields);
            }
            case "csv": {
                List<String> columns = csv(body, options.csvDelimiter().map(d -> d.charAt(0)).orElse(','));
                if (columns.size() < 2) {
                    return Optional.empty();
                }
                Map<String, String> out = new LinkedHashMap<>();
                for (int i = 0; i < Math.min(columns.size(), MAX_FIELDS); i++) {
                    out.put("col_" + (i + 1), columns.get(i));
                }
                return Optional.of(out);
            }
            default: {
                Map<String, String> out = new LinkedHashMap<>();
                out.put("raw", body);
                return Optional.of(out);
            }
        }
    }

    /** CEF 머리 7칸({@code \|}·{@code \\} 이스케이프) + 확장 key=value(값에 공백이 들어갈 수 있다). */
    private static Optional<Map<String, String>> cef(String body) {
        List<String> headers = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int at = 4;
        for (; at < body.length() && headers.size() < SourceColumns.CEF_HEADER.size(); at++) {
            char c = body.charAt(at);
            if (c == '\\' && at + 1 < body.length()) {
                current.append(body.charAt(++at));
            } else if (c == '|') {
                headers.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        if (headers.size() < SourceColumns.CEF_HEADER.size()) {
            return Optional.empty();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (int i = 0; i < headers.size(); i++) {
            out.put(SourceColumns.CEF_HEADER.get(i), headers.get(i));
        }
        cefExtension(body.substring(at), out);
        return Optional.of(out);
    }

    /** 확장: 값은 "다음 key=가 시작하는 곳"까지. {@code \=}은 키가 아니다. 정규식 없이 한 번 훑는다. */
    private static void cefExtension(String text, Map<String, String> out) {
        List<int[]> marks = new ArrayList<>();
        int i = 0;
        while (i < text.length() && marks.size() < MAX_FIELDS) {
            if (i > 0 && !Character.isWhitespace(text.charAt(i - 1))) {
                i++;
                continue;
            }
            int j = i;
            while (j < text.length() && j - i <= MAX_KEY && keyChar(text.charAt(j))) {
                j++;
            }
            if (j > i && j - i <= MAX_KEY && j < text.length() && text.charAt(j) == '=') {
                marks.add(new int[] {i, j, j + 1});
                i = j + 1;
            } else {
                i++;
            }
        }
        for (int m = 0; m < marks.size() && out.size() < MAX_FIELDS; m++) {
            int end = m + 1 < marks.size() ? marks.get(m + 1)[0] : text.length();
            String value = text.substring(marks.get(m)[2], end).strip().replace("\\=", "=").replace("\\\\", "\\");
            out.put(text.substring(marks.get(m)[0], marks.get(m)[1]), value);
        }
    }

    private static boolean keyChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '.';
    }

    /** LEEF: {@code LEEF:ver|vendor|product|version|eventID|(구분자|)} + 속성(1.0은 탭, 2.0은 머리의 구분자). */
    private static Optional<Map<String, String>> leef(String body) {
        String[] parts = body.split("\\|", -1);
        if (parts.length < 6) {
            return Optional.empty();
        }
        Map<String, String> out = new LinkedHashMap<>();
        out.put("leef.format_version", parts[0].substring("LEEF:".length()));
        out.put("leef.vendor", parts[1]);
        out.put("leef.product", parts[2]);
        out.put("leef.version", parts[3]);
        out.put("leef.event_id", parts[4]);
        String rest = String.join("|", java.util.Arrays.copyOfRange(parts, 5, parts.length));
        String separator = "\t";
        if (out.get("leef.format_version").startsWith("2") && parts.length >= 7 && !parts[5].isEmpty()
                && parts[5].length() <= 4) {
            out.put("leef.delimiter", parts[5]);
            separator = delimiter(parts[5]);
            rest = String.join("|", java.util.Arrays.copyOfRange(parts, 6, parts.length));
        }
        kv(rest, separator, "=").forEach((k, v) -> {
            if (out.size() < MAX_FIELDS) {
                out.put(k, v);
            }
        });
        return Optional.of(out);
    }

    /** LEEF 2.0 구분자 표기: 글자 하나, 또는 {@code x09}·{@code 0x09}. */
    private static String delimiter(String spec) {
        String hex = spec.startsWith("0x") ? spec.substring(2) : spec.startsWith("x") ? spec.substring(1) : "";
        if (!hex.isEmpty()) {
            try {
                return String.valueOf((char) Integer.parseInt(hex, 16));
            } catch (NumberFormatException e) {
                return "\t";
            }
        }
        return spec.substring(0, 1);
    }

    static Optional<Map<String, String>> json(String body) {
        try {
            if (!(Json.parse(body) instanceof JsonObject root)) {
                return Optional.empty();
            }
            Map<String, String> out = new LinkedHashMap<>();
            flatten(root, "", 0, out);
            return Optional.of(out);
        } catch (JsonParseException e) {
            // 깨진 JSON은 일상이다. 이 건만 "나눌 수 없음"이다.
            return Optional.empty();
        }
    }

    private static void flatten(JsonObject node, String prefix, int depth, Map<String, String> out) {
        for (Map.Entry<String, Json> entry : node.members().entrySet()) {
            if (out.size() >= MAX_FIELDS) {
                return;
            }
            String name = prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey();
            Json value = entry.getValue();
            if (value instanceof JsonObject child && depth + 1 < MAX_JSON_DEPTH) {
                flatten(child, name, depth + 1, out);
            } else if (value instanceof JsonNull) {
                out.put(name, "");
            } else if (value instanceof JsonString s) {
                out.put(name, s.value());
            } else {
                out.put(name, value.toJson());
            }
        }
    }

    /** key=value 나열. 값은 {@code "..."}로 감쌀 수 있다(목 parseKv와 같다). */
    static Map<String, String> kv(String body, String pairSeparator, String valueSeparator) {
        Map<String, String> out = new LinkedHashMap<>();
        int at = 0;
        while (at < body.length() && out.size() < MAX_FIELDS) {
            while (body.startsWith(pairSeparator, at)) {
                at += pairSeparator.length();
            }
            int eq = body.indexOf(valueSeparator, at);
            if (eq < 0) {
                break;
            }
            String key = body.substring(at, eq);
            if (key.isEmpty() || key.length() > MAX_KEY || key.contains(pairSeparator) || key.contains("\"")) {
                int next = body.indexOf(pairSeparator, at);
                if (next < 0) {
                    break;
                }
                at = next + pairSeparator.length();
                continue;
            }
            int valueStart = eq + valueSeparator.length();
            String value;
            if (valueStart < body.length() && body.charAt(valueStart) == '"') {
                int close = body.indexOf('"', valueStart + 1);
                int end = close < 0 ? body.length() : close;
                value = body.substring(valueStart + 1, end);
                at = end + 1;
            } else {
                int next = body.indexOf(pairSeparator, valueStart);
                int end = next < 0 ? body.length() : next;
                value = body.substring(valueStart, end);
                at = end;
            }
            out.put(key, value);
        }
        return out;
    }

    /** 큰따옴표를 지키는 CSV 한 줄 분할(RFC 4180, 안의 {@code ""}는 {@code "}). */
    static List<String> csv(String line, char delimiter) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int at = 0; at < line.length() && out.size() < MAX_FIELDS; at++) {
            char c = line.charAt(at);
            if (quoted) {
                if (c == '"' && at + 1 < line.length() && line.charAt(at + 1) == '"') {
                    current.append('"');
                    at++;
                } else if (c == '"') {
                    quoted = false;
                } else {
                    current.append(c);
                }
            } else if (c == '"' && current.isEmpty()) {
                quoted = true;
            } else if (c == delimiter) {
                out.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        out.add(current.toString());
        return out;
    }

    private static String clip(String raw) {
        return raw.length() <= LogSamples.MAX_RAW_CHARS ? raw : raw.substring(0, LogSamples.MAX_RAW_CHARS);
    }
}
