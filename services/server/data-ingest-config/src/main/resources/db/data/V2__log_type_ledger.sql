-- 로그 유형 등록(H11): 사용자 등록 번호 대장. ADR-0011 §9-5(미결정 7의 결정: 10억 이상, 모듈당 field_id 1,000개 블록).
--
-- 번호는 server 대장이 발급하고 ingest는 범위·겹침만 본다(ingest-config.yaml LogTypeBundle). 같은 칸은 버전이 바뀌어도
-- 같은 field_id다 — 저장된 레코드의 칸 번호가 새 버전에서 다른 칸을 가리키지 않게(spec/journal/README.md §1.3).

-- 로그 유형 하나 = 사용자 모듈 하나. 처음 적용할 때 발급하고 다시 쓰지 않는다.
CREATE UNIQUE INDEX log_type_module_id ON data.log_type (module_id) WHERE module_id IS NOT NULL;
ALTER TABLE data.log_type ADD CONSTRAINT log_type_module_range CHECK (module_id IS NULL OR module_id >= 1000000000);

-- 원천 칸 하나의 번호 둘(원래 이름, raw.<칸>). 블록 [base, base+999] 안에서 순서대로 발급한다.
CREATE TABLE data.log_type_field (
    log_type_id   varchar(64)   NOT NULL REFERENCES data.log_type (id),
    column_name   varchar(256)  NOT NULL,
    field_id      bigint        NOT NULL,
    raw_field_id  bigint        NOT NULL,
    PRIMARY KEY (log_type_id, column_name)
);

CREATE UNIQUE INDEX log_type_field_id ON data.log_type_field (field_id);
CREATE UNIQUE INDEX log_type_raw_field_id ON data.log_type_field (raw_field_id);
