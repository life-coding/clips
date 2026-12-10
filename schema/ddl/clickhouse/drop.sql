-- ClickHouse DDL 되돌리기 (작업 F9). 생성물이다. 손으로 고치지 않는다. ./gradlew :services:server:data-store-clickhouse:generateDdl
-- 접속의 기본 DB 안에서만 지운다. 다른 흐름의 DB에 돌리지 않는다.

DROP VIEW IF EXISTS `entity_seen`;

DROP VIEW IF EXISTS `mv_entity_seen_daily_threat_src_ip`;

DROP VIEW IF EXISTS `mv_entity_seen_daily_threat_dst_ip`;

DROP VIEW IF EXISTS `mv_entity_seen_daily_threat_signature`;

DROP VIEW IF EXISTS `mv_entity_seen_daily_traffic_src_ip`;

DROP VIEW IF EXISTS `mv_entity_seen_daily_traffic_dst_port`;

DROP VIEW IF EXISTS `mv_entity_seen_daily_traffic_app`;

DROP TABLE IF EXISTS `entity_seen_daily`;

DROP VIEW IF EXISTS `ddos_attacks`;

DROP VIEW IF EXISTS `mv_ddos_attack_state_threat`;

DROP VIEW IF EXISTS `mv_ddos_attack_state`;

DROP TABLE IF EXISTS `ddos_attack_state`;

DROP VIEW IF EXISTS `mv_stats_1m_traffic`;

DROP VIEW IF EXISTS `mv_stats_1m_threat`;

DROP VIEW IF EXISTS `mv_stats_1m_ddos`;

DROP VIEW IF EXISTS `mv_stats_1m_auth_vpn`;

DROP VIEW IF EXISTS `mv_stats_1m_system`;

DROP VIEW IF EXISTS `mv_stats_1m_file_malware`;

DROP VIEW IF EXISTS `mv_stats_1m_raw`;

DROP VIEW IF EXISTS `mv_stats_1h_traffic`;

DROP VIEW IF EXISTS `mv_stats_1h_threat`;

DROP VIEW IF EXISTS `mv_stats_1h_ddos`;

DROP VIEW IF EXISTS `mv_stats_1h_auth_vpn`;

DROP VIEW IF EXISTS `mv_stats_1h_system`;

DROP VIEW IF EXISTS `mv_stats_1h_file_malware`;

DROP VIEW IF EXISTS `mv_stats_1h_raw`;

DROP VIEW IF EXISTS `mv_stats_1d_traffic`;

DROP VIEW IF EXISTS `mv_stats_1d_threat`;

DROP VIEW IF EXISTS `mv_stats_1d_ddos`;

DROP VIEW IF EXISTS `mv_stats_1d_auth_vpn`;

DROP VIEW IF EXISTS `mv_stats_1d_system`;

DROP VIEW IF EXISTS `mv_stats_1d_file_malware`;

DROP VIEW IF EXISTS `mv_stats_1d_raw`;

DROP VIEW IF EXISTS `mv_threat_1m_threat`;

DROP VIEW IF EXISTS `mv_threat_1h_threat`;

DROP VIEW IF EXISTS `mv_threat_1d_threat`;

DROP VIEW IF EXISTS `mv_device_types_1d_traffic`;

DROP VIEW IF EXISTS `mv_device_types_1d_threat`;

DROP VIEW IF EXISTS `mv_device_types_1d_ddos`;

DROP VIEW IF EXISTS `mv_device_types_1d_auth_vpn`;

DROP VIEW IF EXISTS `mv_device_types_1d_system`;

DROP VIEW IF EXISTS `mv_device_types_1d_file_malware`;

DROP VIEW IF EXISTS `mv_device_types_1d_raw`;

DROP VIEW IF EXISTS `mv_counter_1m_metrics`;

DROP VIEW IF EXISTS `mv_counter_1h_metrics`;

DROP VIEW IF EXISTS `mv_counter_1d_metrics`;

DROP TABLE IF EXISTS `rollup_stats_1m`;

DROP TABLE IF EXISTS `rollup_stats_1h`;

DROP TABLE IF EXISTS `rollup_stats_1d`;

DROP TABLE IF EXISTS `rollup_threat_1m`;

DROP TABLE IF EXISTS `rollup_threat_1h`;

DROP TABLE IF EXISTS `rollup_threat_1d`;

DROP TABLE IF EXISTS `rollup_device_types_1d`;

DROP TABLE IF EXISTS `rollup_counter_1m`;

DROP TABLE IF EXISTS `rollup_counter_1h`;

DROP TABLE IF EXISTS `rollup_counter_1d`;

DROP TABLE IF EXISTS `log_traffic`;

DROP TABLE IF EXISTS `log_threat`;

DROP TABLE IF EXISTS `log_ddos`;

DROP TABLE IF EXISTS `log_metrics`;

DROP TABLE IF EXISTS `log_auth_vpn`;

DROP TABLE IF EXISTS `log_system`;

DROP TABLE IF EXISTS `log_file_malware`;

DROP TABLE IF EXISTS `log_raw`;

