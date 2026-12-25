package dev.clipsplatform.data.schema.suggest;

import dev.clipsplatform.data.schema.suggest.content.StandardType;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 제안 엔진의 규칙을 작은 가짜 모듈로 확인한다 (작업 A7 산출물 1). 실제 콘텐츠(schema/model, OCSF 스냅샷)를 쓰고
 * 네트워크는 쓰지 않는다. 화면이 샘플 값만으로(타입 없이) 부르는 경우도 본다.
 */
class MappingSuggesterTest {

    private static final SuggestionKnowledge KNOWLEDGE =
            SuggestionKnowledge.load(Path.of(System.getProperty("clips.schemaDir")));
    private static final MappingSuggester SUGGESTER = new MappingSuggester(KNOWLEDGE);

    private static FieldInput field(int column, String name, StandardType type, String example) {
        return new FieldInput(column, name, "data", "", "", Optional.ofNullable(type), "",
                Optional.ofNullable(example));
    }

    private static FieldSuggestion byName(ModuleSuggestion s, String name) {
        return s.fields().stream().filter(f -> f.name().equals(name)).findFirst().orElseThrow();
    }

    private static ModuleSuggestion trafficModule() {
        List<FieldInput> fields = new ArrayList<>();
        fields.add(field(0, "date", StandardType.STRING, "20251024"));
        fields.add(field(1, "time", StandardType.STRING, "15:30:12"));
        fields.add(field(2, "source_ip_address", StandardType.IP, "10.0.0.1"));
        fields.add(field(3, "destinationPort", StandardType.INT64, "443"));
        fields.add(field(4, "src_ip", StandardType.STRING, "not-an-ip"));
        fields.add(field(5, "start_time", StandardType.STRING, "20251024153012"));
        fields.add(field(6, "zz_mystery", StandardType.STRING, "abc"));
        fields.add(field(7, "nat_type", StandardType.STRING, "SNAT"));
        return SUGGESTER.suggest(new ModuleInput("fake_traffic", "허용 로그(Traffic_Allow)", "NGFW", fields));
    }

    @Test
    void 이름_별칭_정규화로_승격_후보를_낸다() {
        ModuleSuggestion s = trafficModule();
        assertEquals(Optional.of("traffic"), s.category());
        assertEquals(Optional.of(4001), s.classUid());
        assertEquals(Optional.of(6), s.activityId());

        FieldSuggestion srcIp = byName(s, "source_ip_address");
        assertEquals(Disposition.PROMOTE, srcIp.disposition());
        assertEquals(Optional.of("src_ip"), srcIp.target());
        assertEquals(Confidence.HIGH, srcIp.confidence(), "손으로 쓴 별칭과 같다");
        assertEquals("src_endpoint.ip", srcIp.ocsfPath());

        FieldSuggestion dstPort = byName(s, "destinationPort");
        assertEquals(Optional.of("dst_port"), dstPort.target(), "camelCase도 정규화하면 dst_port");
        assertEquals(Confidence.MEDIUM, dstPort.confidence());

        FieldSuggestion natType = byName(s, "nat_type");
        assertEquals(Optional.of("nat_type"), natType.target(), "카테고리(traffic) 필드도 이름이 같으면 승격");
        assertEquals("category", natType.targetLayer());
    }

    @Test
    void 대상_하나에는_칸_하나만_배정한다() {
        ModuleSuggestion s = trafficModule();
        // src_ip는 별칭으로 높음인 source_ip_address가 가진다. 이름이 그대로인 src_ip 칸은 example이 IP가 아니라
        // 타입 어긋남으로 확신도가 낮아져 졌다.
        FieldSuggestion other = byName(s, "src_ip");
        assertFalse(other.disposition() == Disposition.PROMOTE && other.target().equals(Optional.of("src_ip")));
        long srcIpCount = s.fields().stream().filter(f -> f.target().equals(Optional.of("src_ip"))).count();
        assertEquals(1, srcIpCount);
    }

    @Test
    void 날짜와_시각_두_칸을_이벤트_시각으로_묶는다() {
        ModuleSuggestion s = trafficModule();
        for (String name : List.of("date", "time")) {
            FieldSuggestion f = byName(s, name);
            assertEquals(Optional.of("event_time"), f.target());
            assertEquals("time", f.transform());
            assertEquals("yyyymmdd_hhmmss", f.timeFormat());
        }
    }

    @Test
    void 공통_필드가_없으면_스냅샷에_있는_OCSF_경로만_매핑한다() {
        FieldSuggestion start = byName(trafficModule(), "start_time");
        assertEquals(Disposition.PATH_ONLY, start.disposition());
        assertEquals("start_time", start.ocsfPath());
        assertTrue(start.target().isEmpty());
    }

    @Test
    void 뜻을_모르는_칸은_추측하지_않고_unmapped_낮음() {
        FieldSuggestion mystery = byName(trafficModule(), "zz_mystery");
        assertEquals(Disposition.UNMAPPED, mystery.disposition());
        assertEquals(Confidence.LOW, mystery.confidence());
        assertEquals("unmapped.zz_mystery", mystery.ocsfPath());
        assertFalse(mystery.evidence().isEmpty(), "unmapped도 왜 그런지 근거를 남긴다");
    }

    @Test
    void 타입이_어긋나면_확신도를_낮추고_표시한다() {
        Optional<String> mismatch = MappingSuggester.typeMismatch(Optional.of(StandardType.STRING),
                ValueShape.of("not-an-ip"), StandardType.IP);
        assertTrue(mismatch.isPresent());
        assertTrue(MappingSuggester.typeMismatch(Optional.of(StandardType.STRING), ValueShape.of("10.0.0.1"),
                StandardType.IP).isEmpty(), "IP 모양 문자열은 copy가 바꾼다");
        assertTrue(MappingSuggester.typeMismatch(Optional.of(StandardType.INT64), ValueShape.of("443"),
                StandardType.INT32).isEmpty());
        assertTrue(MappingSuggester.typeMismatch(Optional.of(StandardType.DOUBLE), ValueShape.of("1.5"),
                StandardType.INT64).isPresent());
    }

    @Test
    void 화면처럼_타입_없이_샘플_값만_있어도_제안한다() {
        List<FieldInput> fields = List.of(
                field(0, "sip", null, "192.0.2.10"),
                field(1, "dport", null, "53"),
                field(2, "cpu", null, "12.5"));
        ModuleSuggestion s = SUGGESTER.suggest(new ModuleInput("sample_only", "시스템 사용량 로그", "", fields));
        assertEquals(Optional.of("src_ip"), byName(s, "sip").target());
        assertEquals(Optional.of(StandardType.IP), byName(s, "sip").sourceType(), "example 모양으로 타입을 추정한다");
        assertEquals(Optional.of("dst_port"), byName(s, "dport").target());
        assertEquals(Optional.of("metrics"), s.category());
        assertEquals(Optional.of("cpu_usage"), byName(s, "cpu").target());
    }

    @Test
    void 키워드_근거는_example_모양이_맞을_때만_쓴다() {
        FieldInput withIp = new FieldInput(0, "peer", "data", "", "", Optional.of(StandardType.STRING),
                "출발지 IP 주소", Optional.of("10.1.1.1"));
        FieldInput withoutIp = new FieldInput(0, "peer", "data", "", "", Optional.of(StandardType.STRING),
                "출발지 IP 주소", Optional.of("abc"));
        assertEquals(Optional.of("src_ip"),
                byName(SUGGESTER.suggest(new ModuleInput("k1", "로그", "", List.of(withIp))), "peer").target());
        assertTrue(byName(SUGGESTER.suggest(new ModuleInput("k2", "로그", "", List.of(withoutIp))), "peer")
                .target().isEmpty());
    }

    @Test
    void 근거가_없으면_카테고리를_고르지_않는다() {
        ModuleSuggestion s = SUGGESTER.suggest(new ModuleInput("qqq", "알 수 없는 로그", "",
                List.of(field(0, "zz_one", StandardType.STRING, "x"))));
        assertTrue(s.category().isEmpty());
        assertTrue(s.classUid().isEmpty());
        assertEquals(Confidence.LOW, s.categoryConfidence());
    }

    @Test
    void 같은_입력이면_같은_제안이다() {
        assertEquals(trafficModule(), trafficModule());
    }

    @Test
    void CEF_LEEF_표준_짧은_키를_안다() {
        // 등록 화면의 샘플처럼 타입 없이 이름과 값만 준다(J44). 키 이름은 형식 표준(CEF 확장 사전·LEEF 2.0)이다.
        List<FieldInput> fields = new ArrayList<>();
        fields.add(field(0, "src", null, "192.0.2.10"));
        fields.add(field(1, "dst", null, "198.51.100.20"));
        fields.add(field(2, "spt", null, "51000"));
        fields.add(field(3, "dpt", null, "443"));
        fields.add(field(4, "act", null, "allow"));
        fields.add(field(5, "srcBytes", null, "1200"));
        ModuleSuggestion s = SUGGESTER.suggest(new ModuleInput("sample", "방화벽 트래픽", "", fields));
        assertEquals(Optional.of("src_ip"), byName(s, "src").target());
        assertEquals(Confidence.HIGH, byName(s, "src").confidence());
        assertEquals(Optional.of("dst_ip"), byName(s, "dst").target());
        assertEquals(Optional.of("src_port"), byName(s, "spt").target());
        assertEquals(Optional.of("dst_port"), byName(s, "dpt").target());
        assertEquals(Optional.of("action"), byName(s, "act").target());
        assertEquals(Optional.of("tx_bytes"), byName(s, "srcBytes").target(), "camelCase가 풀린 src_bytes");
    }
}
