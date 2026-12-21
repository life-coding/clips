package dev.clipsplatform.data.journal;

/**
 * 파일 이름 생성·해석과 이름 문자 규칙
 * ({@code spec/journal/segment-format.md} §2, §7 · {@code streams.md} §1, §2).
 *
 * <p>세그먼트 파일 이름은 <b>숫자로만 생성한다.</b> 외부 입력으로 경로를 만들지 않기 위한
 * 것이다 ({@code docs/coding-rules.md} §3.1 경로 조작). 소비자·스트림 이름은 그대로 경로
 * 구성요소가 되므로 파일을 건드리기 전에 문자 규칙을 강제한다.
 */
public final class JournalNames {

    private JournalNames() {}

    /** 스트림 이름 {@code received}: 장비에서 수신한 로그 ({@code streams.md} §1). */
    public static final String STREAM_RECEIVED = "received";

    /** 스트림 이름 {@code event}: 자체 분석 로그. 단계 2 ({@code streams.md} §1). */
    public static final String STREAM_EVENT = "event";

    /** 필수 소비자 {@code store} ({@code streams.md} §2). */
    public static final String CONSUMER_STORE = "store";

    /** 필수 소비자 {@code archive} ({@code streams.md} §2). */
    public static final String CONSUMER_ARCHIVE = "archive";

    /** 선택 소비자 {@code realtime} ({@code streams.md} §2). */
    public static final String CONSUMER_REALTIME = "realtime";

    /**
     * 전송 소비자 이름 앞부분 {@code forward-} ({@code streams.md} §2). 전송 규칙마다 {@code forward-<대상>} 하나다.
     * 보류(§3.4)와 범위 초과 건너뛰기(§3.5)가 이 이름으로 정해진다.
     */
    public static final String CONSUMER_FORWARD_PREFIX = "forward-";

    /**
     * 세그먼트 파일 이름의 0 채움 10진수 폭 (§2).
     *
     * <p>{@code uint64} 최대값이 20자리이므로 모든 offset이 같은 폭으로 들어가고,
     * 이름 정렬이 곧 offset 정렬이 된다.
     */
    public static final int SEGMENT_FILE_DIGITS = 20;

    /** 소비자 이름 길이 상한 (§7). */
    public static final int MAX_CONSUMER_NAME_LEN = 64;

    /** 스트림 이름 길이 상한 ({@code streams.md} §1). */
    public static final int MAX_STREAM_NAME_LEN = 32;

    /**
     * {@code baseOffset}을 담은 세그먼트의 확장자 없는 이름.
     *
     * @param baseOffset 세그먼트의 첫 레코드 offset. 부호 없는 64비트로 다룬다
     * @return 20자리 0 채움 10진수
     */
    public static String segmentName(long baseOffset) {
        // Long.toUnsignedString을 거치는 이유: offset은 u64다. 부호 있는 포맷을 쓰면
        // 2^63을 넘는 값에서 음수 문자열이 나와 파일 이름이 깨진다.
        String digits = Long.toUnsignedString(baseOffset);
        return "0".repeat(Math.max(0, SEGMENT_FILE_DIGITS - digits.length())) + digits;
    }

    /** {@code baseOffset}의 {@code .seg} 파일 이름. */
    public static String segmentFileName(long baseOffset) {
        return segmentName(baseOffset) + ".seg";
    }

    /** {@code baseOffset}의 {@code .idx} 파일 이름. */
    public static String indexFileName(long baseOffset) {
        return segmentName(baseOffset) + ".idx";
    }

    /**
     * {@code .seg} 파일 이름에서 base offset을 뽑는다.
     *
     * <p>20자리 숫자 + {@code .seg}가 <b>정확히</b> 아니면 거절한다. {@code segments/}에
     * 들어온 임시 파일이나 남은 파일이 유령 세그먼트로 잡히면 엉뚱한 곳을 읽는다.
     * 자릿수를 직접 검사하므로 {@code "+1"}, {@code " 12"}, {@code "0x10"}도 전부 걸러진다.
     *
     * @param name 디렉터리 항목 이름
     * @return base offset, 또는 세그먼트 이름이 아니면 {@code -1}이 아닌 빈 결과.
     *     구분을 위해 {@link #isSegmentFileName}을 먼저 쓴다
     * @throws IllegalArgumentException 세그먼트 파일 이름이 아닐 때
     */
    public static long parseSegmentName(String name) {
        if (!isSegmentFileName(name)) {
            throw new IllegalArgumentException("세그먼트 파일 이름이 아니다: " + name);
        }
        // 20자리라도 u64를 넘을 수 있다(최대 18446744073709551615).
        return Long.parseUnsignedLong(name.substring(0, SEGMENT_FILE_DIGITS));
    }

    /**
     * {@code name}이 {@code .seg} 파일 이름 규칙에 맞는지 본다.
     *
     * @param name 디렉터리 항목 이름
     * @return 20자리 숫자 + {@code .seg}이고 {@code u64}로 해석되면 {@code true}
     */
    public static boolean isSegmentFileName(String name) {
        final String suffix = ".seg";
        if (name.length() != SEGMENT_FILE_DIGITS + suffix.length()
                || !name.endsWith(suffix)) {
            return false;
        }
        for (int i = 0; i < SEGMENT_FILE_DIGITS; i++) {
            char c = name.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        try {
            Long.parseUnsignedLong(name.substring(0, SEGMENT_FILE_DIGITS));
            return true;
        } catch (NumberFormatException e) {
            // 20자리이지만 u64를 넘는다. 유령 세그먼트로 잡지 않는다.
            return false;
        }
    }

    /**
     * 소비자 이름이 {@code [a-z0-9][a-z0-9_-]{0,63}}인지 강제한다 (§7).
     *
     * <p>이 이름이 그대로 파일 이름이 되므로 경로 구분자와 {@code "."}이 <b>문법적으로</b>
     * 들어갈 수 없다. 따라서 {@code ".."}, {@code "a/b"}, 절대 경로가 자동으로 막힌다.
     * 별도의 경로 정규화에 의존하지 않는 것이 핵심이다.
     *
     * @param name 소비자 이름
     * @throws IllegalArgumentException 규칙을 어겼을 때
     */
    public static void validateConsumerName(String name) {
        if (name == null || name.isEmpty() || name.length() > MAX_CONSUMER_NAME_LEN) {
            throw new IllegalArgumentException(
                    "소비자 이름 길이는 1..%d여야 한다: %s".formatted(MAX_CONSUMER_NAME_LEN, name));
        }
        if (!isLowerAlnum(name.charAt(0))) {
            throw new IllegalArgumentException("소비자 이름의 첫 글자는 [a-z0-9]여야 한다: " + name);
        }
        for (int i = 1; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!isLowerAlnum(c) && c != '_' && c != '-') {
                throw new IllegalArgumentException(
                        "소비자 이름의 %d번째 글자가 [a-z0-9_-]가 아니다: %s".formatted(i, name));
            }
        }
    }

    /**
     * 스트림 이름이 {@code [a-z][a-z0-9_]{0,31}}인지 강제한다 ({@code streams.md} §1).
     *
     * <p>정의된 두 스트림으로 <b>제한하지는 않는다.</b> 디렉터리 레이아웃 자체는 이름과
     * 무관하게 동작한다.
     *
     * @param name 스트림 이름
     * @throws IllegalArgumentException 규칙을 어겼을 때
     */
    public static void validateStreamName(String name) {
        if (name == null || name.isEmpty() || name.length() > MAX_STREAM_NAME_LEN) {
            throw new IllegalArgumentException(
                    "스트림 이름 길이는 1..%d여야 한다: %s".formatted(MAX_STREAM_NAME_LEN, name));
        }
        char first = name.charAt(0);
        if (first < 'a' || first > 'z') {
            throw new IllegalArgumentException("스트림 이름의 첫 글자는 [a-z]여야 한다: " + name);
        }
        for (int i = 1; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!isLowerAlnum(c) && c != '_') {
                throw new IllegalArgumentException(
                        "스트림 이름의 %d번째 글자가 [a-z0-9_]가 아니다: %s".formatted(i, name));
            }
        }
    }

    private static boolean isLowerAlnum(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
    }
}
