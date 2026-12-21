-- 알람 저장소 (작업 H30, docs/spec/alerting.md 확정 v2 §4.8). data 스키마, 이력 표 data.alerting_schema_history.
-- 칸 이름·값은 spec/openapi/alerting.yaml의 이름을 그대로 쓴다(handling_state 등) — 응답으로 옮길 때 번역하지 않게.

-- 알람 룰 리비전(증가만). 실시간 룰 스냅샷(realtime-alerting.md §2)의 번호다. 수신 설정 리비전과 따로다.
CREATE TABLE data.alert_rule_revision_head (
    singleton  boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    revision   bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    updated_at timestamptz NOT NULL DEFAULT now()
);
INSERT INTO data.alert_rule_revision_head (singleton) VALUES (true);

-- 사용자 룰 ID 번호(user.<번호>). 지운 룰 번호를 다시 쓰지 않는다(alerting.yaml AlertRuleId).
CREATE SEQUENCE data.alert_rule_user_seq START 1;

-- 사용자 룰. 본문(spec)은 AlertRuleSpec JSON 그대로 둔다 — 칸이 늘어도 표를 고치지 않는다. 자주 거르는 칸만 따로 둔다.
CREATE TABLE data.alert_rule (
    id            text PRIMARY KEY,
    tenant_id     bigint NOT NULL CHECK (tenant_id >= 0),
    kind          text NOT NULL CHECK (kind IN ('realtime', 'periodic')),
    kind_reasons  jsonb NOT NULL DEFAULT '[]',
    rule_version  integer NOT NULL CHECK (rule_version >= 1),
    spec          jsonb NOT NULL,
    enabled       boolean NOT NULL,
    created_at    timestamptz NOT NULL,
    created_by    text NOT NULL,
    updated_at    timestamptz NOT NULL,
    updated_by    text NOT NULL
);
CREATE INDEX alert_rule_tenant ON data.alert_rule (tenant_id, id);

-- 기본 룰(콘텐츠) 덮어쓰기. 기본 룰과 따로 둬 업그레이드로 기본 룰이 바뀌어도 사용자 값이 남는다(§4.4.2).
CREATE TABLE data.alert_rule_override (
    content_rule_id text NOT NULL,
    tenant_id       bigint NOT NULL CHECK (tenant_id >= 0),
    override        jsonb NOT NULL,
    updated_at      timestamptz NOT NULL,
    updated_by      text NOT NULL,
    PRIMARY KEY (tenant_id, content_rule_id)
);

-- 알람 하나 = 룰 하나 × 대상 하나 × 묶음 키 값 하나. 룰 제목·종류는 발동 당시 값을 찍어 둔다 — 룰을 지워도 알람은 읽힌다.
CREATE TABLE data.alert (
    id              text PRIMARY KEY,
    tenant_id       bigint NOT NULL CHECK (tenant_id >= 0),
    site_id         bigint CHECK (site_id >= 0),
    rule_id         text NOT NULL,
    rule_version    integer NOT NULL CHECK (rule_version >= 1),
    rule_title      text NOT NULL,
    kind            text NOT NULL CHECK (kind IN ('realtime', 'periodic', 'health')),
    severity        text NOT NULL,
    severity_rank   smallint NOT NULL CHECK (severity_rank BETWEEN 1 AND 6),
    scope_type      text NOT NULL,
    scope_id        text NOT NULL,
    group_key       text NOT NULL,
    group_values    jsonb NOT NULL DEFAULT '[]',
    handling_state  text NOT NULL CHECK (handling_state IN ('new', 'acknowledged', 'assigned', 'resolved')),
    condition_state text NOT NULL CHECK (condition_state IN ('active', 'cleared')),
    assignee        text,
    count           bigint NOT NULL CHECK (count >= 0),
    reopen_count    integer NOT NULL DEFAULT 0 CHECK (reopen_count >= 0),
    first_at        timestamptz NOT NULL,
    last_at         timestamptz NOT NULL,
    in_maintenance  boolean NOT NULL DEFAULT false,
    late_evaluated  boolean NOT NULL DEFAULT false,
    evidence_filter jsonb,
    resolution_reason text CHECK (resolution_reason IN ('fixed', 'false_positive', 'planned', 'other', 'auto')),
    resolved_at     timestamptz,
    resolved_by     text,
    resolved_by_kind text CHECK (resolved_by_kind IN ('user', 'system')),
    parent_alert_id text,
    created_at      timestamptz NOT NULL,
    updated_at      timestamptz NOT NULL,
    CHECK ((handling_state = 'resolved') = (resolved_at IS NOT NULL))
);
-- 묶기의 기준: 열린(해결 전) 알람은 같은 키에 하나뿐이다(§4.8).
CREATE UNIQUE INDEX alert_open_key ON data.alert (tenant_id, rule_id, scope_type, scope_id, group_key)
    WHERE handling_state <> 'resolved';
-- 억제 창 안 재발: 같은 키의 가장 최근 해결 알람을 찾는다.
CREATE INDEX alert_resolved_key ON data.alert (tenant_id, rule_id, scope_type, scope_id, group_key, resolved_at DESC)
    WHERE handling_state = 'resolved';
-- 목록 기본 정렬(심각도 → 마지막 발생 → id, AL-R6).
CREATE INDEX alert_list_severity ON data.alert (tenant_id, severity_rank DESC, last_at DESC, id DESC);
CREATE INDEX alert_list_last ON data.alert (tenant_id, last_at DESC, id DESC);

-- 전이·메모·건수 이력. 고치지 않고 덧붙인다(건수 요약만 분 단위로 같은 행을 고친다 — AlertActivity `count`).
CREATE TABLE data.alert_activity (
    id         bigserial PRIMARY KEY,
    alert_id   text NOT NULL REFERENCES data.alert (id) ON DELETE CASCADE,
    at         timestamptz NOT NULL,
    actor_kind text NOT NULL CHECK (actor_kind IN ('user', 'system')),
    actor_id   text,
    kind       text NOT NULL CHECK (kind IN ('state', 'assign', 'memo', 'count', 'condition', 'severity')),
    from_value text,
    to_value   text,
    memo       text CHECK (char_length(memo) <= 4096)
);
CREATE INDEX alert_activity_alert ON data.alert_activity (alert_id, id DESC);

-- 통지 채널. 비밀 값은 config가 아니라 secrets(암호문)에 둔다(AL-N9). console은 만들지 않는다(alerting.yaml "통지").
CREATE TABLE data.notification_channel (
    id           text PRIMARY KEY,
    tenant_id    bigint NOT NULL CHECK (tenant_id >= 0),
    name         text NOT NULL,
    channel_type text NOT NULL,
    config       jsonb NOT NULL,
    secrets      text,
    enabled      boolean NOT NULL,
    last_test    jsonb,
    created_at   timestamptz NOT NULL,
    updated_at   timestamptz NOT NULL,
    UNIQUE (tenant_id, name)
);

-- 통지 기록. AL-N5 측정의 근거 자료(§4.8). latency_ms = server가 발동을 받은 때부터 이 시도의 결과까지.
CREATE TABLE data.notification_log (
    id           bigserial PRIMARY KEY,
    alert_id     text REFERENCES data.alert (id) ON DELETE CASCADE,
    channel_id   text NOT NULL,
    channel_type text NOT NULL,
    event        text NOT NULL,
    delivery_id  text NOT NULL,
    at           timestamptz NOT NULL,
    attempt      smallint NOT NULL CHECK (attempt BETWEEN 1 AND 10),
    result       text NOT NULL CHECK (result IN ('delivered', 'failed', 'skipped')),
    latency_ms   bigint CHECK (latency_ms >= 0),
    error_code   text,
    status_code  integer
);
CREATE INDEX notification_log_alert ON data.notification_log (alert_id, id DESC);
CREATE INDEX notification_log_at ON data.notification_log (at);

-- 유지보수 창: 알람은 만들고 통지만 막는다(AL-D3). scope_type이 없으면 테넌트 전체다.
CREATE TABLE data.maintenance_window (
    id         bigserial PRIMARY KEY,
    tenant_id  bigint NOT NULL CHECK (tenant_id >= 0),
    scope_type text,
    scope_id   text,
    starts_at  timestamptz NOT NULL,
    ends_at    timestamptz NOT NULL,
    reason     text CHECK (char_length(reason) <= 512),
    created_at timestamptz NOT NULL,
    created_by text NOT NULL,
    CHECK (ends_at > starts_at),
    CHECK ((scope_type IS NULL) = (scope_id IS NULL))
);
CREATE INDEX maintenance_window_tenant ON data.maintenance_window (tenant_id, ends_at);

-- 발동 멱등(realtime-alerting.md §3 "멱등"): 최근 10분의 firing_id를 기억한다. 오래된 행은 server가 치운다.
CREATE TABLE data.alert_firing_seen (
    firing_id   text PRIMARY KEY,
    alert_id    text,
    outcome     text NOT NULL,
    received_at timestamptz NOT NULL
);
CREATE INDEX alert_firing_seen_at ON data.alert_firing_seen (received_at);
