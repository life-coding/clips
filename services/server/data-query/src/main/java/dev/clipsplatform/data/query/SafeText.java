package dev.clipsplatform.data.query;

// 오류 응답·로그에 담을 입력 발췌를 다듬는다. DSL 파서, IR 리더, API 계층이 모두 쓴다.

/** 사용자 입력을 오류 메시지에 담을 수 있게 만든다. */
public final class SafeText {

    /**
     * 발췌 길이 상한. 출처: spec/openapi/common.yaml {@code ProblemItem.snippet}의
     * {@code maxLength: 256}. 명세보다 길게 자르면 명세를 어기는 응답이 나간다.
     */
    public static final int SNIPPET_MAX_LENGTH = 256;

    private SafeText() {
    }

    /**
     * 입력 발췌를 응답에 담을 수 있게 만든다.
     *
     * <p>길이를 자르고 제어문자를 지운다. 사용자 입력을 그대로 돌려주면 (1) 응답이 커지고
     * (2) 제어문자가 섞여 로그와 콘솔 출력을 위조할 수 있다 (docs/coding-rules.md §3.2).
     * 내부 경로·스택 트레이스·스키마 전문은 애초에 담지 않는다.
     *
     * @param input 사용자가 보낸 값
     * @return 제어문자가 없고 {@link #SNIPPET_MAX_LENGTH}자 이하인 발췌
     */
    public static String safe(String input) {
        int max = Math.min(input.length(), SNIPPET_MAX_LENGTH);
        StringBuilder out = new StringBuilder(max);
        for (int i = 0; i < max; i++) {
            char c = input.charAt(i);
            out.append(c < 0x20 || c == 0x7f ? '.' : c);
        }
        if (input.length() > max) {
            out.append('…');
        }
        return out.toString();
    }
}
