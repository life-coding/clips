-- 장비 대장 v1 (작업 H9). docs/spec/ingest-config.md §4.4, spec/openapi/device-registry.yaml.
-- 이 스키마는 device-registry 모듈만 쓴다(ADR-0005 규칙 2). 이력 표는 device.schema_history다(ADR-0005 결정 4).

CREATE TABLE device.device (
    id                bigint       PRIMARY KEY CHECK (id >= 1 AND id <= 9007199254740991),
    tenant_id         bigint       NOT NULL CHECK (tenant_id BETWEEN 0 AND 4294967295),
    site_id           bigint       NOT NULL CHECK (site_id BETWEEN 0 AND 4294967295),
    name              varchar(64)  NOT NULL,
    device_type_code  bigint       NOT NULL CHECK (device_type_code BETWEEN 1 AND 4294967295),
    ident_mode        varchar(16)  NOT NULL CHECK (ident_mode IN ('ip', 'hostname_first', 'header_id_first')),
    -- null = 장비 유형의 기본 로그 유형(IC-R6)
    log_type_id       varchar(64),
    -- null = 어플라이언스 시간대(IC-R8)
    timezone          varchar(64),
    enabled           boolean      NOT NULL,
    -- 이 행을 마지막으로 바꾼 설정 리비전(data.config_revision과 같은 수열)
    revision          bigint       NOT NULL,
    -- null = 사용 중. 행은 지우지 않는다(IC-R19, IC-D14)
    deleted_at        timestamptz,
    created_at        timestamptz  NOT NULL,
    updated_at        timestamptz  NOT NULL
);

-- 장비 번호는 다시 쓰지 않는다. 씨앗(IC-D10)이 번호를 정해 넣으면 그 뒤로 올린다.
CREATE SEQUENCE device.device_id_seq AS bigint START 1 MAXVALUE 9007199254740991 OWNED BY device.device.id;

-- 이름은 삭제되지 않은 장비끼리 테넌트 안에서 유일하다(대소문자 구분).
CREATE UNIQUE INDEX device_live_name ON device.device (tenant_id, name) WHERE deleted_at IS NULL;
CREATE INDEX device_type_live ON device.device (device_type_code) WHERE deleted_at IS NULL;

CREATE TABLE device.device_match_key (
    device_id    bigint       NOT NULL REFERENCES device.device (id),
    tenant_id    bigint       NOT NULL,
    kind         varchar(16)  NOT NULL CHECK (kind IN ('ip', 'hostname', 'header_id', 'allowed_source')),
    -- 요청에 온 순서(응답 배열 순서를 지킨다)
    position     smallint     NOT NULL,
    -- 응답에 보이는 값: IP는 정규화, 호스트 이름·헤더 ID는 등록한 글자 그대로
    value        varchar(255) NOT NULL,
    -- 비교 값: 호스트 이름·헤더 ID는 소문자(§4.2 규칙 2)
    match_value  varchar(255) NOT NULL,
    PRIMARY KEY (device_id, kind, match_value)
);

-- 식별 키는 테넌트 안에서 장비 하나에만 속한다. 허용 출발지는 겹쳐도 된다(중계 서버 하나 뒤 여러 장비).
-- 장비를 삭제하면 키 행을 지운다 — 키가 풀려 다른 장비가 쓸 수 있다(spec deleteDevice).
CREATE UNIQUE INDEX device_match_key_owner ON device.device_match_key (tenant_id, kind, match_value)
    WHERE kind <> 'allowed_source';

CREATE TABLE device.device_token (
    id            varchar(64)  PRIMARY KEY,
    device_id     bigint       NOT NULL REFERENCES device.device (id),
    tenant_id     bigint       NOT NULL,
    label         varchar(64),
    -- SHA-256(원문) 소문자 16진수. 원문은 저장하지 않는다(IC-N6)
    token_hash    char(64)     NOT NULL UNIQUE,
    created_at    timestamptz  NOT NULL,
    last_used_at  timestamptz,
    -- null = 활성
    revoked_at    timestamptz
);

CREATE INDEX device_token_active ON device.device_token (device_id) WHERE revoked_at IS NULL;
