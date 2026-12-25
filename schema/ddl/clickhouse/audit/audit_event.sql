-- 감사 본체 (ADR-0006 §결정 4, docs/spec/access.md §4.4.4, 작업 P4). 손으로 쓴 파일이다 — create.sql처럼 생성물이 아니다.
--
-- 로그 표와 따로 두는 이유: 칸이 스키마(log-schema.json)에서 오지 않고 감사 이벤트(audit.yaml AuditEvent)에서 온다. 그리고 로그 표
-- 정리(drop.sql, 디스크 정리)가 이 표를 건드리면 안 된다(AC-N15) — 생성물 묶음 밖에 두면 drop.sql에 섞이지 않는다.
--
-- server가 기동할 때 관리 계정으로 이 문을 보낸다(IF NOT EXISTS). 문 하나이고 세미콜론은 끝에만 있다(README §2 규칙).
-- DB 이름은 접속의 기본 DB(platform.audit.clickhouse.database)다.
--
-- 권한(AC-N9): server의 일반 계정에는 이 표의 INSERT·SELECT만 준다 — ALTER(UPDATE·DELETE·TTL)·TRUNCATE·DROP이 없다.
--   GRANT INSERT, SELECT ON <db>.audit_event TO <일반 계정>
-- 보관 기간을 바꾸는 ALTER TABLE … MODIFY TTL은 관리 계정만 한다.

CREATE TABLE IF NOT EXISTS `audit_event`
(
    -- 해시체인 순번(아웃박스 seq). 무결성 검사가 이 순서로 다시 계산한다.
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
    -- 검사가 범위 앞뒤의 이음새를 순번으로 찾는다(정렬 키가 시각이라 순번만으로는 파트를 고르지 못한다).
    INDEX `idx_seq` `seq` TYPE minmax GRANULARITY 1
)
ENGINE = ReplacingMergeTree
PARTITION BY toYYYYMM(`occurred_at`)
-- at-least-once 전달의 중복을 event_id로 접는다. 조회는 FINAL로 병합 전에도 한 번만 보인다.
ORDER BY (`tenant_id`, `occurred_at`, `event_id`)
-- 기본 1년(AC-R20). 설정이 바뀌면 server가 관리 계정으로 고친다(ClickHouseAuditStore.applyRetention).
TTL toDateTime(`occurred_at`) + INTERVAL 365 DAY;
