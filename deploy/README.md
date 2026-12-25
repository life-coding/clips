# deploy — clips-deploy

| 경로 | 내용 | 시기 |
|---|---|---|
| `compose/` | 개발·테스트용 ClickHouse, PostgreSQL | 기반 F5 |
| [`packaging/`](packaging/README.md) | RPM·오프라인 설치 번들 만들기(`build-bundle.sh`), 외부 RPM 버전 고정, 설치 시험 | OP1 |
| [`install/`](install/README.md) | 장비에 깔리는 것(`clips-deploy` RPM): `clips-install`·`clips-ctl`, systemd 단위, 프로파일 S/M/L, 설정 틀 | OP1 |
| `docker/`, `helm/` ... | 다른 배포 형태 | 단계 2 |

스키마가 바뀐 빌드로 server·ingest를 바꿀 때는 ClickHouse DDL을 다시 적용한다 — [compose/README.md](compose/README.md)
"스키마가 바뀐 빌드로 바꿀 때"(설정 `data.store.clickhouse.apply-ddl=true` 또는 `create.sql` 손으로).
설치물에서는 ingest가 기동 때 `create.sql`(`data.store.clickhouse.create_ddl`)을 적용한다.
