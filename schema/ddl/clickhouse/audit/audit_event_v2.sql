-- 감사 본체 (ADR-0006 §결정 4, docs/spec/access.md §4.4.4, 작업 P4·FX5). 손으로 쓴 파일이다 — create.sql처럼 생성물이 아니다.
--
-- 로그 표와 따로 두는 이유: 칸이 스키마(log-schema.json)에서 오지 않고 감사 이벤트(audit.yaml AuditEvent)에서 온다. 그리고 로그 표
-- 정리(drop.sql, 디스크 정리)가 이 표를 건드리면 안 된다(AC-N15) — 생성물 묶음 밖에 두면 drop.sql에 섞이지 않는다.
--
-- 누가 만드나: 설치된 장비에서는 root(clips-install·clips-upgrade·clips-audit-upkeep)가 감사 관리 계정으로 이 문을 보낸다
-- (IF NOT EXISTS). server는 관리 계정을 갖지 않는다. 개발 구성(전용 계정 없이 저장소 계정 하나)에서만 server가 직접 만든다.
-- 문 하나이고 세미콜론은 끝에만 있다(README §2 규칙). DB 이름은 접속의 기본 DB다.
--
-- 왜 _v2인가(FX5): 앞 판(audit_event)은 ReplacingMergeTree였다 — 같은 키로 다시 넣으면 병합 뒤 원래 행이 사라진다. 이 판은 MergeTree라
-- 넣은 행이 그대로 남고, 같은 순번·event_id에 내용이 다른 행이 있으면 무결성 검사가 변조로 낸다. 엔진은 고칠 수 없어 새 표를 두고
-- clips-upgrade가 앞 판의 기록을 옮긴다(앞 판 표는 지우지 않는다 — 옛 판으로 되돌릴 때 그대로 쓴다).
--
-- 권한(AC-N9): server 계정에는 이 표의 INSERT·SELECT만 준다 — ALTER(UPDATE·DELETE·TTL)·TRUNCATE·DROP이 없다.
--   GRANT INSERT, SELECT ON <db>.audit_event_v2 TO <일반 계정>
-- 보관 기간을 바꾸는 ALTER TABLE … MODIFY TTL은 root가 관리 계정으로만 한다(하한 183일).
--
-- 체인은 테넌트를 가로질러 하나다(전달기가 매기는 체인 순번이 하나 — AuditVerifier). 그래서 정렬 키에 tenant_id를 앞세우지 않는다.

CREATE TABLE IF NOT EXISTS `audit_event_v2`
(
    -- 해시체인 순번(전달기가 매긴 체인 순번). 무결성 검사가 이 순서로 다시 계산한다.
    `seq` UInt64,
    `event_id` String,
    -- 해시는 밀리초까지 넣는다(HashChain) — 그보다 세밀하게 둘 까닭이 없다.
    `occurred_at` DateTime64(3, 'UTC'),
    `tenant_id` UInt32,
    `site_id` Nullable(UInt32),
    `actor_type` LowCardinality(String),
    `actor_id` String,
    `on_behalf_of` Nullable(String),
    `source_ip` Nullable(String),
    `auth_method` Nullable(String),
    `action` LowCardinality(String),
    `resource_type` Nullable(String),
    `resource_id` Nullable(String),
    `resource_name` Nullable(String),
    `outcome` LowCardinality(String),
    `reason` Nullable(String),
    -- 변경 전후 JSON. 아웃박스 jsonb가 돌려준 글자 그대로다 — 해시가 이 글자를 품는다.
    `change_before` Nullable(String),
    `change_after` Nullable(String),
    `masked_fields` Array(String),
    `request_id` Nullable(String),
    `job_id` Nullable(String),
    `prev_hash` String,
    `hash` String,
    -- 감사 화면은 시각 범위로 거른다. 월 파티션이 먼저 좁히고, 정렬 키가 순번이라 파트 안은 이 인덱스로 좁힌다(순번과 시각은 거의
    -- 같은 순서라 그래뉼마다 시각 폭이 좁다).
    INDEX `idx_time` `occurred_at` TYPE minmax GRANULARITY 1
)
-- 접지 않는 엔진이다. at-least-once 전달의 중복(같은 순번·같은 해시)은 조회가 접고 검사가 한 번으로 센다.
ENGINE = MergeTree
PARTITION BY toYYYYMM(`occurred_at`)
ORDER BY (`seq`)
-- 기본 1년(AC-R20). 보안 설정이 바뀌면 root의 clips-audit-upkeep이 맞춘다(하한 183일).
TTL toDateTime(`occurred_at`) + INTERVAL 365 DAY;
