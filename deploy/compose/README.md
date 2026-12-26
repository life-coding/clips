# deploy/compose — 개발·테스트용 공유 인프라

개발과 통합 테스트에 쓰는 ClickHouse, PostgreSQL이다. 작업 문서 [F5](../../docs/plan/tasks/F5.md).

> **이 인프라는 머신 전체에서 하나만 띄운다.**
> Paseo를 쓰면 **lead 워크스페이스에서만** `paseo script start infra`로 올린다.
> 흐름별 워크스페이스에서 각자 올리면 포트와 메모리가 충돌한다 ([docs/plan.md §7.3](../../docs/plan.md)).
> 흐름별 에이전트는 **이미 떠 있는 인프라에 접속**해 자기 DB만 쓴다.

---

## 1. 올리기와 내리기

처음 한 번, `.env`를 만든다. **`.env`는 커밋하지 않는다**(저장소 루트 `.gitignore`).

```bash
cp deploy/compose/.env.example deploy/compose/.env
```

```bash
# 올리기 (두 서비스가 healthy가 될 때까지 기다린다)
docker compose -f deploy/compose/docker-compose.yml up -d --wait

# 상태
docker compose -f deploy/compose/docker-compose.yml ps

# 로그
docker compose -f deploy/compose/docker-compose.yml logs -f clickhouse

# 내리기 (데이터는 named volume에 남는다)
docker compose -f deploy/compose/docker-compose.yml down

# 내리고 데이터까지 지우기 (다시 올리면 init 스크립트가 처음부터 다시 돈다)
docker compose -f deploy/compose/docker-compose.yml down -v
```

Paseo 스크립트로도 같은 일을 한다(저장소 루트 `paseo.json`).

```bash
paseo script ls
paseo script start infra        # lead 워크스페이스에서만
paseo script start infra-down
```

`docker`가 PATH에 없으면(Docker Desktop이 `~/.docker/bin`에만 설치한 경우) 아래를 앞에 붙인다.
`paseo.json`의 스크립트에는 이미 들어 있다.

```bash
export PATH="$PATH:$HOME/.docker/bin"
```

---

## 2. 포트와 접속 문자열

**로컬에 이미 설치된 DB와 충돌하지 않게 기본 포트와 다르게 고정했다.**
포트는 `127.0.0.1`에만 바인딩한다(같은 네트워크의 다른 기기에 노출하지 않는다).

| 서비스 | 기본 포트 | **이 환경의 포트** | `.env` 키 |
|---|---|---|---|
| ClickHouse HTTP | 8123 | **18123** | `CLICKHOUSE_HTTP_PORT` |
| ClickHouse native (TCP) | 9000 | **19000** | `CLICKHOUSE_NATIVE_PORT` |
| PostgreSQL | 5432 | **15432** | `POSTGRES_PORT` |

계정과 비밀번호는 `.env`에 있다. 아래는 `.env.example`의 **개발용 가짜 값** 기준이다.

```
# ClickHouse HTTP
http://clips_dev:dev-not-a-real-password@127.0.0.1:18123/

# ClickHouse JDBC (clickhouse-java)
jdbc:ch://127.0.0.1:18123/clips_h?user=clips_dev&password=dev-not-a-real-password

# ClickHouse Go (clickhouse-go, native)
clickhouse://clips_dev:dev-not-a-real-password@127.0.0.1:19000/clips_d

# PostgreSQL JDBC
jdbc:postgresql://127.0.0.1:15432/clips_h   (user=clips_dev)

# PostgreSQL libpq / Go (pgx)
postgres://clips_dev:dev-not-a-real-password@127.0.0.1:15432/clips_d?sslmode=disable
```

CLI로 확인할 때:

```bash
# ClickHouse
curl "http://127.0.0.1:18123/?user=clips_dev&password=dev-not-a-real-password" \
  --data-binary 'SHOW DATABASES'

# PostgreSQL (컨테이너 안의 psql을 쓴다)
docker exec -it clips-dev-postgres psql -U clips_dev -d clips_h
```

---

## 3. 흐름별 DB 이름 규칙

**DB 이름 = `clips_` + 흐름 기호(소문자).** 흐름 기호는 작업 문서 ID의 접두어다(`docs/plan/tasks/<ID>.md`).
브랜치 이름에서도 바로 찾을 수 있게 아래 표를 둔다.

| 흐름 | 작업 브랜치 | **DB 이름** | 담당 디렉터리 |
|---|---|---|---|
| A. schema | `feat/schema-*` | `clips_a` | `schema/` |
| C. journal | `feat/journal-*` | `clips_c` | `journal/` |
| D. ingest-go | `feat/ingest-go-*` | `clips_d` | `ingest/go/` |
| E. ingest-java | `feat/ingest-java-*` | `clips_e` | `ingest/java/` |
| F. store-ch | `feat/store-ch-*` | `clips_f` | `services/server/data-*`, `schema/ddl` |
| G. store-lucene | `feat/store-lucene-*` | `clips_g` | `services/store-lucene/` |
| H. server-query | `feat/server-query-*` | `clips_h` | `services/server/data-query`, `services/server/app-visibility-search` |
| H9. 수신 설정 (PostgreSQL만) | `feat/server-*` | `clips_h9` | `services/server/data-ingest-config`, `services/server/app-visibility-ops` — 통합 테스트가 스키마를 지우고 만들어 `clips_h`와 나눴다(H9). B9에서 init에 더했다 |
| H30. 알람 (PostgreSQL만) | `feat/server-*` | `clips_h30` | `services/server/data-alerting` — 통합 테스트가 data·platform 스키마를 지우고 만든다. P3 PR에서 init에 더했다(CI에 DB가 없었다) |
| H32. 전송 규칙·상태 평가기 (PostgreSQL만) | `feat/server-*` | `clips_h32` | `services/server/data-forwarding` `ForwardingIT`, `services/server/data-alerting` `HealthAlarmIT` — 통합 테스트가 data·device·platform 스키마를 지우고 만든다. 두 태스크는 `mustRunAfter`로 한 줄로 돈다(구성 캐시는 `--no-parallel`이어도 태스크를 함께 돌린다) |
| H33. 주기 룰·미리보기·로그 끊김 학습 (PostgreSQL만) | `feat/server-*` | `clips_h33` | `services/server/data-alerting` `PeriodicAlarmIT` — 통합 테스트가 data·platform 스키마를 지우고 만든다 |
| H34. 알람 근거 e2e (ClickHouse + PostgreSQL) | `fix/alert-*` | `clips_h34` | bootstrap `AlertEvidenceE2eIT` — 로그 적재(ClickHouse) → 주기 룰 발동 → 근거 로그. 두 저장소에 같은 이름의 DB를 쓰고 통합 테스트가 표·스키마를 지우고 만든다 |
| H38. 보고서 (PostgreSQL만) | `feat/report-generation` | `clips_h38` | `services/server/app-visibility-report` `ReportsIT` — 통합 테스트가 visibility·platform·data 스키마를 지우고 만든다(예약·이력·작업·감사·시스템 알람) |
| OP2. 설정 백업·복원 (PostgreSQL만) | `feat/ops-*` | `clips_op2` | bootstrap `BackupRoundTripIT` — 통합 테스트가 platform·data·device·visibility 스키마를 지우고 두 번(장비 A·B) 띄운다. 이미 띄운 볼륨에는 `CREATE DATABASE clips_op2`를 손으로 한다 |
| P1. 작업 실행 (PostgreSQL만) | `feat/platform-*` | `clips_p1` | `services/server/platform-job` 통합 테스트 — platform 스키마를 지우고 만든다. 이미 띄운 볼륨에는 `CREATE DATABASE clips_p1`을 손으로 한다 |
| P3. 계정·세션 (PostgreSQL만) | `feat/platform-*` | `clips_p3` | `services/server/platform-iam`, bootstrap `AccessHttpIT` — 통합 테스트가 platform·data·device 스키마를 지우고 만든다 |
| P4. 감사 본체·조회 (ClickHouse·PostgreSQL) | `feat/audit-*` | `clips_p4` | `services/server/platform-audit` `AuditLogIT`, bootstrap `AuditHttpIT` — platform·data·device·visibility 스키마와 ClickHouse `audit_event_v2`·감사 전용 계정(`p4_audit_writer`)을 지우고 만든다. 이미 띄운 볼륨에는 두 저장소에 `CREATE DATABASE clips_p4`를 손으로 한다 |
| R1. 실시간 룰 (PostgreSQL만) | `feat/realtime-*` | `clips_r1` | `services/server/data-alerting` `RealtimeRuleSnapshotIT` — P3 PR에서 init에 더했다(CI에 DB가 없었다) |
| I. bench | `feat/bench-*` | `clips_i` | `tools/bench`, `docs/poc/` |

> B(tools)와 J(poc-console)는 DB를 직접 쓰지 않으므로 DB가 없다.
> 필요해지면 같은 규칙으로 `clips_b`, `clips_j`를 추가한다.

PostgreSQL의 각 DB 안에는 [ADR-0005](../../docs/adr/0005-postgresql-schema-separation.md)의 스키마가 들어 있다.

| 스키마 | 소유 모듈 |
|---|---|
| `platform` | `platform-*` |
| `device` | `device-*` |
| `data` | `data-*` |
| `visibility` | `app-visibility-*` |
| `policy` | `app-policy-*` (추후) |

ClickHouse는 흐름별 DB만 만들고 테이블은 만들지 않는다. 테이블·DDL·롤업은 F 흐름이 담당한다.

### 주의사항 (꼭 지킨다)

- **자기 흐름의 DB만 쓴다. 다른 흐름의 DB를 지우거나 고치지 않는다** (AGENTS.md §6).
  `DROP DATABASE`, `TRUNCATE`를 다른 흐름의 DB에 쓰지 않는다.
- 테이블을 지워야 하면 자기 DB 안에서만 한다.
- **`down -v`는 모든 흐름의 데이터를 한꺼번에 지운다.** 다른 흐름이 쓰고 있는지 확인하고 실행한다.
- 부하 테스트(I 흐름)는 다른 흐름과 겹치지 않는 시간에 한다. 같은 서버를 쓰므로 측정값이 서로 오염된다.
- 단위 테스트는 이 인프라에 의존하지 않는다. 통합 테스트만 쓴다 (AGENTS.md §6).

---

## 4. 자원 상한과 그 근거

이 머신에서 Docker에 할당된 자원은 **CPU 10개, 메모리 7.75GiB**다.
에이전트 여러 개가 같은 DB를 동시에 쓰고, 동시에 호스트에서 Gradle·Go 빌드가 돈다.
한 흐름의 무거운 쿼리가 서버를 OOM으로 떨어뜨려 다른 모든 흐름을 막는 일을 막아야 한다.

| 항목 | 값 | 근거 |
|---|---|---|
| ClickHouse 컨테이너 메모리 | **4GiB** | 저장·검색·통계가 주 검증 대상이다(docs/plan.md §13). 둘 중 많이 받아야 하는 쪽이다 |
| PostgreSQL 컨테이너 메모리 | **1GiB** | 메타데이터만 담는다. 어플라이언스 S 프로파일 배분은 0.5G(docs/architecture.md §9.2)이고, 개발 편의를 위해 그 2배를 준다 |
| **합계** | **5GiB / 7.75GiB** | 남는 **2.75GiB**는 Docker VM 커널, 이미지 레이어 캐시, 통합 테스트가 임시로 띄우는 컨테이너(Testcontainers 등) 몫이다 |
| ClickHouse CPU | 4 / 10 | 호스트의 Gradle·Go 빌드가 쓸 코어를 남긴다 |
| PostgreSQL CPU | 2 / 10 | 같은 이유 |

컨테이너 상한 **안쪽에** 다시 ClickHouse 자체 상한을 둔다. 컨테이너가 OOM kill 당해 모든 흐름이
끊기는 대신, 한도를 넘긴 **그 쿼리만** 실패하게 하는 것이 목적이다.

| 설정 | 값 | 위치 |
|---|---|---|
| `max_server_memory_usage` | 3GiB (컨테이너 상한의 75%) | `clickhouse/config/config.d/01-dev-limits.xml` |
| `max_memory_usage` (쿼리 하나) | 1GiB | `clickhouse/config/users.d/01-dev-profile.xml` |
| `max_memory_usage_for_user` | 2GiB | 같은 파일 |
| `max_concurrent_queries` | 24 | `01-dev-limits.xml` |
| mark / uncompressed 캐시 | 각 256MiB | `01-dev-limits.xml` (기본값 5GiB·8GiB는 이 환경에 맞지 않는다) |
| 로그 레벨 | `warning` | `01-dev-limits.xml` (`trace`는 디스크를 빠르게 먹는다) |

PostgreSQL 상한은 `docker-compose.yml`의 `command`에 둔다
(`shared_buffers=192MB`, `work_mem=8MB`, `max_connections=120`).

> **`max_server_memory_usage`를 바꿀 때는 `.env`의 `CLICKHOUSE_MAX_SERVER_MEMORY`를 고친다.**
> XML은 `from_env`로 그 값을 읽는다. `from_env`를 쓰는 요소에는 인라인 값을 함께 둘 수 없다
> (둘 다 있으면 서버가 기동하지 않는다).

---

## 5. 파일 구성

```
deploy/compose/
  docker-compose.yml               clickhouse, postgres 두 서비스
  .env.example                     포트·계정·자원 상한. 복사해서 .env로 쓴다
  .gitignore                       루트 .gitignore의 `.env.*`에서 .env.example만 되살린다
  clickhouse/
    config/config.d/01-dev-limits.xml   서버 메모리·동시성·로그 상한
    config/users.d/01-dev-profile.xml   쿼리 단위 메모리 상한 (default 프로파일)
    init/01-databases.sql               흐름별 DB 생성
  postgres/
    init/01-databases.sql               흐름별 DB 생성 + 각 DB에 ADR-0005 스키마 생성
    sql/schemas.sql                      스키마 생성 본문. init 스크립트가 DB마다 \i로 부른다
```

### init 스크립트가 도는 시점

둘 다 **데이터 디렉터리가 비어 있을 때만** 돈다. 즉 **첫 기동**과 **`down -v` 후 기동**이다.
이미 데이터가 있으면 건너뛴다. 두 스크립트는 **멱등**하게 썼으므로(`IF NOT EXISTS`, `\gexec` 가드)
손으로 다시 돌려도 결과가 같다.

```bash
# 손으로 다시 돌리기 (멱등)
docker exec clips-dev-clickhouse clickhouse-client --user clips_dev --password dev-not-a-real-password \
  --queries-file /docker-entrypoint-initdb.d/01-databases.sql
docker exec clips-dev-postgres psql -v ON_ERROR_STOP=1 -U clips_dev -d postgres \
  -f /docker-entrypoint-initdb.d/01-databases.sql
```

흐름을 추가할 때는 두 `init/01-databases.sql`에 DB를 추가하고 §3의 표를 갱신한다.
이미 떠 있는 서버에는 위 명령으로 반영한다(`down -v`로 다른 흐름 데이터를 지우지 않는다).

### 데이터가 저장되는 곳

호스트 경로를 직접 쓰지 않고 Docker named volume에 둔다. `down -v` 하나로 초기 상태로
돌아갈 수 있어야 하기 때문이다.

| 볼륨 | 컨테이너 경로 |
|---|---|
| `<COMPOSE_PROJECT_NAME>_clickhouse-data` | `/var/lib/clickhouse` |
| `<COMPOSE_PROJECT_NAME>_clickhouse-logs` | `/var/log/clickhouse-server` |
| `<COMPOSE_PROJECT_NAME>_postgres-data` | `/var/lib/postgresql` (PGDATA는 그 아래 `18/docker`) |

실제 호스트 경로는 `docker volume inspect clips-dev_clickhouse-data`로 본다.

### 스키마가 바뀐 빌드로 바꿀 때 — ClickHouse DDL 다시 적용 (B9)

스키마에 **카테고리·칸**이 더해진 빌드(예: A23의 `log_auth_vpn`·`log_system`·`file_malware`)로 server·ingest를 바꾸면, 이미 쓰던 DB에는
새 테이블·칸이 없다. 그대로 띄우면 질의가 모두 500이 되거나(그 테이블을 함께 훑는다 — H20에서 실제 스택이 그랬다) 저장이 RETRY를 되풀이한다.
**바꾼 빌드를 띄우기 전에(또는 띄우면서) `create.sql`을 다시 적용한다.** 모든 문이 `IF NOT EXISTS`라 몇 번 돌려도 되고, 있는 테이블과 데이터는 건드리지 않는다.

| 방법 | 어떻게 | 언제 |
|---|---|---|
| server·ingest-java가 기동할 때 | 설정 `data.store.clickhouse.apply-ddl=true`(기본 false). 그 빌드가 가진 스키마로 만든 `create.sql`을 연결을 만들 때 한 번 돌린다 — 파일이 필요 없고 빌드와 어긋날 수 없다. 문 하나라도 실패하면 기동이 멈춘다 | 개발 스택·PoC 장비. 권장 |
| ingest-go가 기동할 때 | 설정 `data.store.clickhouse.create_ddl=<create.sql 경로>`(D1부터 있음) | ingest-go를 쓸 때 |
| 손으로 | 아래 명령. DB 이름은 접속의 기본 DB로 준다(문에 DB 이름이 없다) | 기동 설정을 바꿀 수 없을 때 |

```bash
# 생성물을 쓴 빌드와 같은 커밋의 schema/ddl/clickhouse/create.sql을 쓴다. <db>는 그 스택의 DB(예: clips_b).
docker exec -i clips-dev-clickhouse clickhouse-client --user clips_dev --password "$CLICKHOUSE_PASSWORD" \
  --database <db> --multiquery < schema/ddl/clickhouse/create.sql
```

**다시 적용으로 안 되는 것:** 이미 있는 테이블의 정렬 키·타입 변경, MV 본문 변경은 `IF NOT EXISTS`가 건너뛴다. 이런 변경은 생성물 README의
"DDL이 바뀌었을 때 — 기존 데이터는 다시 만든다"([schema/ddl/clickhouse/README.md](../../schema/ddl/clickhouse/README.md) §2)를 따른다.
칸 추가는 생성물에 `ALTER TABLE … ADD COLUMN IF NOT EXISTS`가 들어 있어 다시 적용으로 따라온다.

---

## 6. 버전 고정

3rd-party 버전은 모든 배포 형태에서 같게 고정한다(docs/architecture.md §11.1).

| 구성요소 | 버전 | 어디에 적혀 있나 |
|---|---|---|
| ClickHouse | `26.10.2.103` | `.env.example`의 `CLICKHOUSE_IMAGE`. **`mise.toml`의 `clickhouse`와 같아야 한다** |
| PostgreSQL | `18.7` | `.env.example`의 `POSTGRES_IMAGE`. `mise.toml`에는 아직 없다 |

두 이미지 모두 `linux/arm64`와 `linux/amd64` 매니페스트가 있다(Apple Silicon에서 그대로 돈다).

---

## 7. 자주 겪는 문제

| 증상 | 원인과 해결 |
|---|---|
| `docker: command not found` | `export PATH="$PATH:$HOME/.docker/bin"` |
| `CLICKHOUSE_PASSWORD ... is required` | `.env`가 없다. `.env.example`을 복사한다 |
| 포트 18123/19000/15432가 이미 쓰이고 있다 | 다른 워크스페이스가 이 인프라를 띄웠다. **또 띄우지 말고 그걸 쓴다.** `docker compose ps`로 확인 |
| ClickHouse가 `restarting`을 반복한다 | `docker compose logs clickhouse`를 본다. config.d XML 오류면 서버가 기동을 거부한다 |
| PostgreSQL이 `/var/lib/postgresql/data (unused mount/volume)` 오류로 죽는다 | 18+ 이미지는 볼륨을 `/var/lib/postgresql`에 붙여야 한다. `docker-compose.yml`을 임의로 고치지 않는다 |
| 내 DB 데이터가 사라졌다 | 누군가 `down -v`를 했다. init 스크립트가 DB와 스키마는 다시 만든다. 테이블은 각 흐름이 다시 만든다 |

---

## 8. 범위 밖

운영 배포(RPM/DEB, systemd, 컨테이너 이미지 빌드, helm), ClickHouse 테이블·DDL·롤업,
클러스터(shard/replica, Keeper) 구성, CI의 서비스 컨테이너 설정은 이 디렉터리에서 다루지 않는다.
[F5 작업 문서](../../docs/plan/tasks/F5.md)의 "범위 밖"을 본다.
