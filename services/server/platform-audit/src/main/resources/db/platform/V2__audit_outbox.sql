-- 감사 아웃박스 (ADR-0006 §결정 3). platform 스키마의 둘째 판이다.
--
-- 왜 아웃박스인가: 상태를 바꾸는 작업은 변경과 감사 이벤트를 **같은 트랜잭션**으로 넣어야 한다.
-- 변경 뒤 비동기로 발행하면 프로세스가 그 사이에 죽을 때 변경은 남고 감사는 유실된다
-- (ADR-0006 §검토한 대안). 같은 트랜잭션이면 커밋된 변경에는 반드시 감사가 따라붙는다.
--
-- 왜 본체를 여기 두지 않나: 감사로그 본체는 ClickHouse다(ADR-0006 §결정 4, ADR-0010 §2가 명시적으로 뺐다).
-- 이 표는 **전달 대기열**이고 전달 후 삭제한다. PostgreSQL을 작게 유지하는 것이 ADR-0010 §2의 조건이다.

CREATE TABLE audit_outbox (
    -- 전달 순서이자 해시체인의 순번이다. 한 줄로 세워야 체인이 갈라지지 않는다.
    seq             bigserial   NOT NULL,
    event_id        text        NOT NULL,
    occurred_at     timestamptz NOT NULL DEFAULT now(),
    -- ADR-0002 §6. 온프레미스 기본값은 0이다.
    tenant_id       bigint      NOT NULL DEFAULT 0 CHECK (tenant_id BETWEEN 0 AND 4294967295),
    site_id         bigint      CHECK (site_id IS NULL OR site_id BETWEEN 0 AND 4294967295),
    -- 주체 (ADR-0006 §결정 1 who).
    actor_type      text        NOT NULL CHECK (actor_type IN ('user', 'api_client', 'system', 'ai_delegate')),
    actor_id        text        NOT NULL,
    -- 위임한 사용자. AI가 누구 권한으로 했는지 모르면 추적이 끊긴다(ADR-0003 §결정 6).
    on_behalf_of    text,
    source_ip       text,
    auth_method     text,
    -- 동작. 권한 문자열과 **같은 형식**이다(ADR-0003). 같은 문자열을 쓰면 권한과 감사가 어긋날 수 없다.
    action          text        NOT NULL CHECK (action ~ '^[a-z][a-z0-9_-]*:[a-z][a-z0-9_-]*:[a-z][a-z0-9_-]*$'),
    resource_type   text,
    resource_id     text,
    -- 지워진 뒤에도 무엇이었는지 알 수 있게 이름을 찍어 둔다.
    resource_name   text,
    outcome         text        NOT NULL CHECK (outcome IN ('success', 'failure', 'denied')),
    reason          text,
    -- 변경 전후. 읽기 동작에는 없다. 비밀정보·개인정보는 넣기 전에 마스킹한다.
    change_before   jsonb,
    change_after    jsonb,
    -- 무엇을 가렸는지는 밝힌다 — 가린 사실 자체를 숨기면 감사가 아니다.
    masked_fields   text[]      NOT NULL DEFAULT '{}',
    -- 요청·작업을 잇는 값 (ADR-0008, ADR-0007).
    request_id      text,
    job_id          text,

    CONSTRAINT audit_outbox_pk PRIMARY KEY (seq),
    CONSTRAINT audit_outbox_event_uq UNIQUE (event_id),
    -- 실패·거부에는 이유가 있어야 한다. 이유 없는 거부는 감사로서 쓸모가 없다.
    CONSTRAINT audit_outbox_reason_present CHECK (outcome = 'success' OR reason IS NOT NULL)
);

COMMENT ON TABLE audit_outbox IS
    '감사 이벤트 전달 대기열 (ADR-0006 §결정 3). 본체는 ClickHouse이고 전달 후 이 행은 지운다';

-- 전달기는 seq 순으로 읽는다. 체인을 잇기 위해 순서가 중요하다.
CREATE INDEX audit_outbox_seq_idx ON audit_outbox (seq);

-- 전달기의 진행 위치와 해시체인의 끝.
--
-- 왜 표로 두나: 전달기가 죽었다 살아날 때 어디까지 보냈는지와 직전 해시를 알아야 체인을 이어 쓸 수 있다.
-- 행이 하나뿐이라 id를 고정하고 제약으로 못 박는다.
CREATE TABLE audit_delivery (
    id            boolean     NOT NULL DEFAULT true CHECK (id),
    -- 여기까지 ClickHouse에 넣었다.
    delivered_seq bigint      NOT NULL DEFAULT 0 CHECK (delivered_seq >= 0),
    -- 마지막으로 넣은 이벤트의 해시. 다음 이벤트가 이것을 품어 체인이 된다.
    last_hash     text        NOT NULL DEFAULT '',
    updated_at    timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT audit_delivery_pk PRIMARY KEY (id)
);

INSERT INTO audit_delivery (id) VALUES (true);

COMMENT ON TABLE audit_delivery IS
    '감사 전달기의 진행 위치와 해시체인의 끝. 행이 하나다 (ADR-0006 §결정 4)';
