package dev.clipsplatform.platform.authz.generator;

// 생성기가 빌드를 멈춰야 하는 계약 모양을 멈추는지, 대상이 아닌 경로를 빼는지.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.platform.authz.AccessClass;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AccessTableGeneratorTest {

    private static Map<String, Object> operation(Map<String, Object> fields) {
        return fields;
    }

    @Test
    void skipsInternalAndUnclassifiedOperations() {
        Map<String, Object> document = Map.of("paths", Map.of(
                "/internal/metrics", Map.of("get", operation(Map.of("x-permission", "ops:metrics:read"))),
                "/api/v1/things", Map.of(
                        "get", operation(Map.of("x-permission", "x:thing:read")),
                        "post", operation(Map.of("summary", "분류 없음")))));
        List<AccessTableGenerator.Row> rows = AccessTableGenerator.rowsOf("x.yaml", document);
        assertEquals(1, rows.size());
        assertEquals("GET", rows.get(0).method());
        assertEquals(AccessClass.VIEW, rows.get(0).accessClass());
    }

    @Test
    void publicMustComeWithOpenSecurity() {
        Map<String, Object> publicWithoutOpenSecurity = Map.of("paths", Map.of("/api/v1/x", Map.of("post",
                operation(Map.of("x-access-class", "public")))));
        assertThrows(IllegalStateException.class,
                () -> AccessTableGenerator.rowsOf("x.yaml", publicWithoutOpenSecurity));
        Map<String, Object> openSecurityButNotPublic = Map.of("paths", Map.of("/api/v1/x", Map.of("get",
                operation(Map.of("x-permission", "x:thing:read", "security", List.of())))));
        assertThrows(IllegalStateException.class,
                () -> AccessTableGenerator.rowsOf("x.yaml", openSecurityButNotPublic));
    }

    @Test
    void malformedPermissionStopsTheBuild() {
        Map<String, Object> document = Map.of("paths", Map.of("/api/v1/x", Map.of("get",
                operation(Map.of("x-permission", "Logs:Event")))));
        assertThrows(IllegalStateException.class, () -> AccessTableGenerator.rowsOf("x.yaml", document));
    }

    @Test
    void conflictingClassesAcrossContractsStopTheBuild(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("a.yaml"), "paths:\n  /api/v1/x:\n    get:\n      x-permission: 'x:thing:read'\n",
                StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("b.yaml"), "paths:\n  /api/v1/x:\n    get:\n      x-permission: 'x:thing:export'\n",
                StandardCharsets.UTF_8);
        assertThrows(IllegalStateException.class, () -> AccessTableGenerator.generate(dir));
        // 대상이 아닌 계약은 읽지 않는다.
        Files.delete(dir.resolve("b.yaml"));
        Files.writeString(dir.resolve("loadgen.yaml"),
                "paths:\n  /api/v1/x:\n    get:\n      x-permission: 'x:thing:export'\n", StandardCharsets.UTF_8);
        List<AccessTableGenerator.Row> rows = AccessTableGenerator.generate(dir);
        assertEquals(1, rows.size());
        assertTrue(AccessTableGenerator.render(rows).contains("GET\t/api/v1/x\tx:thing:read\tview\ta.yaml"));
    }
}
