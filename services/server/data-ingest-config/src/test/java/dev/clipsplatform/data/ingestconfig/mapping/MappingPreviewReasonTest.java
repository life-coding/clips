package dev.clipsplatform.data.ingestconfig.mapping;

// 미리보기 줄마다 실패 이유 (작업 J44, spec PreviewRow.errors: failed·not_identified 줄은 이유가 한 건 이상).
// 값은 문서용 예약 주소(RFC 5737)와 가짜 장비 이름이다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class MappingPreviewReasonTest {

    private static final Instant NOW = Instant.parse("2026-12-25T00:00:00Z");

    private static List<LogSamples.Sample> samples(String text, String protocol, long port) {
        return PastedSamples.split(text.getBytes(StandardCharsets.UTF_8), protocol, port, NOW, Optional.empty(),
                PastedSamples.HeaderMode.NONE).samples();
    }

    private static JsonObject row(JsonObject preview, int index) {
        return (JsonObject) ((JsonArray) preview.find("rows").orElseThrow()).get(index);
    }

    @Test
    void notIdentifiedRowSaysWhichConditionFailed() {
        MappingPreview preview = new MappingPreview(MappingContent.load());
        // fixture의 식별 조건은 listener udp:514. tcp:601로 들어온 줄은 맞지 않는다.
        JsonObject result = preview.run(MappingFixtures.read(MappingFixtures.kv()),
                samples("time=1733650061 src=192.0.2.10 spt=1 dst=198.51.100.20\n", "tcp", 601), NOW);
        JsonObject row = row(result, 0);
        assertEquals("\"not_identified\"", row.find("status").orElseThrow().toJson());
        String errors = row.find("errors").orElseThrow().toJson();
        assertTrue(errors.contains("식별 조건 1(listener = udp:514)에 맞지 않는다"), errors);
    }

    @Test
    void failedRowSaysFormatCouldNotSplit() {
        MappingPreview preview = new MappingPreview(MappingContent.load());
        JsonObject result = preview.run(MappingFixtures.read(MappingFixtures.cef()),
                samples("this is not cef at all\n", "udp", 514), NOW);
        JsonObject row = row(result, 0);
        assertEquals("\"failed\"", row.find("status").orElseThrow().toJson());
        assertTrue(row.find("errors").orElseThrow().toJson().contains("형식으로 나눌 수 없다"));
    }

    @Test
    void pastedSamplesGoStraightIntoPreview() {
        // 붙여넣기 → 제안 → 그 제안을 같은 샘플로 미리 본다(화면 흐름과 같다). 식별 조건이 리스너라 모두 식별된다.
        String text = """
                src_ip,dst_ip,dst_port
                192.0.2.10,198.51.100.20,443
                192.0.2.11,198.51.100.21,80
                """;
        MappingContent content = MappingContent.load();
        PastedSamples.Split split = PastedSamples.split(text.getBytes(StandardCharsets.UTF_8), "udp", 514, NOW,
                Optional.empty(), PastedSamples.HeaderMode.AUTO);
        JsonObject suggestion = new MappingSuggester(content, SuggestEngine.load()).suggestPasted(split, Optional.empty(),
                Optional.empty());
        MappingDocument mapping = MappingFixtures.read(suggestion.find("mapping").orElseThrow().toJson());
        JsonObject result = new MappingPreview(content).run(mapping, split.samples(), NOW);
        String summary = result.find("summary").orElseThrow().toJson();
        assertTrue(summary.contains("\"ok\":2"), summary);
    }
}
