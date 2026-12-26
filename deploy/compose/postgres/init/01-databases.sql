-- 흐름별 PostgreSQL 데이터베이스와 ADR-0005의 스키마.
--
-- 이름 규칙: clips_<흐름 기호 소문자>  (ClickHouse와 같다)
-- 자기 흐름의 DB만 쓴다. 다른 흐름의 DB를 지우거나 고치지 않는다 (AGENTS.md §6).
--
-- 멱등: CREATE DATABASE에는 IF NOT EXISTS가 없으므로 \gexec로 없을 때만 만든다.
--       스키마는 CREATE SCHEMA IF NOT EXISTS를 쓴다.
--       psql 메타명령(\gexec, \connect)을 쓰므로 반드시 psql -f로 실행해야 한다.
--       docker-entrypoint-initdb.d는 psql로 실행하므로 그대로 동작한다.

\set ON_ERROR_STOP on

-- 1) 흐름별 DB
SELECT format('CREATE DATABASE %I OWNER %I', d, current_user)
  FROM (VALUES
    ('clips_a'),  -- A. schema
    ('clips_c'),  -- C. journal
    ('clips_d'),  -- D. ingest-go
    ('clips_e'),  -- E. ingest-java
    ('clips_f'),  -- F. store-ch
    ('clips_g'),  -- G. store-lucene
    ('clips_h'),  -- H. server-query
    ('clips_h9'), -- H9. 수신 설정(data-ingest-config·app-visibility-ops 통합 테스트가 스키마를 지우고 만든다 — clips_h와 따로)
    ('clips_h30'), -- H30. 알람(data-alerting 통합 테스트가 data·platform 스키마를 지우고 만든다)
    ('clips_h32'), -- H32. 전송 규칙·상태 평가기(data-forwarding·data-alerting 통합 테스트가 data·device·platform 스키마를 지우고 만든다)
    ('clips_h33'), -- H33. 주기 룰·7일 미리보기·로그 끊김 학습(data-alerting 통합 테스트가 data·platform 스키마를 지우고 만든다)
    ('clips_h34'), -- H34. 알람 근거 e2e(bootstrap AlertEvidenceE2eIT가 platform·data·device 스키마를 지우고 만든다 — ClickHouse에도 같은 이름)
    ('clips_h38'), -- H38. 보고서(app-visibility-report 통합 테스트가 visibility·platform·data 스키마를 지우고 만든다)
    ('clips_h39'), -- H39. 장비 끊김 기록(data-ingest-config DeviceOutagesIT가 device·data 스키마를 지우고 만든다)
    ('clips_i'),  -- I. bench
    ('clips_p1'), -- P1. 작업 실행(platform-job 통합 테스트가 platform 스키마를 지우고 만든다)
    ('clips_op2'), -- OP2. 설정 백업·복원 왕복(bootstrap BackupRoundTripIT가 platform·data·device·visibility 스키마를 지우고 두 번 띄운다)
    ('clips_p3'), -- P3. 계정·세션(platform-iam·bootstrap AccessHttpIT가 platform·data·device 스키마를 지우고 만든다)
    ('clips_p4'), -- P4. 감사 본체·조회(bootstrap AuditHttpIT가 platform·data·device·visibility 스키마를 지우고 만든다 — ClickHouse에도 같은 이름)
    ('clips_r1')  -- R1. 실시간 룰 스냅샷(data-alerting RealtimeRuleSnapshotIT)
  ) AS t(d)
 WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = t.d)
\gexec

-- 2) 각 DB 안에 ADR-0005의 계층·도메인 스키마
--    platform / device / data / visibility / policy
--    모듈은 자기 스키마에만 쓴다. 스키마 간 외래키는 아래 계층 방향으로만 허용한다.
\connect clips_a
\i /opt/clips/sql/schemas.sql
\connect clips_c
\i /opt/clips/sql/schemas.sql
\connect clips_d
\i /opt/clips/sql/schemas.sql
\connect clips_e
\i /opt/clips/sql/schemas.sql
\connect clips_f
\i /opt/clips/sql/schemas.sql
\connect clips_g
\i /opt/clips/sql/schemas.sql
\connect clips_h
\i /opt/clips/sql/schemas.sql
\connect clips_h9
\i /opt/clips/sql/schemas.sql
\connect clips_h30
\i /opt/clips/sql/schemas.sql
\connect clips_h32
\i /opt/clips/sql/schemas.sql
\connect clips_h33
\i /opt/clips/sql/schemas.sql
\connect clips_h34
\i /opt/clips/sql/schemas.sql
\connect clips_h38
\i /opt/clips/sql/schemas.sql
\connect clips_h39
\i /opt/clips/sql/schemas.sql
\connect clips_i
\i /opt/clips/sql/schemas.sql
\connect clips_p1
\i /opt/clips/sql/schemas.sql
\connect clips_op2
\i /opt/clips/sql/schemas.sql
\connect clips_p3
\i /opt/clips/sql/schemas.sql
\connect clips_p4
\i /opt/clips/sql/schemas.sql
\connect clips_r1
\i /opt/clips/sql/schemas.sql
