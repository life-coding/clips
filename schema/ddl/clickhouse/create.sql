-- ClickHouse DDL (작업 F9). 생성물이다. 손으로 고치지 않는다. ./gradlew :services:server:data-store-clickhouse:generateDdl
-- 입력: :schema:model (schema_version 12) + schema/ddl/clickhouse/storage.properties
-- DB 이름이 없다. 적용할 DB를 접속의 기본 DB로 정하고 돌린다 (README.md).

CREATE TABLE IF NOT EXISTS `log_traffic`
(
    `journal_stream` LowCardinality(String),
    `journal_generation` LowCardinality(String),
    `journal_offset` UInt64,
    `event_time` DateTime64(6, 'UTC'),
    `recv_time` DateTime64(6, 'UTC'),
    `tenant_id` UInt32,
    `site_id` UInt32,
    `device_id` UInt64,
    `device_type` UInt32,
    `module_id` UInt32,
    `schema_version` UInt32,
    `flags` UInt32,
    `expand_index` UInt8,
    `category` LowCardinality(String) ALIAS 'traffic',
    `action` LowCardinality(Nullable(String)),
    `severity` Nullable(Int32),
    `src_ip` Nullable(IPv6),
    `src_port` Nullable(Int32),
    `src_country` LowCardinality(Nullable(String)),
    `dst_ip` Nullable(IPv6),
    `dst_port` Nullable(Int32),
    `dst_country` LowCardinality(Nullable(String)),
    `proto` Nullable(Int32),
    `user` Nullable(String),
    `rule` Nullable(String),
    `bytes` Nullable(Int64),
    `pkts` Nullable(Int64),
    `session_id` Nullable(String),
    `class_uid` Nullable(Int32),
    `category_uid` Nullable(Int32),
    `activity_id` Nullable(Int32),
    `type_uid` Nullable(Int64),
    `status_id` Nullable(Int32),
    `action_id` Nullable(Int32),
    `disposition_id` Nullable(Int32),
    `src_mac` Nullable(String),
    `dst_mac` Nullable(String),
    `threat_intel_type` Nullable(String),
    `policy` LowCardinality(Nullable(String)),
    `src_zone` LowCardinality(Nullable(String)),
    `dst_zone` LowCardinality(Nullable(String)),
    `src_iface` LowCardinality(Nullable(String)),
    `dst_iface` LowCardinality(Nullable(String)),
    `nat_type` LowCardinality(Nullable(String)),
    `nat_src_ip` Nullable(IPv6),
    `nat_src_port` Nullable(Int32),
    `nat_dst_ip` Nullable(IPv6),
    `nat_dst_port` Nullable(Int32),
    `app` LowCardinality(Nullable(String)),
    `service` LowCardinality(Nullable(String)),
    `session_state` LowCardinality(Nullable(String)),
    `duration_s` Nullable(Int64),
    `tx_bytes` Nullable(Int64),
    `rx_bytes` Nullable(Int64),
    `tx_pkts` Nullable(Int64),
    `rx_pkts` Nullable(Int64),
    `src_hostname` Nullable(String),
    `dst_hostname` Nullable(String),
    `tcp_flag_history` Nullable(String),
    `action__key` LowCardinality(Nullable(String)),
    `src_country__key` LowCardinality(Nullable(String)),
    `dst_country__key` LowCardinality(Nullable(String)),
    `user__key` Nullable(String),
    `rule__key` Nullable(String),
    `src_mac__key` Nullable(String),
    `dst_mac__key` Nullable(String),
    `threat_intel_type__key` Nullable(String),
    `policy__key` LowCardinality(Nullable(String)),
    `src_zone__key` LowCardinality(Nullable(String)),
    `dst_zone__key` LowCardinality(Nullable(String)),
    `src_iface__key` LowCardinality(Nullable(String)),
    `dst_iface__key` LowCardinality(Nullable(String)),
    `nat_type__key` LowCardinality(Nullable(String)),
    `app__key` LowCardinality(Nullable(String)),
    `service__key` LowCardinality(Nullable(String)),
    `session_state__key` LowCardinality(Nullable(String)),
    `src_hostname__key` Nullable(String),
    `dst_hostname__key` Nullable(String),
    `tcp_flag_history__key` Nullable(String),
    `dev_str` Map(LowCardinality(String), String),
    `dev_i64` Map(LowCardinality(String), Int64),
    `dev_f64` Map(LowCardinality(String), Float64),
    `dev_bool` Map(LowCardinality(String), Bool),
    `dev_ip` Map(LowCardinality(String), IPv6),
    `dev_ts` Map(LowCardinality(String), DateTime64(6, 'UTC')),
    `dev_str_list` Map(LowCardinality(String), Array(String)),
    `dev_i64_list` Map(LowCardinality(String), Array(Int64)),
    `dev_str_key` Map(LowCardinality(String), String),
    `dev_str_list_key` Map(LowCardinality(String), Array(String)),
    `dev_raw` Map(LowCardinality(String), String),
    `raw` String CODEC(ZSTD(3)),
    INDEX `idx_journal_offset` `journal_offset` TYPE minmax GRANULARITY 1,
    INDEX `idx_src_ip_bloom` `src_ip` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_dst_ip_bloom` `dst_ip` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_nat_src_ip_bloom` `nat_src_ip` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_nat_dst_ip_bloom` `nat_dst_ip` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_session_id_bloom` `session_id` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_user_ngram` lower(assumeNotNull(`user`)) TYPE ngrambf_v1(3, 65536, 2, 0) GRANULARITY 1,
    INDEX `idx_rule_token` lower(assumeNotNull(`rule`)) TYPE tokenbf_v1(32768, 3, 0) GRANULARITY 1,
    INDEX `idx_raw_token` lower(`raw`) TYPE tokenbf_v1(65536, 3, 0) GRANULARITY 1
)
ENGINE = MergeTree
PARTITION BY toYYYYMMDD(`event_time`)
ORDER BY (`tenant_id`, toStartOfHour(`event_time`), `device_id`, `event_time`)
TTL toDateTime(`event_time`) + INTERVAL 90 DAY
SETTINGS index_granularity = 4096, ttl_only_drop_parts = 1, non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS `log_threat`
(
    `journal_stream` LowCardinality(String),
    `journal_generation` LowCardinality(String),
    `journal_offset` UInt64,
    `event_time` DateTime64(6, 'UTC'),
    `recv_time` DateTime64(6, 'UTC'),
    `tenant_id` UInt32,
    `site_id` UInt32,
    `device_id` UInt64,
    `device_type` UInt32,
    `module_id` UInt32,
    `schema_version` UInt32,
    `flags` UInt32,
    `expand_index` UInt8,
    `category` LowCardinality(String) ALIAS 'threat',
    `action` LowCardinality(Nullable(String)),
    `severity` Nullable(Int32),
    `src_ip` Nullable(IPv6),
    `src_port` Nullable(Int32),
    `src_country` LowCardinality(Nullable(String)),
    `dst_ip` Nullable(IPv6),
    `dst_port` Nullable(Int32),
    `dst_country` LowCardinality(Nullable(String)),
    `proto` Nullable(Int32),
    `user` Nullable(String),
    `rule` Nullable(String),
    `bytes` Nullable(Int64),
    `pkts` Nullable(Int64),
    `session_id` Nullable(String),
    `class_uid` Nullable(Int32),
    `category_uid` Nullable(Int32),
    `activity_id` Nullable(Int32),
    `type_uid` Nullable(Int64),
    `status_id` Nullable(Int32),
    `action_id` Nullable(Int32),
    `disposition_id` Nullable(Int32),
    `src_mac` Nullable(String),
    `dst_mac` Nullable(String),
    `threat_intel_type` Nullable(String),
    `signature` Nullable(String),
    `signature_id` Nullable(Int64),
    `threat_category` LowCardinality(Nullable(String)),
    `direction` LowCardinality(Nullable(String)),
    `profile` LowCardinality(Nullable(String)),
    `detect_pkts` Nullable(Int64),
    `detect_bytes` Nullable(Int64),
    `url` Nullable(String),
    `threat_zone` Nullable(String),
    `threat_attack_id` Nullable(String),
    `threat_rate` Nullable(Int64),
    `cve_uid` Nullable(String),
    `finding_kill_chain_phase` Nullable(String),
    `threat_try_count` Nullable(Int64),
    `threat_vuln_id` Nullable(String),
    `src_os_name` Nullable(String),
    `dst_os_name` Nullable(String),
    `src_browser` Nullable(String),
    `dst_browser` Nullable(String),
    `src_user_full_name` Nullable(String),
    `src_user_ou_name` Nullable(String),
    `dst_user_uid` Nullable(String),
    `dst_user_full_name` Nullable(String),
    `dst_user_ou_name` Nullable(String),
    `query_hostname` Nullable(String),
    `action__key` LowCardinality(Nullable(String)),
    `src_country__key` LowCardinality(Nullable(String)),
    `dst_country__key` LowCardinality(Nullable(String)),
    `user__key` Nullable(String),
    `rule__key` Nullable(String),
    `src_mac__key` Nullable(String),
    `dst_mac__key` Nullable(String),
    `threat_intel_type__key` Nullable(String),
    `signature__key` Nullable(String),
    `threat_category__key` LowCardinality(Nullable(String)),
    `direction__key` LowCardinality(Nullable(String)),
    `profile__key` LowCardinality(Nullable(String)),
    `url__key` Nullable(String),
    `threat_zone__key` Nullable(String),
    `finding_kill_chain_phase__key` Nullable(String),
    `src_os_name__key` Nullable(String),
    `dst_os_name__key` Nullable(String),
    `src_browser__key` Nullable(String),
    `dst_browser__key` Nullable(String),
    `src_user_full_name__key` Nullable(String),
    `src_user_ou_name__key` Nullable(String),
    `dst_user_uid__key` Nullable(String),
    `dst_user_full_name__key` Nullable(String),
    `dst_user_ou_name__key` Nullable(String),
    `query_hostname__key` Nullable(String),
    `dev_str` Map(LowCardinality(String), String),
    `dev_i64` Map(LowCardinality(String), Int64),
    `dev_f64` Map(LowCardinality(String), Float64),
    `dev_bool` Map(LowCardinality(String), Bool),
    `dev_ip` Map(LowCardinality(String), IPv6),
    `dev_ts` Map(LowCardinality(String), DateTime64(6, 'UTC')),
    `dev_str_list` Map(LowCardinality(String), Array(String)),
    `dev_i64_list` Map(LowCardinality(String), Array(Int64)),
    `dev_str_key` Map(LowCardinality(String), String),
    `dev_str_list_key` Map(LowCardinality(String), Array(String)),
    `dev_raw` Map(LowCardinality(String), String),
    `raw` String CODEC(ZSTD(3)),
    INDEX `idx_journal_offset` `journal_offset` TYPE minmax GRANULARITY 1,
    INDEX `idx_src_ip_bloom` `src_ip` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_dst_ip_bloom` `dst_ip` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_session_id_bloom` `session_id` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_url_ngram` lower(assumeNotNull(`url`)) TYPE ngrambf_v1(3, 65536, 2, 0) GRANULARITY 1,
    INDEX `idx_user_ngram` lower(assumeNotNull(`user`)) TYPE ngrambf_v1(3, 65536, 2, 0) GRANULARITY 1,
    INDEX `idx_signature_token` lower(assumeNotNull(`signature`)) TYPE tokenbf_v1(32768, 3, 0) GRANULARITY 1,
    INDEX `idx_rule_token` lower(assumeNotNull(`rule`)) TYPE tokenbf_v1(32768, 3, 0) GRANULARITY 1,
    INDEX `idx_raw_token` lower(`raw`) TYPE tokenbf_v1(65536, 3, 0) GRANULARITY 1
)
ENGINE = MergeTree
PARTITION BY toYYYYMMDD(`event_time`)
ORDER BY (`tenant_id`, toStartOfHour(`event_time`), `device_id`, `event_time`)
TTL toDateTime(`event_time`) + INTERVAL 180 DAY
SETTINGS index_granularity = 4096, ttl_only_drop_parts = 1, non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS `log_ddos`
(
    `journal_stream` LowCardinality(String),
    `journal_generation` LowCardinality(String),
    `journal_offset` UInt64,
    `event_time` DateTime64(6, 'UTC'),
    `recv_time` DateTime64(6, 'UTC'),
    `tenant_id` UInt32,
    `site_id` UInt32,
    `device_id` UInt64,
    `device_type` UInt32,
    `module_id` UInt32,
    `schema_version` UInt32,
    `flags` UInt32,
    `expand_index` UInt8,
    `category` LowCardinality(String) ALIAS 'ddos',
    `action` LowCardinality(Nullable(String)),
    `severity` Nullable(Int32),
    `src_ip` Nullable(IPv6),
    `src_port` Nullable(Int32),
    `src_country` LowCardinality(Nullable(String)),
    `dst_ip` Nullable(IPv6),
    `dst_port` Nullable(Int32),
    `dst_country` LowCardinality(Nullable(String)),
    `proto` Nullable(Int32),
    `user` Nullable(String),
    `rule` Nullable(String),
    `bytes` Nullable(Int64),
    `pkts` Nullable(Int64),
    `session_id` Nullable(String),
    `class_uid` Nullable(Int32),
    `category_uid` Nullable(Int32),
    `activity_id` Nullable(Int32),
    `type_uid` Nullable(Int64),
    `status_id` Nullable(Int32),
    `action_id` Nullable(Int32),
    `disposition_id` Nullable(Int32),
    `src_mac` Nullable(String),
    `dst_mac` Nullable(String),
    `threat_intel_type` Nullable(String),
    `attack_id` Nullable(String),
    `attack_phase` LowCardinality(Nullable(String)),
    `zone` LowCardinality(Nullable(String)),
    `rate` Nullable(Int64),
    `threshold_pkts` Nullable(Int64),
    `threshold_bytes` Nullable(Int64),
    `attack_duration_ms` Nullable(Int64),
    `attack_ip_version` Nullable(String),
    `action__key` LowCardinality(Nullable(String)),
    `src_country__key` LowCardinality(Nullable(String)),
    `dst_country__key` LowCardinality(Nullable(String)),
    `user__key` Nullable(String),
    `rule__key` Nullable(String),
    `src_mac__key` Nullable(String),
    `dst_mac__key` Nullable(String),
    `threat_intel_type__key` Nullable(String),
    `attack_phase__key` LowCardinality(Nullable(String)),
    `zone__key` LowCardinality(Nullable(String)),
    `attack_ip_version__key` Nullable(String),
    `dev_str` Map(LowCardinality(String), String),
    `dev_i64` Map(LowCardinality(String), Int64),
    `dev_f64` Map(LowCardinality(String), Float64),
    `dev_bool` Map(LowCardinality(String), Bool),
    `dev_ip` Map(LowCardinality(String), IPv6),
    `dev_ts` Map(LowCardinality(String), DateTime64(6, 'UTC')),
    `dev_str_list` Map(LowCardinality(String), Array(String)),
    `dev_i64_list` Map(LowCardinality(String), Array(Int64)),
    `dev_str_key` Map(LowCardinality(String), String),
    `dev_str_list_key` Map(LowCardinality(String), Array(String)),
    `dev_raw` Map(LowCardinality(String), String),
    `raw` String CODEC(ZSTD(3)),
    INDEX `idx_journal_offset` `journal_offset` TYPE minmax GRANULARITY 1,
    INDEX `idx_src_ip_bloom` `src_ip` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_dst_ip_bloom` `dst_ip` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_session_id_bloom` `session_id` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_attack_id_bloom` `attack_id` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_user_ngram` lower(assumeNotNull(`user`)) TYPE ngrambf_v1(3, 65536, 2, 0) GRANULARITY 1,
    INDEX `idx_rule_token` lower(assumeNotNull(`rule`)) TYPE tokenbf_v1(32768, 3, 0) GRANULARITY 1,
    INDEX `idx_raw_token` lower(`raw`) TYPE tokenbf_v1(65536, 3, 0) GRANULARITY 1
)
ENGINE = MergeTree
PARTITION BY toYYYYMMDD(`event_time`)
ORDER BY (`tenant_id`, toStartOfHour(`event_time`), `device_id`, `event_time`)
TTL toDateTime(`event_time`) + INTERVAL 180 DAY
SETTINGS index_granularity = 4096, ttl_only_drop_parts = 1, non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS `log_metrics`
(
    `journal_stream` LowCardinality(String),
    `journal_generation` LowCardinality(String),
    `journal_offset` UInt64,
    `event_time` DateTime64(6, 'UTC'),
    `recv_time` DateTime64(6, 'UTC'),
    `tenant_id` UInt32,
    `site_id` UInt32,
    `device_id` UInt64,
    `device_type` UInt32,
    `module_id` UInt32,
    `schema_version` UInt32,
    `flags` UInt32,
    `expand_index` UInt8,
    `category` LowCardinality(String) ALIAS 'metrics',
    `action` LowCardinality(Nullable(String)),
    `severity` Nullable(Int32),
    `src_ip` Nullable(IPv6),
    `src_port` Nullable(Int32),
    `src_country` LowCardinality(Nullable(String)),
    `dst_ip` Nullable(IPv6),
    `dst_port` Nullable(Int32),
    `dst_country` LowCardinality(Nullable(String)),
    `proto` Nullable(Int32),
    `user` Nullable(String),
    `rule` Nullable(String),
    `bytes` Nullable(Int64),
    `pkts` Nullable(Int64),
    `session_id` Nullable(String),
    `class_uid` Nullable(Int32),
    `category_uid` Nullable(Int32),
    `activity_id` Nullable(Int32),
    `type_uid` Nullable(Int64),
    `status_id` Nullable(Int32),
    `action_id` Nullable(Int32),
    `disposition_id` Nullable(Int32),
    `src_mac` Nullable(String),
    `dst_mac` Nullable(String),
    `threat_intel_type` Nullable(String),
    `cpu_usage` Nullable(Float64),
    `memory_usage` Nullable(Float64),
    `disk_usage` Nullable(Float64),
    `session_count` Nullable(Int64),
    `interface_name` Nullable(String),
    `stat_zone` Nullable(String),
    `stat_direction` Nullable(String),
    `outcome` Nullable(String),
    `interval_ms` Nullable(Int64),
    `summary` Nullable(Bool),
    `cpu_usage_max` Nullable(Float64),
    `memory_usage_max` Nullable(Float64),
    `disk_usage_max` Nullable(Float64),
    `stat_ip_version` Nullable(String),
    `link_speed_mbps` Nullable(Int64),
    `filter_status` Nullable(String),
    `uptime_s` Nullable(Int64),
    `ha_state` Nullable(String),
    `ha_link` Nullable(String),
    `stat_policy` Nullable(String),
    `stat_policy_uid` Nullable(String),
    `policy_hit_count` Nullable(Int64),
    `alarm_uid` Nullable(String),
    `alarm_message` Nullable(String),
    `action__key` LowCardinality(Nullable(String)),
    `src_country__key` LowCardinality(Nullable(String)),
    `dst_country__key` LowCardinality(Nullable(String)),
    `user__key` Nullable(String),
    `rule__key` Nullable(String),
    `src_mac__key` Nullable(String),
    `dst_mac__key` Nullable(String),
    `threat_intel_type__key` Nullable(String),
    `interface_name__key` Nullable(String),
    `stat_zone__key` Nullable(String),
    `stat_direction__key` Nullable(String),
    `outcome__key` Nullable(String),
    `stat_ip_version__key` Nullable(String),
    `filter_status__key` Nullable(String),
    `ha_state__key` Nullable(String),
    `ha_link__key` Nullable(String),
    `stat_policy__key` Nullable(String),
    `alarm_message__key` Nullable(String),
    `dev_str` Map(LowCardinality(String), String),
    `dev_i64` Map(LowCardinality(String), Int64),
    `dev_f64` Map(LowCardinality(String), Float64),
    `dev_bool` Map(LowCardinality(String), Bool),
    `dev_ip` Map(LowCardinality(String), IPv6),
    `dev_ts` Map(LowCardinality(String), DateTime64(6, 'UTC')),
    `dev_str_list` Map(LowCardinality(String), Array(String)),
    `dev_i64_list` Map(LowCardinality(String), Array(Int64)),
    `dev_str_key` Map(LowCardinality(String), String),
    `dev_str_list_key` Map(LowCardinality(String), Array(String)),
    `dev_raw` Map(LowCardinality(String), String),
    `raw` String CODEC(ZSTD(3)),
    INDEX `idx_journal_offset` `journal_offset` TYPE minmax GRANULARITY 1,
    INDEX `idx_src_ip_bloom` `src_ip` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_dst_ip_bloom` `dst_ip` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_session_id_bloom` `session_id` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_user_ngram` lower(assumeNotNull(`user`)) TYPE ngrambf_v1(3, 65536, 2, 0) GRANULARITY 1,
    INDEX `idx_rule_token` lower(assumeNotNull(`rule`)) TYPE tokenbf_v1(32768, 3, 0) GRANULARITY 1,
    INDEX `idx_raw_token` lower(`raw`) TYPE tokenbf_v1(65536, 3, 0) GRANULARITY 1
)
ENGINE = MergeTree
PARTITION BY toYYYYMMDD(`event_time`)
ORDER BY (`tenant_id`, toStartOfHour(`event_time`), `device_id`, `event_time`)
TTL toDateTime(`event_time`) + INTERVAL 30 DAY
SETTINGS index_granularity = 4096, ttl_only_drop_parts = 1, non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS `log_auth_vpn`
(
    `journal_stream` LowCardinality(String),
    `journal_generation` LowCardinality(String),
    `journal_offset` UInt64,
    `event_time` DateTime64(6, 'UTC'),
    `recv_time` DateTime64(6, 'UTC'),
    `tenant_id` UInt32,
    `site_id` UInt32,
    `device_id` UInt64,
    `device_type` UInt32,
    `module_id` UInt32,
    `schema_version` UInt32,
    `flags` UInt32,
    `expand_index` UInt8,
    `category` LowCardinality(String) ALIAS 'auth_vpn',
    `action` LowCardinality(Nullable(String)),
    `severity` Nullable(Int32),
    `src_ip` Nullable(IPv6),
    `src_port` Nullable(Int32),
    `src_country` LowCardinality(Nullable(String)),
    `dst_ip` Nullable(IPv6),
    `dst_port` Nullable(Int32),
    `dst_country` LowCardinality(Nullable(String)),
    `proto` Nullable(Int32),
    `user` Nullable(String),
    `rule` Nullable(String),
    `bytes` Nullable(Int64),
    `pkts` Nullable(Int64),
    `session_id` Nullable(String),
    `class_uid` Nullable(Int32),
    `category_uid` Nullable(Int32),
    `activity_id` Nullable(Int32),
    `type_uid` Nullable(Int64),
    `status_id` Nullable(Int32),
    `action_id` Nullable(Int32),
    `disposition_id` Nullable(Int32),
    `src_mac` Nullable(String),
    `dst_mac` Nullable(String),
    `threat_intel_type` Nullable(String),
    `user_name` Nullable(String),
    `user_uid` Nullable(String),
    `auth_protocol` Nullable(String),
    `logon_type` Nullable(String),
    `status_detail` Nullable(String),
    `virtual_ip` Nullable(IPv6),
    `tunnel_name` Nullable(String),
    `action__key` LowCardinality(Nullable(String)),
    `src_country__key` LowCardinality(Nullable(String)),
    `dst_country__key` LowCardinality(Nullable(String)),
    `user__key` Nullable(String),
    `rule__key` Nullable(String),
    `src_mac__key` Nullable(String),
    `dst_mac__key` Nullable(String),
    `threat_intel_type__key` Nullable(String),
    `user_name__key` Nullable(String),
    `auth_protocol__key` Nullable(String),
    `logon_type__key` Nullable(String),
    `status_detail__key` Nullable(String),
    `tunnel_name__key` Nullable(String),
    `dev_str` Map(LowCardinality(String), String),
    `dev_i64` Map(LowCardinality(String), Int64),
    `dev_f64` Map(LowCardinality(String), Float64),
    `dev_bool` Map(LowCardinality(String), Bool),
    `dev_ip` Map(LowCardinality(String), IPv6),
    `dev_ts` Map(LowCardinality(String), DateTime64(6, 'UTC')),
    `dev_str_list` Map(LowCardinality(String), Array(String)),
    `dev_i64_list` Map(LowCardinality(String), Array(Int64)),
    `dev_str_key` Map(LowCardinality(String), String),
    `dev_str_list_key` Map(LowCardinality(String), Array(String)),
    `dev_raw` Map(LowCardinality(String), String),
    `raw` String CODEC(ZSTD(3)),
    INDEX `idx_journal_offset` `journal_offset` TYPE minmax GRANULARITY 1,
    INDEX `idx_src_ip_bloom` `src_ip` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_dst_ip_bloom` `dst_ip` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_session_id_bloom` `session_id` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_user_ngram` lower(assumeNotNull(`user`)) TYPE ngrambf_v1(3, 65536, 2, 0) GRANULARITY 1,
    INDEX `idx_rule_token` lower(assumeNotNull(`rule`)) TYPE tokenbf_v1(32768, 3, 0) GRANULARITY 1,
    INDEX `idx_raw_token` lower(`raw`) TYPE tokenbf_v1(65536, 3, 0) GRANULARITY 1
)
ENGINE = MergeTree
PARTITION BY toYYYYMMDD(`event_time`)
ORDER BY (`tenant_id`, toStartOfHour(`event_time`), `device_id`, `event_time`)
TTL toDateTime(`event_time`) + INTERVAL 180 DAY
SETTINGS index_granularity = 4096, ttl_only_drop_parts = 1, non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS `log_system`
(
    `journal_stream` LowCardinality(String),
    `journal_generation` LowCardinality(String),
    `journal_offset` UInt64,
    `event_time` DateTime64(6, 'UTC'),
    `recv_time` DateTime64(6, 'UTC'),
    `tenant_id` UInt32,
    `site_id` UInt32,
    `device_id` UInt64,
    `device_type` UInt32,
    `module_id` UInt32,
    `schema_version` UInt32,
    `flags` UInt32,
    `expand_index` UInt8,
    `category` LowCardinality(String) ALIAS 'system',
    `action` LowCardinality(Nullable(String)),
    `severity` Nullable(Int32),
    `src_ip` Nullable(IPv6),
    `src_port` Nullable(Int32),
    `src_country` LowCardinality(Nullable(String)),
    `dst_ip` Nullable(IPv6),
    `dst_port` Nullable(Int32),
    `dst_country` LowCardinality(Nullable(String)),
    `proto` Nullable(Int32),
    `user` Nullable(String),
    `rule` Nullable(String),
    `bytes` Nullable(Int64),
    `pkts` Nullable(Int64),
    `session_id` Nullable(String),
    `class_uid` Nullable(Int32),
    `category_uid` Nullable(Int32),
    `activity_id` Nullable(Int32),
    `type_uid` Nullable(Int64),
    `status_id` Nullable(Int32),
    `action_id` Nullable(Int32),
    `disposition_id` Nullable(Int32),
    `src_mac` Nullable(String),
    `dst_mac` Nullable(String),
    `threat_intel_type` Nullable(String),
    `entity_name` Nullable(String),
    `entity_type` Nullable(String),
    `entity_uid` Nullable(String),
    `event_message` Nullable(String),
    `action__key` LowCardinality(Nullable(String)),
    `src_country__key` LowCardinality(Nullable(String)),
    `dst_country__key` LowCardinality(Nullable(String)),
    `user__key` Nullable(String),
    `rule__key` Nullable(String),
    `src_mac__key` Nullable(String),
    `dst_mac__key` Nullable(String),
    `threat_intel_type__key` Nullable(String),
    `entity_name__key` Nullable(String),
    `entity_type__key` Nullable(String),
    `event_message__key` Nullable(String),
    `dev_str` Map(LowCardinality(String), String),
    `dev_i64` Map(LowCardinality(String), Int64),
    `dev_f64` Map(LowCardinality(String), Float64),
    `dev_bool` Map(LowCardinality(String), Bool),
    `dev_ip` Map(LowCardinality(String), IPv6),
    `dev_ts` Map(LowCardinality(String), DateTime64(6, 'UTC')),
    `dev_str_list` Map(LowCardinality(String), Array(String)),
    `dev_i64_list` Map(LowCardinality(String), Array(Int64)),
    `dev_str_key` Map(LowCardinality(String), String),
    `dev_str_list_key` Map(LowCardinality(String), Array(String)),
    `dev_raw` Map(LowCardinality(String), String),
    `raw` String CODEC(ZSTD(3)),
    INDEX `idx_journal_offset` `journal_offset` TYPE minmax GRANULARITY 1,
    INDEX `idx_src_ip_bloom` `src_ip` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_dst_ip_bloom` `dst_ip` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_session_id_bloom` `session_id` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_user_ngram` lower(assumeNotNull(`user`)) TYPE ngrambf_v1(3, 65536, 2, 0) GRANULARITY 1,
    INDEX `idx_rule_token` lower(assumeNotNull(`rule`)) TYPE tokenbf_v1(32768, 3, 0) GRANULARITY 1,
    INDEX `idx_raw_token` lower(`raw`) TYPE tokenbf_v1(65536, 3, 0) GRANULARITY 1
)
ENGINE = MergeTree
PARTITION BY toYYYYMMDD(`event_time`)
ORDER BY (`tenant_id`, toStartOfHour(`event_time`), `device_id`, `event_time`)
TTL toDateTime(`event_time`) + INTERVAL 180 DAY
SETTINGS index_granularity = 4096, ttl_only_drop_parts = 1, non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS `log_file_malware`
(
    `journal_stream` LowCardinality(String),
    `journal_generation` LowCardinality(String),
    `journal_offset` UInt64,
    `event_time` DateTime64(6, 'UTC'),
    `recv_time` DateTime64(6, 'UTC'),
    `tenant_id` UInt32,
    `site_id` UInt32,
    `device_id` UInt64,
    `device_type` UInt32,
    `module_id` UInt32,
    `schema_version` UInt32,
    `flags` UInt32,
    `expand_index` UInt8,
    `category` LowCardinality(String) ALIAS 'file_malware',
    `action` LowCardinality(Nullable(String)),
    `severity` Nullable(Int32),
    `src_ip` Nullable(IPv6),
    `src_port` Nullable(Int32),
    `src_country` LowCardinality(Nullable(String)),
    `dst_ip` Nullable(IPv6),
    `dst_port` Nullable(Int32),
    `dst_country` LowCardinality(Nullable(String)),
    `proto` Nullable(Int32),
    `user` Nullable(String),
    `rule` Nullable(String),
    `bytes` Nullable(Int64),
    `pkts` Nullable(Int64),
    `session_id` Nullable(String),
    `class_uid` Nullable(Int32),
    `category_uid` Nullable(Int32),
    `activity_id` Nullable(Int32),
    `type_uid` Nullable(Int64),
    `status_id` Nullable(Int32),
    `action_id` Nullable(Int32),
    `disposition_id` Nullable(Int32),
    `src_mac` Nullable(String),
    `dst_mac` Nullable(String),
    `threat_intel_type` Nullable(String),
    `target_file_name` Nullable(String),
    `target_file_type` Nullable(String),
    `target_file_size` Nullable(Int64),
    `target_file_md5` Nullable(String),
    `target_file_sha256` Nullable(String),
    `malware_name` Nullable(String),
    `action__key` LowCardinality(Nullable(String)),
    `src_country__key` LowCardinality(Nullable(String)),
    `dst_country__key` LowCardinality(Nullable(String)),
    `user__key` Nullable(String),
    `rule__key` Nullable(String),
    `src_mac__key` Nullable(String),
    `dst_mac__key` Nullable(String),
    `threat_intel_type__key` Nullable(String),
    `target_file_name__key` Nullable(String),
    `target_file_type__key` Nullable(String),
    `target_file_md5__key` Nullable(String),
    `target_file_sha256__key` Nullable(String),
    `malware_name__key` Nullable(String),
    `dev_str` Map(LowCardinality(String), String),
    `dev_i64` Map(LowCardinality(String), Int64),
    `dev_f64` Map(LowCardinality(String), Float64),
    `dev_bool` Map(LowCardinality(String), Bool),
    `dev_ip` Map(LowCardinality(String), IPv6),
    `dev_ts` Map(LowCardinality(String), DateTime64(6, 'UTC')),
    `dev_str_list` Map(LowCardinality(String), Array(String)),
    `dev_i64_list` Map(LowCardinality(String), Array(Int64)),
    `dev_str_key` Map(LowCardinality(String), String),
    `dev_str_list_key` Map(LowCardinality(String), Array(String)),
    `dev_raw` Map(LowCardinality(String), String),
    `raw` String CODEC(ZSTD(3)),
    INDEX `idx_journal_offset` `journal_offset` TYPE minmax GRANULARITY 1,
    INDEX `idx_src_ip_bloom` `src_ip` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_dst_ip_bloom` `dst_ip` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_session_id_bloom` `session_id` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_user_ngram` lower(assumeNotNull(`user`)) TYPE ngrambf_v1(3, 65536, 2, 0) GRANULARITY 1,
    INDEX `idx_rule_token` lower(assumeNotNull(`rule`)) TYPE tokenbf_v1(32768, 3, 0) GRANULARITY 1,
    INDEX `idx_raw_token` lower(`raw`) TYPE tokenbf_v1(65536, 3, 0) GRANULARITY 1
)
ENGINE = MergeTree
PARTITION BY toYYYYMMDD(`event_time`)
ORDER BY (`tenant_id`, toStartOfHour(`event_time`), `device_id`, `event_time`)
TTL toDateTime(`event_time`) + INTERVAL 180 DAY
SETTINGS index_granularity = 4096, ttl_only_drop_parts = 1, non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS `log_raw`
(
    `journal_stream` LowCardinality(String),
    `journal_generation` LowCardinality(String),
    `journal_offset` UInt64,
    `event_time` DateTime64(6, 'UTC'),
    `recv_time` DateTime64(6, 'UTC'),
    `tenant_id` UInt32,
    `site_id` UInt32,
    `device_id` UInt64,
    `device_type` UInt32,
    `module_id` UInt32,
    `schema_version` UInt32,
    `flags` UInt32,
    `expand_index` UInt8,
    `category` LowCardinality(String) ALIAS 'raw',
    `action` LowCardinality(Nullable(String)),
    `severity` Nullable(Int32),
    `src_ip` Nullable(IPv6),
    `src_port` Nullable(Int32),
    `src_country` LowCardinality(Nullable(String)),
    `dst_ip` Nullable(IPv6),
    `dst_port` Nullable(Int32),
    `dst_country` LowCardinality(Nullable(String)),
    `proto` Nullable(Int32),
    `user` Nullable(String),
    `rule` Nullable(String),
    `bytes` Nullable(Int64),
    `pkts` Nullable(Int64),
    `session_id` Nullable(String),
    `class_uid` Nullable(Int32),
    `category_uid` Nullable(Int32),
    `activity_id` Nullable(Int32),
    `type_uid` Nullable(Int64),
    `status_id` Nullable(Int32),
    `action_id` Nullable(Int32),
    `disposition_id` Nullable(Int32),
    `src_mac` Nullable(String),
    `dst_mac` Nullable(String),
    `threat_intel_type` Nullable(String),
    `action__key` LowCardinality(Nullable(String)),
    `src_country__key` LowCardinality(Nullable(String)),
    `dst_country__key` LowCardinality(Nullable(String)),
    `user__key` Nullable(String),
    `rule__key` Nullable(String),
    `src_mac__key` Nullable(String),
    `dst_mac__key` Nullable(String),
    `threat_intel_type__key` Nullable(String),
    `dev_str` Map(LowCardinality(String), String),
    `dev_i64` Map(LowCardinality(String), Int64),
    `dev_f64` Map(LowCardinality(String), Float64),
    `dev_bool` Map(LowCardinality(String), Bool),
    `dev_ip` Map(LowCardinality(String), IPv6),
    `dev_ts` Map(LowCardinality(String), DateTime64(6, 'UTC')),
    `dev_str_list` Map(LowCardinality(String), Array(String)),
    `dev_i64_list` Map(LowCardinality(String), Array(Int64)),
    `dev_str_key` Map(LowCardinality(String), String),
    `dev_str_list_key` Map(LowCardinality(String), Array(String)),
    `dev_raw` Map(LowCardinality(String), String),
    `raw` String CODEC(ZSTD(3)),
    INDEX `idx_journal_offset` `journal_offset` TYPE minmax GRANULARITY 1,
    INDEX `idx_src_ip_bloom` `src_ip` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_dst_ip_bloom` `dst_ip` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_session_id_bloom` `session_id` TYPE bloom_filter(0.01) GRANULARITY 1,
    INDEX `idx_user_ngram` lower(assumeNotNull(`user`)) TYPE ngrambf_v1(3, 65536, 2, 0) GRANULARITY 1,
    INDEX `idx_rule_token` lower(assumeNotNull(`rule`)) TYPE tokenbf_v1(32768, 3, 0) GRANULARITY 1,
    INDEX `idx_raw_token` lower(`raw`) TYPE tokenbf_v1(65536, 3, 0) GRANULARITY 1
)
ENGINE = MergeTree
PARTITION BY toYYYYMMDD(`event_time`)
ORDER BY (`tenant_id`, toStartOfHour(`event_time`), `device_id`, `event_time`)
TTL toDateTime(`event_time`) + INTERVAL 180 DAY
SETTINGS index_granularity = 4096, ttl_only_drop_parts = 1, non_replicated_deduplication_window = 1000;

ALTER TABLE `log_traffic` ADD COLUMN IF NOT EXISTS `journal_generation` LowCardinality(String) AFTER `journal_stream`;

ALTER TABLE `log_threat` ADD COLUMN IF NOT EXISTS `journal_generation` LowCardinality(String) AFTER `journal_stream`;

ALTER TABLE `log_ddos` ADD COLUMN IF NOT EXISTS `journal_generation` LowCardinality(String) AFTER `journal_stream`;

ALTER TABLE `log_metrics` ADD COLUMN IF NOT EXISTS `journal_generation` LowCardinality(String) AFTER `journal_stream`;

ALTER TABLE `log_auth_vpn` ADD COLUMN IF NOT EXISTS `journal_generation` LowCardinality(String) AFTER `journal_stream`;

ALTER TABLE `log_system` ADD COLUMN IF NOT EXISTS `journal_generation` LowCardinality(String) AFTER `journal_stream`;

ALTER TABLE `log_file_malware` ADD COLUMN IF NOT EXISTS `journal_generation` LowCardinality(String) AFTER `journal_stream`;

ALTER TABLE `log_raw` ADD COLUMN IF NOT EXISTS `journal_generation` LowCardinality(String) AFTER `journal_stream`;

ALTER TABLE `log_traffic` ADD COLUMN IF NOT EXISTS `expand_index` UInt8 AFTER `flags`;

ALTER TABLE `log_threat` ADD COLUMN IF NOT EXISTS `expand_index` UInt8 AFTER `flags`;

ALTER TABLE `log_ddos` ADD COLUMN IF NOT EXISTS `expand_index` UInt8 AFTER `flags`;

ALTER TABLE `log_metrics` ADD COLUMN IF NOT EXISTS `expand_index` UInt8 AFTER `flags`;

ALTER TABLE `log_auth_vpn` ADD COLUMN IF NOT EXISTS `expand_index` UInt8 AFTER `flags`;

ALTER TABLE `log_system` ADD COLUMN IF NOT EXISTS `expand_index` UInt8 AFTER `flags`;

ALTER TABLE `log_file_malware` ADD COLUMN IF NOT EXISTS `expand_index` UInt8 AFTER `flags`;

ALTER TABLE `log_raw` ADD COLUMN IF NOT EXISTS `expand_index` UInt8 AFTER `flags`;

CREATE TABLE IF NOT EXISTS `rollup_stats_1m`
(
    `tenant_id` UInt32,
    `bucket` DateTime('UTC'),
    `site_id` UInt32,
    `category` LowCardinality(String),
    `device_type` UInt32,
    `device_id` UInt64,
    `module_id` UInt32,
    `action` LowCardinality(Nullable(String)),
    `severity` Nullable(Int32),
    `proto` Nullable(Int32),
    `src_country` LowCardinality(Nullable(String)),
    `dst_country` LowCardinality(Nullable(String)),
    `action__key` LowCardinality(Nullable(String)),
    `src_country__key` LowCardinality(Nullable(String)),
    `dst_country__key` LowCardinality(Nullable(String)),
    `event_count` SimpleAggregateFunction(sum, UInt64),
    `sum_bytes` SimpleAggregateFunction(sum, Int64),
    `sum_pkts` SimpleAggregateFunction(sum, Int64),
    `distinct_src_ip` AggregateFunction(uniq, Nullable(IPv6)),
    `distinct_dst_ip` AggregateFunction(uniq, Nullable(IPv6))
)
ENGINE = AggregatingMergeTree
PARTITION BY toYYYYMMDD(`bucket`)
ORDER BY (`tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`)
TTL `bucket` + INTERVAL 30 DAY
SETTINGS allow_nullable_key = 1, ttl_only_drop_parts = 1, non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS `rollup_stats_1h`
(
    `tenant_id` UInt32,
    `bucket` DateTime('UTC'),
    `site_id` UInt32,
    `category` LowCardinality(String),
    `device_type` UInt32,
    `device_id` UInt64,
    `module_id` UInt32,
    `action` LowCardinality(Nullable(String)),
    `severity` Nullable(Int32),
    `proto` Nullable(Int32),
    `src_country` LowCardinality(Nullable(String)),
    `dst_country` LowCardinality(Nullable(String)),
    `action__key` LowCardinality(Nullable(String)),
    `src_country__key` LowCardinality(Nullable(String)),
    `dst_country__key` LowCardinality(Nullable(String)),
    `event_count` SimpleAggregateFunction(sum, UInt64),
    `sum_bytes` SimpleAggregateFunction(sum, Int64),
    `sum_pkts` SimpleAggregateFunction(sum, Int64),
    `distinct_src_ip` AggregateFunction(uniq, Nullable(IPv6)),
    `distinct_dst_ip` AggregateFunction(uniq, Nullable(IPv6))
)
ENGINE = AggregatingMergeTree
PARTITION BY toYYYYMM(`bucket`)
ORDER BY (`tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`)
TTL `bucket` + INTERVAL 400 DAY
SETTINGS allow_nullable_key = 1, ttl_only_drop_parts = 1, non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS `rollup_stats_1d`
(
    `tenant_id` UInt32,
    `bucket` DateTime('UTC'),
    `site_id` UInt32,
    `category` LowCardinality(String),
    `device_type` UInt32,
    `device_id` UInt64,
    `module_id` UInt32,
    `action` LowCardinality(Nullable(String)),
    `severity` Nullable(Int32),
    `proto` Nullable(Int32),
    `src_country` LowCardinality(Nullable(String)),
    `dst_country` LowCardinality(Nullable(String)),
    `action__key` LowCardinality(Nullable(String)),
    `src_country__key` LowCardinality(Nullable(String)),
    `dst_country__key` LowCardinality(Nullable(String)),
    `event_count` SimpleAggregateFunction(sum, UInt64),
    `sum_bytes` SimpleAggregateFunction(sum, Int64),
    `sum_pkts` SimpleAggregateFunction(sum, Int64),
    `distinct_src_ip` AggregateFunction(uniq, Nullable(IPv6)),
    `distinct_dst_ip` AggregateFunction(uniq, Nullable(IPv6))
)
ENGINE = AggregatingMergeTree
PARTITION BY toYear(`bucket`)
ORDER BY (`tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`)
TTL `bucket` + INTERVAL 1830 DAY
SETTINGS allow_nullable_key = 1, ttl_only_drop_parts = 1, non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS `rollup_threat_1m`
(
    `tenant_id` UInt32,
    `bucket` DateTime('UTC'),
    `site_id` UInt32,
    `device_type` UInt32,
    `device_id` UInt64,
    `module_id` UInt32,
    `action` LowCardinality(Nullable(String)),
    `severity` Nullable(Int32),
    `src_country` LowCardinality(Nullable(String)),
    `dst_country` LowCardinality(Nullable(String)),
    `signature` Nullable(String),
    `threat_category` LowCardinality(Nullable(String)),
    `direction` LowCardinality(Nullable(String)),
    `threat_zone` Nullable(String),
    `action__key` LowCardinality(Nullable(String)),
    `src_country__key` LowCardinality(Nullable(String)),
    `dst_country__key` LowCardinality(Nullable(String)),
    `signature__key` Nullable(String),
    `threat_category__key` LowCardinality(Nullable(String)),
    `direction__key` LowCardinality(Nullable(String)),
    `threat_zone__key` Nullable(String),
    `event_count` SimpleAggregateFunction(sum, UInt64),
    `sum_bytes` SimpleAggregateFunction(sum, Int64),
    `sum_pkts` SimpleAggregateFunction(sum, Int64),
    `distinct_src_ip` AggregateFunction(uniq, Nullable(IPv6)),
    `distinct_dst_ip` AggregateFunction(uniq, Nullable(IPv6))
)
ENGINE = AggregatingMergeTree
PARTITION BY toYYYYMMDD(`bucket`)
ORDER BY (`tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `src_country`, `dst_country`, `signature`, `threat_category`, `direction`, `threat_zone`, `action__key`, `src_country__key`, `dst_country__key`, `signature__key`, `threat_category__key`, `direction__key`, `threat_zone__key`)
TTL `bucket` + INTERVAL 30 DAY
SETTINGS allow_nullable_key = 1, ttl_only_drop_parts = 1, non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS `rollup_threat_1h`
(
    `tenant_id` UInt32,
    `bucket` DateTime('UTC'),
    `site_id` UInt32,
    `device_type` UInt32,
    `device_id` UInt64,
    `module_id` UInt32,
    `action` LowCardinality(Nullable(String)),
    `severity` Nullable(Int32),
    `src_country` LowCardinality(Nullable(String)),
    `dst_country` LowCardinality(Nullable(String)),
    `signature` Nullable(String),
    `threat_category` LowCardinality(Nullable(String)),
    `direction` LowCardinality(Nullable(String)),
    `threat_zone` Nullable(String),
    `action__key` LowCardinality(Nullable(String)),
    `src_country__key` LowCardinality(Nullable(String)),
    `dst_country__key` LowCardinality(Nullable(String)),
    `signature__key` Nullable(String),
    `threat_category__key` LowCardinality(Nullable(String)),
    `direction__key` LowCardinality(Nullable(String)),
    `threat_zone__key` Nullable(String),
    `event_count` SimpleAggregateFunction(sum, UInt64),
    `sum_bytes` SimpleAggregateFunction(sum, Int64),
    `sum_pkts` SimpleAggregateFunction(sum, Int64),
    `distinct_src_ip` AggregateFunction(uniq, Nullable(IPv6)),
    `distinct_dst_ip` AggregateFunction(uniq, Nullable(IPv6))
)
ENGINE = AggregatingMergeTree
PARTITION BY toYYYYMM(`bucket`)
ORDER BY (`tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `src_country`, `dst_country`, `signature`, `threat_category`, `direction`, `threat_zone`, `action__key`, `src_country__key`, `dst_country__key`, `signature__key`, `threat_category__key`, `direction__key`, `threat_zone__key`)
TTL `bucket` + INTERVAL 400 DAY
SETTINGS allow_nullable_key = 1, ttl_only_drop_parts = 1, non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS `rollup_threat_1d`
(
    `tenant_id` UInt32,
    `bucket` DateTime('UTC'),
    `site_id` UInt32,
    `device_type` UInt32,
    `device_id` UInt64,
    `module_id` UInt32,
    `action` LowCardinality(Nullable(String)),
    `severity` Nullable(Int32),
    `src_country` LowCardinality(Nullable(String)),
    `dst_country` LowCardinality(Nullable(String)),
    `signature` Nullable(String),
    `threat_category` LowCardinality(Nullable(String)),
    `direction` LowCardinality(Nullable(String)),
    `threat_zone` Nullable(String),
    `action__key` LowCardinality(Nullable(String)),
    `src_country__key` LowCardinality(Nullable(String)),
    `dst_country__key` LowCardinality(Nullable(String)),
    `signature__key` Nullable(String),
    `threat_category__key` LowCardinality(Nullable(String)),
    `direction__key` LowCardinality(Nullable(String)),
    `threat_zone__key` Nullable(String),
    `event_count` SimpleAggregateFunction(sum, UInt64),
    `sum_bytes` SimpleAggregateFunction(sum, Int64),
    `sum_pkts` SimpleAggregateFunction(sum, Int64),
    `distinct_src_ip` AggregateFunction(uniq, Nullable(IPv6)),
    `distinct_dst_ip` AggregateFunction(uniq, Nullable(IPv6))
)
ENGINE = AggregatingMergeTree
PARTITION BY toYear(`bucket`)
ORDER BY (`tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `src_country`, `dst_country`, `signature`, `threat_category`, `direction`, `threat_zone`, `action__key`, `src_country__key`, `dst_country__key`, `signature__key`, `threat_category__key`, `direction__key`, `threat_zone__key`)
TTL `bucket` + INTERVAL 1830 DAY
SETTINGS allow_nullable_key = 1, ttl_only_drop_parts = 1, non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS `rollup_device_types_1d`
(
    `tenant_id` UInt32,
    `bucket` DateTime('UTC'),
    `site_id` UInt32,
    `device_type` UInt32,
    `device_id` UInt64,
    `event_count` SimpleAggregateFunction(sum, UInt64)
)
ENGINE = AggregatingMergeTree
PARTITION BY toYear(`bucket`)
ORDER BY (`tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`)
TTL `bucket` + INTERVAL 1830 DAY
SETTINGS allow_nullable_key = 1, ttl_only_drop_parts = 1, non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS `rollup_counter_1m`
(
    `tenant_id` UInt32,
    `bucket` DateTime('UTC'),
    `site_id` UInt32,
    `device_type` UInt32,
    `device_id` UInt64,
    `module_id` UInt32,
    `stat_zone` Nullable(String),
    `stat_direction` Nullable(String),
    `proto` Nullable(Int32),
    `outcome` Nullable(String),
    `summary` Nullable(Bool),
    `stat_ip_version` Nullable(String),
    `stat_zone__key` Nullable(String),
    `stat_direction__key` Nullable(String),
    `outcome__key` Nullable(String),
    `stat_ip_version__key` Nullable(String),
    `event_count` SimpleAggregateFunction(sum, UInt64),
    `sum_bytes` SimpleAggregateFunction(sum, Int64),
    `sum_pkts` SimpleAggregateFunction(sum, Int64),
    `min_cpu_usage` SimpleAggregateFunction(min, Nullable(Float64)),
    `min_memory_usage` SimpleAggregateFunction(min, Nullable(Float64)),
    `min_disk_usage` SimpleAggregateFunction(min, Nullable(Float64)),
    `min_session_count` SimpleAggregateFunction(min, Nullable(Int64)),
    `max_cpu_usage` SimpleAggregateFunction(max, Nullable(Float64)),
    `max_memory_usage` SimpleAggregateFunction(max, Nullable(Float64)),
    `max_disk_usage` SimpleAggregateFunction(max, Nullable(Float64)),
    `max_session_count` SimpleAggregateFunction(max, Nullable(Int64)),
    `max_cpu_usage_max` SimpleAggregateFunction(max, Nullable(Float64)),
    `max_memory_usage_max` SimpleAggregateFunction(max, Nullable(Float64)),
    `max_disk_usage_max` SimpleAggregateFunction(max, Nullable(Float64)),
    `sum_cpu_usage` SimpleAggregateFunction(sum, Float64),
    `count_cpu_usage` SimpleAggregateFunction(sum, UInt64),
    `sum_memory_usage` SimpleAggregateFunction(sum, Float64),
    `count_memory_usage` SimpleAggregateFunction(sum, UInt64),
    `sum_disk_usage` SimpleAggregateFunction(sum, Float64),
    `count_disk_usage` SimpleAggregateFunction(sum, UInt64),
    `sum_session_count` SimpleAggregateFunction(sum, Int64),
    `count_session_count` SimpleAggregateFunction(sum, UInt64)
)
ENGINE = AggregatingMergeTree
PARTITION BY toYYYYMMDD(`bucket`)
ORDER BY (`tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`, `module_id`, `stat_zone`, `stat_direction`, `proto`, `outcome`, `summary`, `stat_ip_version`, `stat_zone__key`, `stat_direction__key`, `outcome__key`, `stat_ip_version__key`)
TTL `bucket` + INTERVAL 30 DAY
SETTINGS allow_nullable_key = 1, ttl_only_drop_parts = 1, non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS `rollup_counter_1h`
(
    `tenant_id` UInt32,
    `bucket` DateTime('UTC'),
    `site_id` UInt32,
    `device_type` UInt32,
    `device_id` UInt64,
    `module_id` UInt32,
    `stat_zone` Nullable(String),
    `stat_direction` Nullable(String),
    `proto` Nullable(Int32),
    `outcome` Nullable(String),
    `summary` Nullable(Bool),
    `stat_ip_version` Nullable(String),
    `stat_zone__key` Nullable(String),
    `stat_direction__key` Nullable(String),
    `outcome__key` Nullable(String),
    `stat_ip_version__key` Nullable(String),
    `event_count` SimpleAggregateFunction(sum, UInt64),
    `sum_bytes` SimpleAggregateFunction(sum, Int64),
    `sum_pkts` SimpleAggregateFunction(sum, Int64),
    `min_cpu_usage` SimpleAggregateFunction(min, Nullable(Float64)),
    `min_memory_usage` SimpleAggregateFunction(min, Nullable(Float64)),
    `min_disk_usage` SimpleAggregateFunction(min, Nullable(Float64)),
    `min_session_count` SimpleAggregateFunction(min, Nullable(Int64)),
    `max_cpu_usage` SimpleAggregateFunction(max, Nullable(Float64)),
    `max_memory_usage` SimpleAggregateFunction(max, Nullable(Float64)),
    `max_disk_usage` SimpleAggregateFunction(max, Nullable(Float64)),
    `max_session_count` SimpleAggregateFunction(max, Nullable(Int64)),
    `max_cpu_usage_max` SimpleAggregateFunction(max, Nullable(Float64)),
    `max_memory_usage_max` SimpleAggregateFunction(max, Nullable(Float64)),
    `max_disk_usage_max` SimpleAggregateFunction(max, Nullable(Float64)),
    `sum_cpu_usage` SimpleAggregateFunction(sum, Float64),
    `count_cpu_usage` SimpleAggregateFunction(sum, UInt64),
    `sum_memory_usage` SimpleAggregateFunction(sum, Float64),
    `count_memory_usage` SimpleAggregateFunction(sum, UInt64),
    `sum_disk_usage` SimpleAggregateFunction(sum, Float64),
    `count_disk_usage` SimpleAggregateFunction(sum, UInt64),
    `sum_session_count` SimpleAggregateFunction(sum, Int64),
    `count_session_count` SimpleAggregateFunction(sum, UInt64)
)
ENGINE = AggregatingMergeTree
PARTITION BY toYYYYMM(`bucket`)
ORDER BY (`tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`, `module_id`, `stat_zone`, `stat_direction`, `proto`, `outcome`, `summary`, `stat_ip_version`, `stat_zone__key`, `stat_direction__key`, `outcome__key`, `stat_ip_version__key`)
TTL `bucket` + INTERVAL 400 DAY
SETTINGS allow_nullable_key = 1, ttl_only_drop_parts = 1, non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS `rollup_counter_1d`
(
    `tenant_id` UInt32,
    `bucket` DateTime('UTC'),
    `site_id` UInt32,
    `device_type` UInt32,
    `device_id` UInt64,
    `module_id` UInt32,
    `stat_zone` Nullable(String),
    `stat_direction` Nullable(String),
    `proto` Nullable(Int32),
    `outcome` Nullable(String),
    `summary` Nullable(Bool),
    `stat_ip_version` Nullable(String),
    `stat_zone__key` Nullable(String),
    `stat_direction__key` Nullable(String),
    `outcome__key` Nullable(String),
    `stat_ip_version__key` Nullable(String),
    `event_count` SimpleAggregateFunction(sum, UInt64),
    `sum_bytes` SimpleAggregateFunction(sum, Int64),
    `sum_pkts` SimpleAggregateFunction(sum, Int64),
    `min_cpu_usage` SimpleAggregateFunction(min, Nullable(Float64)),
    `min_memory_usage` SimpleAggregateFunction(min, Nullable(Float64)),
    `min_disk_usage` SimpleAggregateFunction(min, Nullable(Float64)),
    `min_session_count` SimpleAggregateFunction(min, Nullable(Int64)),
    `max_cpu_usage` SimpleAggregateFunction(max, Nullable(Float64)),
    `max_memory_usage` SimpleAggregateFunction(max, Nullable(Float64)),
    `max_disk_usage` SimpleAggregateFunction(max, Nullable(Float64)),
    `max_session_count` SimpleAggregateFunction(max, Nullable(Int64)),
    `max_cpu_usage_max` SimpleAggregateFunction(max, Nullable(Float64)),
    `max_memory_usage_max` SimpleAggregateFunction(max, Nullable(Float64)),
    `max_disk_usage_max` SimpleAggregateFunction(max, Nullable(Float64)),
    `sum_cpu_usage` SimpleAggregateFunction(sum, Float64),
    `count_cpu_usage` SimpleAggregateFunction(sum, UInt64),
    `sum_memory_usage` SimpleAggregateFunction(sum, Float64),
    `count_memory_usage` SimpleAggregateFunction(sum, UInt64),
    `sum_disk_usage` SimpleAggregateFunction(sum, Float64),
    `count_disk_usage` SimpleAggregateFunction(sum, UInt64),
    `sum_session_count` SimpleAggregateFunction(sum, Int64),
    `count_session_count` SimpleAggregateFunction(sum, UInt64)
)
ENGINE = AggregatingMergeTree
PARTITION BY toYear(`bucket`)
ORDER BY (`tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`, `module_id`, `stat_zone`, `stat_direction`, `proto`, `outcome`, `summary`, `stat_ip_version`, `stat_zone__key`, `stat_direction__key`, `outcome__key`, `stat_ip_version__key`)
TTL `bucket` + INTERVAL 1830 DAY
SETTINGS allow_nullable_key = 1, ttl_only_drop_parts = 1, non_replicated_deduplication_window = 1000;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1m_traffic` TO `rollup_stats_1m` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 MINUTE) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_traffic`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1m_threat` TO `rollup_stats_1m` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 MINUTE) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_threat`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1m_ddos` TO `rollup_stats_1m` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 MINUTE) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_ddos`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1m_auth_vpn` TO `rollup_stats_1m` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 MINUTE) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_auth_vpn`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1m_system` TO `rollup_stats_1m` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 MINUTE) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_system`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1m_file_malware` TO `rollup_stats_1m` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 MINUTE) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_file_malware`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1m_raw` TO `rollup_stats_1m` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 MINUTE) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_raw`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1h_traffic` TO `rollup_stats_1h` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 HOUR) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_traffic`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1h_threat` TO `rollup_stats_1h` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 HOUR) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_threat`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1h_ddos` TO `rollup_stats_1h` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 HOUR) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_ddos`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1h_auth_vpn` TO `rollup_stats_1h` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 HOUR) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_auth_vpn`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1h_system` TO `rollup_stats_1h` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 HOUR) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_system`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1h_file_malware` TO `rollup_stats_1h` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 HOUR) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_file_malware`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1h_raw` TO `rollup_stats_1h` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 HOUR) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_raw`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1d_traffic` TO `rollup_stats_1d` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 DAY) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_traffic`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1d_threat` TO `rollup_stats_1d` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 DAY) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_threat`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1d_ddos` TO `rollup_stats_1d` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 DAY) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_ddos`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1d_auth_vpn` TO `rollup_stats_1d` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 DAY) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_auth_vpn`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1d_system` TO `rollup_stats_1d` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 DAY) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_system`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1d_file_malware` TO `rollup_stats_1d` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 DAY) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_file_malware`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_stats_1d_raw` TO `rollup_stats_1d` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 DAY) AS `bucket`,
    `site_id`,
    `category`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `proto`,
    `src_country`,
    `dst_country`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_raw`
GROUP BY `tenant_id`, `bucket`, `site_id`, `category`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `proto`, `src_country`, `dst_country`, `action__key`, `src_country__key`, `dst_country__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_threat_1m_threat` TO `rollup_threat_1m` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 MINUTE) AS `bucket`,
    `site_id`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `src_country`,
    `dst_country`,
    `signature`,
    `threat_category`,
    `direction`,
    `threat_zone`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    `signature__key`,
    `threat_category__key`,
    `direction__key`,
    `threat_zone__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_threat`
GROUP BY `tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `src_country`, `dst_country`, `signature`, `threat_category`, `direction`, `threat_zone`, `action__key`, `src_country__key`, `dst_country__key`, `signature__key`, `threat_category__key`, `direction__key`, `threat_zone__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_threat_1h_threat` TO `rollup_threat_1h` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 HOUR) AS `bucket`,
    `site_id`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `src_country`,
    `dst_country`,
    `signature`,
    `threat_category`,
    `direction`,
    `threat_zone`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    `signature__key`,
    `threat_category__key`,
    `direction__key`,
    `threat_zone__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_threat`
GROUP BY `tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `src_country`, `dst_country`, `signature`, `threat_category`, `direction`, `threat_zone`, `action__key`, `src_country__key`, `dst_country__key`, `signature__key`, `threat_category__key`, `direction__key`, `threat_zone__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_threat_1d_threat` TO `rollup_threat_1d` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 DAY) AS `bucket`,
    `site_id`,
    `device_type`,
    `device_id`,
    `module_id`,
    `action`,
    `severity`,
    `src_country`,
    `dst_country`,
    `signature`,
    `threat_category`,
    `direction`,
    `threat_zone`,
    `action__key`,
    `src_country__key`,
    `dst_country__key`,
    `signature__key`,
    `threat_category__key`,
    `direction__key`,
    `threat_zone__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    uniqState(`src_ip`) AS `distinct_src_ip`,
    uniqState(`dst_ip`) AS `distinct_dst_ip`
FROM `log_threat`
GROUP BY `tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`, `module_id`, `action`, `severity`, `src_country`, `dst_country`, `signature`, `threat_category`, `direction`, `threat_zone`, `action__key`, `src_country__key`, `dst_country__key`, `signature__key`, `threat_category__key`, `direction__key`, `threat_zone__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_device_types_1d_traffic` TO `rollup_device_types_1d` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 DAY) AS `bucket`,
    `site_id`,
    `device_type`,
    `device_id`,
    count() AS `event_count`
FROM `log_traffic`
GROUP BY `tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_device_types_1d_threat` TO `rollup_device_types_1d` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 DAY) AS `bucket`,
    `site_id`,
    `device_type`,
    `device_id`,
    count() AS `event_count`
FROM `log_threat`
GROUP BY `tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_device_types_1d_ddos` TO `rollup_device_types_1d` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 DAY) AS `bucket`,
    `site_id`,
    `device_type`,
    `device_id`,
    count() AS `event_count`
FROM `log_ddos`
GROUP BY `tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_device_types_1d_auth_vpn` TO `rollup_device_types_1d` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 DAY) AS `bucket`,
    `site_id`,
    `device_type`,
    `device_id`,
    count() AS `event_count`
FROM `log_auth_vpn`
GROUP BY `tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_device_types_1d_system` TO `rollup_device_types_1d` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 DAY) AS `bucket`,
    `site_id`,
    `device_type`,
    `device_id`,
    count() AS `event_count`
FROM `log_system`
GROUP BY `tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_device_types_1d_file_malware` TO `rollup_device_types_1d` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 DAY) AS `bucket`,
    `site_id`,
    `device_type`,
    `device_id`,
    count() AS `event_count`
FROM `log_file_malware`
GROUP BY `tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_device_types_1d_raw` TO `rollup_device_types_1d` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 DAY) AS `bucket`,
    `site_id`,
    `device_type`,
    `device_id`,
    count() AS `event_count`
FROM `log_raw`
GROUP BY `tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_counter_1m_metrics` TO `rollup_counter_1m` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 MINUTE) AS `bucket`,
    `site_id`,
    `device_type`,
    `device_id`,
    `module_id`,
    `stat_zone`,
    `stat_direction`,
    `proto`,
    `outcome`,
    `summary`,
    `stat_ip_version`,
    `stat_zone__key`,
    `stat_direction__key`,
    `outcome__key`,
    `stat_ip_version__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    min(if(isNaN(ifNull(`cpu_usage`, 0)), NULL, `cpu_usage`)) AS `min_cpu_usage`,
    min(if(isNaN(ifNull(`memory_usage`, 0)), NULL, `memory_usage`)) AS `min_memory_usage`,
    min(if(isNaN(ifNull(`disk_usage`, 0)), NULL, `disk_usage`)) AS `min_disk_usage`,
    min(`session_count`) AS `min_session_count`,
    max(if(isNaN(ifNull(`cpu_usage`, 0)), NULL, `cpu_usage`)) AS `max_cpu_usage`,
    max(if(isNaN(ifNull(`memory_usage`, 0)), NULL, `memory_usage`)) AS `max_memory_usage`,
    max(if(isNaN(ifNull(`disk_usage`, 0)), NULL, `disk_usage`)) AS `max_disk_usage`,
    max(`session_count`) AS `max_session_count`,
    max(if(isNaN(ifNull(`cpu_usage_max`, 0)), NULL, `cpu_usage_max`)) AS `max_cpu_usage_max`,
    max(if(isNaN(ifNull(`memory_usage_max`, 0)), NULL, `memory_usage_max`)) AS `max_memory_usage_max`,
    max(if(isNaN(ifNull(`disk_usage_max`, 0)), NULL, `disk_usage_max`)) AS `max_disk_usage_max`,
    sum(ifNull(if(isNaN(ifNull(`cpu_usage`, 0)), NULL, `cpu_usage`), 0)) AS `sum_cpu_usage`,
    count(if(isNaN(ifNull(`cpu_usage`, 0)), NULL, `cpu_usage`)) AS `count_cpu_usage`,
    sum(ifNull(if(isNaN(ifNull(`memory_usage`, 0)), NULL, `memory_usage`), 0)) AS `sum_memory_usage`,
    count(if(isNaN(ifNull(`memory_usage`, 0)), NULL, `memory_usage`)) AS `count_memory_usage`,
    sum(ifNull(if(isNaN(ifNull(`disk_usage`, 0)), NULL, `disk_usage`), 0)) AS `sum_disk_usage`,
    count(if(isNaN(ifNull(`disk_usage`, 0)), NULL, `disk_usage`)) AS `count_disk_usage`,
    sum(ifNull(`session_count`, 0)) AS `sum_session_count`,
    count(`session_count`) AS `count_session_count`
FROM `log_metrics`
GROUP BY `tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`, `module_id`, `stat_zone`, `stat_direction`, `proto`, `outcome`, `summary`, `stat_ip_version`, `stat_zone__key`, `stat_direction__key`, `outcome__key`, `stat_ip_version__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_counter_1h_metrics` TO `rollup_counter_1h` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 HOUR) AS `bucket`,
    `site_id`,
    `device_type`,
    `device_id`,
    `module_id`,
    `stat_zone`,
    `stat_direction`,
    `proto`,
    `outcome`,
    `summary`,
    `stat_ip_version`,
    `stat_zone__key`,
    `stat_direction__key`,
    `outcome__key`,
    `stat_ip_version__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    min(if(isNaN(ifNull(`cpu_usage`, 0)), NULL, `cpu_usage`)) AS `min_cpu_usage`,
    min(if(isNaN(ifNull(`memory_usage`, 0)), NULL, `memory_usage`)) AS `min_memory_usage`,
    min(if(isNaN(ifNull(`disk_usage`, 0)), NULL, `disk_usage`)) AS `min_disk_usage`,
    min(`session_count`) AS `min_session_count`,
    max(if(isNaN(ifNull(`cpu_usage`, 0)), NULL, `cpu_usage`)) AS `max_cpu_usage`,
    max(if(isNaN(ifNull(`memory_usage`, 0)), NULL, `memory_usage`)) AS `max_memory_usage`,
    max(if(isNaN(ifNull(`disk_usage`, 0)), NULL, `disk_usage`)) AS `max_disk_usage`,
    max(`session_count`) AS `max_session_count`,
    max(if(isNaN(ifNull(`cpu_usage_max`, 0)), NULL, `cpu_usage_max`)) AS `max_cpu_usage_max`,
    max(if(isNaN(ifNull(`memory_usage_max`, 0)), NULL, `memory_usage_max`)) AS `max_memory_usage_max`,
    max(if(isNaN(ifNull(`disk_usage_max`, 0)), NULL, `disk_usage_max`)) AS `max_disk_usage_max`,
    sum(ifNull(if(isNaN(ifNull(`cpu_usage`, 0)), NULL, `cpu_usage`), 0)) AS `sum_cpu_usage`,
    count(if(isNaN(ifNull(`cpu_usage`, 0)), NULL, `cpu_usage`)) AS `count_cpu_usage`,
    sum(ifNull(if(isNaN(ifNull(`memory_usage`, 0)), NULL, `memory_usage`), 0)) AS `sum_memory_usage`,
    count(if(isNaN(ifNull(`memory_usage`, 0)), NULL, `memory_usage`)) AS `count_memory_usage`,
    sum(ifNull(if(isNaN(ifNull(`disk_usage`, 0)), NULL, `disk_usage`), 0)) AS `sum_disk_usage`,
    count(if(isNaN(ifNull(`disk_usage`, 0)), NULL, `disk_usage`)) AS `count_disk_usage`,
    sum(ifNull(`session_count`, 0)) AS `sum_session_count`,
    count(`session_count`) AS `count_session_count`
FROM `log_metrics`
GROUP BY `tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`, `module_id`, `stat_zone`, `stat_direction`, `proto`, `outcome`, `summary`, `stat_ip_version`, `stat_zone__key`, `stat_direction__key`, `outcome__key`, `stat_ip_version__key`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_counter_1d_metrics` TO `rollup_counter_1d` AS
SELECT
    `tenant_id`,
    toStartOfInterval(toDateTime(`event_time`, 'UTC'), INTERVAL 1 DAY) AS `bucket`,
    `site_id`,
    `device_type`,
    `device_id`,
    `module_id`,
    `stat_zone`,
    `stat_direction`,
    `proto`,
    `outcome`,
    `summary`,
    `stat_ip_version`,
    `stat_zone__key`,
    `stat_direction__key`,
    `outcome__key`,
    `stat_ip_version__key`,
    count() AS `event_count`,
    sum(ifNull(`bytes`, 0)) AS `sum_bytes`,
    sum(ifNull(`pkts`, 0)) AS `sum_pkts`,
    min(if(isNaN(ifNull(`cpu_usage`, 0)), NULL, `cpu_usage`)) AS `min_cpu_usage`,
    min(if(isNaN(ifNull(`memory_usage`, 0)), NULL, `memory_usage`)) AS `min_memory_usage`,
    min(if(isNaN(ifNull(`disk_usage`, 0)), NULL, `disk_usage`)) AS `min_disk_usage`,
    min(`session_count`) AS `min_session_count`,
    max(if(isNaN(ifNull(`cpu_usage`, 0)), NULL, `cpu_usage`)) AS `max_cpu_usage`,
    max(if(isNaN(ifNull(`memory_usage`, 0)), NULL, `memory_usage`)) AS `max_memory_usage`,
    max(if(isNaN(ifNull(`disk_usage`, 0)), NULL, `disk_usage`)) AS `max_disk_usage`,
    max(`session_count`) AS `max_session_count`,
    max(if(isNaN(ifNull(`cpu_usage_max`, 0)), NULL, `cpu_usage_max`)) AS `max_cpu_usage_max`,
    max(if(isNaN(ifNull(`memory_usage_max`, 0)), NULL, `memory_usage_max`)) AS `max_memory_usage_max`,
    max(if(isNaN(ifNull(`disk_usage_max`, 0)), NULL, `disk_usage_max`)) AS `max_disk_usage_max`,
    sum(ifNull(if(isNaN(ifNull(`cpu_usage`, 0)), NULL, `cpu_usage`), 0)) AS `sum_cpu_usage`,
    count(if(isNaN(ifNull(`cpu_usage`, 0)), NULL, `cpu_usage`)) AS `count_cpu_usage`,
    sum(ifNull(if(isNaN(ifNull(`memory_usage`, 0)), NULL, `memory_usage`), 0)) AS `sum_memory_usage`,
    count(if(isNaN(ifNull(`memory_usage`, 0)), NULL, `memory_usage`)) AS `count_memory_usage`,
    sum(ifNull(if(isNaN(ifNull(`disk_usage`, 0)), NULL, `disk_usage`), 0)) AS `sum_disk_usage`,
    count(if(isNaN(ifNull(`disk_usage`, 0)), NULL, `disk_usage`)) AS `count_disk_usage`,
    sum(ifNull(`session_count`, 0)) AS `sum_session_count`,
    count(`session_count`) AS `count_session_count`
FROM `log_metrics`
GROUP BY `tenant_id`, `bucket`, `site_id`, `device_type`, `device_id`, `module_id`, `stat_zone`, `stat_direction`, `proto`, `outcome`, `summary`, `stat_ip_version`, `stat_zone__key`, `stat_direction__key`, `outcome__key`, `stat_ip_version__key`;

CREATE TABLE IF NOT EXISTS `ddos_attack_state`
(
    `tenant_id` UInt32,
    `site_id` UInt32,
    `device_type` UInt32,
    `device_id` UInt64,
    `attack_id` String,
    `min_event_time` SimpleAggregateFunction(min, DateTime64(6, 'UTC')),
    `max_event_time` SimpleAggregateFunction(max, DateTime64(6, 'UTC')),
    `max_zone` SimpleAggregateFunction(max, Nullable(String)),
    `max_rate` SimpleAggregateFunction(max, Nullable(Int64)),
    `phase_bits_state` SimpleAggregateFunction(groupBitOr, UInt8),
    `event_count` SimpleAggregateFunction(sum, UInt64),
    `linked_max_rate` SimpleAggregateFunction(max, Nullable(Int64)),
    `linked_max_event_time` SimpleAggregateFunction(max, DateTime64(6, 'UTC'))
)
ENGINE = AggregatingMergeTree
ORDER BY (`tenant_id`, `site_id`, `device_type`, `device_id`, `attack_id`)
TTL toDateTime(greatest(`max_event_time`, `linked_max_event_time`)) + INTERVAL 180 DAY
SETTINGS non_replicated_deduplication_window = 1000;

ALTER TABLE `ddos_attack_state` ADD COLUMN IF NOT EXISTS `linked_max_rate` SimpleAggregateFunction(max, Nullable(Int64));

ALTER TABLE `ddos_attack_state` ADD COLUMN IF NOT EXISTS `linked_max_event_time` SimpleAggregateFunction(max, DateTime64(6, 'UTC'));

ALTER TABLE `ddos_attack_state` MODIFY TTL toDateTime(greatest(`max_event_time`, `linked_max_event_time`)) + INTERVAL 180 DAY;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_ddos_attack_state` TO `ddos_attack_state` AS
SELECT
    `tenant_id`,
    `site_id`,
    `device_type`,
    `device_id`,
    assumeNotNull(`attack_id`) AS `attack_id`,
    min(`event_time`) AS `min_event_time`,
    max(`event_time`) AS `max_event_time`,
    max(CAST(`zone`, 'Nullable(String)')) AS `max_zone`,
    max(`rate`) AS `max_rate`,
    groupBitOr(toUInt8(transform(ifNull(`attack_phase`, ''), ['start', 'continue', 'end', 'unknown'], [1, 2, 4, 8], 0))) AS `phase_bits_state`,
    count() AS `event_count`
FROM `log_ddos`
WHERE `attack_id` IS NOT NULL AND `attack_id` != ''
GROUP BY `tenant_id`, `site_id`, `device_type`, `device_id`, `attack_id`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_ddos_attack_state_threat` TO `ddos_attack_state` AS
SELECT
    `tenant_id`,
    `site_id`,
    `device_type`,
    `device_id`,
    assumeNotNull(`threat_attack_id`) AS `attack_id`,
    toDateTime64('2299-12-31 23:59:59.999999', 6, 'UTC') AS `min_event_time`,
    toDateTime64(0, 6, 'UTC') AS `max_event_time`,
    CAST(NULL, 'Nullable(String)') AS `max_zone`,
    CAST(NULL, 'Nullable(Int64)') AS `max_rate`,
    toUInt8(0) AS `phase_bits_state`,
    toUInt64(0) AS `event_count`,
    max(`threat_rate`) AS `linked_max_rate`,
    max(`event_time`) AS `linked_max_event_time`
FROM `log_threat`
WHERE `threat_attack_id` IS NOT NULL AND `threat_attack_id` != ''
GROUP BY `tenant_id`, `site_id`, `device_type`, `device_id`, `attack_id`;

CREATE OR REPLACE VIEW `ddos_attacks` AS
SELECT
    `tenant_id`,
    `site_id`,
    `device_type`,
    `device_id`,
    `attack_id`,
    `started_at`,
    `last_seen`,
    `zone`,
    greatest(coalesce(`own_peak_rate`, `linked_peak_rate`), coalesce(`linked_peak_rate`, `own_peak_rate`)) AS `peak_rate`,
    `phase_bits`,
    `events`,
    toUInt8(bitCount(`phase_bits`)) AS `phases`,
    if(bitAnd(`phase_bits`, 4) != 0, 'closed', 'open') AS `attack_state`
FROM
(
    SELECT
        `tenant_id`,
        `site_id`,
        `device_type`,
        `device_id`,
        `attack_id`,
        min(`min_event_time`) AS `started_at`,
        max(`max_event_time`) AS `last_seen`,
        max(`max_zone`) AS `zone`,
        max(`max_rate`) AS `own_peak_rate`,
        max(`linked_max_rate`) AS `linked_peak_rate`,
        groupBitOr(`phase_bits_state`) AS `phase_bits`,
        sum(`event_count`) AS `events`
    FROM `ddos_attack_state`
    GROUP BY `tenant_id`, `site_id`, `device_type`, `device_id`, `attack_id`
    HAVING `events` > 0
);

CREATE TABLE IF NOT EXISTS `entity_seen_daily`
(
    `tenant_id` UInt32,
    `entity_kind` LowCardinality(String),
    `entity_value` String,
    `category` LowCardinality(String),
    `site_id` UInt32,
    `device_type` UInt32,
    `device_id` UInt64,
    `day` Date,
    `entity_ip` SimpleAggregateFunction(max, Nullable(IPv6)),
    `entity_port` SimpleAggregateFunction(max, Nullable(Int32)),
    `events` SimpleAggregateFunction(sum, UInt64),
    `first_time` SimpleAggregateFunction(min, DateTime64(6, 'UTC')),
    `last_time` SimpleAggregateFunction(max, DateTime64(6, 'UTC'))
)
ENGINE = AggregatingMergeTree
PARTITION BY toYYYYMMDD(`day`)
ORDER BY (`tenant_id`, `entity_kind`, `entity_value`, `category`, `site_id`, `device_type`, `device_id`, `day`)
TTL `day` + INTERVAL 90 DAY
SETTINGS ttl_only_drop_parts = 1, non_replicated_deduplication_window = 1000;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_entity_seen_daily_threat_src_ip` TO `entity_seen_daily` AS
SELECT
    `tenant_id`,
    'src_ip' AS `entity_kind`,
    if(startsWith(toString(assumeNotNull(`src_ip`)), '::ffff:') AND position(toString(assumeNotNull(`src_ip`)), '.') > 0, substring(toString(assumeNotNull(`src_ip`)), 8), toString(assumeNotNull(`src_ip`))) AS `entity_value`,
    'threat' AS `category`,
    `site_id`,
    `device_type`,
    `device_id`,
    toDate(`event_time`, 'UTC') AS `day`,
    `src_ip` AS `entity_ip`,
    CAST(NULL, 'Nullable(Int32)') AS `entity_port`,
    count() AS `events`,
    min(`event_time`) AS `first_time`,
    max(`event_time`) AS `last_time`
FROM `log_threat`
WHERE `src_ip` IS NOT NULL AND `src_ip` NOT IN (toIPv6('::ffff:0.0.0.0'), toIPv6('::'))
GROUP BY `tenant_id`, `entity_kind`, `entity_value`, `category`, `site_id`, `device_type`, `device_id`, `day`, `entity_ip`, `entity_port`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_entity_seen_daily_threat_dst_ip` TO `entity_seen_daily` AS
SELECT
    `tenant_id`,
    'dst_ip' AS `entity_kind`,
    if(startsWith(toString(assumeNotNull(`dst_ip`)), '::ffff:') AND position(toString(assumeNotNull(`dst_ip`)), '.') > 0, substring(toString(assumeNotNull(`dst_ip`)), 8), toString(assumeNotNull(`dst_ip`))) AS `entity_value`,
    'threat' AS `category`,
    `site_id`,
    `device_type`,
    `device_id`,
    toDate(`event_time`, 'UTC') AS `day`,
    `dst_ip` AS `entity_ip`,
    CAST(NULL, 'Nullable(Int32)') AS `entity_port`,
    count() AS `events`,
    min(`event_time`) AS `first_time`,
    max(`event_time`) AS `last_time`
FROM `log_threat`
WHERE `dst_ip` IS NOT NULL AND `dst_ip` NOT IN (toIPv6('::ffff:0.0.0.0'), toIPv6('::'))
GROUP BY `tenant_id`, `entity_kind`, `entity_value`, `category`, `site_id`, `device_type`, `device_id`, `day`, `entity_ip`, `entity_port`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_entity_seen_daily_threat_signature` TO `entity_seen_daily` AS
SELECT
    `tenant_id`,
    'signature' AS `entity_kind`,
    toString(assumeNotNull(`signature`)) AS `entity_value`,
    'threat' AS `category`,
    `site_id`,
    `device_type`,
    `device_id`,
    toDate(`event_time`, 'UTC') AS `day`,
    CAST(NULL, 'Nullable(IPv6)') AS `entity_ip`,
    CAST(NULL, 'Nullable(Int32)') AS `entity_port`,
    count() AS `events`,
    min(`event_time`) AS `first_time`,
    max(`event_time`) AS `last_time`
FROM `log_threat`
WHERE `signature` IS NOT NULL AND `signature` != ''
GROUP BY `tenant_id`, `entity_kind`, `entity_value`, `category`, `site_id`, `device_type`, `device_id`, `day`, `entity_ip`, `entity_port`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_entity_seen_daily_traffic_src_ip` TO `entity_seen_daily` AS
SELECT
    `tenant_id`,
    'src_ip' AS `entity_kind`,
    if(startsWith(toString(assumeNotNull(`src_ip`)), '::ffff:') AND position(toString(assumeNotNull(`src_ip`)), '.') > 0, substring(toString(assumeNotNull(`src_ip`)), 8), toString(assumeNotNull(`src_ip`))) AS `entity_value`,
    'traffic' AS `category`,
    `site_id`,
    `device_type`,
    `device_id`,
    toDate(`event_time`, 'UTC') AS `day`,
    `src_ip` AS `entity_ip`,
    CAST(NULL, 'Nullable(Int32)') AS `entity_port`,
    count() AS `events`,
    min(`event_time`) AS `first_time`,
    max(`event_time`) AS `last_time`
FROM `log_traffic`
WHERE `src_ip` IS NOT NULL AND `src_ip` NOT IN (toIPv6('::ffff:0.0.0.0'), toIPv6('::')) AND ifNull(`action__key`, `action`) IN ('deny', 'reset', 'rate_limit', 'quarantine')
GROUP BY `tenant_id`, `entity_kind`, `entity_value`, `category`, `site_id`, `device_type`, `device_id`, `day`, `entity_ip`, `entity_port`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_entity_seen_daily_traffic_dst_port` TO `entity_seen_daily` AS
SELECT
    `tenant_id`,
    'dst_port' AS `entity_kind`,
    toString(assumeNotNull(`dst_port`)) AS `entity_value`,
    'traffic' AS `category`,
    `site_id`,
    `device_type`,
    `device_id`,
    toDate(`event_time`, 'UTC') AS `day`,
    CAST(NULL, 'Nullable(IPv6)') AS `entity_ip`,
    `dst_port` AS `entity_port`,
    count() AS `events`,
    min(`event_time`) AS `first_time`,
    max(`event_time`) AS `last_time`
FROM `log_traffic`
WHERE `dst_port` IS NOT NULL AND ifNull(`action__key`, `action`) IN ('allow')
GROUP BY `tenant_id`, `entity_kind`, `entity_value`, `category`, `site_id`, `device_type`, `device_id`, `day`, `entity_ip`, `entity_port`;

CREATE MATERIALIZED VIEW IF NOT EXISTS `mv_entity_seen_daily_traffic_app` TO `entity_seen_daily` AS
SELECT
    `tenant_id`,
    'app' AS `entity_kind`,
    toString(assumeNotNull(`app`)) AS `entity_value`,
    'traffic' AS `category`,
    `site_id`,
    `device_type`,
    `device_id`,
    toDate(`event_time`, 'UTC') AS `day`,
    CAST(NULL, 'Nullable(IPv6)') AS `entity_ip`,
    CAST(NULL, 'Nullable(Int32)') AS `entity_port`,
    count() AS `events`,
    min(`event_time`) AS `first_time`,
    max(`event_time`) AS `last_time`
FROM `log_traffic`
WHERE `app` IS NOT NULL AND `app` != ''
GROUP BY `tenant_id`, `entity_kind`, `entity_value`, `category`, `site_id`, `device_type`, `device_id`, `day`, `entity_ip`, `entity_port`;

CREATE OR REPLACE VIEW `entity_seen` AS
SELECT
    `tenant_id`,
    `entity_kind`,
    `entity_value`,
    `category`,
    `site_id`,
    `device_type`,
    `device_id`,
    `entity_ip`,
    `entity_port`,
    min(`first_time`) AS `entity_first_seen`,
    maxIf(`last_time`, `day` >= {from_day:Date}) AS `entity_last_seen`,
    toInt64(sumIf(`events`, `day` >= {from_day:Date})) AS `entity_events`,
    toInt32(uniqExactIf(`day`, `day` >= {from_day:Date})) AS `entity_days`
FROM `entity_seen_daily`
WHERE `day` < {to_day:Date}
GROUP BY `tenant_id`, `entity_kind`, `entity_value`, `category`, `site_id`, `device_type`, `device_id`, `entity_ip`, `entity_port`
HAVING `entity_events` > 0;

