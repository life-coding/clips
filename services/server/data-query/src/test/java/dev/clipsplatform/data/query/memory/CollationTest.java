package dev.clipsplatform.data.query.memory;

// 문자열 eq·ne·in이 필드의 collation을 따르는지 본다 (작업 H5, spec/ir/README.md §3.6, schema/README.md §8).
// 필드 규칙은 실제 생성물(:schema:model의 field-index.json)에서 온다. 테스트가 규칙을 따로 적지 않는다.

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.fields.Collation;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.Normalization;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.CompareOp;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.Literal;
import dev.clipsplatform.data.query.ir.MatchOp;
import dev.clipsplatform.data.query.ir.TimeRange;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class CollationTest {

    private static final int TENANT = 0;
    private static final Instant T0 = Instant.parse("2026-11-30T01:00:00Z");
    private static final TimeRange DAY =
            TimeRange.of(Instant.parse("2026-11-30T00:00:00Z"), Instant.parse("2026-12-01T00:00:00Z"));

    private static final FieldRegistry FIELDS = SchemaFieldRegistry.load();

    /** 같은 값의 대소문자만 다른 레코드 셋. 장비가 같은 값을 섞어 보내는 상황이다(schema/README.md §8). */
    private final InMemoryQueryEngine engine = new InMemoryQueryEngine("memory", List.of(
            record(0, "allow", "Sess-A", "cn", List.of("T1190", "t1059"), "Outbound", "UUID-X", "uuid-x"),
            record(1, "Allow", "sess-a", "CN", List.of("T1059"), "outbound", "uuid-x", "UUID-X"),
            record(2, "ALLOW", "SESS-A", "Kr", List.of("T1566"), "inbound", "UUID-Y", "uuid-y"),
            record(3, "deny", "other", "US", List.of("T9999"), "INBOUND", "other", "other")), FIELDS);

    private static MemoryRecord record(int second, String action, String sessionId, String country,
            List<String> techniques, String deviceDirection, String attackId, String deviceAttackId) {
        return MemoryRecord.builder(TENANT, 1, T0.plusSeconds(second))
                .string("action", action)
                .string("session_id", sessionId)
                .country("src_country", country)
                .put("mitre_attack", MemoryValue.ofStringList(techniques))
                .string("dev.direction", deviceDirection)
                .string("attack_id", attackId)
                .string("dev.attack_id", deviceAttackId)
                .string("not_in_registry", action)
                .build();
    }

    @Test
    @DisplayName("생성물의 collation·normalize가 필드 정의에 담긴다")
    void registryCarriesCollation() {
        assertEquals(Collation.CASE_INSENSITIVE, FIELDS.find("action").orElseThrow().collation());
        assertEquals(Collation.CASE_SENSITIVE, FIELDS.find("session_id").orElseThrow().collation());
        assertEquals(Collation.CASE_SENSITIVE, FIELDS.find("src_country").orElseThrow().collation());
        assertEquals(Optional.of(Normalization.UPPER_ASCII), FIELDS.find("src_country").orElseThrow().normalize());
        assertEquals(Collation.NOT_APPLICABLE, FIELDS.find("src_ip").orElseThrow().collation());
        assertEquals(Optional.empty(), FIELDS.find("action").orElseThrow().normalize());
        // 같은 원래 이름이라도 질의 이름이 갈라지면 규칙도 따로다: 카테고리 attack_id는 식별자(cs), 장비 칸은 ci.
        assertEquals(Collation.CASE_SENSITIVE, FIELDS.find("attack_id").orElseThrow().collation());
        assertEquals(Collation.CASE_INSENSITIVE, FIELDS.find("dev.attack_id").orElseThrow().collation());
    }

    @Test
    @DisplayName("ci 문자열: eq·in은 대소문자를 가리지 않고, ne는 그 부정이다")
    void caseInsensitiveString() throws QueryException {
        assertEquals(3, count(eq("action", Literal.ofString("allow"))));
        assertEquals(3, count(eq("action", Literal.ofString("ALLOW"))));
        assertEquals(4, count(new FilterNode.In("action",
                List.of(Literal.ofString("Allow"), Literal.ofString("DENY")))));
        assertEquals(1, count(compare(CompareOp.NE, "action", Literal.ofString("aLLoW"))));
    }

    @Test
    @DisplayName("cs 식별자: session_id·attack_id는 대소문자가 다르면 다른 값이다")
    void caseSensitiveIdentifier() throws QueryException {
        assertEquals(1, count(eq("session_id", Literal.ofString("Sess-A"))));
        assertEquals(0, count(eq("session_id", Literal.ofString("SESS-a"))));
        assertEquals(2, count(new FilterNode.In("session_id",
                List.of(Literal.ofString("sess-a"), Literal.ofString("SESS-A")))));
        assertEquals(3, count(compare(CompareOp.NE, "session_id", Literal.ofString("sess-a"))));
        assertEquals(1, count(eq("attack_id", Literal.ofString("UUID-X"))));
        // 장비 칸 dev.attack_id는 string 기본(ci)이라 둘 다 잡힌다.
        assertEquals(2, count(eq("dev.attack_id", Literal.ofString("UUID-X"))));
    }

    @Test
    @DisplayName("country: 양쪽을 대문자로 정규화한 뒤 구분해 비교한다")
    void countryNormalized() throws QueryException {
        // 저장 경로가 정규화를 빠뜨린 값(cn, Kr)도 대문자 리터럴로 찾힌다.
        assertEquals(2, count(eq("src_country", Literal.ofCountry("CN"))));
        assertEquals(1, count(eq("src_country", Literal.ofCountry("KR"))));
        assertEquals(3, count(new FilterNode.In("src_country",
                List.of(Literal.ofCountry("CN"), Literal.ofCountry("US")))));
        assertEquals(2, count(compare(CompareOp.NE, "src_country", Literal.ofCountry("CN"))));
    }

    @Test
    @DisplayName("목록 필드: 원소 중 하나가 필드 collation으로 같으면 참이다")
    void listElements() throws QueryException {
        assertEquals(2, count(eq("mitre_attack", Literal.ofString("T1059"))));
        assertEquals(1, count(eq("mitre_attack", Literal.ofString("t1190"))));
        assertEquals(2, count(new FilterNode.In("mitre_attack",
                List.of(Literal.ofString("t1566"), Literal.ofString("T1190")))));
        // ne는 "값이 있고 어느 원소도 같지 않다" (§3.2).
        assertEquals(2, count(compare(CompareOp.NE, "mitre_attack", Literal.ofString("t1059"))));
    }

    @Test
    @DisplayName("타입이 둘인 dev.* 칸(int64|string, ci)의 문자열 값도 ci로 비교한다")
    void multiTypedDeviceField() throws QueryException {
        assertEquals(2, count(eq("dev.direction", Literal.ofString("OUTBOUND"))));
        assertEquals(2, count(eq("dev.direction", Literal.ofString("inbound"))));
    }

    @Test
    @DisplayName("레지스트리에 없는 이름은 값 타입의 기본 규칙(string → ci)을 쓴다")
    void typeDefaultForUnknownName() throws QueryException {
        assertEquals(3, count(eq("not_in_registry", Literal.ofString("ALLOW"))));
    }

    @Test
    @DisplayName("부분 일치는 collation이 아니라 노드의 case_sensitive를 따른다")
    void matchIgnoresCollation() throws QueryException {
        // session_id는 cs지만 contains의 기본은 구분 없음이다 (§3.6).
        assertEquals(3, count(new FilterNode.Match(MatchOp.CONTAINS, "session_id", "sess-a", false)));
        assertEquals(1, count(new FilterNode.Match(MatchOp.CONTAINS, "session_id", "sess-a", true)));
        // action은 ci지만 case_sensitive: true면 구분한다.
        assertEquals(1, count(new FilterNode.Match(MatchOp.STARTS_WITH, "action", "All", true)));
    }

    private long count(FilterNode filter) throws QueryException {
        ExecutionContext context = new ExecutionContext(TENANT, Set.of(), QueryLimits.DEFAULT_MAX_ROWS, 1_000, 0,
                Duration.ofSeconds(5), "test-request-id");
        return engine.count(new CountQuery(Optional.empty(), DAY, Optional.of(filter)), context).count();
    }

    private static FilterNode eq(String field, Literal value) {
        return compare(CompareOp.EQ, field, value);
    }

    private static FilterNode compare(CompareOp op, String field, Literal value) {
        return new FilterNode.Compare(op, field, value);
    }
}
