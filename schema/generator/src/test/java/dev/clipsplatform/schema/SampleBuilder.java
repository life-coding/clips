package dev.clipsplatform.schema;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 골든 테스트 입력을 **원천의 example 값에서** 만든다 (AGENTS.md §6, docs/coding-rules.md §3.5:
 * 실제 고객 로그를 쓰지 않는다).
 *
 * <p>입력 파일(golden/&lt;모듈&gt;/input.txt)은 커밋하지만, 테스트는 매번 여기서 다시 만들어
 * 커밋된 파일과 비교한다. 원천의 example이 바뀌면 골든이 낡았다는 사실이 바로 드러난다.
 */
final class SampleBuilder {

    /**
     * NGFW(XTG) 샘플에 붙이는 RFC 5424 헤더. 원천에 헤더 예시가 없어 테스트가 만든 값이다.
     *
     * <p>기대값은 이 헤더에 의존하지 않는다 — event_time은 본문의 timestamp 칸에서 온다.
     * 모양은 {@code <PRI>VERSION SP TIMESTAMP SP HOSTNAME SP APP-NAME SP PROCID SP MSGID SP SD SP}다.
     */
    static final String SYSLOG_HEADER = "<134>1 2026-12-01T00:00:00.000Z xtg-test clips - - - ";

    private final Registry registry;

    SampleBuilder(Registry registry) {
        this.registry = registry;
    }

    /** 모듈 하나의 샘플 한 줄. 줄바꿈은 붙이지 않는다. */
    String build(String moduleKey) {
        Registry.ResolvedModule module = registry.resolvedModule(moduleKey);
        ParserDef parser = module.parser();
        return switch (parser.bodyKind()) {
            case DELIMITED -> buildDelimited(module, parser);
            case LEEF -> buildLeef(module, parser);
            default -> throw new UnsupportedOperationException("샘플 생성기가 모르는 본문: " + parser.bodyKind()
                    + ". 새 형식의 골든은 schema/golden/formats다");
        };
    }

    private String buildDelimited(Registry.ResolvedModule module, ParserDef parser) {
        String delimiter = new String(new byte[]{parser.delimiter()}, StandardCharsets.UTF_8);
        List<String> values = new ArrayList<>();
        for (Registry.ResolvedColumn column : module.columns()) {
            String example = column.source().example().orElse("");
            if (example.contains(delimiter)) {
                // 따옴표·이스케이프가 없는 포맷이라 값 안에 구분자가 있으면 파싱이 밀린다.
                throw new IllegalStateException("example 값에 구분자가 들어 있다: 모듈 '" + module.moduleKey()
                        + "', 칸 '" + column.source().uniqueName() + "'. 파서 정의에 따옴표 규칙이 없으므로 "
                        + "원천을 고치거나 파서 정의를 늘려야 한다");
            }
            values.add(example);
        }
        return String.join(delimiter, values);
    }

    private String buildLeef(Registry.ResolvedModule module, ParserDef parser) {
        ParserDef.Header leef = parser.header();
        String headerDelimiter = new String(new byte[]{leef.delimiter()}, StandardCharsets.UTF_8);
        String pairDelimiter = new String(new byte[]{parser.pairDelimiter()}, StandardCharsets.UTF_8);
        String kvSeparator = new String(new byte[]{parser.kvSeparator()}, StandardCharsets.UTF_8);

        StringBuilder out = new StringBuilder();
        // 헤더: 선택 칸(delimiter)은 넣지 않는다. LEEF 2.0에서 생략할 수 있고, 생략하면
        // 속성 구분자는 정의의 기본값(Tab)이다.
        for (String headerColumn : leef.columns()) {
            if (leef.columns().indexOf(headerColumn) == leef.columns().size() - 1) {
                out.append(headerDelimiter);
                break;
            }
            out.append(module.column(headerColumn)
                            .flatMap(c -> c.source().example())
                            .orElse(""))
                    .append(headerDelimiter);
        }

        List<String> pairs = new ArrayList<>();
        for (Registry.ResolvedColumn column : module.columns()) {
            if (leef.columns().contains(column.source().uniqueName())) {
                continue;
            }
            String example = column.source().example().orElse("");
            if (example.isEmpty()) {
                continue;
            }
            if (example.contains(pairDelimiter)) {
                throw new IllegalStateException("example 값에 속성 구분자가 들어 있다: 칸 '"
                        + column.source().uniqueName() + "'");
            }
            pairs.add(column.source().uniqueName() + kvSeparator + example);
        }
        out.append(String.join(pairDelimiter, pairs));
        return out.toString();
    }

    /** 파서 정의가 syslog 헤더를 요구하면 테스트 헤더를 붙인다. */
    String buildLine(String moduleKey) {
        Registry.ResolvedModule module = registry.resolvedModule(moduleKey);
        String body = build(moduleKey);
        return module.parser().framingRequired() ? SYSLOG_HEADER + body : body;
    }
}
