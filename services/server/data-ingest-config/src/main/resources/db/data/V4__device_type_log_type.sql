-- 장비 유형의 로그 유형 목록과 적용 + 붙이기 (작업 H40, docs/spec/ingest-config.md v3 §4.11·§4.14·§4.15·§4.16).
--
-- 장비 유형 목록 = 기본 제공 묶음(콘텐츠가 정한다 — 표에 쓰지 않는다) + 이 표에 붙인 사용자 유형. 내장·사용자 장비 유형 모두.
-- 옛 칸 data.device_type.default_log_type_id는 J47 병합 뒤 지운다. 그때까지는 이관(§4.16, server 기동 때 LogTypeListMigration)이
-- 값을 이 표로 옮기고 비운다.

CREATE TABLE data.device_type_log_type (
    tenant_id         bigint        NOT NULL DEFAULT 0 CHECK (tenant_id BETWEEN 0 AND 4294967295),
    -- 내장(1~999)도 받는다 — 그래서 data.device_type을 외래 키로 가리키지 않는다(내장 유형은 콘텐츠 팩에 있다)
    device_type_code  bigint        NOT NULL CHECK (device_type_code BETWEEN 1 AND 4294967295),
    log_type_id       varchar(64)   NOT NULL REFERENCES data.log_type (id),
    -- 0부터. 유효 목록에서 기본 제공 묶음 뒤에 이 순서로 붙는다
    position          smallint      NOT NULL CHECK (position >= 0),
    attached_at       timestamptz   NOT NULL,
    attached_by       varchar(128)  NOT NULL,
    PRIMARY KEY (tenant_id, device_type_code, log_type_id)
);

CREATE UNIQUE INDEX device_type_log_type_position ON data.device_type_log_type (tenant_id, device_type_code, position);
CREATE INDEX device_type_log_type_by_log_type ON data.device_type_log_type (log_type_id);

-- 적용하면서 붙인 곳(log-onboarding.yaml Activation.attach). 붙이지 않은 적용은 비어 있다.
ALTER TABLE data.log_type_activation
    ADD COLUMN attach_scope varchar(16) CHECK (attach_scope IN ('device_type', 'device', 'none')),
    ADD COLUMN attach_device_type_code bigint CHECK (attach_device_type_code BETWEEN 1 AND 4294967295),
    ADD COLUMN attach_device_id bigint CHECK (attach_device_id BETWEEN 1 AND 9007199254740991);
