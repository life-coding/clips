package dev.clipsplatform.data.alerting;

// 화면 알림 자리 (alerting.md §4.6, AL-D15: 기존 콘솔 WebSocket 위에 얹는다).
//
// server에는 아직 콘솔 WebSocket이 없다(콘솔 WebSocket 계약도 없다 — alerting.yaml "통지"). 그래서 이 작업은 자리만 둔다:
// 통지 발송기는 화면 알림 본문(AlertNotification 모양)을 이 인터페이스에 넘기고, 넘긴 순간을 "화면 송신"으로 기록한다.
// 콘솔의 종은 알람 목록을 읽으므로(§4.10) 연결이 없어도 다음 접속 때 보인다.
// TODO(H30-후속): 콘솔 WebSocket(J #10과 계약)이 서면 그 허브를 구현으로 꽂는다.

/** 화면 알림 송신. 구현은 스레드 안전해야 하고 블록하지 않아야 한다(통지 발송 스레드에서 부른다). */
@FunctionalInterface
public interface ConsoleChannel {

    /**
     * @param tenantId 받을 사람의 테넌트
     * @param notificationJson AlertNotification 본문(원본 로그 없음)
     */
    void publish(long tenantId, String notificationJson);

    /** 연결된 화면이 없다 — 넘기기만 한다. */
    ConsoleChannel NONE = (tenantId, notificationJson) -> { };
}
