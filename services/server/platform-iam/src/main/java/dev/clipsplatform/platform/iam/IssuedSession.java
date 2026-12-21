package dev.clipsplatform.platform.iam;

/**
 * 새로 만든 세션. 식별자 원문은 <b>여기에만</b> 있다 — 서버는 해시만 저장한다(AC-N2). 호출자는 쿠키로 내보내고 버린다.
 *
 * @param token 쿠키 값(256비트 난수, base64url 43자). 로그·오류에 쓰지 않는다(AC-N7)
 * @param principal 그 세션의 주체
 */
public record IssuedSession(String token, Principal principal) {

    /** 식별자를 담지 않는다(이 값을 통째로 찍어도 새지 않게). */
    @Override
    public String toString() {
        return "IssuedSession[token=***, user=" + principal.userId() + ", session=" + principal.sessionId() + "]";
    }
}
