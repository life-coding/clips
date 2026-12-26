-- 체인 순번을 전달기가 매긴다 (docs/spec/access.md §4.4.4, 작업 FX5). platform 스키마의 다섯째 판이다.
--
-- 왜 바꾸나: 아웃박스 seq(bigserial)는 INSERT 때 매겨지지만 커밋은 다른 순서로 끝날 수 있다. 전달기가 "진행 위치보다 큰 seq"만
-- 읽으면, 늦게 커밋한 작은 seq는 영영 읽히지 않는다. 롤백으로 건너뛴 seq는 본체에서 "빠짐"처럼 보인다.
-- 그래서 seq는 **읽는 순서**로만 쓰고, 본체에 들어가는 체인 순번(chain_seq)은 전달기가 잠금 아래에서 빈틈 없이 매긴다.
--
-- 배정을 먼저 커밋하는 이유: 본체(ClickHouse)에 쓴 뒤 진행 위치를 적기 전에 죽으면 다시 보낸다(at-least-once). 그때 배정이
-- 사라졌다면 그 사이 늦게 커밋한 행이 끼어 같은 순번에 다른 이벤트가 붙고, 무결성 검사가 변조로 본다. 배정을 아웃박스에 남겨 두면
-- 다시 보낼 때 같은 순번·같은 해시가 나간다.

ALTER TABLE audit_outbox
    ADD COLUMN chain_seq bigint CHECK (chain_seq IS NULL OR chain_seq > 0),
    ADD COLUMN prev_hash text,
    ADD COLUMN hash      text,
    ADD CONSTRAINT audit_outbox_chain_uq UNIQUE (chain_seq),
    -- 배정은 셋이 함께 있거나 함께 없다.
    ADD CONSTRAINT audit_outbox_chain_whole CHECK ((chain_seq IS NULL) = (hash IS NULL) AND (hash IS NULL) = (prev_hash IS NULL));

COMMENT ON COLUMN audit_outbox.seq IS '읽는 순서. 커밋 순서와 다를 수 있어 체인 순번으로 쓰지 않는다';
COMMENT ON COLUMN audit_outbox.chain_seq IS '전달기가 매긴 체인 순번(본체 seq). 본체에 넣고 진행 위치를 적을 때까지 남는다';
COMMENT ON COLUMN audit_delivery.delivered_seq IS '본체에 넣은 마지막 체인 순번';
