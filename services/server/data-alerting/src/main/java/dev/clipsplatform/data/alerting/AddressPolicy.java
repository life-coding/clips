package dev.clipsplatform.data.alerting;

// Webhook 대상 주소 규칙 (alerting.yaml "Webhook 발신" 안전 규칙, alerting.md §4.6, AL-N4·AL-D18).
// 링크 로컬(169.254.0.0/16 — 클라우드 메타데이터 주소, fe80::/10)·루프백·미지정(0.0.0.0, ::)은 거절한다. 사설망은 허용한다 —
// 고객 내부망의 메신저·SOAR가 주 대상이다. 저장 때와 보낼 때마다(이름 풀이 결과로) 본다.

import java.net.InetAddress;

/** 주소 허용 규칙. 구현은 스레드 안전해야 한다. */
@FunctionalInterface
interface AddressPolicy {

    /** 이 주소로 보내도 되나. */
    boolean allowed(InetAddress address);

    /** 제품 규칙. */
    static AddressPolicy standard() {
        return address -> !(address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isAnyLocalAddress());
    }
}
