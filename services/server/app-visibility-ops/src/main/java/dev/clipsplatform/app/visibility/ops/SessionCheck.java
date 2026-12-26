package dev.clipsplatform.app.visibility.ops;

// 오래 가는 응답(SSE)의 세션 다시 보기 (access.md AC-R6 "비활성화하면 모든 세션을 끊는다"). 인증은 요청 처음에 한 번이라, 스트림은
// 로그아웃·세션 만료·계정 비활성화·종류 변경 뒤에도 이어진다 — 원본 로그 스트림이 그 뒤로도 흘러가지 않게 쓰기 전에 다시 본다.

import java.time.Duration;
import java.util.function.BooleanSupplier;

/** 세션이 아직 이 경로를 볼 수 있나. 한 스트림 스레드만 쓴다(스레드 안전하지 않다). */
public final class SessionCheck {

    /** 다시 보는 간격. 세션 조회는 캐시를 타지만 연결마다 묶음마다 부르지 않게 한다 — 끝난 세션에 더 보내는 것은 이 간격까지다. */
    public static final Duration DEFAULT_INTERVAL = Duration.ofSeconds(5);

    private final BooleanSupplier allowed;
    private final long intervalNanos;
    private long checkedAt;

    /**
     * @param allowed 지금 세션이 이 경로를 볼 수 있나(바인딩이 세션을 다시 찾고 권한을 다시 판정한다). 던지면 끝난 것으로 본다
     * @param interval 다시 보는 간격
     */
    public SessionCheck(BooleanSupplier allowed, Duration interval) {
        this.allowed = allowed;
        this.intervalNanos = interval.toNanos();
        this.checkedAt = System.nanoTime();
    }

    /** 세션을 다시 보지 않는다(개발 우회 모드·시험). */
    public static SessionCheck always() {
        return new SessionCheck(() -> true, Duration.ofDays(365));
    }

    /** 이어 보내도 되나. 간격 안이면 다시 묻지 않는다. 조회가 실패하면(저장소 오류) 끝낸다 — 다시 연결하면 그때 다시 판정한다. */
    boolean stillAllowed() {
        long now = System.nanoTime();
        if (now - checkedAt < intervalNanos) {
            return true;
        }
        checkedAt = now;
        try {
            return allowed.getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }
}
