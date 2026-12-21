package dev.clipsplatform.platform.iam;

/**
 * 사람이 넣은 값(로그인 ID, 출발지)을 운영 로그에 쓸 모양으로 바꾼다 (docs/coding-rules.md §3.2 로그 위조 방지,
 * docs/spec/access.md §4.3.4 3번 "없는 ID는 길이·문자를 제한해 남긴다").
 */
final class LogSafe {

    /** 로그에 남길 길이 상한. 로그인 ID 상한(64)과 같다. */
    static final int MAX_CHARS = 64;

    private LogSafe() {
    }

    /** 허용 문자({@code [A-Za-z0-9._@:-]}) 밖은 {@code ?}로, 64자에서 자른다. 비밀번호에는 쓰지 않는다 — 비밀번호는 아예 찍지 않는다. */
    static String text(String value) {
        if (value == null || value.isEmpty()) {
            return "-";
        }
        int length = Math.min(value.length(), MAX_CHARS);
        StringBuilder out = new StringBuilder(length + 1);
        for (int i = 0; i < length; i++) {
            char c = value.charAt(i);
            boolean allowed = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-' || c == '@' || c == ':';
            out.append(allowed ? c : '?');
        }
        if (value.length() > MAX_CHARS) {
            out.append('…');
        }
        return out.toString();
    }
}
