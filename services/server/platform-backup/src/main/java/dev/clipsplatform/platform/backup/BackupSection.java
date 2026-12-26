package dev.clipsplatform.platform.backup;

// 모듈 하나가 설정 백업에 내놓는 범위(docs/spec/operations.md §4.6.1, OP-Q11 결정 ①). 각 모듈이 이것을 구현하고 bootstrap이
// Backups에 등록한다 — 플랫폼은 위 계층의 표를 모른다(ADR-0001). 구현은 표 이름·순서·비밀 칸·복원 뒤 할 일만 적는다.

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 백업 범위 하나.
 *
 * <h2>계약</h2>
 * <ul>
 *   <li>{@link #tables()}는 <b>부모 먼저</b>(외래 키를 받는 표가 앞) 순서다. 복원은 모든 범위의 표를 거꾸로 지우고 앞에서부터 넣는다.
 *       등록 순서도 같은 규칙이다 — 아래 계층(platform)이 먼저다</li>
 *   <li>표 이름은 코드 상수만 쓴다(외부 입력 아님). 식별자라 바인딩할 수 없어 SQL에 이름을 넣는다 — 그래서 무늬를 검사한다</li>
 *   <li>담지 않는 기계 상태 중 이 범위의 표를 외래 키로 가리키는 것은 {@link #clearBeforeRestore()}에 적는다(예: 세션 → 계정)</li>
 *   <li>{@link #afterRestore}는 복원과 <b>같은 트랜잭션</b>이다. 리비전 올리기·알림(pg_notify는 커밋 때 나간다)을 여기서 한다</li>
 * </ul>
 * 구현은 상태가 없고 스레드 안전해야 한다.
 */
public interface BackupSection {

    /** 범위 이름 무늬(system.yaml {@code BackupSection.name}). */
    Pattern NAME = Pattern.compile("^[a-z][a-z0-9-]{0,31}$");

    /** {@code <스키마>.<표>} 무늬. 따옴표가 필요 없는 소문자 식별자만 받는다. */
    Pattern QUALIFIED = Pattern.compile("^[a-z_][a-z0-9_]{0,62}\\.[a-z_][a-z0-9_]{0,62}$");

    /** 범위 이름. 판이 올라도 바꾸지 않는다 — 옛 백업이 이 이름으로 찾아온다. */
    String name();

    /**
     * 이 범위의 Flyway 이력 표({@code <스키마>.<표>}). 마지막 성공 판이 범위의 스키마 판이다(§4.6.2 "모듈별 이력 표의 마지막 판").
     * 여러 모듈이 이력 표 하나를 나눠 쓰면(platform 스키마) 그 표의 판을 쓴다 — 보수적으로 더 새 판으로 본다.
     */
    String historyTable();

    /** 담는 표. 부모 먼저. 비어 있지 않다. */
    List<BackupTable> tables();

    /** 담는 독립 시퀀스({@code <스키마>.<이름>}) — 지운 번호를 다시 쓰지 않게 값까지 옮긴다(예: 사용자 룰 번호). */
    default List<String> sequences() {
        return List.of();
    }

    /** 복원 전에 비울 기계 상태 표. 담지 않지만 이 범위의 표를 가리켜 지우기를 막는 표다. */
    default List<String> clearBeforeRestore() {
        return List.of();
    }

    /**
     * 복원 트랜잭션 끝(모든 범위의 행을 넣은 뒤, 커밋 전). 실패하면 복원 전체가 되돌아간다.
     *
     * @param tx 복원 트랜잭션
     * @throws SQLException DB 실패
     */
    default void afterRestore(Connection tx) throws SQLException {
        // 대부분의 범위는 넣기만 하면 된다.
    }

    /**
     * 복원이 커밋된 뒤(같은 프로세스에서 복원했을 때만). 메모리에 들고 있는 설정을 다시 읽는 자리다 — 커밋 전에 읽으면 아직 안 보인다.
     * 던져도 복원은 이미 끝났다(호출자가 기록만 남긴다).
     */
    default void afterCommit() {
        // 대부분의 범위는 메모리에 든 것이 없다.
    }
}
