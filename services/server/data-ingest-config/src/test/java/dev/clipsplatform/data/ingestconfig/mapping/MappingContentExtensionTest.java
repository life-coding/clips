package dev.clipsplatform.data.ingestconfig.mapping;

// 등록 카탈로그에 자체 확장 class(장비 지표 5999)가 들어 있는지 (작업 J44, lead 결정 2026-12-25 — 장비 지표 로그도 등록한다).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class MappingContentExtensionTest {

    @Test
    void deviceMetricsClassIsSelectableWithMetricsFields() {
        MappingContent content = MappingContent.load();
        MappingContent.OcsfClass metrics = content.ocsfClass(5999).orElseThrow();
        assertEquals("Report", metrics.activities().get(1L));
        assertTrue(metrics.categories().contains("metrics"), metrics.categories().toString());
        assertTrue(metrics.attributes().stream().anyMatch(a -> "cpu_usage".equals(a.flatName())), "metrics 카테고리 필드");
        assertTrue(metrics.attributes().stream().anyMatch(a -> "src_ip".equals(a.flatName())), "공통 필드도 담는다");
        assertTrue(content.catalogJson().toJson().contains("\"class_uid\":5999"));
        assertTrue(content.pathExists(5999, "cpu_usage"), "확장 속성은 경로만 매핑 검사도 통과한다");
    }

    @Test
    void everyExtensionClassFileIsListed() throws IOException {
        Path events = Path.of(System.getProperty("schema.dir")).resolve("ocsf/extension/events");
        try (Stream<Path> files = Files.list(events)) {
            List<String> names = files.map(p -> String.valueOf(p.getFileName())).filter(n -> n.endsWith(".json"))
                    .sorted().toList();
            assertEquals(names, MappingContent.EXTENSION_CLASSES.stream().sorted().toList(),
                    "schema/ocsf/extension/events에 확장 class가 늘면 MappingContent.EXTENSION_CLASSES에도 더한다");
        }
    }
}
