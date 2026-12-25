package dev.clipsplatform.platform.audit;

// 무결성 검사의 변조 시험(작업 P4 할 일 5): 칸 하나 고치기 · 행 지우기 · 끝 지우기 · 같은 순번 끼워 넣기 · 다시 계산한 해시로 바꿔치기 ·
// 보관 기간으로 잘린 앞부분. 본체 없이 메모리에서 체인 규칙만 본다 — 실제 ClickHouse 변조는 bootstrap AuditStoreIT.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

class AuditVerifierTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant FAR = Instant.parse("2030-01-01T00:00:00Z");

    private final MemoryAuditStore store = new MemoryAuditStore();

    /** 1..n을 체인으로 잇는다. i번째는 T0 + i분. */
    private List<AuditDeliverer.Chained> chain(int n) {
        String previous = HashChain.GENESIS;
        for (int i = 1; i <= n; i++) {
            AuditEvent event = event("e" + i, T0.plusSeconds(60L * i), "rule-" + i);
            String hash = HashChain.next(previous, i, event);
            store.rows.add(new AuditDeliverer.Chained(i, event, hash, previous));
            previous = hash;
        }
        return store.rows;
    }

    private static AuditEvent event(String id, Instant at, String name) {
        return new AuditEvent(id, at, AuditActor.user("u-1"), "alerts:rule:write", Optional.of("rule"),
                Optional.of(id), Optional.of(name), 0L, OptionalLong.empty(), AuditOutcome.SUCCESS, Optional.empty(),
                Optional.of(new AuditEvent.AuditChange(Optional.of("{\"threshold\":500}"),
                        Optional.of("{\"threshold\":1000}"), List.of())),
                Optional.of("req-" + id), Optional.empty());
    }

    private AuditVerifier.Result verify(long delivered, Optional<AuditCheckpoints.Checkpoint> checkpoint) {
        return new AuditVerifier(store, () -> checkpoint, () -> delivered).verify(T0, FAR, done -> { }, () -> false);
    }

    private static AuditEvent withName(AuditEvent e, String name) {
        return new AuditEvent(e.eventId(), e.occurredAt(), e.actor(), e.action(), e.resourceType(), e.resourceId(),
                Optional.of(name), e.tenantId(), e.siteId(), e.outcome(), e.reason(), e.change(), e.requestId(),
                e.jobId());
    }

    @Test
    void intactChainPasses() {
        chain(5);
        AuditVerifier.Result result = verify(5, Optional.empty());
        assertEquals(AuditVerifier.Status.INTACT, result.status());
        assertEquals(5, result.checkedEvents());
        assertEquals(OptionalLong.of(1), result.firstSeq());
        assertEquals(OptionalLong.of(5), result.lastSeq());
        assertEquals(List.of(), result.missingSeqs());
    }

    // 대상 이름 하나만 바꿔도 드러난다 — 판 1은 이름을 해시에 넣지 않아 못 잡았다.
    @Test
    void editingOneFieldIsBroken() {
        List<AuditDeliverer.Chained> rows = chain(5);
        AuditDeliverer.Chained third = rows.get(2);
        rows.set(2, new AuditDeliverer.Chained(3, withName(third.event(), "바꾼 이름"), third.hash(), third.previousHash()));
        AuditVerifier.Result result = verify(5, Optional.empty());
        assertEquals(AuditVerifier.Status.BROKEN, result.status());
        assertEquals(OptionalLong.of(3), result.firstMismatchSeq());
    }

    // 같은 길이로 변경 후 값을 바꿔도 드러난다(판 1은 길이만 넣었다).
    @Test
    void sameLengthValueSwapIsBroken() {
        List<AuditDeliverer.Chained> rows = chain(3);
        AuditDeliverer.Chained second = rows.get(1);
        AuditEvent e = second.event();
        AuditEvent swapped = new AuditEvent(e.eventId(), e.occurredAt(), e.actor(), e.action(), e.resourceType(),
                e.resourceId(), e.resourceName(), e.tenantId(), e.siteId(), e.outcome(), e.reason(),
                Optional.of(new AuditEvent.AuditChange(Optional.of("{\"threshold\":500}"),
                        Optional.of("{\"threshold\":9999}"), List.of())), e.requestId(), e.jobId());
        rows.set(1, new AuditDeliverer.Chained(2, swapped, second.hash(), second.previousHash()));
        assertEquals(OptionalLong.of(2), verify(3, Optional.empty()).firstMismatchSeq());
    }

    // 고친 뒤 그 행의 해시만 다시 계산해 넣으면 다음 행의 이음새가 끊긴다.
    @Test
    void recomputedHashBreaksTheNextLink() {
        List<AuditDeliverer.Chained> rows = chain(4);
        AuditDeliverer.Chained second = rows.get(1);
        AuditEvent edited = withName(second.event(), "x");
        rows.set(1, new AuditDeliverer.Chained(2, edited, HashChain.next(second.previousHash(), 2, edited),
                second.previousHash()));
        AuditVerifier.Result result = verify(4, Optional.empty());
        assertEquals(AuditVerifier.Status.BROKEN, result.status());
        assertEquals(OptionalLong.of(3), result.firstMismatchSeq());
    }

    @Test
    void deletedRowIsMissing() {
        List<AuditDeliverer.Chained> rows = chain(5);
        rows.remove(2);
        AuditVerifier.Result result = verify(5, Optional.empty());
        assertEquals(AuditVerifier.Status.MISSING, result.status());
        assertEquals(List.of(3L), result.missingSeqs());
    }

    // 끝을 지우면 범위 안에는 건너뛴 순번이 없다 — 전달 위치로 잡는다.
    @Test
    void deletedTailIsMissing() {
        List<AuditDeliverer.Chained> rows = chain(5);
        rows.remove(4);
        AuditVerifier.Result result = verify(5, Optional.empty());
        assertEquals(AuditVerifier.Status.MISSING, result.status());
        assertEquals(List.of(5L), result.missingSeqs());
    }

    // at-least-once 중복(같은 내용)은 넘기고, 같은 순번에 다른 내용을 끼워 넣으면 잡는다.
    @Test
    void duplicatesAreFineButInjectedRowsAreBroken() {
        List<AuditDeliverer.Chained> rows = chain(3);
        rows.add(rows.get(1));
        assertEquals(AuditVerifier.Status.INTACT, verify(3, Optional.empty()).status(), "같은 내용의 중복");
        assertEquals(3, verify(3, Optional.empty()).checkedEvents(), "중복은 한 번만 센다");

        AuditDeliverer.Chained second = rows.get(1);
        rows.add(new AuditDeliverer.Chained(2, withName(second.event(), "끼워 넣음"), second.hash(),
                second.previousHash()));
        assertEquals(OptionalLong.of(2), verify(3, Optional.empty()).firstMismatchSeq());
    }

    // 보관 기간으로 앞이 지워졌으면 체크포인트로 가른다 — 빠짐이 아니다.
    @Test
    void retentionCutIsNotMissing() {
        List<AuditDeliverer.Chained> rows = chain(6);
        AuditDeliverer.Chained third = rows.get(2);
        rows.subList(0, 3).clear();
        AuditVerifier.Result cut = verify(6, Optional.of(new AuditCheckpoints.Checkpoint(3, third.hash())));
        assertEquals(AuditVerifier.Status.INTACT, cut.status());
        assertEquals(OptionalLong.of(3), cut.retentionCutSeq());

        AuditVerifier.Result noCheckpoint = verify(6, Optional.empty());
        assertEquals(AuditVerifier.Status.MISSING, noCheckpoint.status(), "체크포인트가 없으면 누가 지운 것이다");
        assertEquals(List.of(1L, 2L, 3L), noCheckpoint.missingSeqs());

        AuditVerifier.Result wrongHash = verify(6, Optional.of(new AuditCheckpoints.Checkpoint(3, "ff")));
        assertEquals(AuditVerifier.Status.BROKEN, wrongHash.status(), "잘린 자리의 해시가 다르면 바꾼 것이다");
    }

    // 범위가 가운데서 시작해도 범위 밖의 앞 기록과 잇는다.
    @Test
    void rangeInTheMiddleLinksToThePrevious() {
        chain(5);
        AuditVerifier.Result result = new AuditVerifier(store, Optional::empty, () -> 5)
                .verify(T0.plusSeconds(60L * 3), FAR, done -> { }, () -> false);
        assertEquals(AuditVerifier.Status.INTACT, result.status());
        assertEquals(OptionalLong.of(3), result.firstSeq());
        assertTrue(result.retentionCutSeq().isEmpty());
    }

    @Test
    void missingListIsCapped() {
        List<AuditDeliverer.Chained> rows = chain(300);
        rows.subList(1, 250).clear();
        AuditVerifier.Result result = verify(300, Optional.empty());
        assertEquals(AuditVerifier.MAX_MISSING, result.missingSeqs().size());
        assertEquals(2L, result.missingSeqs().get(0));
    }

    // 값 안에 구분자를 넣어 칸 사이로 글자를 옮겨도 같은 해시가 되지 않는다(판 2의 길이 접두어).
    @Test
    void shiftingTextBetweenFieldsChangesTheHash() {
        AuditEvent a = new AuditEvent("e", T0, AuditActor.user("u"), "alerts:rule:write", Optional.of("rule"),
                Optional.of("a|b"), Optional.of("c"), 0L, OptionalLong.empty(), AuditOutcome.SUCCESS, Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty());
        AuditEvent b = new AuditEvent("e", T0, AuditActor.user("u"), "alerts:rule:write", Optional.of("rule"),
                Optional.of("a"), Optional.of("b|c"), 0L, OptionalLong.empty(), AuditOutcome.SUCCESS, Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty());
        assertTrue(!HashChain.next("", 1, a).equals(HashChain.next("", 1, b)));
    }
}
