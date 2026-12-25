-- 감사 체크포인트 (docs/spec/access.md §4.4.4, 작업 P4). platform 스키마의 넷째 판이다(V1 job, V2 audit_outbox, V3 iam).
--
-- 왜 있나: 감사 본체(ClickHouse audit_event)의 보관 기간(TTL)이 앞부분을 지우면 남은 첫 행의 prev_hash가 가리키는 행이 없다.
-- 그것이 보관 기간으로 지운 것인지 누가 지운 것인지 체인만으로는 가를 수 없다. 지워지기 직전의 (순번, 해시)를 하루 한 번
-- 여기 남겨, 무결성 검사가 이 순번 이하의 빠짐을 "보관 기간으로 지움"으로 본다.
--
-- 행은 지우지 않는다. 하루 한 행이라 1년이어도 365행이다.

CREATE TABLE audit_checkpoint (
    -- 이 순번까지는 보관 기간으로 지워졌을 수 있다.
    cut_seq          bigint      NOT NULL CHECK (cut_seq > 0),
    -- 그 행의 해시. 남은 첫 행이 바로 다음 순번이면 그 prev_hash와 같아야 한다.
    cut_hash         text        NOT NULL,
    -- 그 행이 일어난 시각. 사람이 체크포인트를 읽을 때 쓴다.
    cut_occurred_at  timestamptz NOT NULL,
    recorded_at      timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT audit_checkpoint_pk PRIMARY KEY (cut_seq)
);

COMMENT ON TABLE audit_checkpoint IS
    '감사 본체가 보관 기간으로 잘린 지점 (access.md §4.4.4). 무결성 검사가 보관 기간 삭제와 무단 삭제를 가른다';
