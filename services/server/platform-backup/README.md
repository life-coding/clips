# platform-backup — 설정 백업·복원

작업 [OP2](../../../docs/plan/tasks/OP2.md), 명세 [operations.md](../../../docs/spec/operations.md) 확정 v1 §4.6, 계약 [system.yaml](../../../spec/openapi/system.yaml).

> 쉬운 요약: 장비 설정(DB 표)을 **암호로 잠근 파일 하나**로 묶고, 새 장비에서 미리 보고 통째로 바꾼다. 어느 표를 담을지는 각 모듈이 정한다.

## 1. 누가 무엇을

| 쪽 | 하는 일 |
|---|---|
| 각 모듈 | `BackupSection` 구현: 범위 이름, Flyway 이력 표, 표(부모 먼저)·비밀 칸, 독립 시퀀스, 복원 전에 비울 기계 상태 표, 복원 끝 할 일(리비전 올리기) |
| bootstrap | 범위를 아래 계층부터 등록(`BackupAssembly`), 장비 키 상자(알람 `SecretBox`)를 `SecretCodec`으로, HTTP(`SystemApi`)·명령(`ServerMain backup`) |
| 이 모듈 | 파일 형식·암호화(`BackupFormat`), zip 상한(`BackupArchive`), 표 복사(`TableCopier` — 카탈로그에서 칸을 읽어 글 표현으로 왕복), 보관 디렉터리(`BackupStore`), 감사 |

| 범위 | 모듈 | 표 | 비밀 칸 | 복원 끝 |
|---|---|---|---|---|
| `iam` | platform-iam | `user_account`·`password_history`·`security_settings` | – (해시 그대로) | 세션 비움(전에) |
| `device` | device-registry | `device`·`device_match_key`·`device_token`(해시) | – | 장비 ID 시퀀스 |
| `ingest-config` | data-ingest-config | 리스너·장비 유형·로그 유형(판·적용·칸) | – | 설정 리비전 올림 + NOTIFY |
| `alerting` | data-alerting | 룰·덮어쓰기·유지보수 창·알림 채널 | `notification_channel.secrets` | 룰 리비전 올림 |
| `forwarding` | data-forwarding | `forward_rule` | `forward_rule.client_key` | 전송 리비전 올림·이름 표 digest 비움 |
| `report` | app-visibility-report | `report_schedule` | – | 없는 이력을 가리키는 `last_run_id` 비움 |

담지 않는다: 감사 기록(OP-Q10), 세션·알람·통지 기록·작업·보고서 이력·후보 장부(기계 상태), 리비전 머리(이 장비의 증가 순서).

## 2. 파일 형식

`"CFGBK1" | u16 머리 길이 | 머리 JSON | AES-256-GCM(zip)`. 머리 전체가 GCM 추가 인증 데이터다. 키는 PBKDF2-HMAC-SHA256(백업 암호, 솔트 16 B,
600,000회 — 머리의 반복 수가 이보다 작거나 200만을 넘으면 거절), 업그레이드 전 내부 백업은 HMAC-SHA256(장비 키, `backup-internal-v1` ‖ 솔트).
zip: `manifest.json`(범위마다 스키마 판·표마다 행 수와 SHA-256·시퀀스 값), `tables/<스키마>.<표>.jsonl`(한 줄에 한 행, 값은 PostgreSQL 글 표현), `files/<이름>`(참고 사본).

상한(입력은 적대적이다): 파일 64 MiB, 풀어서 256 MiB(읽은 바이트로 센다), 항목 256, 표마다 100만 행, 머리 4 KiB, JSON 깊이 16. 항목 이름은 세 꼴만(`..`·절대 경로 거절).

## 3. 복원 규칙

판 호환: 범위마다 백업 판 ≤ 장비 판, 백업의 칸 ⊆ 장비의 칸(없는 새 칸은 기본값). 한 트랜잭션에서 표 잠금 → 기계 상태 비우기 → 거꾸로 지우기 → 넣기
(비밀 칸은 새 장비 키로) → 시퀀스 → 범위별 뒤처리 → 감사 → 커밋. 틀린 암호와 깨진 파일은 가르지 않는다.

## 4. 테스트

`./gradlew :services:server:platform-backup:test` — 형식 왕복·틀린 암호·머리 변조·적대적 머리, zip 경로 조작·체크섬·폭탄(작은 상한), 보관 디렉터리.
실제 표로 하는 왕복은 bootstrap `BackupRoundTripIT`(DB `clips_op2`).
