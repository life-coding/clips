package dev.clipsplatform.data.realtime;

// 로그·상태 응답에 넣는 글자 다듬기(docs/coding-rules.md §3.2 "외부 입력을 로그에 그대로 쓰지 않는다").
// 룰의 필드 이름·server 응답 조각은 이 프로세스가 만든 값이 아니다 — 줄바꿈·제어 문자를 바꾸고 길이를 자른다.

/** 글자 다듬기. 상태가 없다. */
final class SafeText {

    /** 한 조각의 길이 상한(글자). */
    static final int MAX_CLIP = 64;

    private SafeText() {
    }

    /** 제어 문자를 {@code ?}로 바꾸고 {@link #MAX_CLIP}자에서 자른다. */
    static String clip(String text) {
        return clip(text, MAX_CLIP);
    }

    static String clip(String text, int max) {
        int limit = Math.min(text.length(), max);
        StringBuilder out = new StringBuilder(limit + 1);
        for (int i = 0; i < limit; i++) {
            char c = text.charAt(i);
            out.append(Character.isISOControl(c) ? '?' : c);
        }
        if (text.length() > max) {
            out.append('…');
        }
        return out.toString();
    }
}
