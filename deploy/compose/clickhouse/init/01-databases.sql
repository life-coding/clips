-- 흐름별 ClickHouse 데이터베이스.
--
-- 이름 규칙: clips_<흐름 기호 소문자>  (docs/plan/tasks/README.md의 작업 ID 접두어와 같다)
-- 자기 흐름의 DB만 쓴다. 다른 흐름의 DB를 지우거나 고치지 않는다 (AGENTS.md §6).
--
-- 멱등: IF NOT EXISTS. `down -v` 후 재기동하면 이 파일이 다시 실행되어 같은 상태가 된다.

CREATE DATABASE IF NOT EXISTS clips_a COMMENT 'A. schema';
CREATE DATABASE IF NOT EXISTS clips_c COMMENT 'C. journal';
CREATE DATABASE IF NOT EXISTS clips_d COMMENT 'D. ingest-go';
CREATE DATABASE IF NOT EXISTS clips_e COMMENT 'E. ingest-java';
CREATE DATABASE IF NOT EXISTS clips_f COMMENT 'F. store-ch';
CREATE DATABASE IF NOT EXISTS clips_g COMMENT 'G. store-lucene';
CREATE DATABASE IF NOT EXISTS clips_h COMMENT 'H. server-query';
CREATE DATABASE IF NOT EXISTS clips_h34 COMMENT 'H34. alert evidence e2e';
CREATE DATABASE IF NOT EXISTS clips_i COMMENT 'I. bench';
CREATE DATABASE IF NOT EXISTS clips_p4 COMMENT 'P4. audit store (bootstrap AuditHttpIT)';
