# data-alerting — 알람 저장소·처리·통지 (작업 H30)

기준: [docs/spec/alerting.md](../../../docs/spec/alerting.md) 확정 v2 §4.3.3·§4.5·§4.6·§4.8, [spec/openapi/alerting.yaml](../../../spec/openapi/alerting.yaml),
[spec/interfaces/realtime-alerting.md](../../../spec/interfaces/realtime-alerting.md).

## 1. 왜 `data-*`인가 (ADR-0001)

- ADR-0008 표가 `/api/v1/alerts`를 **데이터 플랫폼 API**로 두었다.
- 룰의 조건이 검색과 같은 IR(`data-query`)이고, 발동 근거가 검색으로 이어진다(AL-R13). 같은 계층에서 바로 쓴다.
- 제품 앱(`app-*`)에 두면 다른 앱(정책 등)이 알람을 쓸 때 앱끼리 의존이 생긴다(ADR-0001 금지).
- 의존: `data-query`(JSON·IR), `platform-audit`(감사 아웃박스). 위로는 의존하지 않는다(ArchUnit).

## 2. 구성

| 클래스 | 하는 일 |
|---|---|
| `Alerting` | 입구. 마이그레이션·조립·`submit`(같은 프로세스의 판정기) |
| `AlertingApi` | 공개 API(알람·룰·채널)와 내부 `POST /internal/alerting/firings`·`GET /internal/alerting/rules/snapshot`. HTTP를 모른다 |
| `RealtimeRuleSnapshots`·`RuleRevisionSignal`·`RuleRevisionWatcher` | 실시간 룰 스냅샷(작업 R1): 켜진 realtime 룰 전부를 덮어쓰기 적용 값으로, 장비 유형은 코드(`DeviceTypeCodes`)로, digest(JCS + SHA-256). long-poll은 LISTEN `alerting_rule_revision`으로 깬다 |
| `FiringIntake` | 발동 → 멱등(firing_id 10분) → 묶기·억제·유지보수 창 → 저장. 키마다 권고 잠금 |
| `AlertHandling` | 확인·담당·해결·다시 열기·메모(alerting.yaml "상태 모델" 표) |
| `AlertQueries` | 목록(키셋 커서, 심각도→마지막 발생)·상세(근거·활동 200·통지 50) |
| `Rules` | 사용자 룰 저장·기본 룰 덮어쓰기·종류 자동 결정(`RuleKindClassifier`, AL-D22)·리비전+NOTIFY·감사 |
| `Channels` | 메일·Webhook 채널 저장. 비밀 값은 AES-GCM(`SecretBox`) 암호문, 응답엔 `*_set`만 |
| `Notifier` | 화면(늘) + 룰 채널. 1·5·30초 재시도, 끝내 실패 → `sys.notify_failure`(화면만). 통지 기록·지연 계측 |
| `WebhookSender`·`SmtpSender` | 서명(HMAC-SHA256)·주소 규칙·리다이렉트 금지 / 최소 SMTP(STARTTLS·AUTH PLAIN) |
| `MaintenanceWindows` | 유지보수 창(통지만 막는다, AL-D3). HTTP 경로는 계약이 없어 Java 경로만 |
| `HealthEvaluator`·`HealthReading` | 상태 평가기(작업 H32, alerting.md §5.2 #5): 1초마다 입력(수집기·전송 상태 — 조립이 옮긴다)을 읽어 콘텐츠 health 룰의 `check`로 판정하고, 바뀐 것만 `submit`. 해소는 연속 2번(AL-D7) |

PostgreSQL: `data` 스키마, 원본 `db/data-alerting`, 이력 표 `alerting_schema_history`(data-ingest-config와 섞이지 않게).

## 3. 결정 (작업 H30)

| 결정 | 이유 |
|---|---|
| 처리자 = 읽기 관리자가 아닌 사용자, 신원은 개발용 사용자(`Operator.development()`) | 사용자 결정 2026-12-21. 세밀한 권한은 2단계 — `Operator`·`OperatorDirectory` 자리만 둔다 |
| 감사는 룰·채널·유지보수 창 변경과 시험 발송만, 처리(확인·해결·메모)는 감사하지 않는다. 동작 문자열은 계약의 `x-permission` 그대로(`alerts:rule:write`·`alerts:channel:write`) | 같은 결정("주요 설정 변경만"), access.md 확정 v1 §4.4.2·AC-D4. 처리 이력은 `alert_activity` |
| 지연 계측 = 발동 수신 → 그 통지가 처음 어느 채널에 넘어간 때(`AlertingMetrics`), 채널별은 `notification_log.latency_ms` | AL-D25. `/internal/metrics`엔 자리가 없어(ops-metrics.yaml) 아직 프로세스 안에서만 |
| SMTP는 직접 쓴다(새 의존성 없음), STARTTLS 없이 비밀번호를 보내지 않는다 | 릴레이 한 통이면 충분. 평문 비밀번호 노출 방지 |
| 묶음 키 값의 NUL은 U+FFFD로 바꾸고 256자에서 자른다. 사용자 본문의 NUL은 400 | PostgreSQL text가 NUL을 받지 않는다 — 묶음 전체가 503으로 끝없이 재전송되지 않게 |
| (R1) 스냅샷의 테넌트 = 기본 테넌트 0 + 룰·덮어쓰기 행이 있는 테넌트 | 테넌트 대장이 없다. 온프레미스 기본값은 0(ADR-0002) |
| (R1) `applies_to`의 장비 유형 이름을 모르면 그 룰을 싣지 않는다. 풀이는 조립이 `Settings.deviceTypeCodes`로 넘긴다(기본: 모른다 → `"*"` 룰만) | 일부만 빼면 룰 뜻이 바뀌고 전부 빠지면 "모든 장비"가 된다. 장비 유형 표는 data-ingest-config가 가진다 — 직접 의존하지 않게 |
| (R1) `CanonicalJson`을 data-ingest-config에서 복사 | 수신 설정 모듈(Flyway·콘텐츠)에 의존하지 않게. 공용 자리로 모으는 일은 R1 PR "남은 문제" |

### 3.1 상태 평가기 결정 (작업 H32)

| 결정 | 이유 |
|---|---|
| 판정은 룰 ID가 아니라 `health.check` 이름으로 고른다. 임계·단계는 룰의 `params`·`levels`(덮어쓰기 포함) | 장비·판정 지식을 엔진 코드에 박지 않는다(ADR-0009, AN-K3) |
| `process.down` = 수집 연속 N회 실패(unreachable·error). `stale`은 실패가 아니다. 수집 순번이 바뀐 회차만 센다 | alerting.md §4.2.4 #2(알람용 판정 분리, AL-R9). 수집이 멈췄을 때 같은 회차를 두 번 세지 않게 |
| forwarder 멈춤은 `forward.process_stale`(30초)로만 본다 — forwarder는 운영 수집 대상이 아니라 `process.down`이 덮지 않는다 | 같은 일로 알람 두 개(A24 남은 문제). 전송 모듈이 forwarder 지표를 따로 모은다(운영 수집기는 forwarding 묶음을 버린다). 켜진 전송 규칙이 없으면 판정하지 않는다 |
| 단계 심각도(`levels`)는 발동의 `severity`로 넘긴다(`Firing.severity`, 같은 프로세스만). 열린 알람의 단계가 오르면 다시 통지 | alert-rule.schema.json HealthRef.levels "가장 높은 단계", AL-D23 |
| `forward.gap`은 `gaps_total`이 늘면 늘어난 만큼을 건수로 발동. 첫 관측·되감김은 기준만 잡는다 | server가 뜨기 전 구간은 이미 알렸는지 알 수 없다 |
| `device.log_gap`은 고정 임계(`gap` 5분)만. `learned`(MO-R2 학습 판정)는 학습 기준이 server에 없어 아직 쓰지 않는다. 한 번도 받지 않은 장비는 판정하지 않는다 | TODO(H32-후속). 기준 없는 판정은 오탐이다 |
| 장비 수신 표는 ingest 표 수집 주기(5초)를 그대로 쓴다 — 표를 모르면(신선한 표 없음) 판정하지 않는다 | alerting.md §4.2.4 #3의 1초·변경분 조회는 ops-metrics 계약 추가(제안만)다. #5 "모두 끊김" 오판 방지 |
| 넘기기에 실패하면 상태를 바꾸지 않아 다음 회차에 같은 판정을 다시 낸다 | 저장소 장애가 알람을 잃게 하지 않는다 |
| 기본 룰은 조립(bootstrap)이 생성물 `schema/gen/json/alert-rules.json`을 클래스패스에서 읽어 싣는다(`BuiltinRules.fromBundle`) | H30 TODO. 원천 디렉터리를 읽지 않는다(spec/content/README.md §7) |

## 4. 테스트

```bash
./gradlew :services:server:data-alerting:test               # 단위(네트워크는 루프백 시험 수신기만)
# 통합: 공유 PostgreSQL의 clips_h30 (POSTGRES_USER·POSTGRES_PASSWORD 환경 변수)
./gradlew :services:server:data-alerting:integrationTest
```

`RealtimeRuleSnapshotIT`(작업 R1, DB `clips_r1`)가 실시간 룰 스냅샷의 내용·digest·long-poll(LISTEN으로 깸, 304)·리비전 되돌림을 본다.
`HealthAlarmIT`(작업 H32, DB `clips_h32`)가 실제 기본 룰 묶음으로 장애 판정 → 발동 → 알람(심각도 단계·자동 해결·전송 알람)을, `HealthEvaluatorTest`가 판정 10가지를 DB 없이 본다.
`NotificationE2eIT`가 발동 → 서명된 Webhook 수신 e2e와 실패 → 재시도 → 통지 실패 알람을, `AlertingIT`가 묶기·억제·유지보수 창·처리 전이·
자동 해결·룰·채널·감사를 본다.
