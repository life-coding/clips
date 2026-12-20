-- ADR-0005의 PostgreSQL 스키마. 현재 접속된 DB에 만든다.
-- init/01-databases.sql이 흐름별 DB마다 \i로 불러온다.
-- 이 디렉터리는 /docker-entrypoint-initdb.d가 아니라 /opt/clips/sql로 마운트한다.
-- 엔트리포인트가 이 파일을 기본 DB에 직접 실행하지 않게 하기 위해서다.

CREATE SCHEMA IF NOT EXISTS platform;    -- platform-*: 조직, 사용자, 역할, 라이선스, 설정, 작업, 감사 아웃박스
CREATE SCHEMA IF NOT EXISTS device;      -- device-*: 장비, 장비 그룹, 연결 정보, 커넥터 상태, Fleet
CREATE SCHEMA IF NOT EXISTS data;        -- data-*: 스키마·콘텐츠 버전, 룰 IR, 전송 설정, 상태 스냅샷 메타
CREATE SCHEMA IF NOT EXISTS visibility;  -- app-visibility-*: 대시보드, 저장 검색, 알람 설정, 보고서 정의
CREATE SCHEMA IF NOT EXISTS policy;      -- app-policy-* (추후): 정책 객체, 버전, 변경 요청
