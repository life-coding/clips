-- 수신 설정 v1 (작업 H9). docs/spec/ingest-config.md §4.4·§4.5, spec/openapi/ingest-config.yaml.
-- data 스키마의 이 표들은 data-ingest-config 모듈만 쓴다(ADR-0005 규칙 2). 이력 표는 data.ingest_config_schema_history다
-- (data 스키마는 다른 data-* 모듈도 쓸 것이라 이력 표 이름에 모듈을 붙인다, ADR-0005 결정 4).

-- 설정 리비전의 머리(한 행). 모든 설정 쓰기 트랜잭션이 이 행을 FOR UPDATE로 잡아 한 줄로 선다.
CREATE TABLE data.config_revision_head (
    singleton   boolean      PRIMARY KEY DEFAULT true CHECK (singleton),
    revision    bigint       NOT NULL CHECK (revision >= 0),
    updated_at  timestamptz  NOT NULL
);

-- 리비전 기록. 최근 N개만 남긴다 — 변경 본문은 감사 이벤트에 있다(ADR-0010 §2, ingest-config.yaml "리비전").
CREATE TABLE data.config_revision (
    revision    bigint        PRIMARY KEY,
    created_at  timestamptz   NOT NULL,
    actor       varchar(128)  NOT NULL,
    summary     varchar(256)  NOT NULL
);

CREATE TABLE data.listener (
    id                 varchar(64)  PRIMARY KEY CHECK (id ~ '^[a-z0-9][a-z0-9_-]{0,63}$'),
    -- 어플라이언스 설정이라 테넌트에 속하지 않는다. 모든 표에 tenant_id를 둔다는 규칙(§4.4)을 따라 0으로 둔다.
    tenant_id          bigint       NOT NULL DEFAULT 0,
    name               varchar(64)  NOT NULL,
    protocol           varchar(8)   NOT NULL CHECK (protocol IN ('udp', 'tcp', 'tls', 'http')),
    bind               varchar(64)  NOT NULL,
    port               integer      NOT NULL CHECK (port BETWEEN 1 AND 65535),
    tls_profile        varchar(64),
    recv_buffer_bytes  integer      CHECK (recv_buffer_bytes BETWEEN 0 AND 268435456),
    enabled            boolean      NOT NULL,
    -- null = 모든 ingest가 연다
    instance           varchar(64),
    revision           bigint       NOT NULL,
    created_at         timestamptz  NOT NULL,
    updated_at         timestamptz  NOT NULL
);

-- 같은 ingest 범위에서 같은 (protocol, bind, port)는 하나. null instance(모든 ingest)와의 겹침은 코드가 잠금 안에서 본다.
CREATE UNIQUE INDEX listener_endpoint ON data.listener (coalesce(instance, ''), protocol, bind, port);

-- 사용자 정의 장비 유형(코드 1000+). 내장(1~999)은 콘텐츠 팩에 있다.
CREATE TABLE data.device_type (
    code                 bigint       PRIMARY KEY CHECK (code BETWEEN 1000 AND 4294967295),
    tenant_id            bigint       NOT NULL DEFAULT 0,
    name                 varchar(32)  NOT NULL,
    -- 유일성 비교 값: 대문자, '-'를 '_'로(A9 규칙)
    name_key             varchar(32)  NOT NULL,
    display_name         varchar(32)  NOT NULL,
    ocsf_device_type_id  integer      CHECK (ocsf_device_type_id >= 0),
    default_log_type_id  varchar(64),
    retired              boolean      NOT NULL DEFAULT false,
    revision             bigint       NOT NULL,
    created_at           timestamptz  NOT NULL,
    updated_at           timestamptz  NOT NULL
);

CREATE UNIQUE INDEX device_type_live_name ON data.device_type (name_key) WHERE NOT retired;

-- 사용자 등록 로그 유형(log-onboarding.yaml LogType). 내장 로그 유형(schema/parsers)은 콘텐츠 팩에 있다.
CREATE TABLE data.log_type (
    id              varchar(64)   PRIMARY KEY CHECK (id ~ '^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$'),
    tenant_id       bigint        NOT NULL DEFAULT 0,
    display_name    varchar(128)  NOT NULL,
    module_id       bigint,
    candidate_id    varchar(64),
    active_version  integer,
    draft_version   integer,
    created_at      timestamptz   NOT NULL,
    updated_at      timestamptz   NOT NULL
);

-- 매핑 버전(log-onboarding.yaml MappingVersion). 버전은 불변이고 초안만 고친다(ADR-0011 §9-6).
CREATE TABLE data.log_type_version (
    log_type_id       varchar(64)   NOT NULL REFERENCES data.log_type (id),
    version           integer       NOT NULL CHECK (version >= 1),
    state             varchar(8)    NOT NULL CHECK (state IN ('draft', 'active', 'inactive')),
    -- 초안 동시 수정 검사(MappingVersion.revision). 설정 리비전과 다른 수열이다
    edit_revision     integer       NOT NULL DEFAULT 1,
    based_on_version  integer,
    mapping           jsonb         NOT NULL,
    samples           jsonb         NOT NULL DEFAULT '[]',
    issues            jsonb         NOT NULL DEFAULT '[]',
    -- ingest가 컴파일할 묶음(ingest-config.yaml LogTypeBundle의 parser·log_schema·mappings·dictionaries·field_ids·
    -- module_ids). 매핑 문서를 schema/ 형식으로 바꾼 결과다. 없으면 스냅샷에 싣지 못한다
    bundle            jsonb,
    created_at        timestamptz   NOT NULL,
    created_by        varchar(128)  NOT NULL,
    comment           varchar(512),
    PRIMARY KEY (log_type_id, version)
);

-- 활성판은 로그 유형마다 하나다.
CREATE UNIQUE INDEX log_type_version_active ON data.log_type_version (log_type_id) WHERE state = 'active';

-- 적용·되돌리기 이력(log-onboarding.yaml Activation).
CREATE TABLE data.log_type_activation (
    id                varchar(64)   PRIMARY KEY,
    log_type_id       varchar(64)   NOT NULL REFERENCES data.log_type (id),
    version           integer       NOT NULL,
    previous_version  integer,
    kind              varchar(8)    NOT NULL CHECK (kind IN ('activate', 'rollback')),
    status            varchar(8)    NOT NULL CHECK (status IN ('pending', 'applied', 'failed')),
    -- 이 활성화로 오른 설정 리비전. 재처리(IC-R18)가 ingest의 적용 리비전과 비교한다
    config_revision   bigint        NOT NULL,
    requested_at      timestamptz   NOT NULL,
    applied_at        timestamptz,
    requested_by      varchar(128)  NOT NULL,
    comment           varchar(512),
    detail            varchar(512)
);
