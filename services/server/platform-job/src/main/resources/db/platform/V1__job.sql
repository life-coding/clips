-- 작업 실행 프레임워크 (ADR-0007). platform 스키마의 첫 표다.
--
-- 왜 DB가 곧 큐인가 (ADR-0007 §결정 2): 어플라이언스에 프로세스를 늘리지 않기 위해서다. 꺼낼 때
-- SELECT ... FOR UPDATE SKIP LOCKED를 쓰고 실행 중인 것은 임대(lease)로 관리한다. server가 여러 대여도
-- 같은 행을 둘이 집어 가지 않는다.
--
-- 왜 이력을 쌓지 않나 (ADR-0010 §2): 끝난 작업은 보관 기간 뒤 지운다. "누가 무엇을 했나"의 영구 기록은
-- 감사 이벤트(ADR-0006)이고 ClickHouse에 있다. 여기는 현재 상태(head)만 둔다.

CREATE TABLE job (
    id              text        NOT NULL,
    -- ADR-0002 §6: 테넌트 범위 표는 모두 tenant_id를 가진다. 온프레미스 기본값은 0이다.
    tenant_id       bigint      NOT NULL DEFAULT 0 CHECK (tenant_id BETWEEN 0 AND 4294967295),
    -- <도메인>.<동작>. platform-job은 이 값의 의미를 모른다 — 종류별 핸들러가 등록한다(ADR-0007 §결정 1).
    kind            text        NOT NULL CHECK (kind ~ '^[a-z][a-z0-9]*(\.[a-z][a-z0-9]*)+$'),
    state           text        NOT NULL CHECK (state IN (
                                    'pending', 'running', 'succeeded', 'partially_succeeded', 'failed', 'cancelled')),
    -- 작업 종류가 해석하는 입력. 구조는 종류마다 달라 JSONB다(ADR-0010 §3과 같은 발상).
    params          jsonb       NOT NULL DEFAULT '{}'::jsonb,
    -- 끝난 작업의 결과. 모양도 종류마다 다르다.
    result          jsonb,
    created_by      text        NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now(),
    started_at      timestamptz,
    finished_at     timestamptz,
    -- 진행률. total은 모를 수 있다 — 내보내기는 다 뽑아 보기 전에는 바이트 수를 모른다.
    progress_done   bigint      NOT NULL DEFAULT 0 CHECK (progress_done >= 0),
    progress_total  bigint      CHECK (progress_total IS NULL OR progress_total >= 0),
    progress_unit   text        NOT NULL DEFAULT 'rows' CHECK (progress_unit IN ('bytes', 'rows', 'targets')),
    -- 몇 번째 실행인가. 재시작 복구로 다시 돌면 늘어난다. 1보다 크면 앞선 시도가 끊겼다는 뜻이다.
    attempt         integer     NOT NULL DEFAULT 0 CHECK (attempt >= 0),
    max_attempts    integer     NOT NULL DEFAULT 3 CHECK (max_attempts >= 1),
    -- 실행기가 집어 간 임대. 이 시각이 지나면 다른 실행기가 집어 갈 수 있다(재시작 복구, ADR-0007 §결정 4).
    lease_until     timestamptz,
    lease_owner     text,
    -- 취소 신호. running인 작업은 바로 멈출 수 없으므로 깃발을 세우고 핸들러가 본다.
    cancel_requested boolean    NOT NULL DEFAULT false,
    error_code      text,
    error_message   text,
    -- 멱등 키. 같은 키로 두 번 요청하면 작업이 하나만 생긴다(ADR-0007 §결정 4).
    idempotency_key text,

    CONSTRAINT job_pk PRIMARY KEY (id),
    -- 끝난 작업에는 끝난 시각이 있고, 끝나지 않은 작업에는 없다. 둘이 어긋나면 화면이 영원히 도는 작업을 그린다.
    CONSTRAINT job_finished_consistent CHECK (
        (state IN ('succeeded', 'partially_succeeded', 'failed', 'cancelled')) = (finished_at IS NOT NULL)),
    -- 실패에는 이유가 있어야 한다. 이유 없는 실패는 운영자가 손쓸 수 없다.
    CONSTRAINT job_failure_has_reason CHECK (state <> 'failed' OR error_code IS NOT NULL)
);

-- 같은 테넌트 안에서 멱등 키는 하나다. NULL은 여러 개여도 된다(키를 안 준 요청).
CREATE UNIQUE INDEX job_idempotency_uq ON job (tenant_id, kind, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

-- 큐에서 꺼낼 때 쓰는 길: 집어 갈 수 있는 것(pending, 또는 임대가 끝난 running)을 오래된 순으로.
CREATE INDEX job_claimable_idx ON job (state, lease_until, created_at);

-- 목록 화면: 테넌트 안에서 최근 순, 종류로 거르기.
CREATE INDEX job_recent_idx ON job (tenant_id, created_at DESC);

COMMENT ON TABLE job IS '작업 실행 (ADR-0007). 큐이자 현재 상태다. 이력은 감사 이벤트(ADR-0006)에 있다';

-- 대상이 여럿인 작업(장비 10대에 설정 적용 등)의 대상별 단위.
--
-- 내보내기는 대상이 하나(질의 하나)라 이 표를 쓰지 않는다. 그래도 지금 만드는 이유: ADR-0007 §결정 1이
-- Job/Task 2층을 정했고, 나중에 추가하면 이미 도는 작업들의 모델이 바뀐다.
CREATE TABLE job_task (
    job_id       text        NOT NULL,
    seq          integer     NOT NULL CHECK (seq >= 0),
    -- 무엇에 대한 단위인가(예: 장비 ID). 종류마다 뜻이 달라 문자열이다.
    target       text        NOT NULL,
    state        text        NOT NULL CHECK (state IN ('pending', 'running', 'succeeded', 'failed', 'cancelled')),
    attempt      integer     NOT NULL DEFAULT 0 CHECK (attempt >= 0),
    result       jsonb,
    error_code   text,
    error_message text,
    started_at   timestamptz,
    finished_at  timestamptz,

    CONSTRAINT job_task_pk PRIMARY KEY (job_id, seq),
    -- 같은 계층 안의 외래키다(ADR-0005 규칙 3은 스키마를 가로지르는 것만 다룬다).
    CONSTRAINT job_task_job_fk FOREIGN KEY (job_id) REFERENCES job (id) ON DELETE CASCADE
);

CREATE INDEX job_task_job_idx ON job_task (job_id, state);

COMMENT ON TABLE job_task IS 'Job의 대상별 단위 (ADR-0007 §결정 1). 부분 실패를 표현한다';
