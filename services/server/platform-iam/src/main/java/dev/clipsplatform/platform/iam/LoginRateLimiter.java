package dev.clipsplatform.platform.iam;

// 출발지 IP별 로그인 시도 상한 (docs/spec/access.md AC-N8, §4.3.2 "IP당 1분에 20회"). 계정 잠금만으로는 여러 계정을
// 돌아가며 찌르는 공격을 못 막는다.

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * 고정 창(1분) 카운터. 스레드 안전하다(메서드가 {@code synchronized} — 로그인은 드물고 해시 계산이 훨씬 비싸서
 * 잠금 경합이 병목이 되지 않는다).
 *
 * <p>왜 미끄럼 창이 아닌가: 창 경계에서 최대 2배(40회)까지 갈 수 있지만, 계정 잠금(5회)이 뒤에 있고 해시 비용이
 * 시도마다 수백 ms라 차이가 공격 속도를 바꾸지 않는다. 대신 IP당 상태가 숫자 둘이다.
 */
final class LoginRateLimiter {

    /** IP당 1분에 20회(고정, access.md §4.3.2). */
    static final int ATTEMPTS_PER_WINDOW = 20;
    static final Duration WINDOW = Duration.ofMinutes(1);

    /**
     * 기억하는 IP 수 상한. 출발지를 바꿔 가며 찌르면 표가 끝없이 자라므로 막는다. 넘으면 지난 창을 치우고, 그래도 차면
     * 새 IP를 <b>거절</b>한다 — 이만큼의 IP가 1분 안에 로그인을 시도하는 것은 정상이 아니다(관리자 몇 명의 콘솔이다).
     */
    static final int MAX_TRACKED = 10_000;

    private final Clock clock;
    private final Map<String, long[]> windows = new HashMap<>();

    LoginRateLimiter(Clock clock) {
        this.clock = clock;
    }

    /**
     * 시도 하나를 센다.
     *
     * @param sourceIp 출발지(모르면 빈 문자열 — 모르는 출발지끼리 한 묶음으로 센다)
     * @return 받아도 되면 {@code true}. {@code false}면 429
     */
    synchronized boolean tryAcquire(String sourceIp) {
        long now = clock.millis();
        long[] window = windows.get(sourceIp);
        if (window == null) {
            if (windows.size() >= MAX_TRACKED) {
                purge(now);
                if (windows.size() >= MAX_TRACKED) {
                    return false;
                }
            }
            windows.put(sourceIp, new long[] {now, 1});
            return true;
        }
        if (now - window[0] >= WINDOW.toMillis()) {
            window[0] = now;
            window[1] = 1;
            return true;
        }
        if (window[1] >= ATTEMPTS_PER_WINDOW) {
            return false;
        }
        window[1]++;
        return true;
    }

    private void purge(long now) {
        Iterator<long[]> values = windows.values().iterator();
        while (values.hasNext()) {
            if (now - values.next()[0] >= WINDOW.toMillis()) {
                values.remove();
            }
        }
    }
}
