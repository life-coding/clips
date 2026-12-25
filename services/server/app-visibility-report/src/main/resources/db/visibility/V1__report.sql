-- 보고서 예약·이력 (docs/spec/report.md §4.1, 작업 H38). visibility 스키마의 주인은 이 모듈이다(ADR-0005 규칙 2).
--
-- 이력(report_run)은 작업 표(platform.job)와 따로 둔다 — 작업 기록은 purgeFinished로 지워지지만 보고서 이력은 보관 기간 동안 남아야 한다.
-- 예약을 지워도 이력은 남는다 — 그래서 report_run.schedule_id에 외래키를 두지 않는다.
-- 배열·객체 칸(항목·형식·받는 사람·파일·발송)은 jsonb다. 따로 묻지 않고 한 줄째 읽고 쓰기만 한다.

CREATE TABLE report_schedule (
    id              text        PRIMARY KEY,
    tenant_id       bigint      NOT NULL,
    name            text        NOT NULL,
    template_id     text        NOT NULL,
    disabled_items  jsonb       NOT NULL,
    cadence         jsonb       NOT NULL,
    formats         jsonb       NOT NULL,
    channel_id      text        NOT NULL,
    recipients      jsonb       NOT NULL,
    enabled         boolean     NOT NULL,
    owner_id        text        NOT NULL,
    owner_name      text,
    -- 생성 실패 메일을 받을 소유자 주소(RP-R9). 계정 메일이 없으면 null — 실패는 시스템 알람과 이력으로만 알린다.
    owner_email     text,
    next_run_at     timestamptz,
    last_run_id     text,
    created_at      timestamptz NOT NULL,
    updated_at      timestamptz NOT NULL
);

CREATE INDEX report_schedule_tenant ON report_schedule (tenant_id, name);
-- 스케줄러가 1분마다 "때가 된 켜진 예약"을 찾는다.
CREATE INDEX report_schedule_due ON report_schedule (next_run_at) WHERE enabled;

CREATE TABLE report_run (
    id               text        PRIMARY KEY,
    tenant_id        bigint      NOT NULL,
    template_id      text        NOT NULL,
    template_title   text        NOT NULL,
    template_version text        NOT NULL,
    period_from      timestamptz NOT NULL,
    period_to        timestamptz NOT NULL,
    compare_from     timestamptz NOT NULL,
    compare_to       timestamptz NOT NULL,
    time_zone        text        NOT NULL,
    disabled_items   jsonb       NOT NULL,
    formats          jsonb       NOT NULL,
    trigger_kind     text        NOT NULL CHECK (trigger_kind IN ('manual', 'schedule', 'test', 'retry')),
    schedule_id      text,
    user_id          text,
    retry_of         text,
    -- 메일을 보내는 실행(예약·시험·예약의 다시 시도)만 채운다. 수시 생성은 null.
    channel_id       text,
    recipients       jsonb,
    job_id           text,
    state            text        NOT NULL CHECK (state IN ('pending', 'running', 'succeeded', 'partially_succeeded',
                                                           'failed', 'skipped')),
    reason           text,
    item_errors      jsonb       NOT NULL DEFAULT '[]',
    attempts         integer     NOT NULL DEFAULT 0,
    retry_at         timestamptz,
    created_at       timestamptz NOT NULL,
    started_at       timestamptz,
    finished_at      timestamptz,
    elapsed_ms       bigint,
    files            jsonb       NOT NULL DEFAULT '[]',
    deliveries       jsonb       NOT NULL DEFAULT '[]',
    -- 예약 한 번이 실행을 둘 만들지 않는다(RP-N8 멱등 키 report:<예약 ID>:<기간 시작>). 시험·수시는 null.
    slot_key         text
);

CREATE UNIQUE INDEX report_run_slot ON report_run (tenant_id, schedule_id, slot_key) WHERE slot_key IS NOT NULL;
CREATE INDEX report_run_recent ON report_run (tenant_id, created_at DESC, id DESC);
CREATE INDEX report_run_schedule ON report_run (tenant_id, schedule_id, created_at DESC);
-- 예약 실행의 5분 뒤 다시 시도(RP-R9)를 스케줄러가 찾는다.
CREATE INDEX report_run_retry ON report_run (retry_at) WHERE retry_at IS NOT NULL;
