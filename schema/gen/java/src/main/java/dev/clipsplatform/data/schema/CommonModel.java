// 이 파일은 생성물이다. 손으로 고치지 않는다.
// 생성: ./gradlew :schema:generator:generate  (입력: schema/의 선언형 콘텐츠)
// 관련 문서: schema/README.md, ADR-0009(장비 중립성), spec/journal/record.proto
package dev.clipsplatform.data.schema;

/**
 * 공통 필드(1계층)를 담는 자리.
 *
 * <p>**의도적으로 가변이다.** 데이터 경로에서 이벤트마다 객체를 만들지 않으려고
 * 레코드마다 {@link #reset()}을 부르고 같은 객체를 재사용한다 (AGENTS.md §5.6).
 * 그래서 이 객체는 **스레드 안전하지 않다** — 파싱 스레드마다 하나씩 둔다.
 *
 * <p>값이 담겼는지는 {@code present} 비트마스크로 본다. 시각은 epoch 마이크로초(UTC)다
 * (spec/journal/README.md §2.1).
 */
public final class CommonModel {

    public static final long BIT_EVENT_TIME = 1L << 0;
    public static final long BIT_RECV_TIME = 1L << 1;
    public static final long BIT_TENANT_ID = 1L << 2;
    public static final long BIT_SITE_ID = 1L << 3;
    public static final long BIT_DEVICE_ID = 1L << 4;
    public static final long BIT_DEVICE_TYPE = 1L << 5;
    public static final long BIT_MODULE_ID = 1L << 6;
    public static final long BIT_CATEGORY = 1L << 7;
    public static final long BIT_ACTION = 1L << 8;
    public static final long BIT_SEVERITY = 1L << 9;
    public static final long BIT_SRC_IP = 1L << 10;
    public static final long BIT_SRC_PORT = 1L << 11;
    public static final long BIT_SRC_COUNTRY = 1L << 12;
    public static final long BIT_DST_IP = 1L << 13;
    public static final long BIT_DST_PORT = 1L << 14;
    public static final long BIT_DST_COUNTRY = 1L << 15;
    public static final long BIT_PROTO = 1L << 16;
    public static final long BIT_USER = 1L << 17;
    public static final long BIT_RULE = 1L << 18;
    public static final long BIT_BYTES = 1L << 19;
    public static final long BIT_PKTS = 1L << 20;
    public static final long BIT_SESSION_ID = 1L << 21;
    public static final long BIT_CLASS_UID = 1L << 22;
    public static final long BIT_CATEGORY_UID = 1L << 23;
    public static final long BIT_ACTIVITY_ID = 1L << 24;
    public static final long BIT_TYPE_UID = 1L << 25;
    public static final long BIT_STATUS_ID = 1L << 26;
    public static final long BIT_ACTION_ID = 1L << 27;
    public static final long BIT_DISPOSITION_ID = 1L << 28;
    public static final long BIT_SRC_MAC = 1L << 29;
    public static final long BIT_DST_MAC = 1L << 30;
    public static final long BIT_THREAT_INTEL_TYPE = 1L << 31;

    /** 장비가 기록한 이벤트 시각. 검색의 기본 시간 축 */
    public long eventTime;
    /** ingest 수신 시각 */
    public long recvTime;
    /** 데이터 격리 단위. 온프레미스는 0 (ADR-0002) */
    public int tenantID;
    /** 장비 소속 사이트. 모르면 0 */
    public int siteID;
    /** device-registry가 부여한 장비 ID. 미등록은 0 */
    public long deviceID;
    /** 장비 종류 코드. 사전은 dictionaries/device-type.json */
    public int deviceType;
    /** 로그 종류 코드. 사전은 dictionaries/module-id.json */
    public int moduleID;
    /** 카테고리. module_id로 정해지며 ingest가 채운다. clips의 저장 단위라 OCSF 대응이 없다 — OCSF 분류는 class_uid가 맡는다 (ADR-0011 §3) */
    public String category;
    /** 장비가 취한 조치의 정규 라벨 (미결정 I5의 결정: 라벨). OCSF로는 이 라벨에서 유도한 action_id·disposition_id가 나간다 (dictionaries/action-ocsf.json, ADR-0011 §3) */
    public String action;
    /** 위험도 코드값 0~6 (미결정 I5의 결정: 코드값). 사전은 dictionaries/severity.json */
    public int severity;
    /** 출발지 주소 */
    public byte[] srcIP;
    /** 출발지 포트 */
    public int srcPort;
    /** 출발지 국가 (ISO 3166-1 alpha-2 대문자) */
    public String srcCountry;
    /** 목적지 주소 */
    public byte[] dstIP;
    /** 목적지 포트 */
    public int dstPort;
    /** 목적지 국가 */
    public String dstCountry;
    /** IP 프로토콜 번호(IANA). 6=TCP, 17=UDP, 1=ICMP (미결정 I5의 결정: 코드값) */
    public int proto;
    /** 사용자 식별자 */
    public String user;
    /** 이벤트를 만든 규칙(정책 또는 시그니처)의 이름. 카테고리 필드 policy·signature와 값이 겹칠 수 있다. 장비를 가로지르는 검색용이다 */
    public String rule;
    /** 전체 바이트(송신+수신) */
    public long bytes;
    /** 전체 패킷 수 */
    public long pkts;
    /** 세션 식별자. 장비마다 정수(XTG·TG·AIPS) 또는 UUID(DPX 공격 로그)라서 string으로 통일한다 (미결정 I4의 결정: 공통 필드로 올린다) */
    public String sessionID;
    /** OCSF 클래스 번호(category_uid * 1000 + 클래스 번호). 모듈 매핑의 ocsf.class_uid 고정값이다. 자체 확장 클래스는 내부 전용 값이다 (ADR-0011 §3·§6) */
    public int classUid;
    /** OCSF 카테고리 번호. 생성기가 class_uid에서 계산해 매핑 표에 넣는다(콘텐츠에 쓰지 않는다). clips의 category(저장 단위)와 다르다 */
    public int categoryUid;
    /** OCSF 활동 번호. 값의 뜻은 클래스마다 다르다 — 라벨은 type_uid 사전으로 본다. 0 Unknown, 99 Other는 공통 */
    public int activityID;
    /** OCSF 이벤트 종류 = class_uid * 100 + activity_id. 생성기가 매핑 표의 상수·사전으로 미리 계산한다(콘텐츠에 쓰지 않는다) */
    public long typeUid;
    /** OCSF 결과 상태(0 Unknown, 1 Success, 2 Failure, 99 Other). Finding 클래스처럼 값 집합이 다른 클래스에는 아직 채우지 않는다(생성기가 막는다) */
    public int statusID;
    /** OCSF 조치(0 Unknown, 1 Allowed, 2 Denied, 3 Observed, 4 Modified, 99 Other). action 라벨에서 dictionaries/action-ocsf.json으로 유도한다 */
    public int actionID;
    /** OCSF 처리 결과(1 Allowed, 2 Blocked, 15 Detected …). action 라벨에서 dictionaries/action-ocsf.json으로 유도한다 */
    public int dispositionID;
    /** 출발지 MAC 주소 (장비가 주는 표기 그대로 — 대소문자·구분자가 장비마다 다르다). 같은 망 안의 단말을 IP가 바뀌어도 알아보는 데 쓴다 (A18) */
    public String srcMac;
    /** 목적지 MAC 주소 (장비가 주는 표기 그대로) (A18) */
    public String dstMac;
    /** 장비가 이미 하는 위협 정보·목록 일치의 종류. blacklist = 차단 목록(IP) 일치, cnc = C&C·봇넷 서버, malicious_site = 유해 사이트, dns = DNS 필터, web_category = 웹 분류 필터. 모듈이 정한다(const). 위험 점수의 '위협 정보 일치' 항목(RK1)과 일치 패널(WF3)이 이 칸으로 고른다 — 장비별 모듈 이름을 콘텐츠에 적지 않으려는 것이다. 차단 목록 로그가 traffic(XTG 2103)과 threat(AIPS) 두 카테고리에 있어 공통에 둔다 (A18) */
    public String threatIntelType;

    /** 값이 담긴 필드의 비트마스크. 비트 자리는 위의 BIT_* 상수다. */
    public long present;

    /** 객체를 재사용할 수 있게 비운다. */
    public void reset() {
        present = 0L;
        eventTime = 0L;
        recvTime = 0L;
        tenantID = 0;
        siteID = 0;
        deviceID = 0L;
        deviceType = 0;
        moduleID = 0;
        category = null;
        action = null;
        severity = 0;
        srcIP = null;
        srcPort = 0;
        srcCountry = null;
        dstIP = null;
        dstPort = 0;
        dstCountry = null;
        proto = 0;
        user = null;
        rule = null;
        bytes = 0L;
        pkts = 0L;
        sessionID = null;
        classUid = 0;
        categoryUid = 0;
        activityID = 0;
        typeUid = 0L;
        statusID = 0;
        actionID = 0;
        dispositionID = 0;
        srcMac = null;
        dstMac = null;
        threatIntelType = null;
    }

    /** 그 필드에 값이 담겼는가. */
    public boolean has(long bit) {
        return (present & bit) != 0L;
    }
}
