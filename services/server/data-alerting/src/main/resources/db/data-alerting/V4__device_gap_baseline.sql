-- 장비별 평소 수신 간격 (작업 H33, monitoring.md MO-R2·MO-N4 v2, alerting.md §4.4.1 #1 "학습 후 MO-R2 판정").
--
-- 주기 룰 작업이 한 시간마다 롤업(1시간 버킷 건수 — MO-N2 "기준선 학습은 롤업에서만")에서 배워 여기 쓰고, 상태 평가기(모든 server)가 읽는다.
-- 학습은 server 하나만 하고(주기 룰 작업의 임대) 판정은 server마다 하므로 메모리가 아니라 표에 둔다.
-- typical_seconds[1..168]: 요일·시각대(UTC, 월요일 0시 = 1)별 평소 수신 간격(초) 가운데값. 그 시각대에 로그가 없었으면 NULL.
CREATE TABLE data.device_gap_baseline (
    tenant_id       bigint NOT NULL CHECK (tenant_id >= 0),
    device_id       bigint NOT NULL CHECK (device_id >= 1),
    first_seen      timestamptz NOT NULL,
    typical_seconds double precision[] NOT NULL CHECK (cardinality(typical_seconds) = 168),
    updated_at      timestamptz NOT NULL,
    PRIMARY KEY (tenant_id, device_id)
);
