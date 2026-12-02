package dev.clipsplatform.data.ingest.parse;

/**
 * 줄을 받은 맥락. 장비·테넌트는 로그 내용이 아니라 리스너 설정과 송신 주소로 정한다
 * (spec/openapi/ingest.yaml "장비 식별과 테넌트"). 로그 본문이나 HTTP 본문의 값은 위조할 수 있어 쓰지 않는다.
 *
 * <p>수신기가 기동 시 장비마다 하나씩 만들고 줄마다 참조만 넘긴다(이벤트마다 객체를 만들지 않는다). 불변이라
 * 여러 스레드가 함께 읽어도 안전하다. 수신 시각은 줄마다 다르므로 여기 두지 않고 따로 넘긴다.
 *
 * @param parser     파서 정의(장비 종류, 포맷 버전으로 고른 것)
 * @param tenantId   온프레미스 기본 0 (ADR-0002)
 * @param siteId     모르면 0
 * @param deviceId   미등록 장비는 0
 * @param deviceType 장비 종류 코드
 * @param flags      ingest가 파싱 전에 정한 플래그 비트(예: {@link RecordFlags#DEVICE_UNKNOWN})
 */
public record Source(Catalog.ParserDef parser, int tenantId, int siteId, long deviceId, int deviceType, int flags) {

    /** 값을 검증한다. */
    public Source {
        if (parser == null) {
            throw new IllegalArgumentException("parser가 필요하다");
        }
    }

    /** 플래그를 더한 사본. 기동 시에만 쓴다. */
    public Source withFlags(int extra) {
        return new Source(parser, tenantId, siteId, deviceId, deviceType, flags | extra);
    }
}
