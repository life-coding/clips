# data-forwarding — 전송 규칙·전송 리비전·스냅샷·전송 상태 (작업 H32)

기준: [docs/spec/forwarding.md](../../../docs/spec/forwarding.md) 확정 v1 §4.2·§4.9~§4.13(T5), [spec/openapi/forwarding.yaml](../../../spec/openapi/forwarding.yaml).

## 1. 왜 `data-*`인가 (ADR-0001)

- 전송은 데이터 플랫폼 기능이다(forwarding.md §4.2 "`data` 스키마, `data-forwarding`"). 범위 조건이 검색과 같은 IR(`data-query`)이다.
- 의존: `data-ingest-config`(이름 표의 원천 — 장비·장비 유형, 리비전 신호·LISTEN 틀), `data-alerting`(SecretBox·JCS digest·상태 평가기 입력 모양),
  `platform-audit`(감사 아웃박스). 위로는 의존하지 않는다(ArchUnit).

## 2. 구성

| 클래스 | 하는 일 |
|---|---|
| `Forwarding` | 입구. 마이그레이션·조립·스레드(LISTEN, 이름 표 반영, forwarder 지표). 상태 평가기 입력 `healthReading()` |
| `ForwardingApi` | 공개 `/api/v1/forwarding/*`: 규칙 CRUD·켜기/끄기, 미리 보기·테스트 전송 중계(FW-D12), 상태. HTTP를 모른다 |
| `InternalForwardingApi` | 내부 `GET /internal/forwarding/snapshot`(long-poll, IC-D6과 같은 규칙)·`POST /internal/forwarding/applied` |
| `ForwardRules`·`RuleSpec`·`ScopeCheck`·`TlsCheck` | 저장·검증(켜진 규칙 8 FW-D4, 범위 FW-D8·노드 64·`in` 1,000, TLS PEM·키 짝)·기본값·응답/스냅샷 모양·감사 |
| `ForwardRevisions`·`NamesSync` | 전송 전용 리비전(FW-D7) + NOTIFY `data_forwarding`. 이름 표(장비·장비 유형) digest가 바뀌면 리비전 +1 |
| `ForwardSnapshots`·`NameTables` | 스냅샷(규칙 전부 + 이름 표, JCS + SHA-256 digest), 리비전마다 캐시 |
| `ApplyState` | forwarder 적용 보고·물음(메모리) → `ForwarderApplyState`, 규칙별 적용 오류, 남은 소비자 |
| `ForwarderClient`·`ForwarderMonitor`·`RuleMetrics` | forwarder 내부 포트 호출, 1초 지표 수집(거르기·`stale`), 규칙 지표 거르기 |

PostgreSQL: `data` 스키마, 원본 `db/data-forwarding`, 이력 표 `forwarding_schema_history`. 표 `forward_rule`(규칙, 개인 키는 SecretBox 암호문)·
`forward_revision_head`(리비전·이름 표 digest), 시퀀스 `forward_rule_id_seq`(번호를 다시 쓰지 않는다 — `forward-<id>` offset).

## 3. 결정 (작업 H32)

| 결정 | 이유 |
|---|---|
| 켜진 규칙 상한은 **모든 테넌트** 합계 | 상한은 어플라이언스 하나의 forwarder 자원 상한이다(FW-N3) |
| 클라이언트 개인 키는 알람 채널 비밀 값과 **같은 키**(`data.alerting.secret_key`)의 SecretBox로 둔다 | FW-D9 "server 비밀 저장 방식". 키가 없으면 임시 키 — 재기동 뒤 풀 수 없는 키는 스냅샷에 `null`로 나가 그 규칙만 적용 오류가 된다 |
| `cidr` 리터럴(§3.8)은 server가 직접 검사한다: `eq`·`ne`·`in`만, 접두어 필수, `in`은 모두 cidr. IR 모양 검사에는 주소 리터럴로 바꿔 넘기고 저장 값은 그대로 | server IR(IrReader)은 아직 cidr를 읽지 못한다(검색 미지원). 평가는 forwarder(K2)가 한다. "ip 필드에만"(4.20)은 필드 타입을 아는 forwarder가 적용 때 본다(`apply_error`). TODO(H32-후속) |
| 스냅샷 `log_type_fields`는 빈 배열 | 싣는 형식은 A(forwarding.md §5 T4)가 정한다 |
| 이름 표 변화는 수신 설정 리비전 신호(같은 프로세스 + LISTEN)로 깨서 digest를 비교해 반영 | 수신 설정의 쓰기 경로에 끼어들지 않는다. 장비 이름을 바꾸면 몇 초 안에 forwarder가 새 HOSTNAME을 쓴다 |
| forwarder 지표는 이 모듈이 1초마다 따로 모은다 | 운영 수집기(app-visibility-ops)는 `forwarding` 묶음을 버린다. 상태 API와 상태 평가기(FW-D11)가 같은 관측을 본다 |
| 상태의 규칙 행: forwarder가 답했는데 그 규칙 지표가 없으면 `collect_status: ok` + `metrics: null` | 적용 전·적용 실패 — 이유는 `apply_error`. 0으로 채우지 않는다(common.yaml §6) |
| 남은 소비자(`orphan_consumers`)는 시스템 테넌트(0)에만 보인다 | 지운 규칙이라 테넌트를 알 수 없다 — 다른 테넌트의 번호를 흘리지 않게 |
| 저장 전 초안의 미리 보기·테스트 명령에는 `rule_id`를 싣지 않는다 | 계약 `SnapshotForwardRule.rule_id`는 필수지만 초안은 번호가 없다. forwarder(K1)는 1 미만을 1로 바꿔 쓴다(소비자를 만들지 않는다) — 계약 정리는 남은 문제 |
| 테스트 전송 상한: 사용자 × 대상(호스트:포트) 5초에 1번, 결과는 감사(`forwarding:rule:test`, 대상·분류만) | forwarding.md §4.10·§4.11 |
| 적용 보고 본문 상한 256 KiB | 계약에 숫자가 없다(413만). 규칙 256개 × 이유 512자를 담는다 |

## 4. 테스트

```bash
./gradlew :services:server:data-forwarding:test               # 본문 검증·기본값·FW-D8(DB 없음)
# 통합: 공유 PostgreSQL의 clips_h32 (POSTGRES_USER·POSTGRES_PASSWORD 환경 변수)
./gradlew :services:server:data-forwarding:integrationTest
```

`ForwardingIT`: 규칙 저장 → 스냅샷 long-poll이 커밋으로 깨어남(digest 재계산) → 가짜 forwarder 적용 보고 → 상태(in_sync·apply_error·지표·남은 소비자)·
상태 평가기 입력, 상한 8·이름 충돌·읽기 관리자 403·다른 테넌트 404·번호 재사용 없음·감사 수, 미리 보기·테스트 중계(429·503), 장비 추가 → 전송 리비전 +1.
