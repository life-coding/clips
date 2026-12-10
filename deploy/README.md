# deploy — clips-deploy

| 경로 | 내용 | 시기 |
|---|---|---|
| `compose/` | 개발·테스트용 ClickHouse, PostgreSQL | 기반 F5 |
| `packaging/`, `systemd/`, `profiles/`, `docker/`, `helm/` ... | 배포물 | 단계 2 |

스키마가 바뀐 빌드로 server·ingest를 바꿀 때는 ClickHouse DDL을 다시 적용한다 — [compose/README.md](compose/README.md)
"스키마가 바뀐 빌드로 바꿀 때"(설정 `data.store.clickhouse.apply-ddl=true` 또는 `create.sql` 손으로).
