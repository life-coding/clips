-- 계정·비밀번호 이력·세션·보안 정책 (docs/spec/access.md §4.3.1, 작업 P3). platform 스키마의 셋째 판이다.
--
-- 비밀값을 원문으로 두지 않는다: 비밀번호는 느린 단방향 해시(AC-N1), 세션은 식별자의 SHA-256만(AC-N2) — DB가 새도
-- 비밀번호·세션을 쓸 수 없게. 계정 행은 지우지 않는다(비활성화, AC-R9) — 감사의 actor.id가 끊기지 않게.

CREATE TABLE user_account (
    -- 불변 내부 ID(서버 생성). 감사의 actor.id다.
    user_id              text        NOT NULL CHECK (user_id ~ '^[A-Za-z0-9_-]{1,64}$'),
    -- ADR-0002. MVP는 0만 쓴다.
    tenant_id            bigint      NOT NULL DEFAULT 0 CHECK (tenant_id BETWEEN 0 AND 4294967295),
    -- 소문자로 정규화해 저장한다. 비활성 계정을 포함해 유일하고 다시 쓰지 않는다(AC-R9) — 행을 지우지 않으므로 유일 제약이 지킨다.
    login_id             text        NOT NULL CHECK (login_id ~ '^[a-z0-9._-]{3,64}$'),
    display_name         text        NOT NULL CHECK (char_length(display_name) BETWEEN 1 AND 128),
    email                text        CHECK (email IS NULL OR char_length(email) BETWEEN 3 AND 254),
    kind                 text        NOT NULL CHECK (kind IN ('superadmin', 'admin', 'readonly')),
    -- 권한 집합. MVP는 kind가 정해 저장한다(편집 경로 없음, AC-D15). 저장하는 이유는 access.md §4.3.1.
    permissions          text[]      NOT NULL,
    state                text        NOT NULL CHECK (state IN ('active', 'disabled')),
    -- pbkdf2-sha256$<반복>$<솔트>$<해시> (AC-D5). 형식에 알고리즘을 적어 두어 나중에 로그인하면서 옮겨 간다.
    password_hash        text        NOT NULL,
    password_changed_at  timestamptz NOT NULL,
    -- 1회용·임시 비밀번호(AC-R3). 변경 주기 만료는 password_changed_at으로 따로 계산한다.
    must_change_password boolean     NOT NULL,
    failed_count         integer     NOT NULL DEFAULT 0 CHECK (failed_count >= 0),
    -- 잠금. locked_until이 NULL이고 locked면 무기한이다(LockoutPolicy.duration_minutes = null).
    locked               boolean     NOT NULL DEFAULT false,
    locked_until         timestamptz,
    last_login_at        timestamptz,
    last_login_ip        text        CHECK (last_login_ip IS NULL OR char_length(last_login_ip) <= 45),
    created_at           timestamptz NOT NULL,
    created_by           text        NOT NULL,
    updated_at           timestamptz,
    updated_by           text,
    disabled_at          timestamptz,
    disabled_by          text,

    CONSTRAINT user_account_pk PRIMARY KEY (user_id),
    CONSTRAINT user_account_login_uq UNIQUE (tenant_id, login_id),
    CONSTRAINT user_account_lock_consistent CHECK (locked OR locked_until IS NULL)
);

-- 최상위 관리자는 테넌트마다 하나뿐이다(AC-R10). 설치가 두 번 돌거나 server가 둘이어도 둘째가 들어가지 못한다.
CREATE UNIQUE INDEX user_account_one_superadmin ON user_account (tenant_id) WHERE kind = 'superadmin';

COMMENT ON TABLE user_account IS '계정 (access.md §4.3.1). 행을 지우지 않는다 — 삭제는 비활성화다(AC-R9)';

-- 직전 비밀번호(재사용 금지 검사, AC-R2). 정책 상한(10개)만큼만 남긴다.
CREATE TABLE password_history (
    user_id        text        NOT NULL REFERENCES user_account (user_id),
    password_hash  text        NOT NULL,
    changed_at     timestamptz NOT NULL
);

CREATE INDEX password_history_user_idx ON password_history (user_id, changed_at DESC);

-- 서버 세션 (access.md §4.3.3, AC-D8·D9). 식별자 원문은 쿠키에만 있고 여기에는 해시만 있다(AC-N2).
CREATE TABLE session (
    -- SHA-256(식별자)의 16진수 64자.
    session_hash   text        NOT NULL CHECK (session_hash ~ '^[0-9a-f]{64}$'),
    -- 계정 상세의 세션 목록에 보이는 표시용 ID. 쿠키로 쓸 수 없다(access.yaml SessionSummary).
    display_id     text        NOT NULL CHECK (display_id ~ '^[A-Za-z0-9_-]{1,64}$'),
    user_id        text        NOT NULL REFERENCES user_account (user_id),
    -- 벽걸이 세션: 유휴 만료 없음, 동시 세션 상한에 세지 않음(AC-D8).
    kiosk          boolean     NOT NULL DEFAULT false,
    created_at     timestamptz NOT NULL,
    -- 사람이 한 마지막 요청. 자동 갱신 요청(X-Background: 1)은 늘리지 않는다. 메모리에서 늘리고 1분마다 적는다.
    last_seen_at   timestamptz NOT NULL,
    -- 늦어도 끝나는 시각(만들 때의 최대 시간). 정책이 바뀌면 판정은 created_at + 지금 정책으로 다시 계산한다.
    expires_at     timestamptz NOT NULL,
    source_ip      text        CHECK (source_ip IS NULL OR char_length(source_ip) <= 45),
    -- 표시용, 256자에서 자른다. 적대적 입력이다.
    user_agent     text        CHECK (user_agent IS NULL OR char_length(user_agent) <= 256),

    CONSTRAINT session_pk PRIMARY KEY (session_hash),
    CONSTRAINT session_display_uq UNIQUE (display_id)
);

CREATE INDEX session_user_idx ON session (user_id, created_at);

COMMENT ON TABLE session IS '서버 세션 (access.md §4.3.3). 식별자는 해시만 둔다. 만료·로그아웃·끊기면 지운다';

-- 보안 정책 (access.md §4.3.2·§4.3.3, access.yaml SecuritySettings). 행 하나. 범위는 계약과 같다.
CREATE TABLE security_settings (
    id                     boolean     NOT NULL DEFAULT true CHECK (id),
    password_min_length    integer     NOT NULL DEFAULT 10 CHECK (password_min_length BETWEEN 8 AND 64),
    password_min_classes   integer     NOT NULL DEFAULT 2 CHECK (password_min_classes BETWEEN 1 AND 4),
    password_history       integer     NOT NULL DEFAULT 2 CHECK (password_history BETWEEN 0 AND 10),
    -- NULL이면 변경 주기를 끈다.
    password_max_age_days  integer     DEFAULT 90 CHECK (password_max_age_days IS NULL OR password_max_age_days BETWEEN 1 AND 365),
    lockout_threshold      integer     NOT NULL DEFAULT 5 CHECK (lockout_threshold BETWEEN 3 AND 10),
    -- NULL이면 무기한 잠금(최상위 관리자만 푼다).
    lockout_minutes        integer     DEFAULT 10 CHECK (lockout_minutes IS NULL OR lockout_minutes BETWEEN 1 AND 10080),
    session_idle_minutes   integer     NOT NULL DEFAULT 30 CHECK (session_idle_minutes BETWEEN 10 AND 120),
    session_max_hours      integer     NOT NULL DEFAULT 12 CHECK (session_max_hours BETWEEN 1 AND 24),
    -- 감사 보관 기간. 하한 183(6개월) — ADR-0006 §4, AC-R20.
    audit_retention_days   integer     NOT NULL DEFAULT 365 CHECK (audit_retention_days BETWEEN 183 AND 3650),
    updated_at             timestamptz,
    updated_by             text,

    CONSTRAINT security_settings_pk PRIMARY KEY (id)
);

INSERT INTO security_settings (id) VALUES (true);

COMMENT ON TABLE security_settings IS '보안 정책과 감사 보관 기간. 행 하나. 변경은 감사(platform:security:write)';
