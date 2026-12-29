-- 장비의 로그 유형 목록 (작업 H40, docs/spec/ingest-config.md v3 §4.11·§4.15·§4.16, spec/openapi/device-registry.yaml).
--
-- 장비는 로그 유형 하나(log_type_id)가 아니라 목록을 갖는다: "장비 유형 목록을 쓰나" + 그 장비에만 붙인 유형.
-- 옛 칸 device.log_type_id는 J47 병합 뒤의 다음 마이그레이션에서 지운다. 그때까지는 이관(§4.16)이 읽고 비운다 —
-- 값을 목록으로 옮기는 일은 콘텐츠 팩(장비 유형의 기본 제공 묶음)을 알아야 해서 SQL이 아니라 server 기동 때 한다
-- (data-ingest-config LogTypeListMigration).

-- 기본 true: 지금까지의 모든 장비는 장비 유형의 목록(옛 "장비 유형 기본")을 썼다. log_type_id가 기본이 아닌 장비만 이관이 false로 바꾼다.
ALTER TABLE device.device ADD COLUMN use_device_type_log_types boolean NOT NULL DEFAULT true;

-- 그 장비에만 붙인 로그 유형(붙인 순). 로그 유형이 있는지는 data 계층이 참조 검사로 본다(외래 키를 남의 스키마에 걸지 않는다, ADR-0005).
CREATE TABLE device.device_log_type (
    tenant_id    bigint       NOT NULL CHECK (tenant_id BETWEEN 0 AND 4294967295),
    device_id    bigint       NOT NULL REFERENCES device.device (id),
    log_type_id  varchar(64)  NOT NULL CHECK (log_type_id ~ '^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$'),
    -- 0부터. 유효 목록에서 장비 유형 목록 뒤에 이 순서로 붙는다(§4.11)
    position     smallint     NOT NULL CHECK (position >= 0),
    PRIMARY KEY (device_id, log_type_id)
);

CREATE UNIQUE INDEX device_log_type_position ON device.device_log_type (device_id, position);
-- "이 로그 유형을 붙인 장비"(LogType.attachments)를 찾는다.
CREATE INDEX device_log_type_by_log_type ON device.device_log_type (tenant_id, log_type_id);
