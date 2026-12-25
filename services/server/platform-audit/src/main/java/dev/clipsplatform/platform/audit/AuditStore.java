package dev.clipsplatform.platform.audit;

// 감사 본체 저장소의 자리 (ADR-0006 §결정 4, docs/spec/access.md §4.4.4, 작업 P4).
//
// 이 모듈은 ClickHouse를 모른다(ADR-0001 — platform 계층이 data 계층의 저장 모듈에 기대지 않는다). 구현은 조립하는 쪽
// (bootstrap ClickHouseAuditStore)이 만든다 — AuditWriter를 bootstrap이 꽂는 것과 같은 방식이다.

import java.util.Optional;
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
     * 시각 범위 {@code [from, to)}의 기록을 <b>순번 순</b>으로 흘린다. 무결성 검사가 쓴다.
     *
     * <p>중복을 <b>접지 않는다</b> — 같은 순번이 두 번 들어 있으면 둘 다 준다. 같은 내용이면 검사가 넘기고, 내용이 다르면
     * 끼워 넣은 것으로 본다(본체 엔진의 중복 접기가 끼워 넣은 행을 원래 행 대신 남길 수 있다).
     *
     * @param from 시작(포함)
     * @param to 끝(제외)
     * @param sink 한 건씩 받는다. 예외를 던지면 흘리기를 멈추고 그 예외가 올라온다
     * @throws AuditStorageException 본체에 닿지 못했다
     */
    void scan(java.time.Instant from, java.time.Instant to, Consumer<AuditDeliverer.Chained> sink);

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
