# 보안 관제 솔루션 비교 조사

| 항목 | 값 |
|---|---|
| 종류 | 조사 문서(결정 문서 아님). 결정은 ADR·명세(`docs/spec/`)에서 한다 |
| 날짜 | 2026-12-09 (모든 출처 이 날 접속) |
| 범위 | SIEM 4종(Splunk ES·Security Essentials, IBM QRadar, Elastic Security, Microsoft Sentinel), 보안 장비 회사의 로그 분석·관제 3종(Fortinet FortiAnalyzer·FortiView, Palo Alto ACC·Strata·Cortex, Check Point SmartEvent·Infinity), DDoS 방어 콘솔 5종(NETSCOUT Arbor, Akamai Prolexic, Cloudflare, Azure DDoS Protection, Radware) |
| 함께 볼 문서 | [보안 콘텐츠 명세 v1](../spec/security-content.md)·[v2](../spec/security-content-v2.md)(화면 기법 조사 부록 A·B), [보안 화면 설계](../ui/security-boards-design.md)(클릭·탭 조사 부록 I), [architecture.md](../architecture.md)(Clips 서비스 S1~S9·배포 형태) |

> **쉬운 요약:** 업계 보안 관제 제품은 크게 세 무리다. ① 무엇이든 받아 저장·탐지하는 **SIEM**, ② 자기 회사 장비 로그를 깊게 보는
> **장비 회사 관제 콘솔**, ③ 공격을 직접 막는 **DDoS 방어 서비스**의 콘솔. Clips는 ②에 가장 가깝다. 우리 장비(방화벽·IPS·DDoS 등) 로그를
> **우리 장비 지식으로 깊게** 보되, ①의 좋은 습관(공통 스키마, 계층 저장, 위험 점수, 표준 내보내기)을 가져온다.
> 그리고 **사내 설치형 어플라이언스를 먼저** 만든다. SIEM들이 클라우드로 옮겨 가면서 사내 설치형 자리가 줄었다(QRadar SaaS는 2026년에 서비스를 끝냈다).
> 이 점을 Clips의 기회로 본다.

표기

| 기호 | 뜻 |
|---|---|
| [R] | 공식 페이지를 직접 읽었다 |
| [S] | 검색 결과 요약으로만 확인했다(페이지 본문 미확인) |
| [?] | 불확실하거나 일반 지식. 인용 전에 최신 페이지 확인 필요 |
| ✅ | Clips에 **이번에 들어감** — 단계 1(PoC) 또는 확정된 보안 콘텐츠 v1·v2 범위 |
| ◐ | Clips에 **비슷한 것**이 있음 — 차이를 적는다 |
| ⏳ | Clips **단계 2 이후** 계획에 있음(architecture.md S5~S9, plan.md §5) |
| ✖ | Clips **계획 없음** — 이유를 §5에 적는다 |

- 가격은 **공개 자료 기준(2026-12-09)** 이고, 공개 페이지에 숫자가 있을 때만 적었다. 나머지는 가격 **모델**(무엇을 기준으로 받는가)만 적는다.
- 제품 화면의 모양·이름을 옮기지 않는다. 기능과 특성만 비교한다.

---

## 1. 한눈에 보기

표 읽는 법: **분류**는 제품이 주로 하는 일, **배포**는 사내 설치(온프레미스)·SaaS·혼합 중 무엇을 파는가, **주 사용자**는 누가 매일 쓰는가, **강점**은 다른 제품과 다른 점이다.

| 솔루션 | 분류 | 배포 | 주 사용자 | 강점 |
|---|---|---|---|---|
| **Splunk Enterprise Security** (+ Security Essentials, SOAR) | SIEM | 사내·사설 클라우드·혼합 / SaaS(Splunk Cloud Platform) [R] | 대기업 SOC, MSSP | 검색 언어(SPL)·앱 생태계, 위험 기반 경보(RBA), 탐지 콘텐츠 꾸준한 공급(ESCU), 무료 학습 앱(Security Essentials) [R][S] |
| **IBM QRadar SIEM** | SIEM | **사내 어플라이언스·VM만**(SaaS 제품군은 Palo Alto에 매각 후 2026-04~08 서비스 종료) [R] | 대기업·공공 SOC, MSSP | 장비별 파서(DSM), 흐름(Flow)·패킷 분석(QNI), 사건(Offense) 크기 점수, 사내 설치형 경험 [R][S] |
| **Elastic Security** | SIEM + XDR | SaaS(Serverless·Cloud Hosted)·자체 설치 [R] | 개발·검색 친화 조직, 중견~대기업 | 공개 탐지 규칙 저장소, 규칙 종류 다양(순서·새 값·ML), 계층 저장(hot~frozen), 사용량 기반 요금 [R][S] |
| **Microsoft Sentinel** | 클라우드 SIEM + SOAR | **SaaS만(Azure)** [R] | Microsoft 환경 SOC | Defender와 통합된 사건 대기열, 데이터 레이크(최대 12년), 약정 계층 요금, 콘텐츠 허브 [R] |
| **Fortinet FortiAnalyzer** (FortiView, FortiSIEM) | 장비 회사 로그 분석·관제 | 하드웨어·VM·SaaS(FortiAnalyzer Cloud) [R] | Fortinet 장비 운영팀, MSSP | 자기 장비 로그 기본 수용, 위협 정보·보고서 구독 콘텐츠, 내장 플레이북 [R][S] |
| **Palo Alto Networks** (PAN-OS ACC, Strata Cloud Manager·Logging Service, Cortex XDR·XSIAM) | 장비 콘솔 + 클라우드 로그 + AI SOC 플랫폼 | 장비 내장 / SaaS [R][S] | 방화벽 운영팀(ACC), SOC(XSIAM) | 앱·사용자·위협 분류 일관, 장비 수 기준 무제한 저장(새 로그 서비스 요금), SIEM·SOAR·XDR 통합(XSIAM) [R][S] |
| **Check Point** (SmartEvent, Infinity Events·XDR/XPR) | 장비 회사 사건 상관·보고 / SaaS 통합 로그 | 사내 서버(SmartEvent) / SaaS(Infinity) [R][S] | Check Point 장비 운영팀, MSP | 상관 장치(로그 → 진행 중 사건), 모든 Check Point 제품 통합, 자동 대응 블록 [R][S] |
| **NETSCOUT Arbor** (Sightline, AED, Arbor Cloud) | DDoS 탐지·방어 | 사내 장비(AED, TMS) + 흐름 분석(Sightline) + 클라우드 세정(Arbor Cloud) [R] | 통신사·대기업 망 운영 | 통신사 DDoS 경력, 흐름 기반 탐지, 혼합(사내 + 클라우드 신호) [R] |
| **Akamai Prolexic** | 클라우드 DDoS 세정 | SaaS(상시·요청 시) + 사내·혼합 선택 [R] | 금융·공공·데이터센터 | 전용 방어 용량, 0초 완화 SLA(조건부), 24시간 관제 센터 [R][S] |
| **Cloudflare** (Magic Transit, DDoS Protection, Network Analytics) | 망 단위 DDoS 방어 + 망 보안 | SaaS(애니캐스트) [R] | 기업·호스팅·통신사 | 무제한 DDoS 보호(모든 요금제), 적응형 기준선, 패킷 단위 분석과 GraphQL API [R][S] |
| **Azure DDoS Protection** | 클라우드 플랫폼 내장 DDoS 방어 | SaaS(Azure) [R] | Azure 사용자 | ML로 IP별 임계값 자동 조정, 공격 중 5분 보고·사후 요약, 공격 비용 보상 [R] |
| **Radware** (DefensePro, Cyber Controller, Cloud DDoS) | DDoS 방어 장비 + 클라우드 | 사내 장비·혼합·클라우드 [S] | 대기업·통신사·금융 | 행위 기반 탐지 + 실시간 서명 자동 생성, 6개 지표 SLA [S] |
| **Clips (우리)** | 장비 회사 로그 분석·관제 플랫폼 | **사내 어플라이언스 먼저**, VM·클러스터, 이후 Edge·SaaS(같은 바이너리, 프로파일로 구분) — architecture.md §2 | 우리 보안 장비 운영자, 이후 SOC·MSSP | 장비 지식을 콘텐츠로(장비 중립 엔진, ADR-0009), OCSF 정규화(ADR-0011), Journal·롤업 기반 빠른 집계, 통합·연계 + 장비 유형별 관제 |

---

## 2. 솔루션별 기능 목록

> 쉬운 요약: 제품마다 같은 11개 묶음으로 기능을 적고, 오른쪽에 Clips의 상태를 붙였다. 같은 이름의 기능도 제품마다 성격이 다르면 "특징"에 적었다.

11개 묶음: **수집·파싱 · 저장·검색 · 대시보드·시각화 · 탐지·상관분석 · 위험 점수·UEBA · 위협 인텔 · 조사·사건 관리 · 자동 대응/SOAR · 보고·규정 준수 · 콘텐츠 생태계 · API·확장**. UEBA는 사용자·개체 행위 분석(평소와 다른 행동 찾기), SOAR는 대응 자동화(플레이북)다.

Clips 칸의 근거: 단계 1·보안 콘텐츠 = [security-content.md](../spec/security-content.md)·[v2](../spec/security-content-v2.md), 단계 2 = [architecture.md](../architecture.md) §1.2(S1~S9)·§4.5~4.7, [plan.md](../plan.md) §5.

### 2.1 Splunk Enterprise Security (+ Cloud Platform, SOAR, Security Essentials)

| 묶음 | 기능과 특징 | Clips |
|---|---|---|
| 수집·파싱 | 추가 앱(add-on)이 수집·파싱, **CIM**(공통 정보 모델)으로 정규화 [S]. 색인 전 처리기(Edge·Ingest Processor) [R] | ✅ 파서 정의 + **OCSF** 정규화(ADR-0011). CIM은 검색 때 맞추는 모델, 우리는 수신 때 정규화 |
| 저장·검색 | 검색 언어 **SPL**. ES 화면·상관은 **가속 데이터 모델** 위에서 돈다(추가 저장 필요) [S]. 외부 저장소 연합 검색 [R] | ◐ 검색 DSL → IR(엔진 중립), **롤업**(1분·1시간·1일)이 가속 데이터 모델 역할. 연합 검색 없음 |
| 대시보드·시각화 | Dashboard Studio, 토큰으로 제자리 거르기, 탭, 링크 이동(새 탭 선택) [R] | ✅ 콘텐츠 팩 화면 + 제자리 거르기·옆 패널(SC2-D19~D21), Monitor 탭(SC2-D15) |
| 탐지·상관분석 | ES 8: 이벤트 기반 탐지 → **finding**, finding을 개체·누적 위험·ATT&CK로 묶는 탐지, **Detection Studio**(시험·배포·ATT&CK 범위) [R][S] | ⏳ 실시간·주기 룰(S5, realtime). 단계 1은 조사 화면의 단계 잇기(CO1)만 |
| 위험 점수·UEBA | **RBA**: 탐지가 개체에 위험 점수를 쌓고 기준(24시간 합 > 100 등)을 넘으면 사건 [R]. 판매사 주장 "경보 최대 90% 감소" [R]. UEBA(Premier), 개체 위험 0~100(ES 8.3) [S] | ◐ 화면 계산 **가벼운 위험 점수**(RK1, 항목별 기여 표시, 저장 안 함). 누적·감쇠는 ⏳(RK3). UEBA ML ✖ |
| 위협 인텔 | 위협 정보 일치 화면(모음별·값별, 억제) [R] | ⏳ 외부 피드(WF3). 장비가 이미 하는 일치 로그 매핑은 명세 v2 §9(유형 1) |
| 조사·사건 관리 | 분석가 대기열·조사(Mission Control과 합침), 필드 종류별 동작 메뉴, 내장 작업대 [S][R] | ◐ 개체 화면·옆 패널·저장 조사(브라우저) ✅ / 사건·상태 관리 ⏳(clips_event 인시던트) |
| 자동 대응/SOAR | **Splunk SOAR**(플레이북, 좌석 단위 요금) [S], ES Premier에 포함 [R] | ◐ REST API(S8)로 외부 SOAR가 호출 + 차단 요청 API ⏳. 자체 플레이북 엔진 ✖ |
| 보고·규정 준수 | 규정 준수는 주로 앱으로 [?] | ⏳ 보고서(S6: PDF·Excel·HWP, 정기 발송). 1차는 보고서 화면 ✅(R-*) |
| 콘텐츠 생태계 | **ESCU**(연구팀 탐지 콘텐츠), Security Essentials(무료, 24시간마다 갱신), Splunkbase [S] | ◐ `schema/content` 콘텐츠 팩(장비 지식·위젯·화면). 외부 마켓 ✖ |
| API·확장 | REST(클라우드는 일부만), HEC(요청당 1MB 권장) [R] | ✅ OpenAPI v1(`/api/v1/logs/search`·`stats/query`·`content/boards`) / S8 연동 API ⏳ |

### 2.2 IBM QRadar SIEM (사내 설치)

| 묶음 | 기능과 특징 | Clips |
|---|---|---|
| 수집·파싱 | 장비별 파서 **DSM**, DSM 편집기, 7.6에서 정규식 줄인 사용자 속성 [R][S]. "700개 연동" 주장 [R] | ✅ 파서 정의·매핑을 스키마 콘텐츠로(장비 분기 없음, ADR-0009). 연동 수는 우리 장비 중심 |
| 저장·검색 | **Ariel** DB + **AQL**, 고유 수 근사(HyperLogLog+), Hot/Warm 계층 저장(7.5 UP14~15) [R] | ✅ ClickHouse + 롤업 + 근사 `distinct_count`, 보관 기간 설정. 계층(warm/archive)은 ⏳(원본 아카이브) |
| 네트워크 | 흐름(QFlow)·패킷 분석(QNI), JA4 TLS 지문, ASN 보강 [R] | ◐ 장비 카운터·세션 로그로 트래픽 분석(M-DD5·DD6, BH2). 패킷 분석 ✖, ASN 보강 ⏳(명세 v2 §9 유형 4) |
| 대시보드·시각화 | Analyst Workflow 앱이 기본 화면, 밝은·어두운 테마 [R] | ✅ J10·J12 셸, 라이트·다크 |
| 탐지·상관분석 | **CRE** 규칙 + 빌딩 블록, 규칙 판 기록·비교(7.5 UP14~15), **Sigma** 규칙 지원 [R][S] | ⏳ 룰 엔진(S5). Sigma 지원은 검토 후보(같은 IR로 번역) |
| 위험 점수·UEBA | 사건 **크기(magnitude)** = 관련성·신뢰도·심각도, UBA 앱 [R][S] | ◐ RK1 점수(이유 칩). 크기 같은 사건 점수는 ⏳(사건 모델) |
| 위협 인텔 | X-Force 피드(SaaS 판은 2026-08 종료), 참조 집합(CIDR) [R] | ⏳ 관심 목록·피드(WF3) |
| 조사·사건 관리 | **Offense**(사건) 정보 그림, 7.6 공격 시간축(새 출발지·새 사용자·새 규칙 이정표) [R] | ◐ 개체 사건 띠(EN1), 단계 잇기(CO1) ✅ / 사건 객체 ⏳ |
| 자동 대응/SOAR | 사내 SOAR 판매 여부 불확실 [?], SaaS SOAR 2026-04-14 종료 [R] | ◐ API 연동 ⏳ |
| 보고·규정 준수 | 규정 준수 확장(GDPR·PCI — PCI는 보고서 30여 개) [S] | ⏳ 보고서 템플릿(S6) |
| 콘텐츠 생태계 | X-Force App Exchange [S], Sigma 가져오기 [R] | ◐ 콘텐츠 팩 |
| API·확장 | REST(Ariel·자산), **사건을 OCSF로 내보내기**(UP11) [R] | ✅ OCSF 정규화(ADR-0011) / OCSF 내보내기 ⏳(forwarder S7) |

### 2.3 Elastic Security

| 묶음 | 기능과 특징 | Clips |
|---|---|---|
| 수집·파싱 | Elastic Agent·Fleet 연동, **ECS**(OpenTelemetry에 기증) 정규화, 로그 표본으로 연동을 만드는 **Automatic Import**(AI) [R][S] | ✅ OCSF 매핑 + 로그 유형 등록 화면(J5, 미매칭 로그 미리보기). AI 연동 생성 ⏳(S9 AI Assistant 후보) |
| 저장·검색 | KQL·EQL(순서)·**ES\|QL**(파이프), hot/warm/cold/frozen 계층과 검색 가능한 스냅숏 [S] | ◐ DSL·IR. 계층 저장 ⏳ |
| 대시보드·시각화 | Kibana 차트 클릭 = 화면 전체 필터, 필터 알약(포함·제외·끄기·고정), 개체 옆 패널(쌓기·뒤로·이전/다음) [R] | ✅ 같은 상호작용 원칙 채택(SC2-D19~D21) |
| 탐지·상관분석 | 규칙 7종: 질의, **EQL 순서·빠진 이벤트**, ES\|QL, 임계, 지표 일치, ML, **새 값(new terms)** [S] | ⏳ 룰(S5). "새 값"은 화면에서 처음 본 것(NW1~NW4) ✅ |
| 위험 점수·UEBA | 개체 위험 0~100(Unknown~Critical), 자산 중요도 가중(Low 0.5 ~ Extreme 2), 관심 목록 [R][S] | ◐ RK1(화면 계산), 자산 중요도는 자산 그룹(SC2-D5) 뒤 |
| 위협 인텔 | 지표 일치 규칙, 위협 정보 관리(Complete 등급) [R][S] | ⏳ |
| 조사·사건 관리 | **Cases**, **Timeline**(조사 캔버스·메모·고정), AI로 경보를 공격으로 묶는 Attack Discovery [R] | ◐ 개체 화면·저장 조사 ✅ / 사례 관리 ⏳ / AI 묶기 ⏳(S9) |
| 자동 대응/SOAR | **Workflows**(스크립트·에이전트 자동화), Agent Builder, 엔드포인트 대응 [R] | ✖ 자체 워크플로 엔진 / ◐ API 연동 ⏳ |
| 엔드포인트·클라우드 | Elastic Defend(EDR), CSPM·KSPM [R] | ✖ (EPP·ATP는 우리 장비 로그로만 — 명세 v1 G6) |
| 보고·규정 준수 | CSPM 기준 점검 [R], SIEM 보고서 팩 미확인 [?] | ⏳ |
| 콘텐츠 생태계 | **공개 탐지 규칙 저장소**(Elastic License v2, 1,100여 개) [S] | ◐ 콘텐츠 팩(우리 저장소) |
| API·확장 | 규칙 API, **Spaces**(팀·고객 분리) [R][S] | ✅ OpenAPI / 테넌트·site(ADR-0002) |

### 2.4 Microsoft Sentinel

| 묶음 | 기능과 특징 | Clips |
|---|---|---|
| 수집·파싱 | 콘텐츠 허브 "솔루션"(연결기 + 콘텐츠), CEF/Syslog → CommonSecurityLog, **ASIM**(질의 때·수집 때 정규화), 수집 때 변환(가리기·나누기·거르기) [R] | ✅ 수신 때 정규화(OCSF) / forwarder 변환(마스킹·해시) ⏳(S7) |
| 저장·검색 | **KQL**. 분석 계층(기본 90일, 2년까지) + **데이터 레이크**(Parquet, 최대 12년, 노트북·KQL 작업, 요약해 분석 계층으로 올림) [R] | ◐ 원본 + 롤업(롤업 1일 1,830일 보관 — 요약해 오래 두는 생각은 같음). 레이크·노트북 ✖ |
| 대시보드·시각화 | **Workbooks**(매개변수, 선택 → 다른 단계 다시 읽기, 문맥 창, 조건부 보이기) [R] | ✅ 콘텐츠 화면(보기·탭·필터) |
| 탐지·상관분석 | 예약(KQL), **NRT**(약 1분), Fusion(ML 다단계), 이상(ML), Defender 통합 상관 [R][S] | ⏳ 실시간·주기 룰(S5) |
| 위험 점수·UEBA | UEBA(개체 페이지·이상·조사 우선순위 0~10), 행동 계층, AI 개체 분석(MCP, 과금) [R][S] | ◐ RK1·NW(처음 본 것, 기준 창 명시) ✅ / ML UEBA ✖ |
| 위협 인텔 | TI 연동·관심 목록, Defender의 Microsoft TI 피드 [R] | ⏳ |
| 조사·사건 관리 | Defender 통합 사건 대기열, 공격 이야기, 피해 범위 그래프, 사례 관리(작업·증거) [R] | ⏳ 인시던트(clips_event) |
| 자동 대응/SOAR | 자동화 규칙 + **Logic Apps 플레이북**(별도 과금), 공격 자동 차단(Defender) [R] | ◐ API + 차단 요청 ⏳ / 자체 플레이북 ✖ |
| 보고·규정 준수 | 통합 문서 템플릿, 레이크 감사 로그 기본 켜짐 [R] | ⏳ 보고서 · ✅ 감사로그 모델(ADR-0006) |
| 콘텐츠 생태계 | **콘텐츠 허브**, 저장소(CI/CD), 커뮤니티, SOC 최적화 권고 [R] | ◐ 콘텐츠 팩(생성기 검사) |
| API·확장 | Defender·Sentinel 통합 API, **MCP 서버**, Lighthouse(MSSP 여러 테넌트) [R] | ✅ OpenAPI / ⏳ AI(S9)·MSSP 클러스터 |

### 2.5 Fortinet FortiAnalyzer (+ FortiView, FortiSIEM)

| 묶음 | 기능과 특징 | Clips |
|---|---|---|
| 수집·파싱 | 자기 장비(Security Fabric) 로그 기본 수용, 타사는 Fabric 연결기 [R]. 장비 처리량 25 GB/일 ~ 8,300 GB/일(제품 페이지) [R] | ✅ 우리 장비 로그 기본 수용(log-schema 130개 모듈 정의) |
| 저장·검색 | 원본 로그 + 분석 DB 이중 구조 [S] | ◐ Journal(원본·복구) + ClickHouse(분석). 원본 아카이브 ⏳ |
| 대시보드·시각화 | **FortiView**: 상위 N → 로그 상세로 파고들기(두 번 눌러 차원별 탭, 닫으면 위로) [R][S] | ✅ 장비 유형별 탭 + 개체 옆 패널. 제자리 파고들기 대신 거르기 + 옆 패널(SC2-D19) |
| 탐지·상관분석 | 이벤트 처리기(8.0 "경보 처리기"), FortiGuard **Outbreak** 경보 처리기·보고서 실시간 배포(구독) [S] | ⏳ 룰 팩(S5) |
| 위험 점수·UEBA | FAZ에는 없음. FortiSIEM에 UEBA·사용자·장비 위험 점수 [S] | ◐ RK1 |
| 위협 인텔 | FortiGuard **IOC 서비스**(저장 로그를 되돌아 일치 → 감염 호스트) [R] | ⏳ (되돌아 일치는 WF3 확장 후보) |
| 조사·사건 관리 | 이벤트 → 사건 → 담당·시간축, AI 에이전트(분류·조사·헌팅) [R][S] | ⏳ |
| 자동 대응/SOAR | 내장 플레이북 + 연결기(FortiGate 등) [S] | ◐ 차단 요청 API ⏳(우리 장비 커넥터, ADR-0004) |
| 보고·규정 준수 | 보고서·차트 라이브러리, 예약 보고, Outbreak 보고서 폴더 [S] | ⏳ S6 / 화면 보고서 ✅ |
| 콘텐츠 생태계 | **FortiGuard 구독 콘텐츠**(Outbreak·IOC·SOC) [R] | ◐ 콘텐츠 팩. 구독형 갱신은 ⏳ 검토 |
| API·확장 | JSON-RPC API [?] | ✅ OpenAPI |

### 2.6 Palo Alto Networks (ACC, Strata Cloud Manager·Logging Service, Cortex XDR·XSIAM)

| 묶음 | 기능과 특징 | Clips |
|---|---|---|
| 수집·파싱 | 장비가 클라우드 로그 서비스로 직접 전송 [R]. XDR는 HTTP 수집기·syslog(CEF·LEEF)로 타사 로그 [S]. XSIAM **데이터 파이프라인**(무엇을 어디에 넣을지 — 비용 조절) [S] | ✅ 수신·파싱 / ◐ "전송만 하고 저장 안 함" 플래그, 보관 정책(architecture §4.6) |
| 저장·검색 | 로그 종류별 보관 일수(0 = 저장 안 함), S3 등으로 장기 보관 전달 [S]. 질의 언어 XQL [S] | ✅ 종류별 보관 일수(storage.properties) / ⏳ 외부 장기 보관(forwarder S3) |
| 대시보드·시각화 | **ACC**: 주제 탭(네트워크·위협·차단 활동), 위젯 필터 → 전역 필터 승격·부정, 끌어서 다시 읽기, "차단한 상위 규칙" 위젯 [R][S]. Activity Insights(위협 9분류, CVE 보기) [S] | ✅ 탭·필터 알약(고정 = 전역 승격과 같은 생각) |
| 탐지·상관분석 | XDR 분석·IOC·BIOC·상관 규칙 경보 [S], 장비의 **상관 객체**(패턴 + 시간 창 + 증거) [R] | ⏳ |
| 위험 점수·UEBA | 행위 분석, 사용자·호스트 위험 점수 [S][?] | ◐ RK1 |
| 위협 인텔 | Advanced Threat Prevention, Unit 42 [S][?] | ⏳ |
| 조사·사건 관리 | 경보 묶음 사건, 인과 사슬 보기 [?] | ◐ 단계 잇기(CO1) / ⏳ 사건 |
| 자동 대응/SOAR | XSIAM 플레이북(XSOAR 계열) [S] | ✖ 자체 / ◐ API |
| 보고·규정 준수 | Activity Insights 예약 보고 [S] | ⏳ |
| 콘텐츠 생태계 | XSOAR·XSIAM 마켓 팩 [?] | ✖ 마켓 |
| API·확장 | Cortex 공개 API [S] | ✅ OpenAPI |

### 2.7 Check Point (SmartEvent, Infinity Events·XDR/XPR)

| 묶음 | 기능과 특징 | Clips |
|---|---|---|
| 수집·파싱 | 관리 서버·클라우드 관리·Harmony 제품, 사내 장비 로그를 클라우드로 공유(R81.10+) [S] | ✅ / Cloud Link ⏳ |
| 저장·검색 | 중앙 클라우드 저장소, 여러 출처 검색 [R] | ✅ 통합 검색(S1) |
| 대시보드·시각화 | SmartView(보기·보고서 목록, 사용자화·예약), 위젯 종류(차트·시간축·표·지도·큰 숫자·묶음), **보고서 → 보기 → 위젯 3단 필터 상속** [R][S] | ✅ 화면 → 보기 → 위젯 조건 조립(콘텐츠 §4.2) |
| 탐지·상관분석 | **상관 장치**: 로그를 "나중 패턴 후보 / 사건 생성 / 진행 중 사건에 붙임 / 버림"으로 처리. 방화벽 로그는 기본으로 사건화하지 않음(성능) [R] | ⏳ realtime 상태 모델(상태 변화 이벤트: DDoS 시작·종료 등) |
| 위험 점수·UEBA | 미확인 [?] | ◐ RK1 |
| 위협 인텔 | ThreatCloud AI, 타사 위협 정보 [R] | ⏳ |
| 조사·사건 관리 | 사건(incident) 중심, 통합 분석, AI Copilot [R][S] | ⏳ |
| 자동 대응/SOAR | **Playblocks**(탐지 즉시 자동 실행) [S] | ✖ 자체 / ◐ API |
| 보고·규정 준수 | SmartEvent 보고서, 중요 사건 알림 [R][S] | ⏳ |
| 콘텐츠 생태계 | ThreatCloud 갱신, 관리형 서비스(MDR) [R] | ✖ 관리형 서비스 |
| API·확장 | Infinity Portal API [?] | ✅ |

### 2.8 DDoS 방어 콘솔 (NETSCOUT Arbor · Akamai Prolexic · Cloudflare · Azure DDoS · Radware)

> DDoS 서비스는 공격을 **직접 막는** 제품이다. Clips는 우리 DDoS 장비(DPX)의 로그를 **분석**한다. 그래서 "방어" 기능은 비교 대상이 아니고(✖ — 장비가 한다),
> 콘솔이 보여 주는 **분석·보고 방식**을 비교한다.

| 묶음 | Arbor | Akamai Prolexic | Cloudflare | Azure DDoS | Radware | Clips |
|---|---|---|---|---|---|---|
| 수집 | 흐름(flow) 수집 [S] | 고객 트래픽을 세정 센터로 우회(BGP·GRE·애니캐스트) [R] | 프리픽스 BGP 광고 + GRE·IPsec·전용 연결 [R] | Azure 공인 IP·가상망에 내장 [R] | 사내 장비 인라인, 클라우드 우회 [S] | ✅ 장비 공격 로그·카운터 로그(bridgePort 등) 수신 |
| 탐지 | ML·행위 기준선, 관리 대상(고객 대역 전체) 합 탐지 [R] | 평시 트래픽 분석 기반 사전 제어 [S] | 적응형(트래픽 패턴 학습) + 상태 검사 [R] | IP별 정책 3개(SYN·TCP·UDP)를 ML이 자동 조정 [R] | 행위 기반 + 실시간 서명 자동 생성 [S] | ✖ 탐지는 장비 / ✅ 기준선 띠로 "평소 대비" 표시(BL2) |
| 방어 방식 | 상시 인라인(AED) + 요청 시 클라우드, "공격 감지 60초 안 완화 시작" [R] | 상시·요청 시, **0초 SLA**(사전 제어에 맞는 공격·UDP/ICMP 범람 등 조건부) [R][S] | 상시·요청 시, 대부분 3초 안 완화 주장 [S] | 임계 넘으면 즉시 자동 [R] | 요청 시·상시·혼합, 6개 지표 SLA(숫자 비공개) [S] | ✖ (장비가 함) |
| 화면·분석 | 경보 중요도, 임계 대비 % (`severity_percent`), 진행 중 여부 [R] | 마지막 막은 공격 띠, 최고 bps, 상위 표적·송신자 [R] | 공격 수 = 고유 공격 ID, 막은 비율, 최고 속도, 통과·차단 누적, 방어 시스템별, TCP 플래그 [R] | 전체·차단·전달 나눔 + 발동 임계선, 평시 원격 측정(미리보기) [R] | 평시·공격 중 보고, 실시간 상태 [S] | ✅ 공격 단위 행·타임라인·존별 트래픽·통과 vs 차단(v1), 전·중·후 비교·방어까지 시간(DL1~DL4, v2) |
| 보고 | Enterprise Manager 통합 보고 [R] | 요약 화면(30일), 보고서 [R] | Network Analytics 16주 보관(8주 넘으면 해상도 낮아질 수 있음), GraphQL [R] | **공격 중 5분마다 보고 + 사후 요약**, 흐름 로그를 SIEM으로 [R] | 평시·공격 보고서 내보내기 [S] | ⏳ DDoS 대응 보고서 템플릿(S6) / ✅ 보고서 화면(R-W3·R-M2) |
| 위협 인텔 | ATLAS 피드(IOC 수백만) [R] | – | – | – | – | ⏳ |
| 대응 조직 | 전문가 티켓 [R] | 24시간 관제 센터(SOCC) [R] | – | 신속 대응팀(Network Protection 등급) [R] | 비상 대응팀(ERT) [S] | ✖ 서비스 조직(제품 범위 밖) |

---

## 3. 기능 영역별 비교

> 쉬운 요약: 같은 일을 제품마다 어떻게 다르게 하는지 영역별로 모았다. 마지막 줄이 Clips의 선택이다.

### 3.1 정규화 스키마 — 각 제품의 핵심 자산

| 제품 | 스키마 | 언제 맞추나 | 특징 |
|---|---|---|---|
| Splunk | CIM | 검색 때(데이터 모델) | 가속 데이터 모델이 화면 속도를 낸다 [S] |
| QRadar | DSM + QID 매핑 | 수신 때 | 사건을 **OCSF로 내보낸다**(UP11) [R] |
| Elastic | ECS | 수신 때 | OpenTelemetry에 기증 [S] |
| Sentinel | ASIM | 질의 때·수신 때 둘 다 | 질의 함수(파서)로 여러 표를 같은 모양으로 [R] |
| **Clips** | **OCSF**(ADR-0011) + 장비 고유 칸 `dev.*` | 수신 때(ingest 매핑) | 공통 필드 + 카테고리 필드, 코드값 사전, 모르는 칸은 버리지 않고 장비 칸으로 |

### 3.2 저장 계층과 보관

| 제품 | 계층 | 특징 |
|---|---|---|
| Splunk Cloud | 검색 가능(DDAS, 90일 비압축 포함) / 활성 아카이브(DDAA, 복원 24시간 안, 30일 검색) / 고객 저장소 내보내기(DDSS) [R] | 복원해야 검색되는 아카이브 |
| Elastic | hot · warm · cold · frozen(검색 가능한 스냅숏) [S], Serverless는 GB-월 과금만 [R] | 계층을 사용자가 관리하지 않는 판도 있다 |
| Sentinel | 분석 계층(90일 기본, 2년) + 데이터 레이크(12년, Parquet, 6:1 압축 가정 과금) [R] | 레이크에서 KQL 작업으로 요약해 분석 계층으로 올린다 |
| QRadar | Hot/Warm(7.5 UP14~) [R] | 사내 장비 안의 계층 |
| Palo Alto 로그 서비스 | 로그 종류별 보관 일수, 새 요금은 저장 무제한·1년 보관 기본(장비 수 상한) [R] | 용량 대신 장비 수로 묶음 |
| Check Point Infinity | 기본 90일, 180·365일 연장(별도) [S] | 고정 기간 + 연장 상품 |
| **Clips** | 원본 카테고리별(traffic 90일, threat·ddos 180일, metrics 30일), **롤업 1분 30일·1시간 400일·1일 1,830일**(storage.properties). 원본 아카이브·외부 장기 보관은 ⏳ | 오래 보는 화면은 롤업에서 답한다(SC-N1) — 레이크의 "요약해서 오래" 생각을 처음부터 구조로 가짐 |

### 3.3 탐지·상관

| 제품 | 방식 | 특징 |
|---|---|---|
| Splunk ES 8 | 이벤트 탐지 → finding → 개체·위험·ATT&CK로 묶는 탐지 [S] | 경보 대신 위험을 쌓는다 |
| QRadar | CRE 규칙 + 빌딩 블록, 이상·임계·행위(계절성) 규칙 [R][S] | 행위 규칙은 첫 주기에 경보하지 않는다 |
| Elastic | 7종(순서·새 값·ML 포함) [S] | "새 값" 규칙이 처음 본 것 탐지 |
| Sentinel | 예약·NRT·Fusion·이상 [S] | 거의 실시간(약 1분) 규칙 |
| Palo Alto 장비 | 상관 객체(패턴 + 창 + 증거) [R] | 장비 안 판정 "침해 호스트" |
| Check Point | 상관 장치(진행 중 사건이 로그를 흡수) [R] | 상태를 가진 사건 |
| **Clips** | 단계 1: 조사 화면의 단계 잇기·스캔·처음 본 것(화면 계산, 상태 없음). 단계 2: realtime 룰(IR 공유 — 검색·탐지·전송이 같은 조건 언어), 주기 쿼리 룰, 상태 모델 | **조건 언어 하나(IR)를 검색·탐지·전송이 공유** — 같은 조건을 세 번 만들지 않는다 |

### 3.4 위험 점수·우선순위

| 제품 | 점수 | 설명 가능성 |
|---|---|---|
| Splunk | 개체별 위험 합(24시간 > 100 등), 0~100 개체 점수(8.3) [R][S] | 위험 이벤트 목록으로 근거 |
| QRadar | 사건 크기 = 관련성·심각도·신뢰도 [R] | 크기 그래프로 분해 |
| Elastic | 0~100, 자산 중요도 가중 [R] | 입력 경보 목록 |
| Sentinel | UEBA 조사 우선순위 0~10 [R] | 이상 근거 |
| **Clips** | 0~100, 항목 7개(고위험·탐지만·여러 장비·넓게 두드림·처음 봄·허용으로 이어짐·DDoS 관여), 가중치는 콘텐츠 상수(RK1, SC2-D3) | **항목별 기여를 늘 보인다**(SC2-R5). 저장·감쇠는 ⏳ |

### 3.5 화면과 상호작용

| 제품 | 클릭 | 구성 |
|---|---|---|
| Kibana·Elastic | 클릭 = 화면 전체 필터(알약), 값 메뉴, 개체 옆 패널 [R] | 기능별 페이지 + 원천별 대시보드 |
| Splunk | 토큰(제자리) / 링크 이동(새 탭 선택), 필드 동작 메뉴 [R] | 대시보드 탭(10.x) |
| Sentinel | 선택 → 매개변수 → 다시 읽기, 문맥 창 [R] | 통합 문서 탭 |
| Palo Alto ACC | 위젯 필터 → 전역 승격·부정 [R] | **주제 탭 한 화면** |
| FortiView | 두 번 눌러 차원별로 파고들기 [R][S] | 주제별 대시보드 |
| **Clips** | 클릭 = 제자리 거르기(되돌리기) + 메뉴 + 옆 패널, 이동은 고를 때만(SC2-D19~D21) | **Monitor 한 화면 + 탭(첫 탭 통합 → 장비 유형)**, Dashboard 유형 고르개, Analysis 개체 중심(SC2-D15~D18) |

### 3.6 DDoS 분석

| 기법 | 쓰는 곳 | Clips |
|---|---|---|
| 공격 목록 + 수명 주기(진행 중·끝, 시작·지속·최고·유형) | Arbor·Akamai·Cloudflare·Radware [R][S] | ✅ 공격 단위 행(원천 `attacks`) |
| 전체·차단·통과 나눔 + 발동 임계선 | Azure·Cloudflare [R] | ✅ 통과 vs 차단(M-DD7) / 임계선은 단위 확인 뒤(명세 v2 §9.4) |
| 임계 대비 % | Arbor [R] | ◐ DL2(단위 확정 뒤) |
| 평시 기준선 | Azure·Akamai·Cloudflare·Radware [R][S] | ✅ 기준선 띠(BL2) — 화면 표시용(방어용 아님) |
| 공격 중 주기 보고 + 사후 요약 | Azure [R] | ✅ 전·중·후 비교(DL1) / 자동 보고서 ⏳ |
| 데이터 품질 주의(최고치는 집계 단위마다 다름, 없음 ≠ 0) | Azure·Cloudflare [R] | ✅ 상태 표시 규칙(화면 설계 §8) |

---

## 4. SaaS 특성

> 쉬운 요약: SaaS로 파는 제품은 **무엇을 기준으로 돈을 받는지**(하루 수집량, 계산 자원, 장비 수, 보호 IP)와 **얼마나 오래 두는지**,
> **데이터가 어느 나라에 있는지**가 핵심이다. Clips는 사내 어플라이언스가 먼저라 바로 쓰지 않지만, 나중 SaaS 판(architecture §2 Cloud)을 위해 정리했다.

### 4.1 요금 모델 (공개 자료 기준, 2026-12-09)

| 제품 | 요금 기준 | 공개 숫자 |
|---|---|---|
| Splunk Cloud | 수집량(GB/일) · **작업량(SVC 계산 단위)** · 활동 기반, 일 사용량 초과는 달에 5번까지 허용 [R]. SOAR는 좌석 [S] | 목록 가격 비공개("영업 문의") |
| QRadar(사내) | 사용량: **EPS + FPM**(초당 이벤트·분당 흐름) / 엔터프라이즈: 관리 가상 서버(MVS) 단위, 구독 또는 영구 [R] | 비공개 |
| Elastic Serverless Security | **수집 GB + 보관 GB-월**(정규화 뒤·압축 전 기준) [R][S] | Essentials 수집 $0.09/GB~·보관 $0.017/GB-월~, Complete $0.11/GB~·$0.019/GB-월~ (2025-11-01부터) [R]. 엔드포인트 요금은 2026-03-23부터 없음 [R] |
| Elastic Cloud Hosted | 자원 기반(월 종량·선불) [S] | "최저" 월 $99(Standard)~$184(Enterprise), 120 GB·2존 구성 기준 [S] |
| Microsoft Sentinel | 분석 계층 GB 종량 또는 **약정 계층 100~50,000 GB/일**(종량 대비 최대 52% 절감, 내리기는 31일마다) + 레이크(수집·저장 GB-월·스캔 GB·노트북 vCore-시간) [R] | 가격은 지역별(페이지에 고정 숫자 없음). 무료 체험 10 GB/일 31일 [R] |
| FortiAnalyzer Cloud | **장비 단위 구독** + GB/일 추가(+5·+50·+500) [R] | 비공개 |
| FortiSIEM | 장비 + EPS(3분 평균) [S] | 비공개 |
| Palo Alto 로그 서비스 | 새 모델: **TB 크기 없이 장비 수 상한**, 저장 무제한·1년 보관 기본(2024-10 이후 활성 라이선스) [R] | 비공개 |
| Cortex XSIAM | 기본 수집 층 + 등급, 분석 층은 GB/일(최소 100 GB/일), 기본 보관 31일 [S] | 비공개 |
| Check Point Infinity Events | 구독, 보관 연장 별도(90일 → 6개월·1년) [S] | 비공개 |
| Akamai Prolexic | 비공개 [?] | – |
| Cloudflare Magic Transit | Enterprise 계약 [R] | 비공개. DDoS 보호 자체는 "무제한·무과금" [R] |
| Azure DDoS Protection | Network Protection: 월 고정(공인 IP 100개 포함, 넘으면 개당), IP Protection: **보호 IP당 월 $199**(730시간 기준) [R] | Network Protection 금액은 페이지에 "$-/month"로 표시 [R] |
| Radware Cloud | 비공개, 클라우드 마켓 판매 [S] | – |

### 4.2 운영 특성

| 제품 | 테넌시 | 지역·데이터 위치 | 인증 | 갱신 | 마켓·콘텐츠 | API 제한 | 사내·혼합 |
|---|---|---|---|---|---|---|---|
| Splunk Cloud | 고객별 스택 [R][?] | AWS(가장 넓음)·GCP·Azure, 고른 지역에 머묾, 여러 지역은 여러 구독 [R] | SOC 2 Type II, ISO 27001, FedRAMP Moderate·High(GovCloud), DoD IL5, HIPAA, IRAP, ISMAP, PCI DSS v4.0 [R] | 월 최대 2회 점검, 14일 전(보안 7일 전) 알림 [R] | Splunkbase | 인덱스·동시 검색·예약 검색 수 상한 공개, REST 속도 숫자 미공개 [R] | Splunk Enterprise(사내) |
| QRadar | 도메인·테넌트(MSSP) [S] | (SaaS 종료) | (SaaS 종료) | 7.5 UP1~UP16, 7.6 (2026-06-30) [R] | X-Force App Exchange [S] | – | **사내·클라우드 마켓 BYOL만** [R] |
| Elastic | Serverless 프로젝트별, Spaces [R] | AWS·GCP·Azure GA [S] | Serverless: SOC 2 Type 2, ISO 27001/27017/27018/27701, PCI-DSS, HIPAA, CSA STAR. FedRAMP High는 Cloud Hosted(GovCloud) [S] | 지속 배포 [?] | 공개 규칙 저장소 | – | 자체 설치 |
| Sentinel | Azure 작업 영역, Lighthouse로 여러 테넌트 [R] | 작업 영역 지역에 저장, 처리는 EU·이스라엘·그 외 미국. **레이크가 한국 중부·남부 포함**(2026-09 내장 레이크) [R] | Azure 인증을 따름 [?] | Azure 포털 지원 2027-03-31 종료 → Defender 포털 [R] | 콘텐츠 허브 | – | **없음**(수집기만 사내) |
| FortiAnalyzer Cloud | 계정당 인스턴스 [R] | 포털에서 지역 선택(도쿄·프랑크푸르트 등, 현재 목록 미확인) [S] | 미확인 | – | FortiGuard 구독 | – | 하드웨어·VM |
| Palo Alto 로그 서비스 | 테넌트 | 미국·유럽 여러 나라·일본·인도·이스라엘·사우디·중국·FedRAMP [S] | 미확인 | 2025-03 새 요금으로 자동 이전 [R] | XSOAR 마켓 [?] | – | 장비 내장 ACC |
| Check Point Infinity | Infinity Portal 테넌트, MSP 교차 보기 [R] | 미확인 | "규제 준수" 문구뿐 [R] | – | – | – | SmartEvent(사내) |
| Azure DDoS | Azure 테넌트 [R] | Azure 지역 | Azure 인증 [?] | – | – | – | 없음 |

### 4.3 Clips에 주는 뜻

| 관찰 | Clips 판단 |
|---|---|
| 대형 SIEM이 SaaS로 옮겼다. Sentinel은 사내 판이 없고, QRadar는 SaaS를 매각하고 사내판만 남았다 [R] | **사내 어플라이언스 먼저**가 맞다. 망 분리·공공 고객은 데이터를 밖에 둘 수 없다. 같은 바이너리로 나중에 SaaS(architecture §2) |
| 요금 기준이 하루 수집량(GB) → 계산 자원(SVC) → 장비 수(Palo Alto)로 다양해졌다 | 어플라이언스는 **장비 수·EPS 등급**(하드웨어 프로파일 S/M/L)이 자연스럽다. SaaS 판을 만들면 우리 장비 고객에게는 장비 수 기준이 단순하다(검토 후보, 결정 아님) |
| 계층 저장(요약해서 오래)이 표준이 됐다 | 롤업 보관 1일 1,830일로 이미 같은 구조. 원본 아카이브·외부 장기 보관(⏳)을 단계 2에 넣는다 |
| 데이터 위치가 지역별로 고정된다(여러 지역 = 여러 구독) | 테넌트 모델(ADR-0002: tenant·site)은 사내·SaaS 모두 같다. SaaS 판은 지역별 배포 단위가 필요(단계 2 이후) |
| 인증(SOC 2·ISO 27001 등)이 SaaS 판매 조건이다 | SaaS 판을 할 때의 일. 사내판은 감사로그(ADR-0006)·권한(ADR-0003)·비밀 미노출 규칙이 기본 |
| 콘텐츠를 구독으로 꾸준히 공급한다(ESCU, FortiGuard, 콘텐츠 허브) | 콘텐츠 팩을 **장비 로그 정의와 함께 갱신**하는 판 관리가 필요(⏳ 검토) |

---

## 5. Clips 시사점

> 쉬운 요약: 가져올 것은 "정규화·계층 저장·설명 가능한 점수·제자리 조사·표준 내보내기", 일부러 안 할 것은 "범용 SIEM 경쟁·자체 SOAR 엔진·ML UEBA·방어 서비스"다.
> 이유는 한 가지: Clips의 차별점은 **우리 장비를 가장 잘 아는 관제**이고, 사내 어플라이언스에서 가볍고 빠르게 돌아야 한다.

### 5.1 가져온다 (이미 들어갔거나 들어갈 것)

| 무엇 | 어디서 배웠나 | Clips에서 | 상태 |
|---|---|---|---|
| 수신 때 공통 스키마로 정규화 | ECS·ASIM·DSM, QRadar의 OCSF 내보내기 | OCSF(ADR-0011) + 장비 칸 | ✅ |
| 요약해서 오래(계층 저장) | Sentinel 레이크, Splunk DDAS/DDAA, Elastic frozen | 롤업 1분·1시간·1일, Dashboard·Monitor는 롤업에서만 | ✅ |
| 기준선·처음 본 것·스캔 탐지 | QRadar 행위 규칙, SSE·UEBA 처음 본 것, Splunk 스캔 패널 | BL·NW·BH(화면 계산, 엔진 변경 최소) | ✅ v2 |
| 설명 가능한 위험 점수 | Splunk RBA, QRadar 크기, Elastic 위험 | RK1(항목별 기여 표시) | ✅ v2 |
| 개체 한 장 보기·옆 패널·제자리 거르기 | Elastic 옆 패널·알약, Kibana, ACC 전역 필터, Sentinel 문맥 창 | EN·SC2-D19~D21 | ✅ v2 |
| 주제 탭 한 화면 | Palo Alto ACC, FortiView | Monitor 보안 관제 탭(통합 → 유형) | ✅ v2 |
| DDoS 공격 수명 주기·통과 vs 차단·전중후 | Arbor·Azure·Cloudflare·Akamai | 공격 단위 행, M-DD7, DL1~DL4 | ✅ v1·v2 |
| 조건 언어 하나를 검색·탐지·전송이 공유 | (여러 제품이 탐지·검색 언어를 나눠 고생하는 것의 반대) | IR(spec/ir) | ✅ 구조 |
| 표준 내보내기(CEF·LEEF·OCSF·Syslog, SIEM으로) | 모든 제품이 서로 연동 | forwarder(S7) | ⏳ |
| 탐지 룰 팩 + 과거 데이터로 시험 | ESCU·Detection Studio·Sigma | 룰 팩·시뮬레이션(S5) | ⏳ |
| 사건·처리 이력 | Offense, Cases, 통합 사건 대기열 | clips_event 인시던트 | ⏳ |
| 연동 API(외부 SOAR가 호출, 차단 요청) | Splunk·Sentinel·XSIAM 연동 | S8 REST + 승인 정책 | ⏳ |
| AI 비서(권한 위임, MCP 같은 도구 호출) | Sentinel MCP, Elastic Agent Builder, Splunk 분류 에이전트 | S9 | ⏳ |

### 5.2 일부러 하지 않는다

| 무엇 | 이유 |
|---|---|
| 범용 SIEM으로 수백 가지 타사 연동 경쟁 | 우리 강점은 우리 장비 지식. 타사 로그는 로그 유형 등록(J5)·표준 형식으로 받되, 연동 수 경쟁은 하지 않는다 |
| 자체 SOAR 플레이북 엔진 | 고객은 이미 SOAR를 쓰거나 안 쓴다. API(S8)·Webhook·차단 요청으로 붙는 쪽이 가볍다. 장비 차단은 우리 커넥터(ADR-0004)가 승인 정책과 함께 |
| ML 기반 UEBA·사용자 행위 학습 | 어플라이언스 자원과 설명 가능성. 대신 통계 기준선(가운데값·MAD)과 처음 본 것 — 운영자가 이유를 읽을 수 있다 |
| EDR·CSPM 같은 다른 제품군 | 범위 밖. EPP·ATP는 우리 장비 로그로만 본다 |
| DDoS 방어 서비스·세정 센터·대응 조직 | 방어는 장비가 한다. Clips는 장비 로그로 **보이게** 한다 |
| 데이터 레이크·노트북 | 사내 어플라이언스 자원. 장기 보관은 원본 아카이브 + 외부 전송(⏳)으로 |
| 콘텐츠 마켓 | 콘텐츠는 장비 로그 정의와 함께 우리가 판 관리한다(생성기 검사). 사용자 편집은 단계 2 |

### 5.3 더 볼 것

| 항목 | 왜 |
|---|---|
| Sigma 규칙을 IR로 번역 | QRadar가 지원 — 룰 팩을 처음부터 만들지 않아도 된다(S5 설계 때) |
| 장비가 이미 하는 위협 정보 일치 로그 매핑(C&C·블랙리스트) | FortiGuard IOC처럼 "되돌아 일치"의 출발점, 매핑만으로 된다(명세 v2 §9 유형 1) |
| 콘텐츠 구독형 갱신 | Outbreak·ESCU처럼 새 공격 콘텐츠를 꾸준히 — 어플라이언스는 오프라인 갱신 파일 |
| SaaS 판 요금 기준 | 장비 수 기준(Palo Alto 새 모델)이 우리 고객에게 단순한지 — 사업 결정 |

---

## 부록. 출처 (2026-12-09 접속)

[R] 직접 읽음, [S] 검색 요약만. 화면 기법·상호작용 출처는 [security-content-v2.md](../spec/security-content-v2.md) 부록 B(B1~B47)와 [security-boards-design.md](../ui/security-boards-design.md) 부록 I(I-1~I-18)에도 있다.

### SIEM

| # | 출처 | |
|---|---|---|
| 1 | Splunk Cloud Platform Service Details v10.7 — https://help.splunk.com/en/splunk-cloud-platform/get-started/service-terms-and-policies/10.7/information-about-the-service/splunk-cloud-platform-service-details | R |
| 2 | Licensing for Splunk ES 8.8 — https://help.splunk.com/en/splunk-enterprise-security-8/user-guide/8.8/introduction/licensing-for-splunk-enterprise-security | R |
| 3 | Splunk Enterprise Security product page — https://www.splunk.com/en_us/products/enterprise-security.html | R |
| 4 | Splunk ES 8.0 release notes — https://docs.splunk.com/Documentation/ES/8.0.0/RN/NewFeatures | S |
| 5 | Splunk Lantern, ES 8.3 Premier — https://lantern.splunk.com/Security_Use_Cases/Advanced_Threat_Detection/What's_new_in_Splunk_Enterprise_Security_8.3_Premier | S |
| 6 | Splunk security pricing FAQ — https://www.splunk.com/en_us/products/pricing/faqs/cyber-security.html | S |
| 7 | About Splunk Security Essentials — https://help.splunk.com/en/splunk-enterprise-security-8/security-essentials/use-splunk-security-essentials/3.8/introduction/about-splunk-security-essentials | S |
| 8 | Splunk ES 7.3 Default risk incident rules — https://help.splunk.com/en/splunk-enterprise-security-7/risk-based-alerting/7.3/identify-threat/default-risk-incident-rules-in-splunk-enterprise-security | R |
| 9 | Palo Alto Networks End-of-Life Summary — https://www.paloaltonetworks.com/services/support/end-of-life-announcements/end-of-life-summary | R |
| 10 | PANW closes acquisition of IBM's QRadar SaaS assets — https://www.paloaltonetworks.com/company/press/2024/palo-alto-networks--closes-acquisition-of-ibm-s-qradar-saas-assets | S |
| 11 | IBM QRadar SIEM pricing — https://www.ibm.com/products/qradar-siem/pricing | R |
| 12 | IBM QRadar SIEM product page — https://www.ibm.com/products/qradar-siem | R |
| 13 | What's new in QRadar 7.5.0 — https://www.ibm.com/docs/en/SS42VS_7.5/com.ibm.qradar.doc/c_qradar_ov_whats_new_750.html | R |
| 14 | Announcing IBM QRadar 7.6.0 (2026-06-30) — https://community.ibm.com/community/user/blogs/ashish-kothekar/2026/06/30/announcing-ibm-qradar-760-the-biggest-qradar-relea | R |
| 15 | JSA offense prioritization — https://networkingdocs.hpe.com/documentation/us/en/software/jsa7.5.0/jsa/topics/concept/jsa-user-offense-prioritization.html | R |
| 16 | Elastic Serverless Security pricing — https://www.elastic.co/pricing/serverless-security | R |
| 17 | Elastic Security docs — https://www.elastic.co/docs/solutions/security | R |
| 18 | Elastic rule types — https://www.elastic.co/docs/solutions/security/detect-and-alert/rule-types | S |
| 19 | Elastic entity risk scoring — https://www.elastic.co/docs/solutions/security/advanced-entity-analytics/entity-risk-scoring | R |
| 20 | Elastic data tiers — https://www.elastic.co/docs/manage-data/lifecycle/data-tiers | S |
| 21 | Elastic Cloud Hosted pricing — https://www.elastic.co/pricing/cloud-hosted | S |
| 22 | Elastic Serverless certifications — https://www.elastic.co/blog/elastic-cloud-serverless-aws-azure-gcp-certifications | S |
| 23 | elastic/detection-rules — https://github.com/elastic/detection-rules | S |
| 24 | Microsoft Sentinel billing — https://learn.microsoft.com/azure/sentinel/billing | R |
| 25 | Microsoft Sentinel data lake overview — https://learn.microsoft.com/azure/sentinel/datalake/sentinel-lake-overview | R |
| 26 | Sentinel log retention tiers — https://learn.microsoft.com/en-us/azure/sentinel/log-plans | R |
| 27 | Sentinel in the Defender portal — https://learn.microsoft.com/en-us/azure/sentinel/microsoft-sentinel-defender-portal | R |
| 28 | Sentinel geographical availability and data residency — https://learn.microsoft.com/en-us/azure/sentinel/geographical-availability-data-residency | R |
| 29 | Microsoft Sentinel pricing — https://www.microsoft.com/en-us/security/pricing/microsoft-sentinel/ | R |
| 30 | Sentinel UEBA reference — https://learn.microsoft.com/en-us/azure/sentinel/ueba-reference | R |
| 31 | Sentinel threat detection — https://learn.microsoft.com/azure/sentinel/threat-detection | S |

### 장비 회사 관제

| # | 출처 | |
|---|---|---|
| 32 | FortiAnalyzer product page — https://www.fortinet.com/products/management/fortianalyzer | R |
| 33 | FortiAnalyzer Cloud Licensing — https://docs.fortinet.com/document/fortianalyzer-cloud/7.6.6/cloud-deployment/216561 | R |
| 34 | FortiAnalyzer 8.0 predefined alert handlers — https://docs.fortinet.com/document/FortiAnalyzer/8.0.0/administration-guide/778986/predefined-basic-alert-handlers | S |
| 35 | FortiAnalyzer 7.4.2 Outbreak Alerts — https://docs.fortinet.com/document/fortianalyzer/7.4.2/administration-guide/658619 | S |
| 36 | FortiSIEM Licensing Guide — https://docs2.fortinet.com/document/fortisiem/7.5.0/licensing-guide | S |
| 37 | FortiAnalyzer 7.0 Viewing FortiView — https://docs.fortinet.com/document/fortianalyzer/7.0.0/administration-guide/570191 | R |
| 38 | Strata Logging Service License — https://docs.paloaltonetworks.com/strata-logging-service/activation-and-onboarding/license-overview | R |
| 39 | SLS supported regions — https://docs.paloaltonetworks.com/strata-logging-service/administration/overview/supported-regions | S |
| 40 | ACC widget descriptions — https://docs.paloaltonetworks.com/ngfw/administration/monitoring/use-the-application-command-center/widget-descriptions | R |
| 41 | Interact with the ACC — https://docs.paloaltonetworks.com/ngfw/administration/monitoring/use-the-application-command-center/interact-with-the-acc | R |
| 42 | Correlation Object — https://docs.paloaltonetworks.com/pan-os/10-2/pan-os-admin/monitoring/use-the-automated-correlation-engine/automated-correlation-engine-concepts/correlation-object | R |
| 43 | Cortex XSIAM license plan — https://docs-cortex.paloaltonetworks.com/r/Cortex-XSIAM/Cortex-XSIAM-Documentation/Understand-the-Cortex-XSIAM-license-plan | S |
| 44 | Cortex XDR license plans — https://docs-cortex.paloaltonetworks.com/r/Cortex-XDR/Cortex-XDR-3.x-Documentation/Understand-Cortex-XDR-license-plans | S |
| 45 | Check Point Infinity Events — https://www.checkpoint.com/infinity/events/ | R |
| 46 | Check Point XDR/XPR — https://www.checkpoint.com/infinity/xdr-xpr/ | R |
| 47 | XDR/XPR Admin Guide, Events Logs — https://sc1.checkpoint.com/documents/Infinity_Portal/WebAdminGuides/EN/XDR-XPR-Admin-Guide/Content/Common-Topics/Events-Logs.htm | S |
| 48 | Check Point R82 Event Analysis — https://sc1.checkpoint.com/documents/R82/WebAdminGuides/EN/CP_R82_LoggingAndMonitoring_AdminGuide/Content/Topics-LMG/Event-Analysis.htm | R |
| 49 | Check Point R81 Widgets — https://sc1.checkpoint.com/documents/R81/WebAdminGuides/EN/CP_R81_LoggingAndMonitoring_AdminGuide/Topics-LMG/Widgets.htm | R |

### DDoS

| # | 출처 | |
|---|---|---|
| 50 | NETSCOUT Arbor Cloud — https://www.netscout.com/product/arbor-cloud | R |
| 51 | NETSCOUT Arbor Sightline — https://www.netscout.com/product/arbor-sightline | R |
| 52 | NETSCOUT Arbor Edge Defense — https://www.netscout.com/product/arbor-edge-defense | R |
| 53 | Arbor SP REST API Cookbook — https://arbor.github.io/sp-rest-api-cookbook/sp-rest-api-tutorial.html | R |
| 54 | NETSCOUT Managed Object Misuse Detection — https://www.netscout.com/blog/managed-object-misuse-detection-key-mitigating-carpet-bombing | R |
| 55 | Akamai Prolexic — https://www.akamai.com/products/prolexic-solutions | R |
| 56 | Akamai Prolexic summary dashboard — https://techdocs.akamai.com/edge-dns/docs/prolexic-summary-dashboard | R |
| 57 | Akamai SLA (Texas DIR contract, 2025-07) — https://www.carahsoft.com/buy/slg-contracts/txdir/5687-sla/docFileDownload/449140/07686686-ac6a-4bff-ba95-9d4cbf2a6f67 | S |
| 58 | Cloudflare Magic Transit — https://developers.cloudflare.com/magic-transit/about/ | R |
| 59 | Cloudflare DDoS Protection — https://developers.cloudflare.com/ddos-protection/about/ | R |
| 60 | Cloudflare Network Analytics — https://developers.cloudflare.com/analytics/network-analytics/ | R |
| 61 | Cloudflare Network Analytics main dashboard — https://developers.cloudflare.com/analytics/network-analytics/understand/main-dashboard | R |
| 62 | Azure DDoS Protection overview — https://learn.microsoft.com/en-us/azure/ddos-protection/ddos-protection-overview | R |
| 63 | Azure DDoS Protection pricing — https://azure.microsoft.com/en-us/pricing/details/ddos-protection/ | R |
| 64 | Azure DDoS monitoring data reference — https://learn.microsoft.com/en-us/azure/ddos-protection/monitor-ddos-protection-reference | R |
| 65 | Cisco Secure Cloud DDoS Protection (Radware 기반) — https://cisco.com/c/en/us/products/collateral/security/cloud-ddos-sb.html | R |
| 66 | Radware DefensePro X cloud-augmented (2026) — https://www.radware.com/newsevents/pressreleases/2026/radware-introduces-cloud-augmented-protection-for-defenseprox/ | S |
| 67 | Radware 6 SLA metrics — https://www.radware.com/blog/security/6-must-have-sla-metrics/ | S |

확인하지 못한 것: Radware 공식 페이지(자동 접근 차단 — Cisco 재판매 문서·검색 요약으로만), Cloudflare·Akamai 인증·가격, FortiAnalyzer Cloud 현재 지역 목록, Sentinel·Elastic Serverless 인증 증명 페이지, 사내 ES 8.x에서 SOAR(Cloud) 필요 여부, QRadar 사내 SOAR 판매 여부. 인용 전 최신 공식 페이지를 다시 확인한다.
