-- 저장된 검색 (작업 J42, spec/openapi/data-query.yaml createSavedSearch). data 스키마, 이력 표 data.query_schema_history.
-- 칸 이름은 계약(SavedSearch)의 이름을 따른다 — 응답으로 옮길 때 번역하지 않게.
-- 감사 표를 쓰지 않는다: 주요 설정 변경이 아니다(사용자 결정 2026-12-21 "주요 설정 변경만").

CREATE TABLE data.saved_search (
    id                 uuid PRIMARY KEY,
    tenant_id          bigint NOT NULL CHECK (tenant_id >= 0),
    owner_user_id      text NOT NULL CHECK (char_length(owner_user_id) BETWEEN 1 AND 64),
    owner_display_name text NOT NULL CHECK (char_length(owner_display_name) <= 128),
    name               text NOT NULL CHECK (char_length(name) BETWEEN 1 AND 128),
    visibility         text NOT NULL CHECK (visibility IN ('private', 'shared')),
    dsl                text NOT NULL CHECK (char_length(dsl) <= 8192),
    -- 기간은 상대(relative_seconds) 또는 절대(time_from·time_to) 하나다(SavedSearchTime oneOf).
    relative_seconds   integer CHECK (relative_seconds BETWEEN 60 AND 34560000),
    time_from          timestamptz,
    time_to            timestamptz,
    -- 열 목록(JSON 배열 글). NULL = 범위 프리셋 기본 열.
    columns_json       text CHECK (char_length(columns_json) <= 16384),
    view_state         text CHECK (char_length(view_state) <= 16384),
    created_at         timestamptz NOT NULL,
    updated_at         timestamptz NOT NULL,
    CHECK ((relative_seconds IS NOT NULL AND time_from IS NULL AND time_to IS NULL)
        OR (relative_seconds IS NULL AND time_from IS NOT NULL AND time_to IS NOT NULL AND time_from < time_to))
);

-- 목록 = 내 것 + 테넌트의 공유. 두 길 모두 색인으로 간다.
CREATE INDEX saved_search_owner ON data.saved_search (tenant_id, owner_user_id, updated_at DESC);
CREATE INDEX saved_search_shared ON data.saved_search (tenant_id, updated_at DESC) WHERE visibility = 'shared';
