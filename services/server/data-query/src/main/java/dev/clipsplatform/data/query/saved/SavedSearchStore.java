package dev.clipsplatform.data.query.saved;

// 저장된 검색 저장소 (작업 J42). 권한(주인·공유)은 이 인터페이스가 아니라 API가 판단한다 — 저장소는 테넌트 안에서 읽고 쓰기만 한다.

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 저장된 검색을 읽고 쓴다. 구현은 스레드 안전해야 한다.
 *
 * <p><b>모든 메서드가 테넌트를 받는다</b> — 다른 테넌트의 행을 읽을 길을 두지 않는다(ADR-0002).
 */
public interface SavedSearchStore {

    /** 계약 상한: 사람마다 100개. */
    int MAX_PER_OWNER = 100;

    /** 계약 상한: 테넌트의 공유 검색 500개. */
    int MAX_SHARED_PER_TENANT = 500;

    /**
     * 이 사람이 볼 수 있는 것: 자기 것 전부 + 테넌트의 공유. {@code updated_at} 내림차순.
     *
     * @throws SavedSearchStorageException 저장소 실패
     */
    List<SavedSearch> visibleTo(long tenantId, String userId);

    /**
     * 한 건. 권한은 보지 않는다.
     *
     * @throws SavedSearchStorageException 저장소 실패
     */
    Optional<SavedSearch> find(long tenantId, UUID id);

    /**
     * 넣는다. 상한 검사와 넣기는 한 트랜잭션이다(동시에 넣어도 상한을 넘지 않는다).
     *
     * @throws LimitExceededException 사람·테넌트 공유 상한을 넘는다(넣지 않았다)
     * @throws SavedSearchStorageException 저장소 실패
     */
    void insert(SavedSearch search) throws LimitExceededException;

    /**
     * 바꾼다(같은 ID·같은 테넌트). 공유로 바뀌면 테넌트 공유 상한을 같은 트랜잭션에서 본다.
     *
     * @return 그 행이 있었으면 참
     * @throws LimitExceededException 공유 상한을 넘는다(바꾸지 않았다)
     * @throws SavedSearchStorageException 저장소 실패
     */
    boolean update(SavedSearch search) throws LimitExceededException;

    /**
     * 지운다.
     *
     * @return 그 행이 있었으면 참
     * @throws SavedSearchStorageException 저장소 실패
     */
    boolean delete(long tenantId, UUID id);

    /** 상한 초과. 메시지는 화면에 그대로 보여도 되는 고정 문장이다. */
    final class LimitExceededException extends Exception {
        private static final long serialVersionUID = 1L;

        public LimitExceededException(String message) {
            super(message);
        }
    }
}
