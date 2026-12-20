package dev.clipsplatform.schema;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 파서 정의를 그대로 해석하는 **기준 구현**. 테스트 전용이다.
 *
 * <p>왜 테스트에만 두는가: 파서 **실행** 코드는 D·E 흐름의 몫이고 A1의 범위 밖이다
 * (A1 '범위 밖'). 하지만 골든 테스트가 없으면 파서 정의가 맞는지 확인할 방법이 없다.
 * 그래서 성능을 포기한 읽기 쉬운 구현을 테스트 자리에 두고, 정의와 기대값을 고정한다.
 * D·E는 이 기대값을 그대로 통과해야 한다.
 *
 * <p>입력은 **적대적**이라고 가정한다(docs/coding-rules.md §3.1). 어떤 바이트가 와도
 * 예외를 던지지 않고 {@link Outcome}으로 거절 이유를 돌려준다. 슬라이스 접근 전에 길이를
 * 먼저 확인하고, 상한은 파서 정의에서 읽는다.
 */
final class ReferenceParser {

    /** C0 제어문자 제거 기준. parse-rules.json의 control_char_policy = strip. */
    private static boolean isControlByte(byte b) {
        return (b >= 0x00 && b <= 0x08) || b == 0x0B || b == 0x0C || (b >= 0x0E && b <= 0x1F);
    }

    private final Registry registry;

    ReferenceParser(Registry registry) {
        this.registry = registry;
    }

    /**
     * 한 줄을 파싱한다.
     *
     * @param line   장비에서 온 바이트 한 줄. 줄바꿈은 호출자가 이미 떼어 냈다고 본다
     * @param parser 쓸 파서 정의
     * @return 거절했으면 {@link Outcome#rejected}, 성공했으면 칸 값과 모듈이 담긴 결과.
     *         어떤 입력에도 예외를 던지지 않는다
     */
    Outcome parse(byte[] line, ParserDef parser) {
        if (line.length > parser.limits().maxLineBytes()) {
            return Outcome.rejected("line_too_long");
        }
        if (isBlank(line)) {
            return Outcome.rejected("empty_line");
        }

        int bodyFrom = 0;
        // 기준 구현은 schema/parsers/의 정의가 쓰는 형식(5424 봉투, delimited·leef 본문)만 안다. 나머지 형식의
        // 의미는 schema/golden/formats의 형식 골든이 정하고 ingest Go·Java가 같은 기대값으로 대조한다(작업 A10).
        if (parser.framing() != ParserDef.Framing.NONE && parser.framing() != ParserDef.Framing.SYSLOG_RFC5424) {
            throw new UnsupportedOperationException("기준 구현이 모르는 봉투: " + parser.framing());
        }
        if (parser.framing() == ParserDef.Framing.SYSLOG_RFC5424) {
            int msgStart = stripSyslogHeader(line);
            if (msgStart < 0) {
                if (parser.framingRequired()) {
                    return Outcome.rejected("framing_invalid");
                }
                // 헤더가 없어도 되는 정의다. 줄 전체를 본문으로 본다.
                msgStart = 0;
            }
            bodyFrom = msgStart;
        }

        return switch (parser.bodyKind()) {
            case DELIMITED -> parseDelimited(line, bodyFrom, parser);
            case LEEF -> parseLeef(line, bodyFrom, parser);
            default -> throw new UnsupportedOperationException("기준 구현이 모르는 본문: " + parser.bodyKind());
        };
    }

    private static boolean isBlank(byte[] line) {
        for (byte b : line) {
            if (b != ' ' && b != '\t' && b != '\r' && b != '\n') {
                return false;
            }
        }
        return true;
    }

    /**
     * RFC 5424 헤더를 벗긴 MSG의 시작 위치를 찾는다.
     *
     * <p>{@code <PRI>VERSION SP TIMESTAMP SP HOSTNAME SP APP-NAME SP PROCID SP MSGID SP SD SP MSG}.
     * SD는 {@code -} 또는 {@code [...]}다. 전부 공백 기준 전진이라 정규식이 필요 없다.
     *
     * @return MSG 시작 위치. 헤더 모양이 아니면 -1
     */
    private static int stripSyslogHeader(byte[] line) {
        if (line.length == 0 || line[0] != '<') {
            return -1;
        }
        int cursor = 1;
        while (cursor < line.length && line[cursor] != '>') {
            cursor++;
        }
        if (cursor >= line.length) {
            return -1;
        }
        cursor++; // '>' 다음

        // VERSION, TIMESTAMP, HOSTNAME, APP-NAME, PROCID, MSGID: 공백으로 가른 6개
        for (int headerField = 0; headerField < 6; headerField++) {
            cursor = skipToken(line, cursor);
            if (cursor < 0) {
                return -1;
            }
        }
        if (cursor >= line.length) {
            return -1;
        }
        if (line[cursor] == '-') {
            cursor = skipToken(line, cursor);
            return cursor < 0 ? -1 : cursor;
        }
        if (line[cursor] != '[') {
            return -1;
        }
        // STRUCTURED-DATA: 중첩이 없는 [..] 묶음이 이어진다.
        while (cursor < line.length && line[cursor] == '[') {
            while (cursor < line.length && line[cursor] != ']') {
                // RFC 5424는 ']'를 값 안에서 \] 로 쓴다. 이스케이프된 것은 건너뛴다.
                if (line[cursor] == '\\' && cursor + 1 < line.length) {
                    cursor++;
                }
                cursor++;
            }
            if (cursor >= line.length) {
                return -1;
            }
            cursor++; // ']'
        }
        if (cursor >= line.length || line[cursor] != ' ') {
            return -1;
        }
        return cursor + 1;
    }

    /** 공백 하나까지 토막을 건너뛴다. 끝까지 공백이 없으면 -1. */
    private static int skipToken(byte[] line, int from) {
        int cursor = from;
        while (cursor < line.length && line[cursor] != ' ') {
            cursor++;
        }
        return cursor >= line.length ? -1 : cursor + 1;
    }

    private Outcome parseDelimited(byte[] line, int bodyFrom, ParserDef parser) {
        List<String> columns = new ArrayList<>();
        int start = bodyFrom;
        int sanitized = 0;
        for (int cursor = bodyFrom; cursor <= line.length; cursor++) {
            boolean end = cursor == line.length;
            if (!end && line[cursor] != parser.delimiter()) {
                continue;
            }
            int length = cursor - start;
            if (length > parser.limits().maxFieldBytes()) {
                return Outcome.rejected("field_too_long");
            }
            if (columns.size() >= parser.limits().maxFields()) {
                return Outcome.rejected("too_many_fields");
            }
            Sanitized value = sanitize(line, start, length);
            sanitized += value.removed();
            columns.add(value.text());
            start = cursor + 1;
        }
        if (columns.size() < parser.minFields()) {
            return Outcome.rejected("too_few_fields");
        }

        // const:<logId>(A23 — 로그가 하나뿐인 정의)면 줄에서 읽지 않는다.
        String moduleIdValue = parser.moduleSource().kind() == ParserDef.ModuleSource.Kind.CONST
                ? parser.moduleSource().name()
                : columns.get(parser.moduleIdColumn());
        Optional<Registry.ResolvedModule> module = moduleByLogId(parser, moduleIdValue);
        if (module.isEmpty()) {
            return Outcome.rejected("unknown_module");
        }
        Registry.ResolvedModule resolved = module.get();

        Map<String, String> byColumn = new LinkedHashMap<>();
        int declared = resolved.columns().size();
        // 선언된 칸보다 적으면 부분 매핑이다. 많으면 초과분에 field_id가 없어 raw에만 남으므로
        // 역시 부분 매핑이다 — 단 끝 구분자 때문에 생긴 빈 칸은 값이 없으니 세지 않는다
        // (parsers/parse-rules.json의 field_count_rules).
        int extraWithValue = 0;
        for (int i = declared; i < columns.size(); i++) {
            if (!columns.get(i).isEmpty()) {
                extraWithValue++;
            }
        }
        boolean partial = columns.size() < declared || extraWithValue > 0 || sanitized > 0;
        int usable = Math.min(columns.size(), declared);
        for (int i = 0; i < usable; i++) {
            String value = columns.get(i);
            if (!value.isEmpty()) {
                byColumn.put(resolved.columns().get(i).source().uniqueName(), value);
            }
        }
        return Outcome.parsed(resolved, byColumn, partial, columns.size(), sanitized);
    }

    private Outcome parseLeef(byte[] line, int bodyFrom, ParserDef parser) {
        ParserDef.Header leef = parser.header();
        List<String> header = new ArrayList<>();
        int cursor = bodyFrom;
        int start = cursor;
        int sanitized = 0;
        while (cursor < line.length && header.size() < leef.columns().size()) {
            if (line[cursor] == leef.delimiter()) {
                Sanitized value = sanitize(line, start, cursor - start);
                sanitized += value.removed();
                header.add(value.text());
                start = cursor + 1;
            }
            cursor++;
        }
        if (header.size() < parser.minFields()) {
            return Outcome.rejected("too_few_fields");
        }
        if (!header.get(0).startsWith("LEEF:")) {
            return Outcome.rejected("framing_invalid");
        }

        int moduleColumn = leef.columns().indexOf(parser.moduleSource().name());
        if (moduleColumn >= header.size()) {
            return Outcome.rejected("too_few_fields");
        }
        Optional<Registry.ResolvedModule> module = moduleByLogId(parser, header.get(moduleColumn));
        if (module.isEmpty()) {
            return Outcome.rejected("unknown_module");
        }
        Registry.ResolvedModule resolved = module.get();

        // 헤더 6번째 칸(delimiter)이 있으면 그 값이 속성 구분자다. 없으면 정의의 기본값을 쓴다.
        byte pairDelimiter = parser.pairDelimiter();
        if (header.size() == leef.columns().size()) {
            String declared = header.get(leef.columns().size() - 1);
            byte[] declaredBytes = declared.getBytes(StandardCharsets.UTF_8);
            if (declaredBytes.length == 1) {
                pairDelimiter = declaredBytes[0];
            } else if (declared.matches("(?i)(0x|x)[0-9a-f]{2}")) {
                // LEEF 2.0: 구분자를 16진(x09·0x09)으로도 적는다. 기준 구현은 테스트 코드라 정규식으로 짧게 쓴다.
                pairDelimiter = (byte) Integer.parseInt(declared.substring(declared.length() - 2), 16);
            }
        }

        Map<String, String> byColumn = new LinkedHashMap<>();
        for (int i = 0; i < header.size() && i < leef.columns().size(); i++) {
            String name = leef.columns().get(i);
            if (!header.get(i).isEmpty() && resolved.column(name).isPresent()) {
                byColumn.put(name, header.get(i));
            }
        }

        boolean partial = false;
        int pairs = 0;
        start = cursor;
        for (int i = cursor; i <= line.length; i++) {
            boolean end = i == line.length;
            if (!end && line[i] != pairDelimiter) {
                continue;
            }
            int length = i - start;
            if (length > parser.limits().maxFieldBytes()) {
                return Outcome.rejected("field_too_long");
            }
            if (++pairs > parser.limits().maxFields()) {
                return Outcome.rejected("too_many_fields");
            }
            if (length > 0) {
                Sanitized pair = sanitize(line, start, length);
                sanitized += pair.removed();
                int equals = pair.text().indexOf('=');
                if (equals <= 0) {
                    // key=value 모양이 아닌 토막. 버리지 않고 부분 파싱으로 표시한다.
                    partial = true;
                } else {
                    String key = pair.text().substring(0, equals);
                    String value = pair.text().substring(equals + 1);
                    if (resolved.column(key).isEmpty()) {
                        // 사전에 없는 키는 raw에만 남는다(parse-rules.json: flag_partial_raw_only).
                        partial = true;
                    } else if (!value.isEmpty()) {
                        byColumn.put(key, value);
                    }
                }
            }
            start = i + 1;
        }
        return Outcome.parsed(resolved, byColumn, partial || sanitized > 0, pairs, sanitized);
    }

    /** 모듈 칸의 원문 토막으로 모듈을 찾는다. 토막은 원천 logId 문자열이다. */
    private Optional<Registry.ResolvedModule> moduleByLogId(ParserDef parser, String logIdToken) {
        return registry.resolvedModules().stream()
                .filter(m -> m.parser().id().equals(parser.id()))
                .filter(m -> m.sourceModule().logId().equals(logIdToken))
                .findFirst();
    }

    /** 제어문자를 뺀 문자열과 뺀 개수. */
    private record Sanitized(String text, int removed) {
    }

    private static Sanitized sanitize(byte[] line, int from, int length) {
        if (from < 0 || length < 0 || from + length > line.length) {
            // 호출 전에 길이를 확인하므로 여기 오면 구현 실수다.
            throw new IllegalStateException("칸 범위가 줄 밖이다: from=" + from + ", length=" + length
                    + ", line=" + line.length);
        }
        byte[] buffer = new byte[length];
        int written = 0;
        int removed = 0;
        for (int i = 0; i < length; i++) {
            byte b = line[from + i];
            if (isControlByte(b)) {
                removed++;
                continue;
            }
            buffer[written++] = b;
        }
        return new Sanitized(new String(buffer, 0, written, StandardCharsets.UTF_8), removed);
    }

    /**
     * 파싱 결과.
     *
     * @param rejectReason 거절했으면 parse-rules.json의 이유 이름, 아니면 빈 문자열
     * @param columns      칸 이름 → 값. 빈 칸은 담지 않는다(spec/journal/README.md §2)
     * @param partial      일부만 매핑했는가. FLAG_PARSE_PARTIAL에 대응한다
     * @param fieldCount   실제로 읽은 칸(또는 key=value 쌍) 수
     * @param sanitized    제거한 제어문자 수
     */
    record Outcome(
            String rejectReason,
            Registry.ResolvedModule module,
            Map<String, String> columns,
            boolean partial,
            int fieldCount,
            int sanitized) {

        static Outcome rejected(String reason) {
            return new Outcome(reason, null, Map.of(), false, 0, 0);
        }

        static Outcome parsed(Registry.ResolvedModule module,
                              Map<String, String> columns,
                              boolean partial,
                              int fieldCount,
                              int sanitized) {
            return new Outcome("", module, Map.copyOf(columns), partial, fieldCount, sanitized);
        }

        boolean isRejected() {
            return !rejectReason.isEmpty();
        }
    }
}
