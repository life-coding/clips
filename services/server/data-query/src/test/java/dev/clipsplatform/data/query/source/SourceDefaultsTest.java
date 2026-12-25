package dev.clipsplatform.data.query.source;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;

/** AN-K3(H39): 상수를 콘텐츠에서 읽어도 값은 지금과 같고, 틀린 콘텐츠는 기동 때 드러난다. */
class SourceDefaultsTest {

    @Test
    void valuesFromContentMatchPreviousConstants() {
        assertEquals("ddos", AttackSource.RECORD_CATEGORY);
        assertEquals(List.of(
                new EntitySource.Kind("threat", "src_ip", EntitySource.Shape.IP, List.of()),
                new EntitySource.Kind("threat", "dst_ip", EntitySource.Shape.IP, List.of()),
                new EntitySource.Kind("threat", "signature", EntitySource.Shape.TEXT, List.of()),
                new EntitySource.Kind("traffic", "src_ip", EntitySource.Shape.IP,
                        List.of("deny", "reset", "rate_limit", "quarantine")),
                new EntitySource.Kind("traffic", "dst_port", EntitySource.Shape.PORT, List.of("allow")),
                new EntitySource.Kind("traffic", "app", EntitySource.Shape.TEXT, List.of())),
                EntitySource.DEFAULT_KINDS);
    }

    @Test
    void contentDecidesKinds() {
        List<EntitySource.Kind> kinds = SourceDefaults.entityKinds(
                "entity.kinds = threat.src_port, ddos.zone\nentity.action.threat.src_port = deny\n", SchemaFieldRegistry.load());
        assertEquals(List.of(new EntitySource.Kind("threat", "src_port", EntitySource.Shape.PORT, List.of("deny")),
                new EntitySource.Kind("ddos", "zone", EntitySource.Shape.TEXT, List.of())), kinds);
        assertEquals("threat", SourceDefaults.attackRecordCategory(
                "{\"sources\":{\"attacks\":{\"record_category\":\"threat\"}}}"));
    }

    @Test
    void brokenContentFailsLoudly() {
        SchemaFieldRegistry fields = SchemaFieldRegistry.load();
        assertThrows(IllegalStateException.class, () -> SourceDefaults.entityKinds("", fields));
        assertThrows(IllegalStateException.class, () -> SourceDefaults.entityKinds("entity.kinds = nodot", fields));
        assertThrows(IllegalStateException.class, () -> SourceDefaults.entityKinds("entity.kinds = threat.no_such", fields));
        assertThrows(IllegalStateException.class, () -> SourceDefaults.attackRecordCategory("{\"sources\":{}}"));
        assertThrows(IllegalStateException.class, () -> SourceDefaults.attackRecordCategory("{"));
    }
}
