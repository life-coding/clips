package dev.clipsplatform.platform.report;

// 그리기 전에 글자를 정리한다 (RP-N4: 장비가 보낸 문자열은 글자로만). 제어 문자·줄바꿈·양방향 제어 문자를 지운다 — PDF 줄을 깨거나
// 화면에 다른 글자처럼 보이게(트로이 소스류) 하지 못하게. 길이는 코드 포인트 단위로 자른다(서로게이트 쌍을 반으로 가르지 않는다).

/** 글자 정리 도우미. 상태가 없다. */
final class PlainText {

    /** 잘린 표시. */
    static final String ELLIPSIS = "…";

    private PlainText() {
    }

    /**
     * 한 줄 글자로 정리한다.
     *
     * @param maxCodePoints 남길 코드 포인트 수. 넘으면 자르고 끝에 {@link #ELLIPSIS}를 붙인다
     */
    static String oneLine(String text, int maxCodePoints) {
        if (text == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(text.length(), maxCodePoints + 1));
        int count = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (count >= maxCodePoints) {
                out.append(ELLIPSIS);
                break;
            }
            out.appendCodePoint(isInvisible(cp) ? ' ' : cp);
            count++;
        }
        return out.toString();
    }

    /** 제어 문자(C0·C1), 줄·문단 구분자, 양방향 제어(U+202A~202E, U+2066~2069), BOM. */
    static boolean isInvisible(int cp) {
        return cp < 0x20 || (cp >= 0x7f && cp < 0xa0) || cp == 0x2028 || cp == 0x2029
                || (cp >= 0x202a && cp <= 0x202e) || (cp >= 0x2066 && cp <= 0x2069) || cp == 0xfeff
                || cp == 0x200e || cp == 0x200f;
    }
}
