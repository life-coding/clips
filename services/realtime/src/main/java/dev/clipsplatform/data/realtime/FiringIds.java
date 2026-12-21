package dev.clipsplatform.data.realtime;

// 발동 멱등 키(alerting.yaml Firing.firing_id "프로세스 시작 시각 + 순번 등 — 재시작해도 겹치지 않게").
// 시작 시각(밀리초)만으로는 같은 밀리초에 다시 뜬 프로세스와 겹칠 수 있어 난수 4바이트를 더한다. server는 최근 10분을 기억한다.

import java.security.SecureRandom;
import java.util.HexFormat;

/** 순번과 ID. 평가 스레드 하나가 부른다. */
final class FiringIds {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final String prefix;
    private long sequence;

    FiringIds(long startMillis) {
        byte[] salt = new byte[4];
        RANDOM.nextBytes(salt);
        this.prefix = "rt-" + Long.toHexString(startMillis) + "-" + HexFormat.of().formatHex(salt) + "-";
    }

    /** 다음 순번(1부터). */
    long next() {
        return ++sequence;
    }

    /** 마지막으로 낸 순번(아직 없으면 0). */
    long current() {
        return sequence;
    }

    /** 순번의 ID. 64자를 넘지 않는다("rt-" 3 + 16 + 1 + 8 + 1 + 16 = 45). */
    String id(long value) {
        return prefix + Long.toHexString(value);
    }
}
