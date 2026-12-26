package dev.clipsplatform.platform.audit;

// P2 완료 기준의 증명. 여기서 보는 것은 ADR-0006이 약속한 것이 실제로 지켜지는가다 —
// 변경이 되돌아가면 감사도 없다, 커밋되면 반드시 남는다, 중복 없이 한 번 전달된다, 비밀정보가 안 샌다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("postgres")
class AuditLogIT {

    private DataSource dataSource;
    private AuditLog audit;

    @BeforeEach
    void setUp() throws SQLException {
        dataSource = AuditFixture.fresh();
        audit = new AuditLog(dataSource);
    }

    // 완료 기준 2 앞쪽: 변경 트랜잭션이 되돌아가면 감사 이벤트도 남지 않는다.
    @Test
    void rollbackLosesBothChangeAndAudit() throws Exception {
        try (Connection tx = dataSource.getConnection()) {
            tx.setAutoCommit(false);
            audit.recordInTransaction(tx, AuditFixture.change("e1", "ingest:config:write", null, "{}", List.of()));
            tx.rollback();
        }
        assertEquals(0, countOutbox(), "되돌린 트랜잭션의 감사는 남지 않는다");
    }

    // 완료 기준 2 뒤쪽: 커밋되면 반드시 남는다. 이것이 아웃박스의 요점이다.
    @Test
    void commitKeepsBothChangeAndAudit() throws Exception {
        try (Connection tx = dataSource.getConnection()) {
            tx.setAutoCommit(false);
            audit.recordInTransaction(tx, AuditFixture.change("e1", "ingest:config:write", null, "{}", List.of()));
            tx.commit();
        }
        assertEquals(1, countOutbox());
    }

    @Test
    void sameEventIdCannotBeRecordedTwice() {
        audit.record(AuditFixture.read("dup", "logs:event:read"));
        assertThrows(AuditStorageException.class,
                () -> audit.record(AuditFixture.read("dup", "logs:event:read")),
                "같은 이벤트 ID는 두 번 남지 않는다");
    }

    // ADR-0006 §결정 1: 동작은 권한 문자열과 같은 형식이어야 한다. 어긋나면 권한과 감사를 맞춰 볼 수 없다.
    @Test
    void actionMustLookLikeAPermission() {
        assertThrows(IllegalArgumentException.class,
                () -> AuditFixture.read("bad", "로그읽기"), "형식이 아니면 받지 않는다");
        assertThrows(IllegalArgumentException.class,
                () -> AuditFixture.read("bad", "logs:event"), "조각이 둘이면 받지 않는다");
    }

    // 이유 없는 실패·거부는 감사로서 쓸모가 없다.
    @Test
    void failureNeedsAReason() {
        assertThrows(IllegalArgumentException.class, () -> new AuditEvent("x", java.time.Instant.now(),
                AuditActor.user("u"), "logs:event:read", Optional.empty(), Optional.empty(), Optional.empty(),
                0L, java.util.OptionalLong.empty(), AuditOutcome.DENIED, Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty()));
    }

    // AI가 누구 권한으로 했는지 모르면 추적이 끊긴다(ADR-0003 §결정 6).
    @Test
    void aiDelegateNeedsTheDelegatingUser() {
        assertThrows(IllegalArgumentException.class, () -> new AuditActor(AuditActor.Type.AI_DELEGATE, "ai-1",
                Optional.empty(), Optional.empty(), Optional.empty()));
    }

    // 완료 기준 3: 전달기가 죽었다 살아나도 중복 없이 한 번 전달된다.
    @Test
    void deliversEachEventOnceAcrossRestart() {
        for (int i = 0; i < 5; i++) {
            audit.record(AuditFixture.read("e" + i, "logs:event:read"));
        }

        List<String> written = new ArrayList<>();
        AuditDeliverer first = new AuditDeliverer(dataSource,
                events -> events.forEach(e -> written.add(e.event().eventId())));
        assertEquals(5, first.deliverOnce());
        assertEquals(0, first.deliverOnce(), "더 보낼 것이 없다");

        // 전달기를 새로 만든다(= 프로세스가 다시 떴다). 진행 위치를 DB에서 읽으므로 처음부터 보내지 않는다.
        AuditDeliverer second = new AuditDeliverer(dataSource,
                events -> events.forEach(e -> written.add(e.event().eventId())));
        assertEquals(0, second.deliverOnce(), "다시 떠도 이미 보낸 것을 또 보내지 않는다");
        assertEquals(List.of("e0", "e1", "e2", "e3", "e4"), written);
    }

    // 커밋 순서가 아웃박스 순번과 달라도 빠뜨리지 않는다: 먼저 INSERT한 트랜잭션(작은 순번)이 늦게 커밋하는 사이에 전달기가 돌아도
    // 그 기록이 다음 주기에 나가고, 체인 순번은 빈틈 없이 이어진다.
    @Test
    void lateCommitIsStillDeliveredWithGaplessChain() throws Exception {
        List<AuditDeliverer.Chained> seen = new ArrayList<>();
        AuditDeliverer deliverer = new AuditDeliverer(dataSource, seen::addAll);
        try (Connection slow = dataSource.getConnection()) {
            slow.setAutoCommit(false);
            audit.recordInTransaction(slow, AuditFixture.read("slow", "logs:event:read"));
            audit.record(AuditFixture.read("fast", "logs:event:read"));
            assertEquals(1, deliverer.deliverOnce(), "커밋된 것만 보인다");
            slow.commit();
        }
        assertEquals(1, deliverer.deliverOnce(), "늦게 커밋한 기록도 다음 주기에 나간다");
        assertEquals(List.of("fast", "slow"), seen.stream().map(c -> c.event().eventId()).toList());
        assertEquals(List.of(1L, 2L), seen.stream().map(AuditDeliverer.Chained::seq).toList(), "체인 순번은 빈틈이 없다");
        assertEquals(seen.get(0).hash(), seen.get(1).previousHash());
        assertEquals(0, countOutbox());
    }

    // 되돌린 트랜잭션이 아웃박스 순번을 건너뛰어도 체인 순번에는 빈칸이 없다 — 검사가 거짓 빠짐을 내지 않게.
    @Test
    void rolledBackSequenceLeavesNoChainGap() throws Exception {
        audit.record(AuditFixture.read("a", "logs:event:read"));
        try (Connection tx = dataSource.getConnection()) {
            tx.setAutoCommit(false);
            audit.recordInTransaction(tx, AuditFixture.read("gone", "logs:event:read"));
            tx.rollback();
        }
        audit.record(AuditFixture.read("b", "logs:event:read"));
        List<AuditDeliverer.Chained> seen = new ArrayList<>();
        new AuditDeliverer(dataSource, seen::addAll).deliverOnce();
        assertEquals(List.of(1L, 2L), seen.stream().map(AuditDeliverer.Chained::seq).toList());
    }

    // 본체에 쓴 뒤 확인 전에 실패하면 다시 보낸다. 그 사이 늦게 커밋한 기록이 끼어도 다시 보내는 묶음은 처음과 같은 순번·해시다 —
    // 같은 순번에 다른 이벤트가 붙으면 무결성 검사가 변조로 본다.
    @Test
    void retryResendsTheSameAssignmentEvenIfAnEarlierRowCommitsMeanwhile() throws Exception {
        List<AuditDeliverer.Chained> seen = new ArrayList<>();
        boolean[] fail = {true};
        AuditDeliverer deliverer = new AuditDeliverer(dataSource, events -> {
            seen.addAll(events);
            if (fail[0]) {
                throw new IllegalStateException("넣은 뒤 응답을 잃었다");
            }
        });
        try (Connection slow = dataSource.getConnection()) {
            slow.setAutoCommit(false);
            audit.recordInTransaction(slow, AuditFixture.read("slow", "logs:event:read"));
            audit.record(AuditFixture.read("fast", "logs:event:read"));
            assertEquals(0, deliverer.deliverOnce());
            slow.commit();
        }
        fail[0] = false;
        assertEquals(1, deliverer.deliverOnce(), "배정된 묶음을 먼저 다시 보낸다");
        assertEquals(1, deliverer.deliverOnce());
        assertEquals(List.of("fast", "fast", "slow"), seen.stream().map(c -> c.event().eventId()).toList());
        assertEquals(seen.get(0), seen.get(1), "다시 보낸 것은 처음과 같은 순번·해시다");
        assertEquals(2L, seen.get(2).seq());
        assertEquals(seen.get(1).hash(), seen.get(2).previousHash());
    }

    // 본체 쓰기가 실패하면 진행 위치를 적지 않고 다음에 다시 보낸다 — 유실보다 중복을 고른다.
    @Test
    void retriesWhenTheSinkFails() {
        audit.record(AuditFixture.read("e1", "logs:event:read"));

        boolean[] fail = {true};
        List<String> written = new ArrayList<>();
        AuditDeliverer deliverer = new AuditDeliverer(dataSource, events -> {
            if (fail[0]) {
                throw new IllegalStateException("본체가 아프다");
            }
            events.forEach(e -> written.add(e.event().eventId()));
        });

        assertEquals(0, deliverer.deliverOnce(), "실패하면 0을 돌려주고 진행 위치를 안 적는다");
        assertEquals(1, countOutbox(), "아웃박스에 그대로 남아 있다");

        fail[0] = false;
        assertEquals(1, deliverer.deliverOnce(), "다음 주기에 다시 보낸다");
        assertEquals(List.of("e1"), written);
    }

    // 전달한 것은 지운다(ADR-0010 §2). 남겨 두면 PostgreSQL이 커져 "작게 유지"를 깬다.
    @Test
    void deletesDeliveredRows() {
        audit.record(AuditFixture.read("e1", "logs:event:read"));
        audit.record(AuditFixture.read("e2", "logs:event:read"));
        new AuditDeliverer(dataSource, events -> { }).deliverOnce();
        assertEquals(0, countOutbox(), "전달 후 아웃박스를 비운다");
    }

    @Test
    void backlogCountsUndelivered() {
        assertEquals(0, audit.backlog());
        audit.record(AuditFixture.read("e1", "logs:event:read"));
        audit.record(AuditFixture.read("e2", "logs:event:read"));
        assertEquals(2, audit.backlog(), "전달이 멈추면 이 값이 는다 — 모니터링이 봐야 한다");
        new AuditDeliverer(dataSource, events -> { }).deliverOnce();
        assertEquals(0, audit.backlog());
    }

    // ADR-0006 §결정 4: 해시체인으로 위변조를 검증한다.
    @Test
    void chainsHashesInSequence() {
        for (int i = 0; i < 3; i++) {
            audit.record(AuditFixture.read("e" + i, "logs:event:read"));
        }
        List<AuditDeliverer.Chained> seen = new ArrayList<>();
        new AuditDeliverer(dataSource, seen::addAll).deliverOnce();

        assertEquals(3, seen.size());
        assertEquals(HashChain.GENESIS, seen.get(0).previousHash(), "첫 이벤트의 앞은 비어 있다");
        for (int i = 1; i < seen.size(); i++) {
            assertEquals(seen.get(i - 1).hash(), seen.get(i).previousHash(),
                    i + "번째 이벤트가 앞의 해시를 품는다");
        }
        // 이어서 전달해도 체인이 끊기지 않는다.
        audit.record(AuditFixture.read("e9", "logs:event:read"));
        List<AuditDeliverer.Chained> more = new ArrayList<>();
        new AuditDeliverer(dataSource, more::addAll).deliverOnce();
        assertEquals(seen.get(2).hash(), more.get(0).previousHash(), "다음 묶음이 앞 묶음의 끝을 잇는다");
    }

    // 고치면 티가 난다 — 그것이 이 체인이 약속하는 전부다(HashChain 주석).
    @Test
    void changingAnEventBreaksTheChain() {
        AuditEvent original = AuditFixture.read("e1", "logs:event:read");
        String hash = HashChain.next(HashChain.GENESIS, 1, original);
        AuditEvent tampered = AuditFixture.read("e1", "logs:event:export");
        assertFalse(hash.equals(HashChain.next(HashChain.GENESIS, 1, tampered)),
                "동작을 바꾸면 해시가 달라진다");
        assertFalse(hash.equals(HashChain.next(HashChain.GENESIS, 2, original)),
                "순번을 바꿔도 달라진다 — 행을 지워 순번이 비는 것도 드러난다");
    }

    // 완료 기준 5: 비밀정보가 diff에 안 들어간다.
    @Test
    void masksSecretFieldsByName() {
        assertTrue(Masking.secret("password"));
        assertTrue(Masking.secret("device_token"), "토큰");
        assertTrue(Masking.secret("tlsPrivateKey"), "대소문자 섞여도");
        assertTrue(Masking.secret("db_passwd"));
        assertFalse(Masking.secret("port"), "비밀이 아닌 것까지 가리지 않는다");
        assertFalse(Masking.secret("name"));

        assertEquals(List.of("password", "api_key"),
                Masking.fieldsToMask(List.of("name", "password", "port", "api_key"), java.util.Set.of()));
        assertEquals(List.of("custom"),
                Masking.fieldsToMask(List.of("custom", "port"), java.util.Set.of("custom")),
                "모듈이 선언한 칸도 가린다");
    }

    // 가린 사실 자체는 숨기지 않는다 — 무엇이 바뀌었는지는 남아야 한다.
    @Test
    void recordsWhichFieldsWereMasked() {
        audit.record(AuditFixture.change("e1", "devices:device:write",
                "{\"name\":\"fw\",\"device_token\":\"" + Masking.REDACTED + "\"}",
                "{\"name\":\"fw2\",\"device_token\":\"" + Masking.REDACTED + "\"}",
                List.of("device_token")));
        List<AuditDeliverer.Chained> seen = new ArrayList<>();
        new AuditDeliverer(dataSource, seen::addAll).deliverOnce();

        AuditEvent.AuditChange change = seen.get(0).event().change().orElseThrow();
        assertEquals(List.of("device_token"), change.maskedFields(), "무엇을 가렸는지 남는다");
        assertFalse(change.afterJson().orElseThrow().contains("secret-value"), "값은 안 남는다");
        assertTrue(change.afterJson().orElseThrow().contains("fw2"), "비밀이 아닌 변경은 그대로 남는다");
    }

    // 감사로그에 수정·삭제 API가 없다(ADR-0006 §결정 4). 이 모듈의 공개 메서드로 확인한다.
    @Test
    void auditLogHasNoMutationApi() {
        List<String> mutators = new ArrayList<>();
        for (var method : AuditLog.class.getDeclaredMethods()) {
            String name = method.getName().toLowerCase(java.util.Locale.ROOT);
            if (name.startsWith("update") || name.startsWith("delete") || name.startsWith("modify")) {
                mutators.add(method.getName());
            }
        }
        assertEquals(List.of(), mutators, "감사로그는 추가만 가능하다");
    }

    private int countOutbox() {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT count(*) FROM platform.audit_outbox")) {
            return rows.next() ? rows.getInt(1) : 0;
        } catch (SQLException e) {
            throw new AuditStorageException("아웃박스 개수", e);
        }
    }
}
