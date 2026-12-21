# spec/interfaces — 저장·조회 인터페이스 v0

> 상태: **v0** (작업 F4).

저장소를 바꿔 끼울 수 있게 하는 두 경계다. 이 경계가 있어야 ClickHouse와 Lucene을
**같은 조건으로** 비교할 수 있다 (docs/architecture.md §5.3).

| 파일 | 경계 | 선언 | 구현 |
|---|---|---|---|
| [store-writer.md](store-writer.md) | Journal 배치 → 저장소 | C 흐름의 소비자 런너가 호출 | F(`store-clickhouse`), G(`store-lucene`) |
| [realtime-alerting.md](realtime-alerting.md) | **S24.** realtime ↔ server 알람: 룰 적재(long-poll 스냅샷), 발동 넘김, 룰 상태. 본문 모양은 [alerting.yaml](../openapi/alerting.yaml) `internal` 경로 | R(realtime)이 부르고 H(server)가 연다 | R, H |
| [query-engine.md](query-engine.md) | IR → 검색·집계·건수 | H(`services/server/data-query`) | F(`ClickHouseEngine`), G(`LuceneEngine` — 원격 어댑터, §9·[remote-query.yaml](../openapi/remote-query.yaml)), H(`InMemoryQueryEngine`) |

규칙:

- 여기서는 **시그니처와 규약만** 정한다. 구현 모듈은 각 흐름이 만든다.
- 저장소 고유 개념(SQL, Lucene 문법, 인덱스 이름, 병합)이 경계를 넘어오면 안 된다.
- 두 파일의 엔진 이름(`clickhouse`, `lucene`)은 같은 값 공간이다.
  `StoreWriterInfo.name` = `QueryEngine.name()` = `spec/openapi/data-query.yaml`의 `EngineName`.
- 패키지 루트 `dev.clipsplatform`는 임시값이다 (AGENTS.md §2).
- 바꿔야 하면 구현을 멈추고 `spec/` 단독 PR로 먼저 제안한다 (AGENTS.md §5.4).
