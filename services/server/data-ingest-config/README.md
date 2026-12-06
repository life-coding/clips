# data-ingest-config — 수신 설정의 단일 기준

리스너·사용자 장비 유형·로그 유형 활성판·설정 리비전을 PostgreSQL `data` 스키마에 두고, 장비 대장과 묶어 번호 붙은 스냅샷을 ingest에
내준다. 작업 문서: [H9](../../../docs/plan/tasks/H9.md). 명세: [ingest-config.md](../../../docs/spec/ingest-config.md) §4.4·§4.5·§4.7,
계약: [ingest-config.yaml](../../../spec/openapi/ingest-config.yaml).

| 클래스 | 하는 일 |
|---|---|
| `IngestConfig` | 조립 한 곳: device·data 마이그레이션 → 콘텐츠 팩 → 리비전 초기화(+ 첫 기동 씨앗) → LISTEN |
| `ConfigRevisions` | `ConfigChangeLog` 구현. 머리 행 `FOR UPDATE`로 모든 설정 쓰기를 한 줄로 세운다. 다음 값 = max(지금, 바닥) + 1, 같은 트랜잭션에서 `pg_notify('data_ingest_config', <리비전>)`. 기록은 최근 1,000개 |
| `RevisionSignal`, `RevisionWatcher` | server 안 신호. 커밋 직후 바로, 다른 server의 커밋은 LISTEN으로, 놓친 알림은 3초마다 머리 행을 읽어 메운다 |
| `ConfigSnapshots`, `CanonicalJson` | REPEATABLE READ 한 번으로 전체 스냅샷, RFC 8785 정규화 + SHA-256 `digest`. 리비전·instance마다 캐시 |
| `InternalConfigApi` | `GET /internal/config/snapshot`(long-poll ≤60초, 304, 되돌린 DB의 `X-Config-Revision-Reset`), `POST /internal/config/applied` |
| `ApplyReports` | ingest마다 마지막 보고(메모리, 64개 상한) |
| `Listeners`, `DeviceTypes`, `ReferenceCatalog`, `LogTypeStore` | 리스너 저장, 사용자 장비 유형(1000+), 장비 대장의 참조 검사 구현, 로그 유형 읽기(후보 연결·활성 묶음) |
| `SeedFile` | 첫 기동 씨앗(ingest 설정 파일의 `listeners`·`devices`). 리비전을 한 번도 올린 적 없을 때만 |

마이그레이션은 `db/data/`, 이력 표는 `data.ingest_config_schema_history`(data 스키마를 다른 data-* 모듈도 쓸 것이라 이름에 모듈을 붙였다).

```bash
export POSTGRES_USER=clips_dev POSTGRES_PASSWORD=...   # deploy/compose/.env 의 값
./gradlew :services:server:data-ingest-config:integrationTest   # DB clips_h9의 device·data 스키마를 지우고 다시 만든다
```
