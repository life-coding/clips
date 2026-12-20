package dev.clipsplatform.device.registry;

// 설정 리비전 기록의 자리 (docs/spec/ingest-config.md §4.5 리비전 규칙, IC-D11).
//
// 왜 인터페이스인가: 리비전은 장비·리스너·로그 유형 공통 하나이고 data 스키마(data.config_revision)에 있다. 장비 계층은
// data 계층을 볼 수 없고(ADR-0001) 남의 스키마에 쓰지 않는다(ADR-0005 규칙 2). 그래서 장비 대장은 "같은 트랜잭션에서
// 리비전을 하나 올려 달라"는 자리만 정하고, 구현(data-ingest-config)이 자기 스키마에 쓴다. 조립은 bootstrap이 한다.

import java.sql.Connection;
import java.sql.SQLException;

/**
 * 수신 설정을 바꾸는 트랜잭션이 부르는 리비전 기록. 구현은 스레드 안전해야 한다.
 *
 * <p>쓰기 트랜잭션은 {@link #lock}을 <b>첫 문장으로</b> 부르고, 바꾼 뒤 {@link #record}로 리비전을 받고, 커밋한 뒤
 * {@link #committed}를 부른다. {@code lock}이 모든 설정 쓰기를 한 줄로 세우므로, 그 뒤의 "검사 후 쓰기"(이름·키 중복,
 * 상한)는 다른 트랜잭션과 엇갈리지 않는다.
 */
public interface ConfigChangeLog {

    /**
     * 설정 쓰기 잠금을 잡는다. 트랜잭션이 끝날 때 풀린다.
     *
     * @throws SQLException DB 실패
     */
    void lock(Connection tx) throws SQLException;

    /**
     * 지금 리비전(아직 없으면 0).
     *
     * @throws SQLException DB 실패
     */
    long current(Connection tx) throws SQLException;

    /**
     * 리비전을 하나 올려 기록한다. {@link #lock} 뒤에만 부른다. 변경 알림은 커밋할 때 나간다.
     *
     * @param actor 바꾼 사람(표시용)
     * @param summary 한 줄 요약(비밀정보·원본 로그를 넣지 않는다)
     * @return 새 리비전
     * @throws SQLException DB 실패
     */
    long record(Connection tx, String actor, String summary) throws SQLException;

    /** 커밋이 끝났다. 같은 프로세스의 대기자를 바로 깨우는 데 쓴다(LISTEN 알림보다 먼저 올 수 있다). */
    void committed(long revision);
}
