package dev.clipsplatform.platform.audit;

// 감사 이음매(작업 P5): 걸어 둔 감사가 커밋 직전에 한 번만 불리고, 형이 다르면 변경을 막고, 호출이 끝나면 지워진다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class TransactionAuditTest {

    @Test
    void writesOnceBeforeTheFirstCommit() throws Exception {
        List<String> written = new ArrayList<>();
        String value = TransactionAudit.around(String.class, (tx, result) -> written.add(result), () -> {
            TransactionAudit.beforeCommit(null, "첫 쓰기");
            TransactionAudit.beforeCommit(null, "둘째 쓰기");
            return "끝";
        });
        assertEquals("끝", value);
        assertEquals(List.of("첫 쓰기"), written, "한 번만 붙는다");
        TransactionAudit.beforeCommit(null, "감싸지 않은 쓰기");
        assertEquals(1, written.size(), "호출이 끝나면 지워진다");
    }

    @Test
    void wrongResultTypeRefusesTheChange() {
        assertThrows(IllegalStateException.class, () -> TransactionAudit.around(Integer.class, (tx, result) -> { },
                () -> {
                    TransactionAudit.beforeCommit(null, "글자");
                    return null;
                }));
    }

    @Test
    void writerFailurePropagatesSoTheChangeRollsBack() {
        assertThrows(AuditStorageException.class, () -> TransactionAudit.around(String.class, (tx, result) -> {
            throw new AuditStorageException("아웃박스 없음");
        }, () -> {
            TransactionAudit.beforeCommit(null, "x");
            return null;
        }));
    }

    @Test
    void nestingIsRefused() {
        assertThrows(IllegalStateException.class, () -> TransactionAudit.around(String.class, (tx, r) -> { },
                () -> TransactionAudit.around(String.class, (tx, r) -> { }, () -> "안")));
    }
}
