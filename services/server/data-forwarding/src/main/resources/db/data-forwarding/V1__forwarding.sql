-- 전송 규칙 (작업 H32, docs/spec/forwarding.md §4.2 규칙 데이터 모델·§4.9 설정 저장과 전달, spec/openapi/forwarding.yaml).
--
-- 전송 전용 리비전(FW-D7): 수신 설정 리비전(config_revision_head)과 따로 간다. 규칙 쓰기와 이름 표(장비·장비 유형) 변화가 올린다.
-- rule_id는 시퀀스로 매기고 다시 쓰지 않는다 — Journal 소비자 이름이 forward-<rule_id>라 번호를 다시 쓰면 지운 규칙의 옛 offset이
-- 새 규칙에 붙는다(forwarding.md §4.1).

CREATE TABLE data.forward_revision_head (
    singleton    boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    revision     bigint NOT NULL CHECK (revision >= 0),
    -- 마지막으로 스냅샷에 실은 이름 표의 SHA-256. 다르면 리비전을 올린다(NamesSync).
    names_digest char(64),
    updated_at   timestamptz NOT NULL
);

CREATE SEQUENCE data.forward_rule_id_seq AS bigint START WITH 1 NO CYCLE;

CREATE TABLE data.forward_rule (
    rule_id     bigint PRIMARY KEY CHECK (rule_id >= 1),
    tenant_id   bigint NOT NULL CHECK (tenant_id BETWEEN 0 AND 4294967295),
    name        varchar(64) NOT NULL,
    enabled     boolean NOT NULL,
    -- ForwardRule의 칸(기본값을 채운 값): stream·dest·scope·format·advanced. 클라이언트 개인 키는 여기 없다.
    spec        jsonb NOT NULL,
    -- 클라이언트 개인 키(TLS mTLS) 암호문(SecretBox, FW-D9). 응답·감사·로그에 나가지 않는다.
    client_key  text,
    created_at  timestamptz NOT NULL,
    created_by  varchar(128) NOT NULL,
    updated_at  timestamptz NOT NULL,
    updated_by  varchar(128) NOT NULL,
    UNIQUE (tenant_id, name)
);
