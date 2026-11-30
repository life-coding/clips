package dev.clipsplatform.data.query.dsl;

/** 오류 응답에 담는 발췌를 다듬는다. */
final class DslText {

    /** 발췌 길이 상한. 출처: spec/openapi/common.yaml {@code ProblemItem.snippet}의 {@code maxLength}. */
    private static final int SNIPPET_MAX_LENGTH = 256;

    private DslText() {
    }

    /**
     * 입력 발췌를 응답에 담을 수 있게 만든다.
     *
     * <p>길이를 자르고 제어문자를 지운다. 제어문자를 그대로 두면 로그와 콘솔 출력을 위조할 수 있다
     * (docs/coding-rules.md §3.2). 내부 경로·스택·스키마는 애초에 담지 않는다.
     */
    static String safe(String input) {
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
