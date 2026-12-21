package dev.clipsplatform.data.alerting;

// AL-D22: 사용자 룰의 실시간/주기 자동 결정과 이유(kind_reasons).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.json.Json;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class RuleKindClassifierTest {

    private static FilterNode filter(String json) throws Exception {
        return IrReader.readFilter(Json.parse(json), "/filter");
    }

    private static final String EQ = "{\"op\":\"eq\",\"field\":\"action\",\"value\":{\"type\":\"string\",\"value\":\"deny\"}}";

    @Test
    void simpleCountRuleIsRealtime() throws Exception {
        RuleKindClassifier.Decision decision = RuleKindClassifier.classify(filter(EQ), Optional.empty(),
                Optional.of(new RuleDefinition.Threshold("1m", 1000)), 1, false);
        assertEquals(Wire.RuleKind.REALTIME, decision.kind());
        assertEquals(List.of(), decision.reasons());
    }

    @Test
    void eachLimitGivesAReason() throws Exception {
        String regex = "{\"op\":\"and\",\"nodes\":[" + EQ
                + ",{\"op\":\"regex\",\"field\":\"url\",\"pattern\":\"a.*b\"}]}";
        RuleKindClassifier.Decision decision = RuleKindClassifier.classify(filter(regex), Optional.empty(),
                Optional.of(new RuleDefinition.Threshold("1h", 10)), 3, false);
        assertEquals(Wire.RuleKind.PERIODIC, decision.kind());
        assertEquals(List.of("window_too_long", "too_many_group_keys", "regex"), decision.reasons());

        RuleKindClassifier.Decision aggregation = RuleKindClassifier.classify(filter(EQ), Optional.empty(),
                Optional.empty(), 0, true);
        assertEquals(List.of("aggregation"), aggregation.reasons());
    }

    @Test
    void onlyPrefixWildcardStaysRealtime() throws Exception {
        assertTrue(RuleKindClassifier.prefixWildcard("abc*"));
        assertFalse(RuleKindClassifier.prefixWildcard("*abc"));
        assertFalse(RuleKindClassifier.prefixWildcard("a*b*"));
        assertFalse(RuleKindClassifier.prefixWildcard("a?c*"));
        assertFalse(RuleKindClassifier.prefixWildcard("a\\*b*"));
        String wildcard = "{\"op\":\"wildcard\",\"field\":\"url\",\"pattern\":\"*admin*\"}";
        assertEquals(List.of("wildcard_form"), RuleKindClassifier.classify(filter(EQ),
                Optional.of(filter(wildcard)), Optional.of(new RuleDefinition.Threshold("5m", 5)), 0, false).reasons());
    }
}
