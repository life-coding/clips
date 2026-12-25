package dev.clipsplatform.app.visibility.ops;

// 붙여넣은 샘플 제안·미리보기 응답이 계약(log-onboarding.yaml PastedSuggestion·PreviewResponse)을 지키는지 (작업 J44).
// 엔드포인트 전체 흐름은 OpsLogTypeApiIT(공유 PostgreSQL)가 본다. 여기서는 DB 없이 같은 조립 경로(PastedSamples →
// MappingSuggester → MappingPreview)의 모양과, IT가 기대하는 kv 샘플의 결과(class 4001, 두 줄 성공)를 미리 고정한다.
// 값은 문서용 예약 주소(RFC 5737)와 가짜 장비 이름이다.

import static dev.clipsplatform.app.visibility.ops.OpsFixture.assertConforms;
import static dev.clipsplatform.app.visibility.ops.OpsFixture.json;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.clipsplatform.data.ingestconfig.mapping.LogSamples;
import dev.clipsplatform.data.ingestconfig.mapping.MappingContent;
import dev.clipsplatform.data.ingestconfig.mapping.MappingDocument;
import dev.clipsplatform.data.ingestconfig.mapping.MappingPreview;
import dev.clipsplatform.data.ingestconfig.mapping.MappingSuggester;
import dev.clipsplatform.data.ingestconfig.mapping.PastedSamples;
import dev.clipsplatform.data.ingestconfig.mapping.SuggestEngine;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PastedSuggestionContractTest {

    private static final String DOC = OpenApiSchema.LOG_ONBOARDING;
    private static final Instant NOW = Instant.parse("2026-12-25T00:00:00Z");
    private static final OpenApiSchema SPEC = new OpenApiSchema();

    private static MappingContent content;
    private static MappingSuggester suggester;

    @BeforeAll
    static void load() {
        content = MappingContent.load();
        suggester = new MappingSuggester(content, SuggestEngine.load());
    }

    private static JsonObject response(String text) {
        PastedSamples.Split split = PastedSamples.split(text.getBytes(StandardCharsets.UTF_8), "udp", 514, NOW,
                Optional.empty(), PastedSamples.HeaderMode.AUTO);
        return JsonObject.builder().put("split", split.json()).put("samples", LogSamples.toJson(split.samples()))
                .put("suggestion", suggester.suggestPasted(split, Optional.of("방화벽 트래픽"), Optional.empty())).build();
    }

    @Test
    void everyFormatConformsToPastedSuggestion() {
        for (String text : List.of(
                "time,src_ip,dst_ip,dst_port,action\n1733650061,192.0.2.10,198.51.100.20,443,allow\n1733650062,192.0.2.11,198.51.100.21,80,deny\n",
                "<134>Dec 25 10:00:00 gw1 app: src=192.0.2.10 dst=198.51.100.20 dpt=443 act=allow\n",
                "CEF:0|Example|Gateway|1.0|100|blocked|5|src=192.0.2.10 dst=198.51.100.20 dpt=443 act=deny\n",
                "LEEF:2.0|Example|Gateway|1.0|100|^|src=192.0.2.10^dst=198.51.100.20^dstPort=443\n",
                "{\"src_ip\":\"192.0.2.10\",\"dst\":{\"port\":443}}\n",
                "\u0000\u0001 garbage\n")) {
            assertConforms(SPEC, DOC, "PastedSuggestion", response(text));
        }
    }

    @Test
    void itKvSamplesSuggestTrafficAndPreviewBothRows() throws Exception {
        // OpsLogTypeApiIT의 SAMPLES와 같은 줄. 거기서 기대하는 값을 DB 없이 먼저 본다.
        String text = """
                <134>Dec  7 10:00:00 gw1 app: time=1733650061 src=192.0.2.10 dst=198.51.100.20 dpt=443 act=allow proto=tcp sent=10 rcvd=20
                <134>Dec  7 10:00:01 gw1 app: time=1733650062 src=192.0.2.11 dst=198.51.100.21 dpt=80 act=deny proto=udp sent=1 rcvd=0
                """;
        PastedSamples.Split split = PastedSamples.split(text.getBytes(StandardCharsets.UTF_8), "udp", 514, NOW,
                Optional.empty(), PastedSamples.HeaderMode.AUTO);
        JsonObject suggestion = suggester.suggest(Optional.empty(), split.samples(), Optional.empty());
        assertConforms(SPEC, DOC, "MappingSuggestion", suggestion);
        assertEquals("4001", json(suggestion, "/mapping/event_class/class_uid"), suggestion.toJson());
        String mapping = OpsFixture.at(suggestion, "/mapping").toJson()
                .replace("\"vendor_name\":\"확인 필요\"", "\"vendor_name\":\"Example\"")
                .replace("\"product_name\":\"확인 필요\"", "\"product_name\":\"Gateway\"");
        MappingDocument document = MappingDocument.read(Json.parse(mapping), "/mapping");
        JsonObject preview = new MappingPreview(content).run(document, split.samples(), NOW);
        assertConforms(SPEC, DOC, "PreviewResponse", preview);
        assertEquals("2", json(preview, "/summary/ok"), preview.toJson());
        assertEquals("\"192.0.2.10\"", json(preview, "/rows/0/output/src_ip"));
        assertEquals("\"allow\"", json(preview, "/rows/0/output/action"));
    }
}
