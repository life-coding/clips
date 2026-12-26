package dev.clipsplatform.platform.internalauth;

// 프로세스 사이 내부 API(/internal/...)의 공유 토큰(작업 FX10, spec/openapi/common.yaml internalToken·§5).
// 루프백 바인드만으로는 같은 장비의 다른 계정·프로세스를 막지 못해서 둔다. Go 쪽 같은 규칙: services/ingest/go/internal/internaltoken.

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.Optional;

/**
 * 검사를 마친 내부 토큰. 불변이고 스레드 안전하다.
 *
 * <p>{@link #toString()}은 값을 담지 않는다 — 설정 객체를 통째로 찍어도 새지 않게(coding-rules §3.4).
 */
public final class InternalToken {

    /** 요청 헤더 이름(common.yaml internalToken). */
    public static final String HEADER = "X-Internal-Token";

    /** 토큰 환경 변수. 설정 파일·명령 인자로는 받지 않는다. */
    public static final String ENV_TOKEN = "PLATFORM_INTERNAL_TOKEN"; // gitleaks:allow — 환경 변수 이름(값 아님)

    /** {@code true}면 토큰이 없거나 개발 기본값일 때 기동을 거절한다(설치물의 systemd 단위가 켠다). */
    public static final String ENV_REQUIRED = "PLATFORM_INTERNAL_TOKEN_REQUIRED";

    /** 개발 기본값. 명백한 가짜 값이다 — 개발 실행·시험이 설정 없이 서로 부를 수 있게. */
    public static final String DEVELOPMENT_DEFAULT = "dev-not-a-real-internal-api-token";

    /** 길이 범위(common.yaml §5). 설치는 16진수 64자를 만든다. 하한은 짧은 손 값을 막으려고, 상한은 헤더 크기를 묶으려고. */
    static final int MIN_LENGTH = 32;
    static final int MAX_LENGTH = 256;

    private final String value;
    private final byte[] digest;
    private final boolean development;

    private InternalToken(String value, boolean development) {
        this.value = value;
        this.digest = sha256(value);
        this.development = development;
    }

    /**
     * 환경 변수에서 읽는다.
     *
     * @param environment 보통 {@code System.getenv()}
     * @return 토큰. {@link #ENV_TOKEN}이 없거나 비면 개발 기본값({@link #development()}가 참)
     * @throws IllegalArgumentException 값 모양이 틀렸거나, 필수인데 없거나 개발 기본값이다. 메시지에 값을 넣지 않는다
     */
    public static InternalToken fromEnvironment(Map<String, String> environment) {
        boolean required = "true".equals(environment.get(ENV_REQUIRED));
        String given = environment.get(ENV_TOKEN);
        if (given == null || given.isEmpty()) {
            if (required) {
                throw new IllegalArgumentException(ENV_TOKEN + "가 없다 — 설치물은 /etc/clips/secrets의 환경 파일로 받는다"
                        + "(clips-upgrade 또는 clips-install을 다시 실행하면 만든다)");
            }
            return new InternalToken(DEVELOPMENT_DEFAULT, true);
        }
        if (given.length() < MIN_LENGTH || given.length() > MAX_LENGTH || !visibleAscii(given)) {
            throw new IllegalArgumentException(ENV_TOKEN + "는 " + MIN_LENGTH + "~" + MAX_LENGTH + "자 보이는 ASCII다");
        }
        if (required && given.equals(DEVELOPMENT_DEFAULT)) {
            throw new IllegalArgumentException(ENV_TOKEN + "가 개발 기본값이다 — 설치물에서는 쓰지 않는다");
        }
        return new InternalToken(given, given.equals(DEVELOPMENT_DEFAULT));
    }

    /** 시험용: 주어진 값으로 만든다(모양 검사는 같다). */
    public static InternalToken of(String value) {
        return fromEnvironment(Map.of(ENV_TOKEN, value));
    }

    /**
     * 받은 헤더 값이 이 토큰인가. SHA-256 요약을 상수 시간으로 비교한다 — 길이나 앞부분이 맞는지가 시간으로 새지 않는다.
     *
     * @param presented 요청의 {@link #HEADER} 값. 없으면 빈 값
     */
    public boolean matches(Optional<String> presented) {
        // 없을 때도 같은 일을 한다 — 없음과 틀림이 시간으로 갈리지 않게.
        byte[] other = sha256(presented.orElse(""));
        return MessageDigest.isEqual(digest, other) && presented.isPresent();
    }

    /** 보낼 헤더 값. <b>로그·오류·응답에 쓰지 않는다.</b> */
    public String value() {
        return value;
    }

    /** 개발 기본값인가(기동 때 경고한다). */
    public boolean development() {
        return development;
    }

    @Override
    public String toString() {
        return development ? "InternalToken[개발 기본값]" : "InternalToken[설정됨]";
    }

    private static boolean visibleAscii(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '!' || c > '~') {
                return false;
            }
        }
        return true;
    }

    private static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            // JDK는 SHA-256을 늘 가진다(Java SE 필수 알고리즘). 없으면 실행 환경이 깨진 것이다.
            throw new IllegalStateException("SHA-256이 없다", e);
        }
    }
}
