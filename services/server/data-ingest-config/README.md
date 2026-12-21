# data-ingest-config — 수신 설정의 단일 기준

리스너·사용자 장비 유형·로그 유형 활성판·설정 리비전을 PostgreSQL `data` 스키마에 두고, 장비 대장과 묶어 번호 붙은 스냅샷을 ingest에
내준다. 작업 문서: [H9](../../../docs/plan/tasks/H9.md). 명세: [ingest-config.md](../../../docs/spec/ingest-config.md) §4.4·§4.5·§4.7,
계약: [ingest-config.yaml](../../../spec/openapi/ingest-config.yaml).

| 클래스 | 하는 일 |
|---|---|
| `IngestConfig` | 조립 한 곳: device·data 마이그레이션 → 콘텐츠 팩 → 리비전 초기화(+ 첫 기동 씨앗·기본 리스너) → LISTEN |
| `ConfigRevisions` | `ConfigChangeLog` 구현. 머리 행 `FOR UPDATE`로 모든 설정 쓰기를 한 줄로 세운다. 다음 값 = max(지금, 바닥) + 1, 같은 트랜잭션에서 `pg_notify('data_ingest_config', <리비전>)`. 기록은 최근 1,000개 |
| `RevisionSignal`, `RevisionWatcher` | server 안 신호. 커밋 직후 바로, 다른 server의 커밋은 LISTEN으로, 놓친 알림은 3초마다 머리 행을 읽어 메운다 |
| `ConfigSnapshots`, `CanonicalJson` | REPEATABLE READ 한 번으로 전체 스냅샷, RFC 8785 정규화 + SHA-256 `digest`. 리비전·instance마다 캐시 |
| `InternalConfigApi` | `GET /internal/config/snapshot`(long-poll ≤60초, 304, 되돌린 DB의 `X-Config-Revision-Reset`), `POST /internal/config/applied` |
| `ApplyReports` | ingest마다 마지막 보고(메모리, 64개 상한) |
| `Listeners`, `DeviceTypes`, `ReferenceCatalog`, `LogTypeStore` | 리스너 저장, 사용자 장비 유형(1000+), 장비 대장의 참조 검사 구현, 로그 유형 읽기(후보 연결·활성 묶음) |
| `SeedFile` | 첫 기동 씨앗(ingest 설정 파일의 `listeners`·`devices`). 장비 칸은 등록 API `DeviceSpec`과 같다(식별 방법 셋). 부트스트랩 표시(V3 `bootstrapped_at`)가 없을 때 한 번만 |
| `DefaultListeners` | 첫 기동 기본 리스너: syslog `udp-514`·`tcp-514`(켬), `tls-6514`(끔). 씨앗에 같은 프로토콜·포트가 있으면 건너뛴다(H26) |

## 로그 유형 등록 (H11)

| 클래스 | 하는 일 |
|---|---|
| `LogTypes` | 만들기(초안 1)·초안 저장(revision 충돌 409)·버리기·버전·적용(활성판 교체 + 묶음 저장 + 리비전 +1)·`settle`(ingest 보고로 applied, 실패면 failed + 앞 활성판으로 되돌림). 내장 로그 유형 = 콘텐츠 팩 파서 정의(읽기만) |
| `mapping.MappingDocument` | 매핑 문서 모양 검사(400 위치) |
| `mapping.MappingValidator` | 뜻 검사(issues): J5 목 규칙 + D3 컴파일러가 거절할 것(transforms.json 시각 형식, 사전 keep_raw, 분류 필드, 카테고리 하나, 칸 500개) |
| `mapping.BundleConverter` | 매핑 문서 → D3 묶음(파서 정의·log-schema·매핑·사전·field_id/module_id 대장). 로그 유형 하나 = 모듈 하나(`user_<module_id>`, `const:<logId>`) |
| `mapping.MappingContent` | OCSF 카탈로그(기존 공통·카테고리 필드 중 OCSF 경로가 있는 것), 변환 형식, 내장 사전. 원본은 `schema/`에서 빌드 때 싣는다 |
| `mapping.SampleParser`·`MappingPreview`·`MappingSuggester` | 미리보기·규칙 기반 제안(J5 목 서버와 같은 규칙·필드 이름) |

검색용 사용자 장비 칸(H13): `LogTypeFields`가 활성 묶음에서 매핑이 읽지 않는 칸을 뽑는다(질의 이름은 ingest 컴파일러와 같이
공통·카테고리·헤더 이름과 겹치면 `dev.<이름>`). `IngestConfig.fieldSource()`로 검색 필드 목록(`LayeredFieldRegistry`)과 ClickHouse
칸 위치표에 넘긴다. 리비전이 바뀔 때만 다시 읽는다.

번호 대장(`data.log_type_field`, V2): module_id는 10억부터, field_id 블록은 module_id마다 1,000개(원래 이름 base+k, raw base+500+k).
같은 칸은 버전이 바뀌어도 같은 번호다.

마이그레이션은 `db/data/`, 이력 표는 `data.ingest_config_schema_history`(data 스키마를 다른 data-* 모듈도 쓸 것이라 이름에 모듈을 붙였다).

```bash
export POSTGRES_USER=clips_dev POSTGRES_PASSWORD=...   # deploy/compose/.env 의 값
./gradlew :services:server:data-ingest-config:integrationTest   # DB clips_h9의 device·data 스키마를 지우고 다시 만든다
```
