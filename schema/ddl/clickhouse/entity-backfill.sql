-- 개체 상태 표 채우기 (작업 F13). 생성물이다. 손으로 고치지 않는다. ./gradlew :services:server:data-store-clickhouse:generateDdl
-- 이미 쌓인 원본을 entity_seen_daily에 한 번 옮긴다. 절차·주의: README.md §8. 다시 돌리면 건수가 두 번 더해진다.
-- 매개변수 before: 이 시각보다 먼저 받은(recv_time) 레코드만. 예: clickhouse-client --param_before='2026-12-10 00:00:00'

INSERT INTO `entity_seen_daily`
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
    AND `recv_time` < {before:DateTime64(6, 'UTC')}
    AND toDate(`event_time`, 'UTC') > today() - 90
GROUP BY `tenant_id`, `entity_kind`, `entity_value`, `category`, `site_id`, `device_type`, `device_id`, `day`, `entity_ip`, `entity_port`;

INSERT INTO `entity_seen_daily`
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
    AND `recv_time` < {before:DateTime64(6, 'UTC')}
    AND toDate(`event_time`, 'UTC') > today() - 90
GROUP BY `tenant_id`, `entity_kind`, `entity_value`, `category`, `site_id`, `device_type`, `device_id`, `day`, `entity_ip`, `entity_port`;

INSERT INTO `entity_seen_daily`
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
    AND `recv_time` < {before:DateTime64(6, 'UTC')}
    AND toDate(`event_time`, 'UTC') > today() - 90
GROUP BY `tenant_id`, `entity_kind`, `entity_value`, `category`, `site_id`, `device_type`, `device_id`, `day`, `entity_ip`, `entity_port`;

INSERT INTO `entity_seen_daily`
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
    AND `recv_time` < {before:DateTime64(6, 'UTC')}
    AND toDate(`event_time`, 'UTC') > today() - 90
GROUP BY `tenant_id`, `entity_kind`, `entity_value`, `category`, `site_id`, `device_type`, `device_id`, `day`, `entity_ip`, `entity_port`;

INSERT INTO `entity_seen_daily`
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
    AND `recv_time` < {before:DateTime64(6, 'UTC')}
    AND toDate(`event_time`, 'UTC') > today() - 90
GROUP BY `tenant_id`, `entity_kind`, `entity_value`, `category`, `site_id`, `device_type`, `device_id`, `day`, `entity_ip`, `entity_port`;

INSERT INTO `entity_seen_daily`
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
    AND `recv_time` < {before:DateTime64(6, 'UTC')}
    AND toDate(`event_time`, 'UTC') > today() - 90
GROUP BY `tenant_id`, `entity_kind`, `entity_value`, `category`, `site_id`, `device_type`, `device_id`, `day`, `entity_ip`, `entity_port`;

