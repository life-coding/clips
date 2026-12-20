# ADR-0001~0010 상태 점검 (2026-12-20)

- 목적: 열 개 ADR이 **제안** 상태인 채로 쓰이고 구현돼 있다. 실제 코드·계약과 대조해 **승인할 것 / 고칠 것 / 열어 둘 것**을 가른다.
- 계기: `SS-D17`(비동기 내보내기)이 ADR-0007을 선행 조건으로 걸면서, ADR-0007만 미승인인 줄 알았으나 **0001~0010이 전부 제안**인 것이 드러났다.
- 방법: 각 ADR의 **결정 절**을 항목별로 코드·계약과 대조했다. 근거는 파일·줄 번호로 적는다.

## 0. 한눈에

| ADR | 주제 | 대조 결과 | 권고 |
|---|---|---|---|
| 0001 | 계층 구조와 모듈 경계 | **강하게 구현** — ArchUnit이 4계층을 강제 | **승인** (단 ④ platform 계층 비어 있음) |
| 0002 | 조직(테넌트) 계층 | **절반** — 컬럼·흐름은 전부 있고 **트리가 없다**. 계약이 없는 검증을 약속 | **승인 + 계약 수정** |
| 0003 | 권한 모델 | **형식만** — 문자열 형식은 맞으나 **강제 안 됨**, 검색 API에 권한 미표기 | **승인 + 계약 수정** |
| 0004 | 장비 모델과 커넥터 | **절반** — 대장은 있고 **커넥터·능력·SecretStore 없음** | **승인** (나머지는 단계 3~4) |
| 0005 | PostgreSQL 스키마 분리 | **구현** — 스키마 5개, 모듈별 Flyway, 교차 접근 금지가 지켜짐 | **승인** |
| 0006 | 감사로그 모델 | **전무** — 그런데 **계약이 이미 참조하고 있다** | **승인 + 즉시 착수 필요** |
| 0007 | 작업 실행 프레임워크 | **전무** | **승인** (SS-D17의 선행) |
| 0008 | API 경로·버전과 이름 | **강하게 구현** | **승인** |
| 0009 | 데이터 엔진의 장비 중립성 | **강하게 구현** — 엔진에 장비 분기 없음 | **승인** |
| 0010 | 메타데이터 저장소 | **구현** — PostgreSQL 고정, LISTEN/NOTIFY 동작 | **승인** |

**가장 큰 발견은 개별 ADR이 아니다.** §11을 먼저 읽는 쪽이 빠르다.

---

## 1. ADR-0001 계층 구조와 모듈 경계 — 강하게 구현

| 결정 | 대조 | 근거 |
|---|---|---|
| §1 4계층 `app-*`/`data-*`/`device-*`/`platform-*` | **3계층만 존재.** app 2개, data 3개, device 1개, **platform 0개** | `services/server/`: `app-visibility-ops`, `app-visibility-search`, `data-ingest-config`, `data-query`, `data-store-clickhouse`, `device-registry`, `bootstrap`, `architecture-test` |
| §2 위에서 아래로만 의존 | **빌드에서 강제됨** | `ArchitectureRules.java:29` "계층 의존은 위에서 아래로만 한다: app → data → device → platform (ADR-0001)" |
| §2 같은 계층 앱끼리 의존 금지 | **강제됨** | `ArchitectureRules.java:50`·53 — `app.(*)..` 규칙 |
| §3 단일 프로세스 멀티모듈 | 그렇다 | Gradle 멀티모듈 + `bootstrap` 하나가 조립 |
| §3 web = `shell`·`design-system`·`apps/*` | 그렇다 | `web/shell`, `web/design-system`, `web/apps` |
| §5 아키텍처 테스트로 강제 | 그렇다 | ArchUnit 1.5.1, `LayerDependencyTest`·`PackageNamingTest`·`InspectedScopeTest` + 규칙 자체를 검증하는 `ArchitectureRulesSelfTest` |

**판정:** 승인할 수 있다. `platform-*`가 0개인 것은 ADR 위반이 아니라 **아직 안 만든 것**이다(§11 참고).

**특기:** 규칙을 검증하는 테스트(`ArchitectureRulesSelfTest`)까지 있다 — 규칙이 조용히 아무것도 안 걸러내는 상태를 막는다.

---

## 2. ADR-0002 조직(테넌트) 계층 — 절반

| 결정 | 대조 | 근거 |
|---|---|---|
| §1 provider → customer → site 트리 | **없다** | `org_node`를 참조하는 곳은 ADR 본문뿐 |
| §3 `platform` 스키마에 노드, 경로는 `ltree` | **없다** | 같음. `platform` 스키마는 비어 있다 |
| §4 로그에 `tenant_id`·`site_id`·`device_id` | **전부 있다** | `schema/ddl/clickhouse/create.sql:12-14`·120-122·237-239 (테이블 3개 모두) |
| §4 정렬 키에 `tenant_id` 선두 | 그렇다 | 같은 파일 109·226·311행 `ORDER BY (tenant_id, …)` |
| Journal 레코드에 테넌트·사이트 | 있다 | `spec/journal/record.proto:60`(`tenant_id`), `:63`(`site_id`) |
| §6 모든 테넌트 범위 테이블에 `tenant_id` | 그렇다 | `data.listener` 등 `V1__ingest_config.sql:23`·44·62 (기본값 0), `device.device` `V1__device_registry.sql:6` |

**판정:** **"컬럼은 다 깔려 있고 트리만 없다."** 이게 좋은 상태다 — 나중에 바꾸기 어려운 쪽(로그 테이블의 컬럼과 정렬 키)이 이미 되어 있고, 나중에 추가해도 되는 쪽(PostgreSQL 트리)만 비어 있다.

**`site_id`는 어떻게 채워지나 (확인함)**

트리가 없어도 `site_id`는 **장비마다 저장되고 흐른다.**

| 어디 | 무엇 |
|---|---|
| 저장 | `device.device.site_id` (`V1__device_registry.sql:7`, `bigint NOT NULL CHECK (0~4294967295)`) |
| 계약 | `device-registry.yaml:831`(필드)·`:862`(필수)·`:120`(거르기 파라미터). `:723` "온프레미스 기본 사이트는 0이다" |
| ingest로 전달 | `devtable.Device.SiteID` → `pipeline.go:307` `parse.Source{… SiteID: dev.SiteID …}` → `writer.go:329` ClickHouse 적재 |

즉 **장비 → 사이트 매핑은 미착수가 아니라 구현돼 있다.** 트리가 없을 뿐 사이트 번호는 장비 등록에서 지정하고 로그까지 흐른다.

**어긋난 것 — 계약이 없는 검증을 약속한다**

`device-registry.yaml:53`이 이렇게 적고 있다.

> `site_id`는 **있는 사이트** … 모름 → `422 device.registry.unknown-reference`

**그런 검증이 없다.** 사이트 테이블(`org_node`)이 없으니 검증할 대상이 없고, `DeviceStore`는 `site_id`를 저장·거르기에만 쓴다. 지금은 **어떤 uint32든 그대로 받는다.** 오타로 `site_id: 99999`를 넣어도 통과하고, 그 장비의 로그는 아무도 보지 않는 사이트에 쌓인다.

고르는 길은 둘이다.

| 안 | 내용 |
|---|---|
| (a) **계약을 현실에 맞춘다** | `site_id` 검증 문구를 빼고 "사이트 트리가 서기 전까지 값은 검증하지 않는다(온프레 기본 0)"를 명시 |
| (b) **최소 검증을 넣는다** | 사이트 트리 없이 `site_id = 0`만 허용하고 그 외는 `422` |

**(b)를 권고한다.** 온프레는 어차피 0 하나이고(ADR-0002 §5), 0만 받으면 오타가 바로 막힌다. 트리가 서면 그때 검증 대상을 테이블로 바꾸면 된다 — 계약 문구(`unknown-reference`)는 그대로 쓸 수 있다.

---

## 3. ADR-0003 권한 모델 — 형식만 있고 강제 안 됨

| 결정 | 대조 | 근거 |
|---|---|---|
| §1 `<도메인>:<리소스>:<동작>` 형식 | **형식은 맞다** | 계약의 `x-permission` 6종: `content:board:read`, `devices:device:read`, `devices:device:write`, `ingest:config:read`, `ingest:config:write`, `ingest:quarantine:read` |
| §2 Role / RoleBinding(주체·역할·범위) | **없다** | `platform` 스키마 비어 있음 |
| §3 코드가 권한 문자열을 검사 | **검사하는 코드가 없다** | `platform-authz` 모듈 없음. `authz`를 참조하는 코드는 `PackageNamingTest`(테스트 픽스처)뿐 |
| §5 Query Service가 범위를 쿼리 조건으로 강제 | **없다** | 같음 |
| §7 기본 역할 | **없다** | 같음 |

**어긋난 것 — 계약 쪽에서 고쳐야 한다**

`x-permission`이 붙은 분포가 고르지 않다.

| 계약 | `x-permission` 수 |
|---|---|
| `device-registry.yaml` | 15 |
| `ops-metrics.yaml` | 6 |
| `content.yaml` | 4 |
| `log-onboarding.yaml` | 2 |
| `ingest-config.yaml` | 1 |
| **`data-query.yaml`** | **0** |
| `ingest.yaml`·`remote-query.yaml`·`loadgen.yaml` | 0 |

**`data-query.yaml`이 0개인 것이 문제다.** 여기에 `/api/v1/logs/search`(83행)와 `/api/v1/stats/query`(148행)가 있다 — 제품의 중심 기능이고, ADR-0003 §1이 **대표 예시로 든 `logs:event:read`가 바로 이것**이다. 권한 표기가 없다.

내보내기 명세가 이것에 걸린다 — `SS-N7`은 "원본 조회·내보내기는 권한을 확인하고 감사로그를 남긴다"를 요구하는데, 조회 쪽에 권한 자리가 없다.

**판정:** 결정 내용은 승인할 수 있다. 다만 **`spec/` 수정이 따라와야 한다** — `data-query.yaml`에 `logs:event:read`·`logs:event:export`·`logs:pii:unmask`를 붙이는 별도 PR.

> `ingest.yaml`·`remote-query.yaml`은 `/internal/*`과 프로세스 간 경로라 사용자 권한 대상이 아니다. `loadgen.yaml`은 측정 도구다. 0개가 맞다.

---

## 4. ADR-0004 장비 모델과 장비 커넥터 — 절반

| 결정 | 대조 | 근거 |
|---|---|---|
| §1 `device` 스키마 장비 모델 | **있다** | `device.device`, `device.device_match_key`, `device.device_token` |
| §1 로그 매칭(헤더 장비 ID, 출발지 IP) | **있다** | `device_match_key` + IC-R3·R4 식별 방식 |
| §1 능력(`status.read`, `logging.configure` …) | **없다** | 계약·DDL 어디에도 capability 없음 |
| §2 `DeviceConnector` 능력 단위 인터페이스 | **없다** | `*Connector*` 파일 없음 |
| §1·§5 인증정보 참조(SecretStore) | **없다** | `SecretStore`·`secret_ref` 없음 |
| §3 연결 경로(Direct / Relay / Device-initiated) | **없다** | – |
| §4 장비 작업을 ADR-0007로 실행 | **없다** (ADR-0007 자체가 없다) | – |

**판정:** 승인할 수 있다. 지금 구현된 것은 ADR이 "현재"로 적은 범위 중 **로그로 장비 식별**뿐이고, 커넥터·능력·SecretStore는 ADR이 "정책 관리(추후)"로 분류한 것이다. **미구현이 아니라 미착수**다.

**다만 적어 둘 것:** ADR §1이 능력을 **장비 모델의 일부**로 정의했는데 `device.device`에 그 칸이 없다. 나중에 추가하면 마이그레이션 한 번이다 — 큰일은 아니지만, 장비 대장 명세에 "능력 칸은 단계 3에서 추가"를 적어 두는 편이 낫다.

---

## 5. ADR-0005 PostgreSQL 스키마 분리 — 구현

| 결정 | 대조 | 근거 |
|---|---|---|
| §1 스키마 5개 | **전부 생성된다** | `deploy/compose/postgres/sql/schemas.sql` — `platform`·`device`·`data`·`visibility`·`policy`, 각 줄에 소유 모듈 주석까지 |
| §2 모듈은 자기 스키마에만 쓴다 | **지켜진다. 그것도 의식적으로** | `ConfigChangeLog.java` 주석: "장비 계층은 data 계층을 볼 수 없고(ADR-0001) **남의 스키마에 쓰지 않는다(ADR-0005 규칙 2)**. 그래서 장비 대장은 … 자리만 정하고, 구현(data-ingest-config)이 자기 스키마에 쓴다" |
| §4 마이그레이션은 모듈별 | **그렇다** | `data-ingest-config/db/data/V1·V2`, `device-registry/db/device/V1` |
| §5 테넌트 테이블에 `tenant_id` | 그렇다 | §2 참고 |
| §5 SaaS에서 RLS | 미적용 (SaaS 미착수) | – |

**판정:** 승인. **이 ADR이 가장 잘 지켜지고 있다** — 어기기 쉬운 지점(다른 모듈 스키마에 직접 쓰기)에서 실제로 인터페이스를 하나 더 만들어 돌아갔다.

**비어 있는 것:** `platform`·`visibility` 스키마에 테이블이 하나도 없다. `policy`는 단계 4라 정상이다.

---

## 6. ADR-0006 감사로그 모델 — 전무. 그런데 계약이 이미 참조한다

| 결정 | 대조 |
|---|---|
| §1 공통 감사 이벤트 모델 | **없다** |
| §3 `platform.audit_outbox` 트랜잭션 아웃박스 | **없다** |
| §4 ClickHouse 감사 테이블 + 해시체인 | **없다** (`create.sql`에 audit 없음) |
| §6 `GET /api/v1/audit-events` | **없다** |
| `platform-audit` 모듈 | **없다** |

**이게 단순 미착수가 아닌 이유 — 이미 가리키는 곳이 있다**

| 어디 | 무엇이라고 적혀 있나 |
|---|---|
| `spec/openapi/ingest-config.yaml:48` | "리비전 행(`data.config_revision`)은 최근 N개만 남긴다. **변경 본문은 감사 이벤트(ADR-0006)에 있다**" |
| `docs/spec/search-stats.md` `SS-N7` | "원본 조회·내보내기는 **권한을 확인하고 감사로그를 남긴다**(ADR-0003·ADR-0006)" |
| `docs/spec/search-stats.md` `SS-D18` | 내보내기 결과를 받을 때도 감사로그 |
| ADR-0007 §7 | Job 생성·취소·완료는 감사로그를 남기고 작업 ID로 연결 |
| ADR-0004 §6 | 모든 장비 작업은 감사로그 |

**즉 설정 변경의 변경 본문이 지금 아무 데도 안 남는다.** 계약은 "감사 이벤트에 있다"고 말하지만 감사 이벤트가 없다. 리비전 행은 최근 N개만 남기므로, 지나간 변경의 내용은 **복구할 수 없다.**

**판정:** 결정 내용은 승인할 수 있다(모델이 잘 설계돼 있다). 다만 **미착수로 두면 안 되는 쪽**이다 — 확정된 명세 여럿이 이미 여기에 기대고 있다.

---

## 7. ADR-0007 작업 실행 프레임워크 — 전무

| 결정 | 대조 |
|---|---|
| §1 Job / Task 모델 | 없다 |
| §2 `platform` 스키마 job·task 테이블 | 없다 |
| §3 실행기 스레드 풀 | 없다 |
| §6 스케줄러 | 없다 |
| `GET /api/v1/jobs` (ADR-0008이 경로까지 정해 둠) | 없다 |

**판정:** 승인. 내용은 `SS-D17`(비동기 내보내기)이 필요로 하는 것을 빠짐없이 덮는다 — 특히 `partially_succeeded` 상태가 `SS-D16`(1 GiB에서 끊김)과 정확히 맞는다.

---

## 8. ADR-0008 API 경로·버전과 이름 — 강하게 구현

| 결정 | 대조 | 근거 |
|---|---|---|
| 경로 체계 | **지켜진다** | `/api/v1/*` 62개, `/internal/*` 11개 |
| `/api/ui/...` 화면 전용 | **쓰이지 않는다** (0개) | 위반이 아니라 미사용 |
| 오류 = RFC 9457 | **그렇다** | `common.yaml`에 `application/problem+json` 12곳 |
| 페이징 = 커서 | **그렇다** | `common.yaml`의 `Cursor`·`Limit` 공통 파라미터 |
| `X-Request-Id` | **그렇다** | `common.yaml` 26곳 |
| 경로·스키마에 `clips` 금지 | **지켜진다** | 경로·스키마 이름에 없다(설명문에만 `clips-server` 같은 배포물 이름) |
| Java 패키지 `<루트>.<계층>.<도메인>` | **그렇다** | `dev.clipsplatform.app`(81) · `.data`(256) · `.device`(25) · `.bootstrap`(21) |
| 설정 키 네임스페이스 | **그렇다** | `data.ingest.*`, `data.query.engines.*`, `data.store.clickhouse.*` |
| PostgreSQL 스키마 이름 | 그렇다 | ADR-0005와 일치 |

**판정:** 승인. **패키지 루트 `dev.clipsplatform`은 AGENTS.md가 임시값으로 명시**하고 있고 상수 한 곳에 모으라고 규정한다 — ADR과 충돌하지 않는다.

---

## 9. ADR-0009 데이터 엔진의 장비 중립성 — 강하게 구현

| 결정 | 대조 | 근거 |
|---|---|---|
| §1 엔진에 장비별 분기 금지 | **지켜진다** | 엔진 코드(`services/ingest`, `journal`, `data-*`)에서 장비 이름을 찾으면 **주석 1곳과 테스트 픽스처뿐**이다. 실행 분기는 없다 |
| §1 장비 지식은 콘텐츠로 | **그렇다** | `schema/`에 `parsers`, `content`, `dictionaries`, `ocsf`, `model`, `presets`, `type-overrides.json`, `registry.json` |
| §2 원천은 clips-schema | 그렇다 | 같음 |
| §4 Journal에 `schema_version` | **있다** | `spec/journal/record.proto:78`. 같은 파일 37행 주석: "장비 종류별 분기를 전제하지 않는다. 해석은 (module_id, schema_version)" |
| §5 콘텐츠마다 골든 테스트 | **있다** | `schema/golden/` — `ssl_vpn_authentication`, `stat_ha_traffic`, `Aips_Securityzone`, `NMS_Alarm` 등 |

**판정:** 승인. AGENTS.md §5가 이미 "반드시 지킬 설계 규칙"으로 적고 있고, 코드가 실제로 그렇게 돼 있다.

---

## 10. ADR-0010 메타데이터 저장소 — 구현

| 결정 | 대조 | 근거 |
|---|---|---|
| §1 메타데이터는 PostgreSQL | 그렇다 | `deploy/compose/docker-compose.yml:61` `postgres:18.7` |
| §1 요구 ② `LISTEN/NOTIFY`로 즉시 전파 | **구현됐다** | `RevisionWatcher.java`, `RevisionSignal.java`, `ConfigRevisions.java` (data-ingest-config) |
| §2 이력을 PostgreSQL에 쌓지 않는다 | **지켜진다** | PG 테이블 11개에 이력 테이블 없음. `data.config_revision`은 최근 N개만 남긴다(`ingest-config.yaml:48`) |
| §2 목표 크기 수백 MB | 측정 안 함 | 테이블 구성상 문제없어 보인다 |
| §3 유형 많은 객체 = 공통 테이블 + JSONB | 미착수 (단계 4) | `policy_object` 없음 — 정상 |
| §5 메이저 버전 고정 | 그렇다 | compose에 18.7 고정 |

**판정:** 승인. §1 요구 ②(알림)는 SQLite를 버린 **결정적 근거**였는데, 실제로 그 기능을 쓰고 있다 — 결정이 사후에 정당화됐다.

---

## 11. 가장 큰 발견 — ④ platform 계층이 통째로 비어 있다

개별 ADR의 미구현을 모으면 **한 곳을 가리킨다.**

| 미구현 ADR | 살아야 할 자리 |
|---|---|
| ADR-0002 조직 트리 (`org_node`) | `platform` 스키마 |
| ADR-0003 권한 (Role·RoleBinding·평가기) | `platform-authz` |
| ADR-0006 감사로그 (모델·아웃박스·전달기) | `platform-audit` + `platform.audit_outbox` |
| ADR-0007 작업 실행 (Job·Task·실행기) | `platform-job` + `platform-scheduler` |

**`services/server`에 `platform-*` 모듈이 0개다.** ADR-0001이 정의한 4계층 중 맨 아래가 비어 있고, 위 세 계층(app·data·device)만 서 있다.

그래서 지금까지 "ADR이 제안 상태다"로 보이던 것의 **실체는 이것**이다 — ADR이 덜 정해진 게 아니라, **플랫폼 공통 계층을 아직 안 열었다.** 단계 1이 데이터 경로(수신·저장·조회) PoC였으니 자연스러운 결과다.

**그리고 이제 그 계층이 필요해졌다.**

| 무엇이 요구하나 | 무엇을 요구하나 |
|---|---|
| `SS-D17` 비동기 내보내기 (확정 v1) | `platform-job` |
| `SS-N7` 원본 조회·내보내기 권한·감사 (확정 v1) | `platform-authz` + `platform-audit` |
| `SS-D18` 결과 파일 받을 때 감사 (확정 v1) | `platform-audit` |
| `ingest-config.yaml:48` (이미 배포된 계약) | `platform-audit` — **지금 변경 본문이 안 남는다** |
| `AL` 알람 통지 (확정 v1) | `platform` 알림 채널 |

---

## 12. 결정이 필요한 것

| # | 무엇 | 선택지 | 권고 |
|---|---|---|---|
| **1** | ADR-0001~0010의 **상태를 승인으로 올릴까** | (a) 열 개 전부 승인 (b) 내용을 하나씩 다시 검토한 뒤 | **(a).** 대조 결과 결정 내용에 틀린 것이 없다. 네 개는 이미 코드가 강제하고 있고, 나머지는 미착수일 뿐 어긋나지 않았다 |
| **2** | **platform 계층을 여는 범위** | (a) `platform-job`만 (b) **`platform-job` + `platform-audit`** (c) authz까지 셋 | **(b).** job만 열면 ADR-0007 §7(작업 감사)을 못 지키고, 감사는 이미 확정 명세 넷과 배포된 계약 하나가 기대고 있다. authz는 더 크고 로그인·세션까지 걸려 단계 2가 맞다 |
| **3** | `data-query.yaml`에 **권한 표기 추가** | (a) 지금 별도 spec PR (b) authz 구현 때 함께 | **(a).** 표기는 계약이고 강제는 구현이다. 표기를 먼저 해 두면 구현이 붙을 자리가 생긴다. `SS-N7`이 이것 없이는 못 지켜진다 |
| **4** | ADR-0002 **조직 트리(`org_node`)를 지금 만들까** | (a) 미룬다 — 온프레는 `tenant_id=0` 고정이라 급하지 않다 (b) 지금 | **(a).** SaaS를 뒤로 미루기로 했고(2026-12-18), 바꾸기 어려운 쪽(로그 컬럼·정렬 키)은 이미 돼 있다 |
| **4b** | `site_id` **검증이 계약에만 있고 구현에 없다**(§2) | (a) 계약 문구를 뺀다 (b) `site_id = 0`만 허용하고 그 외 `422` | **(b).** 온프레는 0 하나뿐이라 비용이 거의 없고, 오타로 로그가 보이지 않는 사이트에 쌓이는 것을 막는다 |
| **5** | ADR-0004 **장비 능력 칸** | (a) 단계 3에서 추가 (b) 지금 칸만 | **(a).** 마이그레이션 한 번이면 되고 지금 쓸 곳이 없다 |

## 13. 이 점검으로 바뀌지 않는 것

- ADR **본문은 하나도 고치지 않았다.** 상태 칸만 바꾸자는 제안이다.
- 승인된 ADR은 고치지 않는다(저장소 규칙). 바꿀 일이 생기면 **대체(supersede)**한다 — ADR-0012·0013이 그 방식을 이미 쓰고 있다.
