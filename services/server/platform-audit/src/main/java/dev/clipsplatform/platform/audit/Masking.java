package dev.clipsplatform.platform.audit;

// 변경 전후 diff에서 비밀정보를 가린다 (ADR-0006 §감수할 점, AGENTS.md §8).

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 가릴 칸을 정하고 가린다.
 *
 * <h2>왜 이름으로 가리나</h2>
 *
 * 값을 보고 "이건 비밀 같다"고 판단하면 놓친다. 칸 이름은 모듈이 정하고 바뀌지 않으므로 이름으로 가른다.
 * 모듈마다 가릴 칸을 선언하고(ADR-0006 §감수할 점) 여기에 공통 목록을 둔다.
 *
 * <h2>왜 지우지 않고 표시하나</h2>
 *
 * 가린 칸 이름은 {@code masked_fields}에 남긴다. 칸을 통째로 없애면 <b>그 칸이 바뀌었다는 사실</b>까지
 * 사라져서, 누가 비밀번호를 바꿨는지 알 수 없게 된다. 감사가 답해야 하는 질문은 "무엇이 바뀌었나"이지
 * "바뀐 값이 무엇인가"가 아니다.
 *
 * <h2>왜 기본이 넓은가</h2>
 *
 * 모르는 칸을 그냥 통과시키면 새 기능이 비밀을 흘린다. 이름에 열쇠말이 들어가면 일단 가린다 —
 * 과하게 가려 불편한 것이 흘리는 것보다 낫다.
 */
public final class Masking {

    /** 가린 값 자리에 넣는 표시. 길이도 숨긴다 — 길이가 보이면 추측에 도움이 된다. */
    public static final String REDACTED = "***";

    /**
     * 이름에 이것이 들어가면 가린다. 소문자로 비교한다.
     *
     * <p>지금 필요한 것: 장비 연결 인증정보, DB 비밀번호, HTTP 수집 토큰({@code device.device_token}),
     * TLS 키.
     */
    private static final Set<String> SECRET_PARTS = Set.of(
            "password", "passwd", "secret", "token", "credential", "apikey", "api_key",
            "private_key", "privatekey", "passphrase", "session", "cookie", "authorization");

    private Masking() {
    }

    /** 이 칸을 가려야 하나. */
    public static boolean secret(String field) {
        if (field == null) {
            return false;
        }
        String lower = field.toLowerCase(Locale.ROOT);
        for (String part : SECRET_PARTS) {
            if (lower.contains(part)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 칸 묶음에서 가려야 할 것들을 골라 이름을 돌려준다.
     *
     * @param fields 바뀐 칸 이름들(전·후 합집합)
     * @param extra 모듈이 추가로 선언한 가릴 칸
     * @return 가릴 칸 이름. 들어온 순서를 지킨다
     */
    public static List<String> fieldsToMask(Iterable<String> fields, Set<String> extra) {
        Set<String> seen = new LinkedHashSet<>();
        for (String field : fields) {
            if (secret(field) || extra.contains(field)) {
                seen.add(field);
            }
        }
        return new ArrayList<>(seen);
    }
}
