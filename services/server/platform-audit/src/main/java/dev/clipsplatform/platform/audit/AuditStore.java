package dev.clipsplatform.platform.audit;

// 감사 본체 저장소의 자리 (ADR-0006 §결정 4, docs/spec/access.md §4.4.4, 작업 P4).
//
// 이 모듈은 ClickHouse를 모른다(ADR-0001 — platform 계층이 data 계층의 저장 모듈에 기대지 않는다). 구현은 조립하는 쪽
// (bootstrap ClickHouseAuditStore)이 만든다 — AuditWriter를 bootstrap이 꽂는 것과 같은 방식이다.

import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Consumer;

/**
 * 감사 본체. 쓰기는 {@link AuditDeliverer}만 한다. <b>고치기·지우기 메서드가 없다</b> — 일부러 없다(AC-R19).
 *
 * <p>구현은 스레드 안전해야 한다(HTTP 요청·작업 실행기·전달기가 함께 부른다).
 */
public interface AuditStore extends AuditDeliverer.AuditWriter {

    /**
     * 검색한다. 최근 순({@code occurred_at} 내림, 같으면 {@code seq} 내림)이고 같은 이벤트는 한 번만 준다.
     *
     * @throws AuditStorageException 본체에 닿지 못했다
     */
    AuditQuery.Page search(AuditQuery query);

    /**
     * 시각 범위 {@code [from, to)}에 든 기록의 가장 작은·가장 큰 순번. 무결성 검사가 시각을 순번 경계로 바꿀 때 쓴다 — 시각 순서는
     * 순번 순서와 다를 수 있어(늦게 커밋한 기록) 시각으로 고른 행의 순번은 이어지지 않을 수 있다.
     *
     * @return 범위에 기록이 없으면 빈 값
     * @throws AuditStorageException 본체에 닿지 못했다
     */
    Optional<SeqRange> seqRange(java.time.Instant from, java.time.Instant to);

    /** 순번 범위(양끝 포함). */
    record SeqRange(long first, long last) {
    }

    /**
     * 시각이 {@code before}보다 앞인 기록 중 가장 큰 순번. 범위가 비었을 때 범위 앞 기록을 찾는다.
     *
     * @throws AuditStorageException 본체에 닿지 못했다
     */
    OptionalLong lastSeqBefore(java.time.Instant before);

    /**
     * {@code afterSeq}보다 큰 순번 중 가장 작은 것. 빈 범위 뒤의 첫 기록을 찾는다.
     *
     * @throws AuditStorageException 본체에 닿지 못했다
     */
    OptionalLong nextSeq(long afterSeq);

    /**
     * 순번 범위 {@code [fromSeq, toSeq]}의 기록을 <b>순번 순</b>으로 흘린다. 무결성 검사가 쓴다.
     *
     * <p>중복을 <b>접지 않는다</b> — 같은 순번이 두 번 들어 있으면 둘 다 준다. 같은 내용이면 검사가 넘기고, 내용이 다르면
     * 끼워 넣은 것으로 본다.
     *
     * @param sink 한 건씩 받는다. 예외를 던지면 흘리기를 멈추고 그 예외가 올라온다
     * @throws AuditStorageException 본체에 닿지 못했다
     */
    void scan(long fromSeq, long toSeq, Consumer<AuditDeliverer.Chained> sink);

    /**
     * 순번 범위 안에 기록이 있는 {@code event_id} 중, 본체 전체에서 (순번, 해시)가 다른 행이 둘 이상인 것의 범위 안 가장 작은 순번.
     * 아웃박스가 {@code event_id}를 유일하게 지키므로 정상 전달에서는 생기지 않는다 — 기록을 고쳐 다른 순번으로 더 넣은 흔적이다.
     *
     * @throws AuditStorageException 본체에 닿지 못했다
     */
    OptionalLong firstConflictingEvent(long fromSeq, long toSeq);

    /**
     * 순번 하나를 찾는다. 범위 앞뒤의 이음새를 확인할 때 쓴다. 여러 건이면 아무거나 하나.
     *
     * @throws AuditStorageException 본체에 닿지 못했다
     */
    Optional<AuditDeliverer.Chained> bySeq(long seq);

    /**
     * 보관 기간으로 곧 지워질 마지막 기록. 체크포인트를 남길 때 쓴다(access.md §4.4.4 "보관 기간으로 지워질 때").
     *
     * @param retentionDays 보관 일수
     * @param marginDays 앞으로 이 일수 안에 지워질 것까지 본다 — 체크포인트를 하루 한 번 남기므로 그 사이에 지워질 것을 덮는다
     * @return 순번이 가장 큰 것. 없으면 빈 값
     */
    Optional<AuditDeliverer.Chained> lastExpiring(int retentionDays, int marginDays);
}
