-- 장비 수신 끊김 기록 (작업 H39 할 일 6, docs/spec/report.md RP-R10, spec/openapi/device-registry.yaml listDeviceOutages).
-- server가 장비별 마지막 수신을 보며 stale_after를 넘으면 행을 열고(ended_at NULL) 다시 받으면 닫는다. 400일 지나면 지운다.

CREATE TABLE device.device_outage (
    tenant_id   bigint       NOT NULL CHECK (tenant_id BETWEEN 0 AND 4294967295),
    device_id   bigint       NOT NULL REFERENCES device.device (id),
    -- 끊김 시작 = 끊기기 전 마지막 수신 시각
    started_at  timestamptz  NOT NULL,
    -- null = 아직 끊겨 있다. 끝 = 다시 받은 것을 본 시각
    ended_at    timestamptz  CHECK (ended_at IS NULL OR ended_at >= started_at),
    PRIMARY KEY (tenant_id, device_id, started_at)
);

-- 장비 하나에 열린 끊김은 하나뿐이다(두 번 열면 기간을 두 번 센다).
CREATE UNIQUE INDEX device_outage_open ON device.device_outage (tenant_id, device_id) WHERE ended_at IS NULL;
-- 기간 질의([from, to)에 걸친 것): 시작 시각으로 좁힌다.
CREATE INDEX device_outage_started ON device.device_outage (tenant_id, started_at);

-- 기록을 시작한 시각(recorded_since). 행 하나뿐이다 — 이보다 앞의 끊김은 모른다.
CREATE TABLE device.device_outage_recorder (
    id          smallint     PRIMARY KEY CHECK (id = 1),
    started_at  timestamptz  NOT NULL
);
