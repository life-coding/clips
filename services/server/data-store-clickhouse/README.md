# data-store-clickhouse

ClickHouse 저장(`StoreWriter`, 이름 `clickhouse`)과 조회(`ClickHouseEngine`). 작업 문서: [F9](../../../docs/plan/tasks/F9.md).

지금 들어 있는 것: **DDL 생성기**(`dev.clipsplatform.data.store.clickhouse.ddl`). 생성물과 테이블 설명은
[schema/ddl/clickhouse/README.md](../../../schema/ddl/clickhouse/README.md).

## 테스트

| 명령 | 무엇 | ClickHouse |
|---|---|---|
| `./gradlew :services:server:data-store-clickhouse:test` | 단위 테스트. 생성물 최신성, 스키마와 컬럼 대조, 힌트 검사 | 필요 없다 |
| `./gradlew :services:server:data-store-clickhouse:integrationTest` | 통합 테스트. `clips_f`에 DDL을 만들고 넣고 지운다 | 공유 ClickHouse (deploy/compose) |

통합 테스트는 JUnit 태그 `clickhouse`로 가른다. `test`(그리고 `./gradlew build`, CI)는 이 태그를 **빼므로**
ClickHouse 없이 돈다. `integrationTest`만 이 태그를 넣는다.

접속 정보는 환경 변수로만 받는다(빌드 파일·시스템 속성에 비밀번호를 적지 않는다).

```bash
export CLICKHOUSE_URL=http://127.0.0.1:18123     # 생략하면 이 값
export CLICKHOUSE_USER=clips_dev                 # deploy/compose/.env 의 값
export CLICKHOUSE_PASSWORD=...                   # deploy/compose/.env 의 값
./gradlew :services:server:data-store-clickhouse:integrationTest
```

DB는 `clips_f`로 고정이다(deploy/compose/README.md §3). 테스트는 시작할 때 `drop.sql`, 끝날 때 다시
`drop.sql`을 돌리므로 `clips_f`의 이 테이블들을 지운다 — 다른 흐름의 DB는 건드리지 않는다.
