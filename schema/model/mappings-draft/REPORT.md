# 매핑 초안 검토 보고서 (작업 A7, 자동 생성)

> 손으로 고치지 않는다. 다시 만들기: `./gradlew :schema:generator:mappingDraft` · 확인: `./gradlew :schema:generator:mappingDraftCheck`
>
> 기준: `schema_version` 12 · OCSF 1.10.0 · 모듈 130개 · 칸 3909개 · 규칙 `schema/generator/src/main/resources/dev/clipsplatform/schema/suggest/suggest-rules.json`

도구는 **초안만** 만든다. 확정은 사람이 하고, 확정 매핑은 `schema/model/mappings/`에 묶음별 PR로 옮긴다(ADR-0011 §5).
처리: **승격** = 기존 공통·카테고리 필드로 담는다 · **경로만 매핑** = 장비 고유 필드로 두고 OCSF 경로만 적는다 · **unmapped** = OCSF에 같은 뜻이 없거나 뜻을 확인하지 못했다(`unmapped.<이름>`).
확신도: **높음** = 이름·별칭이 그대로 맞다 · **중간** = 규칙·정규화 이름·키워드+example 모양으로 추정했다 · **낮음** = 뜻을 확인하지 못했다(검토 우선). 칸별 근거는 `<모듈>.json`의 `fields[].evidence`에 있다.

## 1. 요약

| 처리 | 칸 | 비율 |
|---|---:|---:|
| 승격 | 1200 | 30.7% |
| 경로만 매핑 | 308 | 7.9% |
| unmapped | 2401 | 61.4% |

| 확신도 | 칸 | 비율 | 그중 승격 |
|---|---:|---:|---:|
| 높음 | 815 | 20.8% | 815 |
| 중간 | 1183 | 30.3% | 363 |
| 낮음 | 1911 | 48.9% | 22 |

| 카테고리 후보 | 모듈 | 높음 | 중간 | 낮음 |
|---|---:|---:|---:|---:|
| (없음) | 3 | 0 | 0 | 3 |
| auth_vpn | 6 | 2 | 4 | 0 |
| ddos | 28 | 2 | 24 | 2 |
| file_malware | 4 | 1 | 3 | 0 |
| metrics | 49 | 39 | 10 | 0 |
| system | 7 | 2 | 4 | 1 |
| threat | 22 | 19 | 2 | 1 |
| traffic | 11 | 6 | 2 | 3 |

## 2. 정답 대조 — 확정 매핑과 비교 (작업 A7 산출물 3)

확정 매핑(`schema/model/mappings/`)이 있는 모듈에 도구를 돌려 칸마다 비교했다. **일치** = 확정이 승격한 대상을 도구도 골랐거나, 확정이 승격하지 않은 칸을 도구도 승격하지 않았다. **재현율** = 확정 승격 중 도구가 맞힌 비율. **정밀도** = 도구 승격 중 맞은 비율. 펼치기(expand)만 쓰는 칸은 세지 않는다.

주의: 규칙 파일은 이 확정 매핑들의 이름 관례를 보고 썼다. 그래서 이 수치는 **표본 안 일치율**이고, 아직 매핑하지 않은 모듈에서는 더 낮을 것이다.

| 범위 | 모듈 | 칸 | 일치율 | 재현율 | 정밀도 | 카테고리 일치 | class_uid 일치 | activity_id 일치 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| PoC 처음 10개 (registry `poc_modules` 앞 10개) | 10 | 540 | 95.9% | 94.3% | 92.2% | 10/10 | 10/10 | 10/10 |
| 확정 매핑 전체 | 47 | 1564 | 95.5% | 91.9% | 91.2% | 44/47 | 45/47 | 44/45 |

| 모듈 | 칸 | 일치율 | 재현율 | 정밀도 | 카테고리 (도구 / 확정) | class_uid (도구 / 확정) |
|---|---:|---:|---:|---:|---|---|
| `Aips_Blacklist` | 64 | 100.0% | 100.0% | 100.0% | threat / threat | 2004 / 2004 |
| `Aips_Event` (PoC 10) | 93 | 100.0% | 100.0% | 100.0% | threat / threat | 2004 / 2004 |
| `Aips_Interface` | 27 | 96.3% | 66.7% | 100.0% | traffic / metrics | 4001 / 5999 |
| `Aips_Securityzone` | 22 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `Aips_System_Monitor` | 37 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `Aips_System_Resource` | 79 | 94.9% | 100.0% | 50.0% | metrics / metrics | 5999 / 5999 |
| `dpxStatus` (PoC 10) | 38 | 94.7% | 100.0% | 75.0% | metrics / metrics | 5999 / 5999 |
| `physicalPort` (PoC 10) | 25 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `bridgePort` (PoC 10) | 27 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `dpxIps` (PoC 10) | 54 | 100.0% | 100.0% | 100.0% | threat / threat | 2004 / 2004 |
| `Attack_Start` (PoC 10) | 14 | 100.0% | 100.0% | 100.0% | ddos / ddos | 2004 / 2004 |
| `Attack_End` (PoC 10) | 14 | 100.0% | 100.0% | 100.0% | ddos / ddos | 2004 / 2004 |
| `GeoIP_Filter_Status` | 19 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `Anti-Spoofing_Protection_DNS_Status` | 17 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `TCP_Session_Limit` | 15 | 60.0% | 33.3% | 33.3% | ddos / metrics | 2004 / 5999 |
| `Threshold-based_Protection_DDoS_Status` | 17 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `Threshold-based_Protection_DoS_Status` | 19 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `Threshold-based_Protection_Anomaly_Status` | 19 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `Threshold-based_Protection_Scan_Status` | 19 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `Signature-based_Protection_Status` | 17 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `Anti-Spoofing_Protection_DNS_NXDomain_Status` | 17 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `Anti-Spoofing_Protection_UDP_Status` | 15 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `Threshold-based_Protection_DrDoS_Status` | 19 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `NMS_Alarm` | 15 | 93.3% | 100.0% | 80.0% | metrics / metrics | 5999 / 5999 |
| `NMS_Performance_Data` | 17 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `system_admin` | 19 | 89.5% | 83.3% | 71.4% | system / system | 3002 / 3002 |
| `system_info` | 19 | 78.9% | 62.5% | 71.4% | system / system | 3004 / 3004 |
| `ipsec_vpn_state` | 11 | 100.0% | 100.0% | 100.0% | auth_vpn / auth_vpn | 3002 / 3002 |
| `ssl_vpn_authentication` | 28 | 100.0% | 100.0% | 100.0% | auth_vpn / auth_vpn | 3002 / 3002 |
| `ssl_vpn_connection` | 19 | 100.0% | 100.0% | 100.0% | auth_vpn / auth_vpn | 3002 / 3002 |
| `lw_vpn_state` | 12 | 100.0% | 100.0% | 100.0% | auth_vpn / auth_vpn | 3002 / 3002 |
| `security_ips` (PoC 10) | 50 | 100.0% | 100.0% | 100.0% | threat / threat | 2004 / 2004 |
| `security_dns` | 32 | 96.9% | 100.0% | 92.9% | threat / threat | 2004 / 2004 |
| `security_webfilter` | 34 | 100.0% | 100.0% | 100.0% | threat / threat | 2004 / 2004 |
| `security_siteguard` | 33 | 93.9% | 93.3% | 93.3% | threat / threat | 2004 / 2004 |
| `security_cnc` | 44 | 100.0% | 100.0% | 100.0% | threat / threat | 2004 / 2004 |
| `stat_monitor` | 64 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `stat_system` | 15 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `stat_interface` | 39 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `stat_policy_traffic` | 14 | 64.3% | 37.5% | 75.0% | metrics / metrics | 5999 / 5999 |
| `stat_ha_traffic` | 16 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `stat_allow_deny_traffic` | 7 | 100.0% | 100.0% | 100.0% | metrics / metrics | 5999 / 5999 |
| `traffic_allow` (PoC 10) | 117 | 91.5% | 85.7% | 83.3% | traffic / traffic | 4001 / 4001 |
| `traffic_deny` (PoC 10) | 108 | 90.7% | 85.7% | 83.3% | traffic / traffic | 4001 / 4001 |
| `traffic_blacklist` | 77 | 87.0% | 81.8% | 84.4% | traffic / traffic | 4001 / 4001 |
| `vmCallback` | 23 | 82.6% | 71.4% | 62.5% | threat / threat | 2004 / 2004 |
| `1001` | 64 | 87.5% | 54.5% | 60.0% | threat / file_malware | 2004 / 2004 |

### 어긋난 칸

| 모듈 | 칸 | 확정 | 도구 제안 | 확신도 |
|---|---|---|---|---|
| `Aips_Interface` | `interface` | interface_name | unmapped | 낮음 |
| `Aips_System_Resource` | `event_level` | 장비 칸 | severity | 높음 |
| `Aips_System_Resource` | `admin_id` | 장비 칸 | user | 중간 |
| `Aips_System_Resource` | `admin_ip` | 장비 칸 | src_ip | 중간 |
| `Aips_System_Resource` | `alert_id` | 장비 칸 | alarm_uid | 중간 |
| `dpxStatus` | `ha` | 장비 칸 | ha_state | 중간 |
| `dpxStatus` | `uptime` | 장비 칸 | uptime_s | 중간 |
| `TCP_Session_Limit` | `duration` | 장비 칸 | attack_duration_ms | 중간 |
| `TCP_Session_Limit` | `attack_id` | 장비 칸 | attack_id | 높음 |
| `TCP_Session_Limit` | `filter_status` | filter_status | unmapped | 낮음 |
| `TCP_Session_Limit` | `zone_name` | stat_zone | zone | 높음 |
| `TCP_Session_Limit` | `zone_type` | stat_ip_version | attack_ip_version | 중간 |
| `TCP_Session_Limit` | `summary_type` | summary | unmapped | 낮음 |
| `NMS_Alarm` | `severity` | 장비 칸 | severity | 높음 |
| `system_admin` | `action` | 장비 칸 | action | 높음 |
| `system_admin` | `policy_name` | entity_name | rule | 중간 |
| `system_info` | `action` | 장비 칸 | action | 높음 |
| `system_info` | `policy_name` | entity_name | rule | 중간 |
| `system_info` | `db_id` | entity_uid | unmapped | 낮음 |
| `system_info` | `db_name` | entity_type | unmapped | 낮음 |
| `security_dns` | `detect_information` | 장비 칸 | signature | 중간 |
| `security_siteguard` | `detect_information` | 장비 칸 | signature | 중간 |
| `security_siteguard` | `description` | signature | 경로만 매핑 | 중간 |
| `stat_policy_traffic` | `policy_name` | stat_policy | rule | 중간 |
| `stat_policy_traffic` | `rx_bytes` | bytes | unmapped | 낮음 |
| `stat_policy_traffic` | `rx_pkts` | pkts | unmapped | 낮음 |
| `stat_policy_traffic` | `tx_bytes` | bytes | unmapped | 낮음 |
| `stat_policy_traffic` | `tx_pkts` | pkts | unmapped | 낮음 |
| `traffic_allow` | `action` | session_state | action | 높음 |
| `traffic_allow` | `tx_pkts` | 장비 칸 | tx_pkts | 높음 |
| `traffic_allow` | `rx_pkts` | 장비 칸 | rx_pkts | 높음 |
| `traffic_allow` | `tx_bytes` | 장비 칸 | tx_bytes | 높음 |
| `traffic_allow` | `rx_bytes` | 장비 칸 | rx_bytes | 높음 |
| `traffic_allow` | `total_tx_pkts` | tx_pkts | unmapped | 낮음 |
| `traffic_allow` | `total_rx_pkts` | rx_pkts | unmapped | 낮음 |
| `traffic_allow` | `total_tx_bytes` | tx_bytes | unmapped | 낮음 |
| `traffic_allow` | `total_rx_bytes` | rx_bytes | unmapped | 낮음 |
| `traffic_allow` | `signature_name` | 장비 칸 | rule | 중간 |
| `traffic_deny` | `action` | session_state | action | 높음 |
| `traffic_deny` | `tx_pkts` | 장비 칸 | tx_pkts | 높음 |
| `traffic_deny` | `rx_pkts` | 장비 칸 | rx_pkts | 높음 |
| `traffic_deny` | `tx_bytes` | 장비 칸 | tx_bytes | 높음 |
| `traffic_deny` | `rx_bytes` | 장비 칸 | rx_bytes | 높음 |
| `traffic_deny` | `total_tx_pkts` | tx_pkts | unmapped | 낮음 |
| `traffic_deny` | `total_rx_pkts` | rx_pkts | unmapped | 낮음 |
| `traffic_deny` | `total_tx_bytes` | tx_bytes | unmapped | 낮음 |
| `traffic_deny` | `total_rx_bytes` | rx_bytes | unmapped | 낮음 |
| `traffic_deny` | `signature_name` | 장비 칸 | rule | 중간 |
| `traffic_blacklist` | `action` | session_state | action | 높음 |
| `traffic_blacklist` | `tx_pkts` | 장비 칸 | tx_pkts | 높음 |
| `traffic_blacklist` | `rx_pkts` | 장비 칸 | rx_pkts | 높음 |
| `traffic_blacklist` | `tx_bytes` | 장비 칸 | tx_bytes | 높음 |
| `traffic_blacklist` | `rx_bytes` | 장비 칸 | rx_bytes | 높음 |
| `traffic_blacklist` | `total_tx_pkts` | tx_pkts | unmapped | 낮음 |
| `traffic_blacklist` | `total_rx_pkts` | rx_pkts | unmapped | 낮음 |
| `traffic_blacklist` | `total_tx_bytes` | tx_bytes | unmapped | 낮음 |
| `traffic_blacklist` | `total_rx_bytes` | rx_bytes | unmapped | 낮음 |
| `traffic_blacklist` | `blacklist_action` | action | unmapped | 낮음 |
| `vmCallback` | `attacker` | url | unmapped | 낮음 |
| `vmCallback` | `attacker_ip` | dst_ip | src_ip | 중간 |
| `vmCallback` | `proto` | 장비 칸 | proto | 높음 |
| `vmCallback` | `sid` | 장비 칸 | signature_id | 높음 |
| `1001` | `obj_name` | target_file_name | unmapped | 낮음 |
| `1001` | `md5` | target_file_md5 | unmapped | 낮음 |
| `1001` | `file_type` | target_file_type | unmapped | 낮음 |
| `1001` | `detect_name` | malware_name | signature | 중간 |
| `1001` | `proto` | 장비 칸 | proto | 높음 |
| `1001` | `direction` | 장비 칸 | direction | 높음 |
| `1001` | `file_size` | target_file_size | unmapped | 낮음 |
| `1001` | `detect_category` | 장비 칸 | threat_category | 중간 |

## 3. 모듈별 매핑률

원천 순서. **확정** = `schema/model/mappings/`에 확정 매핑이 있다. 비율은 그 모듈의 칸 수 대비다.

| 모듈 | 장비 | 로그 이름 | 확정 | 카테고리 후보 (확신도) | class_uid · activity_id | 칸 | 승격 | 경로만 | unmapped | 높음 · 중간 · 낮음 |
|---|---|---|:-:|---|---|---:|---:|---:|---:|---|
| `9010` | SYSTEM | 이벤트 로그 |  | system (높음) | 3004 · 99 | 11 | 3 (27.3%) | 0 (0.0%) | 8 (72.7%) | 3 · 6 · 2 |
| `Aips_Awareness_Asset` | IPS | 자산 인지 로그 |  | threat (중간) | 2004 · 1 | 20 | 7 (35.0%) | 2 (10.0%) | 11 (55.0%) | 4 · 8 · 8 |
| `Aips_Blacklist` | IPS | 차단(블랙리스트) 로그 | ✓ | threat (높음) | 2004 · 1 | 64 | 32 (50.0%) | 2 (3.1%) | 30 (46.9%) | 15 · 19 · 30 |
| `Aips_Event` | IPS | 탐지 로그 | ✓ | threat (높음) | 2004 · 1 | 93 | 33 (35.5%) | 2 (2.2%) | 58 (62.4%) | 15 · 20 · 58 |
| `Aips_Framesize` | IPS | FrameSize 로그 |  | metrics (중간) | 5999 · 1 | 29 | 2 (6.9%) | 1 (3.4%) | 26 (89.7%) | 0 · 6 · 23 |
| `Aips_Interface` | IPS | Interface 로그 | ✓ | traffic (낮음) | 4001 · 6 | 37 | 6 (16.2%) | 1 (2.7%) | 30 (81.1%) | 5 · 5 · 27 |
| `Aips_Qos` | IPS | Qos 로그 |  | traffic (낮음) | 4001 · 6 | 24 | 4 (16.7%) | 1 (4.2%) | 19 (79.2%) | 3 · 5 · 16 |
| `rt_interface` | IPS | 전체 트래픽 로그 |  | metrics (중간) | 5999 · 1 | 98 | 2 (2.0%) | 0 (0.0%) | 96 (98.0%) | 0 · 5 · 93 |
| `Aips_Securityzone` | IPS | Szone(SecurityZone) 로그 | ✓ | metrics (중간) | 5999 · 1 | 30 | 4 (13.3%) | 1 (3.3%) | 25 (83.3%) | 1 · 7 · 22 |
| `Aips_Service` | IPS | Service 로그 |  | metrics (중간) | 5999 · 1 | 30 | 3 (10.0%) | 1 (3.3%) | 26 (86.7%) | 1 · 6 · 23 |
| `Aips_Signature_Load` | IPS | 과부하 규칙 로그 |  | threat (높음) | 2004 · 1 | 60 | 22 (36.7%) | 2 (3.3%) | 36 (60.0%) | 15 · 11 · 34 |
| `Aips_System_Event` | IPS | 시스템 로그 (이벤트) |  | system (낮음) | 3004 · 99 | 30 | 4 (13.3%) | 1 (3.3%) | 25 (83.3%) | 1 · 7 · 22 |
| `Aips_System_Monitor` | IPS | 모니터링 상태 로그 | ✓ | metrics (높음) | 5999 · 1 | 37 | 7 (18.9%) | 1 (2.7%) | 29 (78.4%) | 0 · 10 · 27 |
| `Aips_System_Resource` | IPS | 시스템 로그 (리소스) | ✓ | metrics (높음) | 5999 · 1 | 79 | 8 (10.1%) | 1 (1.3%) | 70 (88.6%) | 3 · 9 · 67 |
| `dpxEvent` | DDOS | 운영 로그 |  | system (중간) | 3004 · 99 | 25 | 11 (44.0%) | 1 (4.0%) | 13 (52.0%) | 10 · 8 · 7 |
| `dpxStatus` | DDOS | 시스템 상태 로그 | ✓ | metrics (높음) | 5999 · 1 | 38 | 8 (21.1%) | 1 (2.6%) | 29 (76.3%) | 2 · 13 · 23 |
| `physicalPort` | DDOS | 인터페이스(이더넷 포트) 통계 로그 | ✓ | metrics (높음) | 5999 · 1 | 29 | 8 (27.6%) | 1 (3.4%) | 20 (69.0%) | 2 · 11 · 16 |
| `bridgePort` | DDOS | 인터페이스(브리지) 통계 로그 | ✓ | metrics (높음) | 5999 · 1 | 87 | 7 (8.0%) | 1 (1.1%) | 79 (90.8%) | 2 · 11 · 74 |
| `dpxIps` | DDOS | IPS 로그 | ✓ | threat (높음) | 2004 · 1 | 54 | 21 (38.9%) | 3 (5.6%) | 30 (55.6%) | 16 · 14 · 24 |
| `Untrusted_Traffic_Block` | DDOS | Untrusted Traffic Block Filter 차단 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `Network_Protection_Block` | DDOS | Network Protection by Segment 차단 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `Anti-Spoofing_Protection_TCP_Block` | DDOS | Anti-Spoofing Protection (TCP) 차단 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `Anti-Spoofing_Protection_TCP_Auth` | DDOS | Anti-Spoofing Protection (TCP) 인증 로그 |  | ddos (중간) | 2004 · 1 | 25 | 13 (52.0%) | 1 (4.0%) | 11 (44.0%) | 10 · 10 · 5 |
| `HTTP_Access_Authentication_Block` | DDOS | HTTP Access Authentication 차단 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `HTTP_Access_Authentication_Auth` | DDOS | HTTP Access Authentication 인증 IP 로그 |  | ddos (중간) | 2004 · 1 | 25 | 13 (52.0%) | 1 (4.0%) | 11 (44.0%) | 10 · 10 · 5 |
| `Stateful_Packet_Inspection_Block` | DDOS | Stateful Packet Inspection 차단 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `System_Quarantine_Block` | DDOS | System Quarantine 차단 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `Rate_Limit_by_QoS_Block` | DDOS | Rate Limit by QoS 차단 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `Unauthorized_IP_Block` | DDOS | Unauthorized IP Block 차단 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `Threshold-based_Protection_DDOS_Block` | DDOS | Threshold-based Protection 차단 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `Segment_Protection_Status` | DDOS | Segment Protection 상태 로그 |  | metrics (높음) | 5999 · 1 | 16 | 5 (31.3%) | 2 (12.5%) | 9 (56.3%) | 2 · 11 · 3 |
| `Attack_Start` | DDOS | 공격 시작 로그 | ✓ | ddos (높음) | 2004 · 1 | 14 | 6 (42.9%) | 1 (7.1%) | 7 (50.0%) | 4 · 9 · 1 |
| `Attack_End` | DDOS | 공격 종료 로그 | ✓ | ddos (높음) | 2004 · 3 | 14 | 6 (42.9%) | 1 (7.1%) | 7 (50.0%) | 4 · 9 · 1 |
| `Filtering_Exceptions_Accept` | DDOS | Filtering Exceptions Filter 허용 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `Global_Untrusted_Traffic_Block` | DDOS | Global Untrusted Traffic Block 차단 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `Global_Filtering_Exceptions_Accept` | DDOS | Global Filtering Exceptions Filter 허용 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `Anti-Spoofing_Protection_DNS_Block` | DDOS | Anti-Spoofing Protection (DNS) 차단 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `Anti-Spoofing_Protection_DNS_Auth` | DDOS | Anti-Spoofing Protection (DNS) 인증 로그 |  | ddos (중간) | 2004 · 1 | 25 | 13 (52.0%) | 1 (4.0%) | 11 (44.0%) | 10 · 10 · 5 |
| `Global System Quarantine_Block` | DDOS | Global System Quarantine 차단 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `Global_GeoIP_Filter_Block` | DDOS | Global GeoIP Filter 차단 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `Global_Protocol_Anomaly_Block` | DDOS | Global Protocol Anomaly 차단 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `GeoIP_Filter_Block` | DDOS | GeoIP Filter 차단 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `GeoIP_Filter_Status` | DDOS | 국가기반 차단 통계 로그 | ✓ | metrics (높음) | 5999 · 1 | 39 | 6 (15.4%) | 2 (5.1%) | 31 (79.5%) | 3 · 11 · 25 |
| `Untrusted_Traffic_Status` | DDOS | 접근 차단 필터 상태 로그 |  | metrics (높음) | 5999 · 1 | 27 | 6 (22.2%) | 2 (7.4%) | 19 (70.4%) | 3 · 11 · 13 |
| `System_Quarantine_Status` | DDOS | 시스템 격리 상태 로그 |  | metrics (높음) | 5999 · 1 | 27 | 6 (22.2%) | 2 (7.4%) | 19 (70.4%) | 3 · 11 · 13 |
| `Global_Protocol_Anomaly_Status` | DDOS | 프로토콜 이상 상태 로그 |  | metrics (높음) | 5999 · 1 | 39 | 6 (15.4%) | 2 (5.1%) | 31 (79.5%) | 3 · 11 · 25 |
| `Anti-Spoofing_Protection_TCP_Status` | DDOS | Anti-Spoofing(TCP) 상태 로그 |  | metrics (높음) | 5999 · 1 | 17 | 6 (35.3%) | 2 (11.8%) | 9 (52.9%) | 3 · 11 · 3 |
| `Anti-Spoofing_Protection_DNS_Status` | DDOS | Anti-Spoofing(DNS) 상태 로그 | ✓ | metrics (높음) | 5999 · 1 | 21 | 6 (28.6%) | 2 (9.5%) | 13 (61.9%) | 3 · 11 · 7 |
| `HTTP_Access_Authentication_Status` | DDOS | HTTP 접속 인증 필터 상태 로그 |  | metrics (중간) | 5999 · 1 | 17 | 6 (35.3%) | 2 (11.8%) | 9 (52.9%) | 3 · 11 · 3 |
| `Network_Protection_Status` | DDOS | Segment Protection 상태 로그 |  | metrics (높음) | 5999 · 1 | 39 | 6 (15.4%) | 2 (5.1%) | 31 (79.5%) | 3 · 11 · 25 |
| `Unauthorized_IP_Status` | DDOS | 비인증 IP 차단 상태 로그 |  | metrics (높음) | 5999 · 1 | 39 | 6 (15.4%) | 2 (5.1%) | 31 (79.5%) | 3 · 11 · 25 |
| `Stateful_Packet_Inspection_Status` | DDOS | Stateful 검사 필터 상태 로그 |  | metrics (높음) | 5999 · 1 | 17 | 6 (35.3%) | 2 (11.8%) | 9 (52.9%) | 3 · 11 · 3 |
| `Stateful_Packet_Inspection` | DDOS | Stateful Inspection 로그 |  | ddos (낮음) | 2004 · 1 | 19 | 6 (31.6%) | 1 (5.3%) | 12 (63.2%) | 4 · 9 · 6 |
| `TCP_Session_Limit` | DDOS | TCP Connection Limit 로그 | ✓ | ddos (낮음) | 2004 · 1 | 19 | 6 (31.6%) | 1 (5.3%) | 12 (63.2%) | 4 · 9 · 6 |
| `Threshold-based_Protection_DDoS_Status` | DDOS | 행위규칙(DDoS) 상태 로그 | ✓ | metrics (높음) | 5999 · 1 | 27 | 6 (22.2%) | 2 (7.4%) | 19 (70.4%) | 3 · 11 · 13 |
| `Threshold-based_Protection_DoS_Status` | DDOS | 행위규칙(DoS) 상태 로그 | ✓ | metrics (높음) | 5999 · 1 | 39 | 6 (15.4%) | 2 (5.1%) | 31 (79.5%) | 3 · 11 · 25 |
| `Threshold-based_Protection_Anomaly_Status` | DDOS | 행위규칙(Anomaly) 상태 로그 | ✓ | metrics (높음) | 5999 · 1 | 39 | 6 (15.4%) | 2 (5.1%) | 31 (79.5%) | 3 · 11 · 25 |
| `Threshold-based_Protection_Scan_Status` | DDOS | 행위규칙(Scan) 상태 로그 | ✓ | metrics (높음) | 5999 · 1 | 39 | 6 (15.4%) | 2 (5.1%) | 31 (79.5%) | 3 · 11 · 25 |
| `Signature-based_Protection_Status` | DDOS | 시그니처 규칙 탐지 상태 로그 | ✓ | metrics (중간) | 5999 · 1 | 27 | 6 (22.2%) | 2 (7.4%) | 19 (70.4%) | 3 · 11 · 13 |
| `Rate_Limit_by_QoS_Status` | DDOS | 사용량 제한 상태 로그 |  | metrics (높음) | 5999 · 1 | 39 | 6 (15.4%) | 2 (5.1%) | 31 (79.5%) | 3 · 11 · 25 |
| `Anti-Spoofing_Protection_DNS_NXDomain_Status` | DDOS | Anti-Spoofing (DNS NXDomain) 통계 로그 | ✓ | metrics (높음) | 5999 · 1 | 21 | 6 (28.6%) | 2 (9.5%) | 13 (61.9%) | 3 · 11 · 7 |
| `Anti-Spoofing_Protection_DNS_NXDomain_Block` | DDOS | Anti-Spoofing Protection (DNS NXDomain) 차단 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `Anti-Spoofing_Protection_DNS_NXDomain_Accept` | DDOS | Anti-Spoofing Protection (DNS NXDomain) 허용 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `Anti-Spoofing_Protection_UDP_Status` | DDOS | Anti-Spoofing(UDP) 상태 로그 | ✓ | metrics (높음) | 5999 · 1 | 17 | 6 (35.3%) | 2 (11.8%) | 9 (52.9%) | 3 · 11 · 3 |
| `Anti-Spoofing_Protection_UDP_Block` | DDOS | Anti-Spoofing Protection (UDP) 차단 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `Anti-Spoofing_Protection_UDP_Accept` | DDOS | Anti-Spoofing Protection (UDP) 허용 로그 |  | ddos (중간) | 2004 · 1 | 24 | 13 (54.2%) | 1 (4.2%) | 10 (41.7%) | 10 · 10 · 4 |
| `Threshold-based_Protection_DrDoS_Status` | DDOS | 행위규칙(DrDoS) 상태 로그 | ✓ | metrics (높음) | 5999 · 1 | 39 | 6 (15.4%) | 2 (5.1%) | 31 (79.5%) | 3 · 11 · 25 |
| `NMS_Alarm` | DDOS | NMS Alarm 로그 | ✓ | metrics (중간) | 5999 · 1 | 15 | 5 (33.3%) | 0 (0.0%) | 10 (66.7%) | 3 · 7 · 5 |
| `NMS_Performance_Data` | DDOS | NMS Performance 로그 | ✓ | metrics (높음) | 5999 · 1 | 17 | 8 (47.1%) | 0 (0.0%) | 9 (52.9%) | 2 · 12 · 3 |
| `system_admin` | NGFW | 관리자 로그 (Admin) | ✓ | system (중간) | 3002 · 99 | 19 | 7 (36.8%) | 2 (10.5%) | 10 (52.6%) | 2 · 8 · 9 |
| `system_info` | NGFW | 이벤트 로그 (Event) | ✓ | system (중간) | 3004 · 99 | 19 | 7 (36.8%) | 2 (10.5%) | 10 (52.6%) | 2 · 8 · 9 |
| `ipsec_vpn_state` | NGFW | IPSec VPN 상태 로그 (IPSec\_VPN\_State) | ✓ | auth_vpn (중간) | 3002 · 99 | 11 | 3 (27.3%) | 1 (9.1%) | 7 (63.6%) | 1 · 4 · 6 |
| `ssl_vpn_authentication` | NGFW | 사용자 인증 로그 (SSL\_VPN\_Authentication) | ✓ | auth_vpn (높음) | 3002 · 99 | 28 | 7 (25.0%) | 3 (10.7%) | 18 (64.3%) | 3 · 8 · 17 |
| `ssl_vpn_connection` | NGFW | 사용자 접속 로그 (SSL\_VPN\_Connection) | ✓ | auth_vpn (높음) | 3002 · 99 | 19 | 7 (36.8%) | 3 (15.8%) | 9 (47.4%) | 4 · 7 · 8 |
| `lw_vpn_state` | NGFW | LW VPN 상태 로그 (LW\_VPN\_STATE) | ✓ | auth_vpn (중간) | 3002 · 99 | 12 | 3 (25.0%) | 1 (8.3%) | 8 (66.7%) | 1 · 4 · 7 |
| `ssl_vpn_event` | NGFW | 사용자 이벤트 로그 (ssl\_vpn\_event) |  | auth_vpn (중간) | 3002 · 99 | 14 | 5 (35.7%) | 3 (21.4%) | 6 (42.9%) | 2 · 6 · 6 |
| `security_ips` | NGFW | IPS 로그 (IPS) | ✓ | threat (높음) | 2004 · 1 | 50 | 18 (36.0%) | 8 (16.0%) | 24 (48.0%) | 15 · 13 · 22 |
| `security_app_ctl` | NGFW | 애플리케이션 제어 로그 (APP\_Control) |  | threat (높음) | 2004 · 1 | 44 | 16 (36.4%) | 8 (18.2%) | 20 (45.5%) | 14 · 12 · 18 |
| `security_proxy_filter` | NGFW | 프록시 필터 로그 (Proxy\_Filter) |  | threat (높음) | 2004 · 1 | 30 | 13 (43.3%) | 8 (26.7%) | 9 (30.0%) | 11 · 12 · 7 |
| `security_dns` | NGFW | DNS 필터 로그 (DNS\_Filter) | ✓ | threat (높음) | 2004 · 1 | 32 | 14 (43.8%) | 8 (25.0%) | 10 (31.3%) | 11 · 12 · 9 |
| `security_virus` | NGFW | 안티 바이러스 로그 (Anti\_Virus) |  | file_malware (중간) | 2004 · 1 | 41 | 17 (41.5%) | 7 (17.1%) | 17 (41.5%) | 11 · 15 · 15 |
| `security_spam` | NGFW | 안티 스팸 로그 (Anti\_Spam) |  | threat (높음) | 2004 · 1 | 37 | 14 (37.8%) | 8 (21.6%) | 15 (40.5%) | 11 · 13 · 13 |
| `security_webfilter` | NGFW | 웹 필터 로그 (Website\_Filter) | ✓ | threat (높음) | 2004 · 1 | 34 | 15 (44.1%) | 8 (23.5%) | 11 (32.4%) | 12 · 13 · 9 |
| `security_siteguard` | NGFW | 유해 사이트 차단 로그 (Anti\_MalSite\_Filter) | ✓ | threat (높음) | 2004 · 1 | 33 | 15 (45.5%) | 8 (24.2%) | 10 (30.3%) | 12 · 13 · 8 |
| `security_cnc` | NGFW | C&C 연결 차단 로그 (C&C\_Filter) | ✓ | threat (높음) | 2004 · 1 | 44 | 15 (34.1%) | 8 (18.2%) | 21 (47.7%) | 11 · 14 · 19 |
| `security_df_sl` | NGFW | 위협파일 분석 요청 로그 (MDS) |  | file_malware (중간) | 1001 · 99 | 33 | 14 (42.4%) | 8 (24.2%) | 11 (33.3%) | 11 · 13 · 9 |
| `security_dlp` | NGFW | DLP 로그 (Data\_Leak\_Prevention) |  | threat (높음) | 2004 · 1 | 43 | 16 (37.2%) | 8 (18.6%) | 19 (44.2%) | 13 · 13 · 17 |
| `security_ddos` | NGFW | DDoS 로그 (Anti\_DDoS) |  | threat (높음) | 2004 · 1 | 43 | 18 (41.9%) | 7 (16.3%) | 18 (41.9%) | 15 · 12 · 16 |
| `security_inspect` | NGFW | SITE inspect 로그 (SITE Inspect Integration Log) |  | threat (높음) | 2004 · 1 | 37 | 11 (29.7%) | 8 (21.6%) | 18 (48.6%) | 10 · 11 · 16 |
| `security_yara` | NGFW | YARA 탐지 로그(yara) |  | threat (중간) | 2004 · 1 | 41 | 16 (39.0%) | 7 (17.1%) | 18 (43.9%) | 14 · 11 · 16 |
| `stat_monitor` | NGFW | 모니터링 상태 로그 (MONITORING STATE) | ✓ | metrics (높음) | 5999 · 1 | 64 | 7 (10.9%) | 1 (1.6%) | 56 (87.5%) | 1 · 9 · 54 |
| `stat_system` | NGFW | 시스템 사용량 로그 (System\_Usage) | ✓ | metrics (높음) | 5999 · 1 | 15 | 5 (33.3%) | 1 (6.7%) | 9 (60.0%) | 4 · 4 · 7 |
| `stat_process` | NGFW | 프로세스 사용량 로그 (Process\_Usage) |  | metrics (높음) | 5999 · 1 | 10 | 3 (30.0%) | 1 (10.0%) | 6 (60.0%) | 3 · 3 · 4 |
| `stat_interface` | NGFW | 인터페이스 사용량 로그 (Interface\_Traffic) | ✓ | metrics (높음) | 5999 · 1 | 55 | 3 (5.5%) | 1 (1.8%) | 51 (92.7%) | 1 · 5 · 49 |
| `stat_policy_traffic` | NGFW | 정책별 트래픽 사용량 로그 (Policy\_Traffic) | ✓ | metrics (높음) | 5999 · 1 | 14 | 4 (28.6%) | 1 (7.1%) | 9 (64.3%) | 1 · 6 · 7 |
| `stat_ha_traffic` | NGFW | HA 트래픽 현황 (HA\_Traffic) | ✓ | metrics (중간) | 5999 · 1 | 24 | 1 (4.2%) | 1 (4.2%) | 22 (91.7%) | 1 · 3 · 20 |
| `stat_allow_deny_traffic` | NGFW | 허용/차단별 트래픽 (Allow\_Deny\_Traffic) | ✓ | metrics (높음) | 5999 · 1 | 11 | 2 (18.2%) | 1 (9.1%) | 8 (72.7%) | 1 · 4 · 6 |
| `stat_vlan_id_traffic` | NGFW | VLAN ID 별 트래픽 (Vlan\_Traffic) |  | metrics (중간) | 5999 · 1 | 11 | 1 (9.1%) | 1 (9.1%) | 9 (81.8%) | 1 · 3 · 7 |
| `stat_ipsec_traffic` | NGFW | IPSec VPN 터널별 트래픽 (IPSec\_VPN\_Traffic) |  | traffic (중간) | 4001 · 6 | 24 | 5 (20.8%) | 1 (4.2%) | 18 (75.0%) | 5 · 3 · 16 |
| `stat_ipsec_tunnel` | NGFW | IPSec VPN 터널 수 로그 (IPSec\_VPN\_Tunnel) |  | metrics (높음) | 5999 · 1 | 8 | 1 (12.5%) | 1 (12.5%) | 6 (75.0%) | 1 · 3 · 4 |
| `stat_ssl_tunnel` | NGFW | SSL VPN 터널 수 (미전송 로그) |  | metrics (높음) | 5999 · 1 | 8 | 1 (12.5%) | 1 (12.5%) | 6 (75.0%) | 0 · 4 · 4 |
| `stat_sdwan_traffic` | NGFW | SD-WAN 트래픽 (SDWAN) |  | metrics (중간) | 5999 · 1 | 11 | 1 (9.1%) | 1 (9.1%) | 9 (81.8%) | 1 · 3 · 7 |
| `stat_hitcount` | NGFW | Hit Count (미전송 로그) |  | metrics (높음) | 5999 · 1 | 13 | 3 (23.1%) | 1 (7.7%) | 9 (69.2%) | 2 · 4 · 7 |
| `stat_lw_traffic` | NGFW | LW VPN 트래픽 (LW\_VPN\_Traffic) |  | traffic (낮음) | 4001 · 6 | 12 | 4 (33.3%) | 1 (8.3%) | 7 (58.3%) | 4 · 3 · 5 |
| `stat_lw_tunnel` | NGFW | LW VPN 터널 수 (LW\_VPN\_Tunnel) |  | metrics (높음) | 5999 · 1 | 8 | 1 (12.5%) | 1 (12.5%) | 6 (75.0%) | 1 · 3 · 4 |
| `traffic_allow` | NGFW | 허용 로그(Traffic\_Allow) | ✓ | traffic (높음) | 4001 · 6 | 117 | 36 (30.8%) | 10 (8.5%) | 71 (60.7%) | 29 · 19 · 69 |
| `traffic_deny` | NGFW | 차단 로그(Traffic\_Deny) | ✓ | traffic (높음) | 4001 · 6 | 108 | 36 (33.3%) | 10 (9.3%) | 62 (57.4%) | 29 · 19 · 60 |
| `traffic_blacklist` | NGFW | 블랙리스트 차단 로그(Blocklist) | ✓ | traffic (높음) | 4001 · 6 | 77 | 32 (41.6%) | 8 (10.4%) | 37 (48.1%) | 27 · 15 · 35 |
| `traffic_geoip` | NGFW | 지역 기반 차단 로그(Regional\_Block) |  | traffic (높음) | 4001 · 6 | 64 | 31 (48.4%) | 9 (14.1%) | 24 (37.5%) | 28 · 14 · 22 |
| `traffic_ipmac` | NGFW | IP/MAC 제어 로그(IP/MAC\_Control) |  | traffic (높음) | 4001 · 6 | 41 | 21 (51.2%) | 8 (19.5%) | 12 (29.3%) | 18 · 13 · 10 |
| `traffic_proto_anomaly` | NGFW | 프로토콜이상 로그(Protocol\_Anomaly) |  | traffic (높음) | 4001 · 6 | 48 | 24 (50.0%) | 8 (16.7%) | 16 (33.3%) | 21 · 13 · 14 |
| `traffic_ztna` | NGFW | ZTNA SWG 로그(ZTNA\_SWG) |  | traffic (중간) | 4001 · 6 | 34 | 13 (38.2%) | 7 (20.6%) | 14 (41.2%) | 12 · 10 · 12 |
| `traffic_ztna_event` | NGFW | ZTNA 로그(ZTNA\_EVENT) |  | auth_vpn (중간) | 3002 · 99 | 14 | 3 (21.4%) | 1 (7.1%) | 10 (71.4%) | 1 · 4 · 9 |
| `mdsEvent` | ATP | 시스템 로그 |  | system (높음) | 3004 · 99 | 9 | 1 (11.1%) | 0 (0.0%) | 8 (88.9%) | 0 · 6 · 3 |
| `sys_status` | ATP | 시스템 상태 로그 |  | metrics (높음) | 5999 · 1 | 21 | 3 (14.3%) | 0 (0.0%) | 18 (85.7%) | 0 · 8 · 13 |
| `vmCallback` | ATP | VM\_Callback 로그 | ✓ | threat (높음) | 2004 · 1 | 23 | 8 (34.8%) | 0 (0.0%) | 15 (65.2%) | 4 · 9 · 10 |
| `agentQuarantine` | ATP | 격리 로그 |  | file_malware (중간) | 1001 · 99 | 15 | 1 (6.7%) | 0 (0.0%) | 14 (93.3%) | 0 · 6 · 9 |
| `agentStatus` | ATP | 상태 로그 |  | metrics (높음) | 5999 · 1 | 12 | 0 (0.0%) | 1 (8.3%) | 11 (91.7%) | 0 · 6 · 6 |
| `agentResult` | ATP | 결과 로그 |  | - (낮음) | - · - | 13 | 1 (7.7%) | 0 (0.0%) | 12 (92.3%) | 0 · 6 · 7 |
| `redirect` | ATP | 요청 로그 |  | - (낮음) | - · - | 10 | 1 (10.0%) | 0 (0.0%) | 9 (90.0%) | 0 · 6 · 4 |
| `response` | ATP | 응답 로그 |  | system (중간) | 3004 · 99 | 22 | 2 (9.1%) | 0 (0.0%) | 20 (90.9%) | 0 · 7 · 15 |
| `1001` | ATP | 탐지 로그 | ✓ | threat (높음) | 2004 · 1 | 64 | 10 (15.6%) | 1 (1.6%) | 53 (82.8%) | 6 · 8 · 50 |
| `856097482` | SYSTEM | 시스템 상태 로그 |  | metrics (높음) | 5999 · 1 | 9 | 3 (33.3%) | 1 (11.1%) | 5 (55.6%) | 0 · 4 · 5 |
| `856097488` | SYSTEM | 탐지 전송 로그 |  | threat (높음) | 2004 · 1 | 12 | 2 (16.7%) | 0 (0.0%) | 10 (83.3%) | 1 · 1 · 10 |
| `detection` | SYSTEM | TMS 탐지 로그 |  | threat (높음) | 2004 · 1 | 15 | 3 (20.0%) | 6 (40.0%) | 6 (40.0%) | 2 · 8 · 5 |
| `tmdetect` | SYSTEM | TMS 통계 탐지 로그 |  | threat (낮음) | 2004 · 1 | 15 | 3 (20.0%) | 2 (13.3%) | 10 (66.7%) | 2 · 4 · 9 |
| `eppAgentStatus` | EPP | Agent 상태 로그 |  | metrics (높음) | 5999 · 1 | 22 | 3 (13.6%) | 2 (9.1%) | 17 (77.3%) | 1 · 6 · 15 |
| `eppStatisticsInfo` | EPP | 엔진 통계 정보 |  | metrics (높음) | 5999 · 1 | 13 | 3 (23.1%) | 1 (7.7%) | 9 (69.2%) | 1 · 4 · 8 |
| `eppServerInfo` | EPP | 서버 엔진 정보 |  | - (낮음) | - · - | 12 | 3 (25.0%) | 1 (8.3%) | 8 (66.7%) | 1 · 3 · 8 |
| `eppV3Malware` | EPP | 악성코드 정보 |  | file_malware (높음) | 2004 · 1 | 30 | 4 (13.3%) | 2 (6.7%) | 24 (80.0%) | 1 · 6 · 23 |

## 4. 승격 후보 — 둘 이상의 모듈에 나오는 장비 칸 (ADR-0011 §5 ②)

승격하지 않은 칸을 정규화 이름으로 묶었다(파서 헤더 칸은 뺐다). 같은 뜻·같은 타입의 OCSF 속성이 있고(①) 여러 모듈에 나오면(②) 새 공통·카테고리 필드로 올릴 후보다. 이름이 같아도 뜻이 다를 수 있다 — 원천 설명으로 확인한다. 타입이 둘 이상이면 같은 뜻인지 먼저 본다. 후보 283개.

| 정규화 이름 | 모듈 수 | 원래 이름 | 타입 | 제안 경로 | 모듈 |
|---|---:|---|---|---|---|
| `hostname` | 57 | `hostname` | string | `device.hostname` | `dpxEvent`, `dpxStatus`, `physicalPort`, `bridgePort`, `dpxIps`, `Untrusted_Traffic_Block` 외 51개 |
| `host_name` | 56 | `host_name` | string | `device.hostname` | `Aips_Awareness_Asset`, `Aips_Blacklist`, `Aips_Event`, `Aips_Framesize`, `Aips_Interface`, `Aips_Qos` 외 50개 |
| `vs_name` | 44 | `vs_name` | string | `unmapped.vs_name` | `system_admin`, `system_info`, `ipsec_vpn_state`, `ssl_vpn_authentication`, `ssl_vpn_connection`, `lw_vpn_state` 외 38개 |
| `vs_uid` | 44 | `vs_uid` | int64 | `unmapped.vs_uid` | `system_admin`, `system_info`, `ipsec_vpn_state`, `ssl_vpn_authentication`, `ssl_vpn_connection`, `lw_vpn_state` 외 38개 |
| `duration` | 35 | `duration` | string, int64 | `duration` | `dpxIps`, `Segment_Protection_Status`, `GeoIP_Filter_Status`, `Untrusted_Traffic_Status`, `System_Quarantine_Status`, `Global_Protocol_Anomaly_Status` 외 29개 |
| `summary_type` | 30 | `summary_type` | string | `unmapped.summary_type` | `dpxEvent`, `dpxIps`, `Untrusted_Traffic_Block`, `Network_Protection_Block`, `Anti-Spoofing_Protection_TCP_Block`, `Anti-Spoofing_Protection_TCP_Auth` 외 24개 |
| `direction` | 28 | `direction` | string, int64 | `unmapped.direction` | `Untrusted_Traffic_Block`, `Network_Protection_Block`, `Anti-Spoofing_Protection_TCP_Block`, `Anti-Spoofing_Protection_TCP_Auth`, `HTTP_Access_Authentication_Block`, `HTTP_Access_Authentication_Auth` 외 22개 |
| `reason` | 22 | `reason` | string, int64 | `status_detail` | `dpxIps`, `security_ips`, `security_app_ctl`, `security_proxy_filter`, `security_dns`, `security_virus` 외 16개 |
| `description` | 21 | `description` | string | `message` | `security_ips`, `security_app_ctl`, `security_proxy_filter`, `security_dns`, `security_virus`, `security_spam` 외 15개 |
| `end_time` | 21 | `end_time` | int64 | `end_time` | `security_ips`, `security_app_ctl`, `security_proxy_filter`, `security_dns`, `security_virus`, `security_spam` 외 15개 |
| `eventid` | 21 | `eventid` | string | `unmapped.eventid` | `Aips_Awareness_Asset`, `Aips_Blacklist`, `Aips_Event`, `Aips_Framesize`, `Aips_Interface`, `Aips_Qos` 외 15개 |
| `start_time` | 21 | `start_time` | int64 | `start_time` | `security_ips`, `security_app_ctl`, `security_proxy_filter`, `security_dns`, `security_virus`, `security_spam` 외 15개 |
| `csc_institution_code` | 20 | `csc_institution_code` | string | `unmapped.csc_institution_code` | `system_admin`, `system_info`, `security_ips`, `security_app_ctl`, `security_proxy_filter`, `security_dns` 외 14개 |
| `sub_reason` | 20 | `sub_reason` | int64 | `status_detail` | `security_ips`, `security_app_ctl`, `security_proxy_filter`, `security_dns`, `security_spam`, `security_webfilter` 외 14개 |
| `attack_id` | 19 | `attack_id` | string | `unmapped.attack_id` | `GeoIP_Filter_Status`, `Untrusted_Traffic_Status`, `System_Quarantine_Status`, `Global_Protocol_Anomaly_Status`, `Anti-Spoofing_Protection_TCP_Status`, `Anti-Spoofing_Protection_DNS_Status` 외 13개 |
| `drop_tcp_pkts` | 18 | `drop_tcp_pkts` | int64, string | `unmapped.drop_tcp_pkts` | `GeoIP_Filter_Status`, `Untrusted_Traffic_Status`, `System_Quarantine_Status`, `Global_Protocol_Anomaly_Status`, `Anti-Spoofing_Protection_DNS_Status`, `Network_Protection_Status` 외 12개 |
| `policy_id` | 18 | `policy_id` | int64 | `firewall_rule.uid` | `system_admin`, `system_info`, `security_ips`, `security_app_ctl`, `security_proxy_filter`, `security_dns` 외 12개 |
| `drop_bytes` | 17 | `drop_bytes` | int64 | `unmapped.drop_bytes` | `Untrusted_Traffic_Block`, `Network_Protection_Block`, `Anti-Spoofing_Protection_TCP_Block`, `HTTP_Access_Authentication_Block`, `Stateful_Packet_Inspection_Block`, `System_Quarantine_Block` 외 11개 |
| `drop_pkts` | 17 | `drop_packets` | int64 | `unmapped.drop_packets` | `Untrusted_Traffic_Block`, `Network_Protection_Block`, `Anti-Spoofing_Protection_TCP_Block`, `HTTP_Access_Authentication_Block`, `Stateful_Packet_Inspection_Block`, `System_Quarantine_Block` 외 11개 |
| `drop_udp_pkts` | 16 | `drop_udp_pkts` | int64, string | `unmapped.drop_udp_pkts` | `GeoIP_Filter_Status`, `Untrusted_Traffic_Status`, `System_Quarantine_Status`, `Global_Protocol_Anomaly_Status`, `Anti-Spoofing_Protection_DNS_Status`, `Network_Protection_Status` 외 10개 |
| `association_session_id` | 15 | `association_session_id` | int64 | `unmapped.association_session_id` | `security_proxy_filter`, `security_dns`, `security_virus`, `security_spam`, `security_webfilter`, `security_siteguard` 외 9개 |
| `drop_tcp_bytes` | 15 | `drop_tcp_bytes` | int64 | `unmapped.drop_tcp_bytes` | `GeoIP_Filter_Status`, `Untrusted_Traffic_Status`, `System_Quarantine_Status`, `Global_Protocol_Anomaly_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status` 외 9개 |
| `drop_total_pkts` | 15 | `drop_total_pkts` | int64, string | `unmapped.drop_total_pkts` | `GeoIP_Filter_Status`, `Untrusted_Traffic_Status`, `System_Quarantine_Status`, `Global_Protocol_Anomaly_Status`, `Anti-Spoofing_Protection_DNS_Status`, `Network_Protection_Status` 외 9개 |
| `ip_version` | 15 | `ip_address_version` | int64 | `unmapped.ip_address_version` | `security_proxy_filter`, `security_dns`, `security_virus`, `security_spam`, `security_webfilter`, `security_siteguard` 외 9개 |
| `service` | 15 | `service` | string | `unmapped.service` | `Aips_Service`, `security_ips`, `security_app_ctl`, `security_proxy_filter`, `security_dns`, `security_virus` 외 9개 |
| `allow_tcp_pkts` | 14 | `allow_tcp_pkts` | int64, string | `unmapped.allow_tcp_pkts` | `GeoIP_Filter_Status`, `Global_Protocol_Anomaly_Status`, `Anti-Spoofing_Protection_DNS_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status`, `Stateful_Packet_Inspection_Status` 외 8개 |
| `delimiter` | 13 | `delimiter` | string | `unmapped.delimiter` | `Aips_Awareness_Asset`, `Aips_Blacklist`, `Aips_Event`, `Aips_Framesize`, `Aips_Interface`, `Aips_Qos` 외 7개 |
| `drop_etc_bytes` | 13 | `drop_etc_bytes` | int64 | `unmapped.drop_etc_bytes` | `GeoIP_Filter_Status`, `Untrusted_Traffic_Status`, `System_Quarantine_Status`, `Global_Protocol_Anomaly_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status` 외 7개 |
| `drop_etc_pkts` | 13 | `drop_etc_pkts` | int64 | `unmapped.drop_etc_pkts` | `GeoIP_Filter_Status`, `Untrusted_Traffic_Status`, `System_Quarantine_Status`, `Global_Protocol_Anomaly_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status` 외 7개 |
| `drop_icmp_bytes` | 13 | `drop_icmp_bytes` | int64 | `unmapped.drop_icmp_bytes` | `GeoIP_Filter_Status`, `Untrusted_Traffic_Status`, `System_Quarantine_Status`, `Global_Protocol_Anomaly_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status` 외 7개 |
| `drop_icmp_pkts` | 13 | `drop_icmp_pkts` | int64 | `unmapped.drop_icmp_pkts` | `GeoIP_Filter_Status`, `Untrusted_Traffic_Status`, `System_Quarantine_Status`, `Global_Protocol_Anomaly_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status` 외 7개 |
| `drop_icmpv6_bytes` | 13 | `drop_icmpv6_bytes` | int64 | `unmapped.drop_icmpv6_bytes` | `GeoIP_Filter_Status`, `Untrusted_Traffic_Status`, `System_Quarantine_Status`, `Global_Protocol_Anomaly_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status` 외 7개 |
| `drop_icmpv6_pkts` | 13 | `drop_icmpv6_pkts` | int64 | `unmapped.drop_icmpv6_pkts` | `GeoIP_Filter_Status`, `Untrusted_Traffic_Status`, `System_Quarantine_Status`, `Global_Protocol_Anomaly_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status` 외 7개 |
| `drop_total_bytes` | 13 | `drop_total_bytes` | int64 | `unmapped.drop_total_bytes` | `GeoIP_Filter_Status`, `Untrusted_Traffic_Status`, `System_Quarantine_Status`, `Global_Protocol_Anomaly_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status` 외 7개 |
| `drop_udp_bytes` | 13 | `drop_udp_bytes` | int64 | `unmapped.drop_udp_bytes` | `GeoIP_Filter_Status`, `Untrusted_Traffic_Status`, `System_Quarantine_Status`, `Global_Protocol_Anomaly_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status` 외 7개 |
| `product` | 13 | `product` | string | `unmapped.product` | `Aips_Awareness_Asset`, `Aips_Blacklist`, `Aips_Event`, `Aips_Framesize`, `Aips_Interface`, `Aips_Qos` 외 7개 |
| `vendor` | 13 | `vendor` | string | `unmapped.vendor` | `Aips_Awareness_Asset`, `Aips_Blacklist`, `Aips_Event`, `Aips_Framesize`, `Aips_Interface`, `Aips_Qos` 외 7개 |
| `allow_udp_pkts` | 12 | `allow_udp_pkts` | int64, string | `unmapped.allow_udp_pkts` | `GeoIP_Filter_Status`, `Global_Protocol_Anomaly_Status`, `Anti-Spoofing_Protection_DNS_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status`, `Threshold-based_Protection_DoS_Status` 외 6개 |
| `host_alias` | 12 | `host_alias` | string | `unmapped.host_alias` | `Aips_Awareness_Asset`, `Aips_Blacklist`, `Aips_Event`, `Aips_Framesize`, `Aips_Interface`, `Aips_Qos` 외 6개 |
| `allow_bytes` | 11 | `allow_bytes` | int64 | `unmapped.allow_bytes` | `Aips_Framesize`, `Aips_Interface`, `Aips_Qos`, `Aips_Securityzone`, `Aips_Service`, `Filtering_Exceptions_Accept` 외 5개 |
| `allow_pkts` | 11 | `allow_pkts`, `allow_packets` | int64 | `unmapped.allow_pkts`, `unmapped.allow_packets` | `Aips_Framesize`, `Aips_Interface`, `Aips_Qos`, `Aips_Securityzone`, `Aips_Service`, `Filtering_Exceptions_Accept` 외 5개 |
| `allow_tcp_bytes` | 11 | `allow_tcp_bytes` | int64 | `unmapped.allow_tcp_bytes` | `GeoIP_Filter_Status`, `Global_Protocol_Anomaly_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status`, `Stateful_Packet_Inspection`, `TCP_Session_Limit` 외 5개 |
| `allow_total_pkts` | 11 | `allow_total_pkts` | int64, string | `unmapped.allow_total_pkts` | `GeoIP_Filter_Status`, `Global_Protocol_Anomaly_Status`, `Anti-Spoofing_Protection_DNS_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status`, `Threshold-based_Protection_DoS_Status` 외 5개 |
| `proto_type` | 10 | `protocol_type` | int64 | `unmapped.protocol_type` | `security_proxy_filter`, `security_virus`, `security_spam`, `security_webfilter`, `security_siteguard`, `security_df_sl` 외 4개 |
| `allow_etc_bytes` | 9 | `allow_etc_bytes` | int64 | `unmapped.allow_etc_bytes` | `GeoIP_Filter_Status`, `Global_Protocol_Anomaly_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status`, `Threshold-based_Protection_DoS_Status`, `Threshold-based_Protection_Anomaly_Status` 외 3개 |
| `allow_etc_pkts` | 9 | `allow_etc_pkts` | int64 | `unmapped.allow_etc_pkts` | `GeoIP_Filter_Status`, `Global_Protocol_Anomaly_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status`, `Threshold-based_Protection_DoS_Status`, `Threshold-based_Protection_Anomaly_Status` 외 3개 |
| `allow_icmp_bytes` | 9 | `allow_icmp_bytes` | int64 | `unmapped.allow_icmp_bytes` | `GeoIP_Filter_Status`, `Global_Protocol_Anomaly_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status`, `Threshold-based_Protection_DoS_Status`, `Threshold-based_Protection_Anomaly_Status` 외 3개 |
| `allow_icmp_pkts` | 9 | `allow_icmp_pkts` | int64 | `unmapped.allow_icmp_pkts` | `GeoIP_Filter_Status`, `Global_Protocol_Anomaly_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status`, `Threshold-based_Protection_DoS_Status`, `Threshold-based_Protection_Anomaly_Status` 외 3개 |
| `allow_icmpv6_bytes` | 9 | `allow_icmpv6_bytes` | int64 | `unmapped.allow_icmpv6_bytes` | `GeoIP_Filter_Status`, `Global_Protocol_Anomaly_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status`, `Threshold-based_Protection_DoS_Status`, `Threshold-based_Protection_Anomaly_Status` 외 3개 |
| `allow_icmpv6_pkts` | 9 | `allow_icmpv6_pkts` | int64 | `unmapped.allow_icmpv6_pkts` | `GeoIP_Filter_Status`, `Global_Protocol_Anomaly_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status`, `Threshold-based_Protection_DoS_Status`, `Threshold-based_Protection_Anomaly_Status` 외 3개 |
| `allow_total_bytes` | 9 | `allow_total_bytes` | int64 | `unmapped.allow_total_bytes` | `GeoIP_Filter_Status`, `Global_Protocol_Anomaly_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status`, `Threshold-based_Protection_DoS_Status`, `Threshold-based_Protection_Anomaly_Status` 외 3개 |
| `allow_udp_bytes` | 9 | `allow_udp_bytes` | int64 | `unmapped.allow_udp_bytes` | `GeoIP_Filter_Status`, `Global_Protocol_Anomaly_Status`, `Network_Protection_Status`, `Unauthorized_IP_Status`, `Threshold-based_Protection_DoS_Status`, `Threshold-based_Protection_Anomaly_Status` 외 3개 |
| `device_id` | 9 | `device_id` | string | `unmapped.device_id` | `mdsEvent`, `sys_status`, `vmCallback`, `agentQuarantine`, `agentStatus`, `agentResult` 외 3개 |
| `type` | 9 | `type` | string, int32, int64 | `unmapped.type` | `Aips_Awareness_Asset`, `ipsec_vpn_state`, `lw_vpn_state`, `ssl_vpn_event`, `stat_interface`, `traffic_ztna_event` 외 3개 |
| `institution_code` | 8 | `institution_code` | string | `unmapped.institution_code` | `system_admin`, `system_info`, `security_ips`, `security_app_ctl`, `security_ddos`, `security_yara` 외 2개 |
| `profile_id` | 8 | `profile_id` | int64 | `unmapped.profile_id` | `security_ips`, `security_app_ctl`, `security_cnc`, `security_ddos`, `security_yara`, `traffic_allow` 외 2개 |
| `total_rx_bytes` | 7 | `total_rx_bytes` | int64 | `unmapped.total_rx_bytes` | `stat_interface`, `traffic_allow`, `traffic_deny`, `traffic_blacklist`, `traffic_geoip`, `traffic_ipmac` 외 1개 |
| `total_rx_pkts` | 7 | `total_rx_pkts` | int64 | `unmapped.total_rx_pkts` | `stat_interface`, `traffic_allow`, `traffic_deny`, `traffic_blacklist`, `traffic_geoip`, `traffic_ipmac` 외 1개 |
| `total_tx_bytes` | 7 | `total_tx_bytes` | int64 | `unmapped.total_tx_bytes` | `stat_interface`, `traffic_allow`, `traffic_deny`, `traffic_blacklist`, `traffic_geoip`, `traffic_ipmac` 외 1개 |
| `total_tx_pkts` | 7 | `total_tx_pkts` | int64 | `unmapped.total_tx_pkts` | `stat_interface`, `traffic_allow`, `traffic_deny`, `traffic_blacklist`, `traffic_geoip`, `traffic_ipmac` 외 1개 |
| `detect_type` | 6 | `detect_type` | int64 | `unmapped.detect_type` | `security_dns`, `security_virus`, `security_spam`, `security_webfilter`, `security_siteguard`, `security_dlp` |
| `dst_floating_ip` | 6 | `destination_floating_ip_address` | ip | `dst_endpoint.intermediate_ips` | `traffic_allow`, `traffic_deny`, `traffic_blacklist`, `traffic_geoip`, `traffic_ipmac`, `traffic_proto_anomaly` |
| `iface` | 6 | `interface` | string | `unmapped.interface` | `Aips_Blacklist`, `Aips_Event`, `Aips_Interface`, `Aips_Signature_Load`, `system_admin`, `system_info` |
| `payload` | 6 | `payload` | string | `unmapped.payload` | `Aips_Event`, `Aips_Signature_Load`, `dpxIps`, `security_ips`, `security_app_ctl`, `security_ddos` |
| `peer_rx_bytes` | 6 | `peer_rx_bytes` | int64 | `unmapped.peer_rx_bytes` | `traffic_allow`, `traffic_deny`, `traffic_blacklist`, `traffic_geoip`, `traffic_ipmac`, `traffic_proto_anomaly` |
| `peer_rx_pkts` | 6 | `peer_rx_pkts` | int64 | `unmapped.peer_rx_pkts` | `traffic_allow`, `traffic_deny`, `traffic_blacklist`, `traffic_geoip`, `traffic_ipmac`, `traffic_proto_anomaly` |
| `peer_tx_bytes` | 6 | `peer_tx_bytes` | int64 | `unmapped.peer_tx_bytes` | `traffic_allow`, `traffic_deny`, `traffic_blacklist`, `traffic_geoip`, `traffic_ipmac`, `traffic_proto_anomaly` |
| `peer_tx_pkts` | 6 | `peer_tx_pkts` | int64 | `unmapped.peer_tx_pkts` | `traffic_allow`, `traffic_deny`, `traffic_blacklist`, `traffic_geoip`, `traffic_ipmac`, `traffic_proto_anomaly` |
| `rx_bps` | 6 | `rx_bps` | int64 | `unmapped.rx_bps` | `Aips_Framesize`, `Aips_Interface`, `Aips_Qos`, `Aips_Securityzone`, `Aips_Service`, `stat_ipsec_traffic` |
| `rx_pps` | 6 | `rx_pps` | int64 | `unmapped.rx_pps` | `Aips_Framesize`, `Aips_Interface`, `Aips_Qos`, `Aips_Securityzone`, `Aips_Service`, `stat_ipsec_traffic` |
| `src_floating_ip` | 6 | `source_floating_ip_address` | ip | `src_endpoint.intermediate_ips` | `traffic_allow`, `traffic_deny`, `traffic_blacklist`, `traffic_geoip`, `traffic_ipmac`, `traffic_proto_anomaly` |
| `vlan_id` | 6 | `vlan_id` | int64 | `unmapped.vlan_id`, `src_endpoint.vlan_uid` | `security_ips`, `security_ddos`, `stat_interface`, `stat_vlan_id_traffic`, `traffic_allow`, `traffic_deny` |
| `allow_bps` | 5 | `allow_bps` | int64 | `unmapped.allow_bps` | `Aips_Framesize`, `Aips_Interface`, `Aips_Qos`, `Aips_Securityzone`, `Aips_Service` |
| `allow_pps` | 5 | `allow_pps` | int64 | `unmapped.allow_pps` | `Aips_Framesize`, `Aips_Interface`, `Aips_Qos`, `Aips_Securityzone`, `Aips_Service` |
| `block_bps` | 5 | `block_bps` | int64 | `unmapped.block_bps` | `Aips_Framesize`, `Aips_Interface`, `Aips_Qos`, `Aips_Securityzone`, `Aips_Service` |
| `block_bytes` | 5 | `block_bytes` | int64 | `unmapped.block_bytes` | `Aips_Framesize`, `Aips_Interface`, `Aips_Qos`, `Aips_Securityzone`, `Aips_Service` |
| `block_pkts` | 5 | `block_pkts` | int64 | `unmapped.block_pkts` | `Aips_Framesize`, `Aips_Interface`, `Aips_Qos`, `Aips_Securityzone`, `Aips_Service` |
| `block_pps` | 5 | `block_pps` | int64 | `unmapped.block_pps` | `Aips_Framesize`, `Aips_Interface`, `Aips_Qos`, `Aips_Securityzone`, `Aips_Service` |
| `dst_country_type` | 5 | `destination_country_type` | int64 | `unmapped.destination_country_type` | `traffic_allow`, `traffic_deny`, `traffic_blacklist`, `traffic_geoip`, `traffic_proto_anomaly` |
| `module` | 5 | `data.module`, `module` | string | `unmapped.data_module`, `unmapped.module`, `start_time` | `Aips_Awareness_Asset`, `Aips_Blacklist`, `Aips_Event`, `Aips_Signature_Load`, `detection` |
| `offset` | 5 | `offset` | string, int64 | `unmapped.offset` | `Aips_Event`, `Aips_Signature_Load`, `dpxIps`, `security_ips`, `security_app_ctl` |
| `rx_bytes` | 5 | `rx_bytes` | int64 | `unmapped.rx_bytes` | `Aips_Framesize`, `Aips_Securityzone`, `Aips_Service`, `ssl_vpn_connection`, `stat_policy_traffic` |
| `src_country_type` | 5 | `source_country_type` | int64 | `unmapped.source_country_type` | `traffic_allow`, `traffic_deny`, `traffic_blacklist`, `traffic_geoip`, `traffic_proto_anomaly` |
| `version` | 5 | `data.version`, `version`, `Version` | string | `unmapped.data_version`, `unmapped.version` | `Aips_System_Monitor`, `dpxStatus`, `stat_monitor`, `1001`, `856097488` |
| `alert_id` | 4 | `alert_id` | string, int64 | `unmapped.alert_id` | `Aips_System_Event`, `dpxEvent`, `system_admin`, `system_info` |
| `client_id` | 4 | `client_id` | string | `unmapped.client_id` | `agentQuarantine`, `agentStatus`, `agentResult`, `1001` |
| `detect_bps` | 4 | `detect_bps` | int64 | `unmapped.detect_bps` | `Aips_Framesize`, `Aips_Interface`, `Aips_Securityzone`, `Aips_Service` |
| `detect_bytes` | 4 | `detect_bytes` | int64 | `unmapped.detect_bytes` | `Aips_Framesize`, `Aips_Interface`, `Aips_Securityzone`, `Aips_Service` |
| `detect_pkts` | 4 | `detect_pkts` | int64 | `unmapped.detect_pkts` | `Aips_Framesize`, `Aips_Interface`, `Aips_Securityzone`, `Aips_Service` |
| `detect_pps` | 4 | `detect_pps` | int64 | `unmapped.detect_pps` | `Aips_Framesize`, `Aips_Interface`, `Aips_Securityzone`, `Aips_Service` |
| `devicename` | 4 | `devicename` | string | `device.name` | `Aips_Awareness_Asset`, `856097482`, `detection`, `tmdetect` |
| `dst_cloud_name` | 4 | `destination_cloud_name` | string | `unmapped.destination_cloud_name` | `traffic_allow`, `traffic_deny`, `traffic_blacklist`, `traffic_geoip` |
| `dst_nat_country` | 4 | `destination_nat_country_code` | string | `unmapped.destination_nat_country_code` | `traffic_allow`, `traffic_deny`, `traffic_blacklist`, `traffic_geoip` |
| `email_from_address` | 4 | `email_from_address` | string | `unmapped.email_from_address` | `security_virus`, `security_spam`, `security_dlp`, `security_yara` |
| `email_subject` | 4 | `email_subject` | string | `unmapped.email_subject` | `security_virus`, `security_spam`, `security_dlp`, `security_yara` |
| `email_to_address` | 4 | `email_to_address` | string | `unmapped.email_to_address` | `security_virus`, `security_spam`, `security_dlp`, `security_yara` |
| `file_name` | 4 | `file_name` | string | `unmapped.file_name` | `Aips_Event`, `security_dlp`, `security_inspect`, `security_yara` |
| `file_type` | 4 | `file_type` | string | `unmapped.file_type` | `security_dlp`, `security_inspect`, `security_yara`, `1001` |
| `nat_id` | 4 | `nat_id` | int64 | `unmapped.nat_id` | `traffic_allow`, `traffic_deny`, `traffic_blacklist`, `traffic_geoip` |
| `processname` | 4 | `processname` | string | `unmapped.processname` | `eppAgentStatus`, `eppStatisticsInfo`, `eppServerInfo`, `eppV3Malware` |
| `profile_name` | 4 | `profile_name` | string | `unmapped.profile_name` | `security_virus`, `traffic_allow`, `traffic_deny`, `traffic_blacklist` |
| `result` | 4 | `result` | int64, string | `unmapped.result` | `ipsec_vpn_state`, `lw_vpn_state`, `agentQuarantine`, `agentResult` |
| `rx_pkts` | 4 | `rx_pkts` | int64 | `unmapped.rx_pkts` | `Aips_Framesize`, `Aips_Securityzone`, `Aips_Service`, `stat_policy_traffic` |
| `session_dir` | 4 | `session_dir` | string | `unmapped.session_dir` | `Aips_Blacklist`, `Aips_Event`, `Aips_Service`, `Aips_Signature_Load` |
| `src_cloud_name` | 4 | `source_cloud_name` | string | `unmapped.source_cloud_name` | `traffic_allow`, `traffic_deny`, `traffic_blacklist`, `traffic_geoip` |
| `src_nat_country` | 4 | `source_nat_country_code` | string | `unmapped.source_nat_country_code` | `traffic_allow`, `traffic_deny`, `traffic_blacklist`, `traffic_geoip` |
| `syslog_data` | 4 | `syslog_data` | string | `unmapped.syslog_data` | `eppAgentStatus`, `eppStatisticsInfo`, `eppServerInfo`, `eppV3Malware` |
| `szone_group` | 4 | `szone_group` | string | `unmapped.szone_group` | `Aips_Blacklist`, `Aips_Event`, `Aips_Securityzone`, `Aips_Signature_Load` |
| `application_id` | 3 | `application_id` | int64 | `unmapped.application_id` | `security_app_ctl`, `traffic_allow`, `traffic_deny` |
| `block_action` | 3 | `block_action` | string | `unmapped.block_action` | `Aips_Blacklist`, `Aips_Event`, `Aips_Signature_Load` |
| `block_time` | 3 | `block_time` | int64 | `unmapped.block_time` | `Aips_Blacklist`, `Aips_Event`, `Aips_Signature_Load` |
| `category_id` | 3 | `category_id` | int64 | `unmapped.category_id` | `security_ips`, `security_ddos`, `security_yara` |
| `connection_count` | 3 | `connection_count` | int64 | `unmapped.connection_count` | `Anti-Spoofing_Protection_TCP_Auth`, `HTTP_Access_Authentication_Auth`, `Anti-Spoofing_Protection_DNS_Auth` |
| `ddos_policy_id` | 3 | `ddos_policy_id` | int64 | `unmapped.ddos_policy_id` | `security_ddos`, `traffic_allow`, `traffic_deny` |
| `ddos_policy_name` | 3 | `ddos_policy_name` | string | `unmapped.ddos_policy_name` | `security_ddos`, `traffic_allow`, `traffic_deny` |
| `detour` | 3 | `detour` | string | `unmapped.detour` | `Aips_Blacklist`, `Aips_Event`, `Aips_Signature_Load` |
| `device_model` | 3 | `device_model` | string | `unmapped.device_model` | `Aips_System_Monitor`, `dpxStatus`, `stat_monitor` |
| `device_name` | 3 | `device_name` | string | `device.name` | `ssl_vpn_authentication`, `ssl_vpn_connection`, `ssl_vpn_event` |
| `dst_external_feed` | 3 | `destination_external_feed` | string | `unmapped.destination_external_feed` | `traffic_allow`, `traffic_deny`, `traffic_blacklist` |
| `dst_external_feed_id` | 3 | `destination_external_feed_id` | int64 | `unmapped.destination_external_feed_id` | `traffic_allow`, `traffic_deny`, `traffic_blacklist` |
| `dst_geo_ip_id` | 3 | `destination_geo_ip_id` | int64 | `unmapped.destination_geo_ip_id` | `traffic_allow`, `traffic_deny`, `traffic_geoip` |
| `dst_service` | 3 | `dst_service` | string | `unmapped.dst_service` | `Aips_Blacklist`, `Aips_Event`, `Aips_Signature_Load` |
| `engine_version` | 3 | `engine_version` | string | `unmapped.engine_version` | `eppAgentStatus`, `eppServerInfo`, `eppV3Malware` |
| `ether_type` | 3 | `ether_type` | string | `unmapped.ether_type` | `Aips_Blacklist`, `Aips_Event`, `Aips_Signature_Load` |
| `etime` | 3 | `etime` | timestamp | `end_time` | `Aips_Blacklist`, `Aips_Event`, `Aips_Signature_Load` |
| `expire_time` | 3 | `data.expire_time` | string | `unmapped.data_expire_time` | `Anti-Spoofing_Protection_TCP_Auth`, `HTTP_Access_Authentication_Auth`, `Anti-Spoofing_Protection_DNS_Auth` |
| `expire_time_15` | 3 | `data.expire_time@15` | string | `unmapped.data_expire_time_15` | `Anti-Spoofing_Protection_TCP_Auth`, `HTTP_Access_Authentication_Auth`, `Anti-Spoofing_Protection_DNS_Auth` |
| `file_size` | 3 | `file_size` | string, int64 | `unmapped.file_size` | `Aips_Event`, `security_yara`, `1001` |
| `inbound_spi` | 3 | `inbound_spi` | string | `unmapped.inbound_spi` | `stat_ipsec_traffic`, `traffic_allow`, `traffic_deny` |
| `ip` | 3 | `ip` | string | `unmapped.ip` | `Segment_Protection_Status`, `eppAgentStatus`, `eppV3Malware` |
| `job_id` | 3 | `job_id` | string | `unmapped.job_id` | `agentQuarantine`, `agentResult`, `response` |
| `localetime` | 3 | `localetime` | timestamp | `unmapped.localetime` | `Aips_Blacklist`, `Aips_Event`, `Aips_Signature_Load` |
| `localstime` | 3 | `localstime` | timestamp | `unmapped.localstime` | `Aips_Blacklist`, `Aips_Event`, `Aips_Signature_Load` |
| `log_id` | 3 | `log_id` | int64 | `unmapped.log_id` | `security_ips`, `security_app_ctl`, `security_ddos` |
| `logcompress` | 3 | `logcompress` | string | `unmapped.logcompress` | `Aips_Blacklist`, `Aips_Event`, `Aips_Signature_Load` |
| `module_name` | 3 | `module_name` | string | `unmapped.module_name` | `dpxEvent`, `dpxStatus`, `dpxIps` |
| `name` | 3 | `Name`, `name` | string | `unmapped.name` | `856097488`, `tmdetect`, `eppV3Malware` |
| `nif_status` | 3 | `nif_status` | string, int32 | `unmapped.nif_status` | `Aips_System_Monitor`, `physicalPort`, `stat_monitor` |
| `os` | 3 | `os` | int64 | `device.os.name` | `ssl_vpn_authentication`, `ssl_vpn_connection`, `ssl_vpn_event` |
| `outbound_spi` | 3 | `outbound_spi` | string | `unmapped.outbound_spi` | `stat_ipsec_traffic`, `traffic_allow`, `traffic_deny` |
| `pattern_size` | 3 | `pattern_size`, `pattern size` | string, int64 | `unmapped.pattern_size` | `dpxIps`, `security_ips`, `security_app_ctl` |
| `pktid` | 3 | `pktid` | string | `unmapped.pktid` | `Aips_Blacklist`, `Aips_Event`, `Aips_Signature_Load` |
| `pkts_frame_size` | 3 | `packet_frame_size` | int64 | `unmapped.packet_frame_size` | `security_ips`, `security_app_ctl`, `security_ddos` |
| `pkts_ownership` | 3 | `packet_ownership`, `packet ownership` | int64 | `unmapped.packet_ownership` | `security_ips`, `security_app_ctl`, `security_ddos` |
| `power_status` | 3 | `power_status` | string | `unmapped.power_status` | `Aips_System_Monitor`, `dpxStatus`, `stat_monitor` |
| `reaction` | 3 | `reaction` | string | `unmapped.reaction` | `Aips_Blacklist`, `Aips_Event`, `Aips_Signature_Load` |
| `scateid` | 3 | `scateid` | string | `unmapped.scateid` | `Aips_Blacklist`, `Aips_Event`, `Aips_Signature_Load` |
| `segment` | 3 | `segment` | string | `unmapped.segment` | `Aips_Blacklist`, `Aips_Event`, `Aips_Signature_Load` |
| `send_time` | 3 | `send_time` | string | `unmapped.send_time` | `eppAgentStatus`, `eppStatisticsInfo`, `eppServerInfo` |
| `sensor_event_id` | 3 | `sensor_event_id` | string | `unmapped.sensor_event_id` | `vmCallback`, `response`, `1001` |
| `signature_id` | 3 | `signature_id` | int64 | `unmapped.signature_id` | `traffic_allow`, `traffic_deny`, `traffic_blacklist` |
| `src_external_feed` | 3 | `source_external_feed` | string | `unmapped.source_external_feed` | `traffic_allow`, `traffic_deny`, `traffic_blacklist` |
| `src_external_feed_id` | 3 | `source_external_feed_id` | int64 | `unmapped.source_external_feed_id` | `traffic_allow`, `traffic_deny`, `traffic_blacklist` |
| `src_geo_ip_id` | 3 | `source_geo_ip_id` | int64 | `unmapped.source_geo_ip_id` | `traffic_allow`, `traffic_deny`, `traffic_geoip` |
| `src_service` | 3 | `src_service` | string | `unmapped.src_service` | `Aips_Blacklist`, `Aips_Event`, `Aips_Signature_Load` |
| `ssl_decrypt` | 3 | `ssl_decrypt` | string | `unmapped.ssl_decrypt` | `Aips_Blacklist`, `Aips_Event`, `Aips_Signature_Load` |
| `state` | 3 | `state` | string | `unmapped.state` | `traffic_allow`, `traffic_deny`, `traffic_blacklist` |
| `state_id` | 3 | `state_id` | int64 | `unmapped.state_id` | `traffic_allow`, `traffic_deny`, `traffic_blacklist` |
| `status` | 3 | `status` | string, int64 | `unmapped.status` | `dpxIps`, `response`, `eppV3Malware` |
| `szone_id` | 3 | `szone_id` | int64, string | `unmapped.szone_id` | `Aips_Blacklist`, `Aips_Event`, `Aips_Signature_Load` |
| `tcp_flag_id` | 3 | `tcp_flag_id` | int64 | `unmapped.tcp_flag_id` | `traffic_allow`, `traffic_deny`, `traffic_blacklist` |
| `total_rx_bps` | 3 | `total_rx_bps` | int64 | `unmapped.total_rx_bps` | `Aips_System_Monitor`, `stat_monitor`, `stat_interface` |
| `total_rx_pps` | 3 | `total_rx_pps` | int64 | `unmapped.total_rx_pps` | `Aips_System_Monitor`, `stat_monitor`, `stat_interface` |
| `total_tx_bps` | 3 | `total_tx_bps` | int64 | `unmapped.total_tx_bps` | `Aips_System_Monitor`, `stat_monitor`, `stat_interface` |
| `total_tx_pps` | 3 | `total_tx_pps` | int64 | `unmapped.total_tx_pps` | `Aips_System_Monitor`, `stat_monitor`, `stat_interface` |
| `ztna_device_name` | 3 | `ztna_device_name` | string | `unmapped.ztna_device_name` | `traffic_allow`, `traffic_ztna`, `traffic_ztna_event` |
| `ztna_device_serial_number` | 3 | `ztna_device_serial_number` | string | `unmapped.ztna_device_serial_number` | `traffic_allow`, `traffic_ztna`, `traffic_ztna_event` |
| `active_tunnel_count` | 2 | `active_tunnel_count` | int64 | `unmapped.active_tunnel_count` | `stat_ipsec_tunnel`, `stat_ssl_tunnel` |
| `admin_level` | 2 | `admin_level` | string | `unmapped.admin_level` | `Aips_System_Event`, `Aips_System_Resource` |
| `agent_ip` | 2 | `agent_ip` | string | `unmapped.agent_ip` | `agentStatus`, `response` |
| `allow_session` | 2 | `allow_session` | int64 | `unmapped.allow_session` | `Anti-Spoofing_Protection_TCP_Status`, `HTTP_Access_Authentication_Status` |
| `analysis_type` | 2 | `analysis_type` | string | `unmapped.analysis_type` | `vmCallback`, `1001` |
| `application_bytes` | 2 | `application_bytes` | int64 | `unmapped.application_bytes` | `traffic_allow`, `traffic_deny` |
| `application_pkts` | 2 | `application_pkts` | int64 | `unmapped.application_pkts` | `traffic_allow`, `traffic_deny` |
| `application_rx_bytes` | 2 | `application_rx_bytes` | int64 | `unmapped.application_rx_bytes` | `traffic_allow`, `traffic_deny` |
| `application_rx_pkts` | 2 | `application_rx_pkts` | int64 | `unmapped.application_rx_pkts` | `traffic_allow`, `traffic_deny` |
| `application_tx_bytes` | 2 | `application_tx_bytes` | int64 | `unmapped.application_tx_bytes` | `traffic_allow`, `traffic_deny` |
| `application_tx_pkts` | 2 | `application_tx_pkts` | int64 | `unmapped.application_tx_pkts` | `traffic_allow`, `traffic_deny` |
| `applog_id` | 2 | `applog_id` | int64 | `unmapped.applog_id` | `traffic_allow`, `traffic_deny` |
| `attacker` | 2 | `attacker` | string | `unmapped.attacker` | `vmCallback`, `1001` |
| `attacker_domain` | 2 | `attacker_domain` | string | `unmapped.attacker_domain` | `vmCallback`, `1001` |
| `avg_latency` | 2 | `avg_latency` | double | `unmapped.avg_latency` | `Aips_Event`, `Aips_Signature_Load` |
| `block_reason` | 2 | `block_reason` | int64 | `unmapped.block_reason` | `traffic_deny`, `traffic_blacklist` |
| `block_session` | 2 | `block_session` | int64 | `unmapped.block_session` | `Anti-Spoofing_Protection_TCP_Status`, `HTTP_Access_Authentication_Status` |
| `category` | 2 | `category` | string | `unmapped.category` | `Aips_System_Event`, `Aips_System_Resource` |
| `cf_size` | 2 | `cf_size` | string | `unmapped.cf_size` | `Aips_System_Monitor`, `stat_monitor` |
| `cmd_type` | 2 | `cmd_type` | string | `unmapped.cmd_type` | `agentQuarantine`, `agentResult` |
| `cnc_type` | 2 | `cnc_type` | string | `unmapped.cnc_type` | `vmCallback`, `1001` |
| `count` | 2 | `count` | string, int64 | `count` | `1001`, `detection` |
| `cpu_status` | 2 | `cpu_status` | string | `unmapped.cpu_status` | `Aips_System_Monitor`, `stat_monitor` |
| `cpu_type` | 2 | `cpu_type` | string | `unmapped.cpu_type` | `Aips_System_Monitor`, `stat_monitor` |
| `db_id` | 2 | `db_id` | int64 | `unmapped.db_id` | `system_admin`, `system_info` |
| `db_name` | 2 | `db_name` | string | `unmapped.db_name` | `system_admin`, `system_info` |
| `ddos_filter_id` | 2 | `ddos_filter_id` | int64 | `unmapped.ddos_filter_id` | `traffic_allow`, `traffic_deny` |
| `ddos_filter_name` | 2 | `ddos_filter_name` | string | `unmapped.ddos_filter_name` | `traffic_allow`, `traffic_deny` |
| `deny_bytes` | 2 | `deny_bytes` | int64 | `unmapped.deny_bytes` | `stat_allow_deny_traffic`, `stat_vlan_id_traffic` |
| `deny_pkts` | 2 | `deny_pkts` | int64 | `unmapped.deny_pkts` | `stat_allow_deny_traffic`, `stat_vlan_id_traffic` |
| `detect_information` | 2 | `detect_information` | int64 | `unmapped.detect_information` | `traffic_allow`, `traffic_deny` |
| `detectvalue` | 2 | `detectvalue` | string | `count`, `unmapped.detectvalue` | `detection`, `tmdetect` |
| `device_code` | 2 | `device_code` | string | `unmapped.device_code` | `NMS_Alarm`, `NMS_Performance_Data` |
| `device_ip` | 2 | `device_ip` | string | `unmapped.device_ip` | `Aips_System_Monitor`, `stat_monitor` |
| `device_sequence` | 2 | `device_sequence` | string | `unmapped.device_sequence` | `NMS_Alarm`, `NMS_Performance_Data` |
| `disk_resource` | 2 | `disk_resource` | int64 | `unmapped.disk_resource` | `Aips_System_Event`, `Aips_System_Resource` |
| `disk_status` | 2 | `disk_status` | string | `unmapped.disk_status` | `Aips_System_Monitor`, `stat_monitor` |
| `dp_usage` | 2 | `dp_usage` | double | `unmapped.dp_usage` | `Aips_System_Event`, `Aips_System_Resource` |
| `dst_cloud_id` | 2 | `destination_cloud_id` | int64 | `unmapped.destination_cloud_id` | `traffic_allow`, `traffic_deny` |
| `dst_domain_id` | 2 | `destination_domain_id` | int64 | `unmapped.destination_domain_id` | `traffic_allow`, `traffic_deny` |
| `email_size` | 2 | `email_size` | int64 | `unmapped.email_size` | `security_spam`, `security_yara` |
| `event_detail` | 2 | `event_detail` | string | `unmapped.event_detail` | `Aips_System_Event`, `Aips_System_Resource` |
| `event_subject` | 2 | `event_subject` | string | `unmapped.event_subject` | `Aips_System_Event`, `Aips_System_Resource` |
| `fan_count` | 2 | `fan_count` | int64 | `unmapped.fan_count` | `dpxStatus`, `stat_system` |
| `file_hash` | 2 | `file_hash` | string | `unmapped.file_hash` | `agentQuarantine`, `eppV3Malware` |
| `filter_status` | 2 | `filter_status` | string | `unmapped.filter_status` | `Stateful_Packet_Inspection`, `TCP_Session_Limit` |
| `finishtime` | 2 | `finishtime` | string | `unmapped.finishtime` | `detection`, `tmdetect` |
| `ha_nif_status` | 2 | `ha_nif_status` | string | `unmapped.ha_nif_status` | `Aips_System_Monitor`, `stat_monitor` |
| `ha_status` | 2 | `ha_status` | string | `unmapped.ha_status` | `Aips_System_Monitor`, `stat_monitor` |
| `hdd_size` | 2 | `hdd_size` | string | `unmapped.hdd_size` | `Aips_System_Monitor`, `stat_monitor` |
| `heartbeat_status` | 2 | `heartbeat_status` | string | `unmapped.heartbeat_status` | `Aips_System_Monitor`, `stat_monitor` |
| `icmp_code` | 2 | `icmp_code` | string | `unmapped.icmp_code` | `Aips_Blacklist`, `Aips_Event` |
| `icmp_rx_bps` | 2 | `icmp_rx_bps` | int64 | `unmapped.icmp_rx_bps` | `stat_monitor`, `stat_interface` |
| `icmp_rx_pps` | 2 | `icmp_rx_pps` | int64 | `unmapped.icmp_rx_pps` | `stat_monitor`, `stat_interface` |
| `icmp_tx_bps` | 2 | `icmp_tx_bps` | int64 | `unmapped.icmp_tx_bps` | `stat_monitor`, `stat_interface` |
| `icmp_tx_pps` | 2 | `icmp_tx_pps` | int64 | `unmapped.icmp_tx_pps` | `stat_monitor`, `stat_interface` |
| `icmp_type` | 2 | `icmp_type` | string | `unmapped.icmp_type` | `Aips_Blacklist`, `Aips_Event` |
| `info_path` | 2 | `info_path` | string | `unmapped.info_path` | `vmCallback`, `1001` |
| `last_login_logout_time` | 2 | `last_login_logout_time` | int64 | `unmapped.last_login_logout_time` | `ssl_vpn_authentication`, `ssl_vpn_connection` |
| `login_state` | 2 | `login_state` | int64 | `unmapped.login_state` | `ssl_vpn_authentication`, `ssl_vpn_connection` |
| `mac` | 2 | `mac` | string | `device.mac` | `eppAgentStatus`, `eppV3Malware` |
| `max_latency` | 2 | `max_latency` | double | `unmapped.max_latency` | `Aips_Event`, `Aips_Signature_Load` |
| `md5` | 2 | `md5` | string | `unmapped.md5` | `security_yara`, `1001` |
| `mem_bytes_resource` | 2 | `mem_byte_resource` | int64 | `unmapped.mem_byte_resource` | `Aips_System_Event`, `Aips_System_Resource` |
| `mem_bytes_used` | 2 | `mem_byte_used` | int64 | `unmapped.mem_byte_used` | `Aips_System_Event`, `Aips_System_Resource` |
| `mem_size` | 2 | `mem_size` | string | `unmapped.mem_size` | `Aips_System_Monitor`, `stat_monitor` |
| `mem_status` | 2 | `mem_status` | string | `unmapped.mem_status` | `Aips_System_Monitor`, `stat_monitor` |
| `my_id` | 2 | `my_id` | string | `unmapped.my_id` | `response`, `1001` |
| `nif_total` | 2 | `nif_total` | int32 | `unmapped.nif_total` | `physicalPort`, `bridgePort` |
| `node_id` | 2 | `node_id` | int64 | `unmapped.node_id` | `eppAgentStatus`, `eppV3Malware` |
| `omc_id` | 2 | `omc_id` | string | `unmapped.omc_id` | `NMS_Alarm`, `NMS_Performance_Data` |
| `other_rx_bps` | 2 | `other_rx_bps` | int64 | `unmapped.other_rx_bps` | `stat_monitor`, `stat_interface` |
| `other_rx_pps` | 2 | `other_rx_pps` | int64 | `unmapped.other_rx_pps` | `stat_monitor`, `stat_interface` |
| `other_tx_bps` | 2 | `other_tx_bps` | int64 | `unmapped.other_tx_bps` | `stat_monitor`, `stat_interface` |
| `other_tx_pps` | 2 | `other_tx_pps` | int64 | `unmapped.other_tx_pps` | `stat_monitor`, `stat_interface` |
| `oversig_detects` | 2 | `oversig_detects` | int64 | `unmapped.oversig_detects` | `Aips_Event`, `Aips_Signature_Load` |
| `oversig_hits` | 2 | `oversig_hits` | int64 | `unmapped.oversig_hits` | `Aips_Event`, `Aips_Signature_Load` |
| `oversig_rate` | 2 | `oversig_rate` | double | `unmapped.oversig_rate` | `Aips_Event`, `Aips_Signature_Load` |
| `patternsize` | 2 | `patternsize` | string | `unmapped.patternsize` | `Aips_Event`, `Aips_Signature_Load` |
| `pid` | 2 | `pid` | string | `unmapped.pid` | `Aips_System_Event`, `Aips_System_Resource` |
| `pname` | 2 | `pname` | string | `unmapped.pname` | `Aips_System_Event`, `Aips_System_Resource` |
| `pol_reverse` | 2 | `pol_reverse` | int64 | `unmapped.pol_reverse` | `traffic_allow`, `traffic_deny` |
| `result_code` | 2 | `result_code` | string | `unmapped.result_code` | `agentQuarantine`, `agentResult` |
| `rx_drop_pkts` | 2 | `rx_drop_pkts` | int64 | `unmapped.rx_drop_pkts` | `Aips_Interface`, `physicalPort` |
| `rx_iface` | 2 | `rx_interface` | string | `unmapped.rx_interface` | `security_ips`, `security_ddos` |
| `sdwan_policy_id` | 2 | `sdwan_policy_id` | int64 | `unmapped.sdwan_policy_id` | `traffic_allow`, `traffic_deny` |
| `sdwan_policy_iface` | 2 | `sdwan_policy_interface` | string | `unmapped.sdwan_policy_interface` | `traffic_allow`, `traffic_deny` |
| `serial_number` | 2 | `serial_number` | string | `unmapped.serial_number` | `Aips_System_Monitor`, `stat_monitor` |
| `sha256_hash` | 2 | `sha256_hash` | string | `unmapped.sha256_hash` | `security_inspect`, `eppV3Malware` |
| `src_cloud_id` | 2 | `source_cloud_id` | int64 | `unmapped.source_cloud_id` | `traffic_allow`, `traffic_deny` |
| `src_domain_id` | 2 | `source_domain_id` | int64 | `unmapped.source_domain_id` | `traffic_allow`, `traffic_deny` |
| `ssl_pol_id` | 2 | `ssl_pol_id` | int64 | `unmapped.ssl_pol_id` | `traffic_allow`, `traffic_deny` |
| `ssl_vpn_status` | 2 | `ssl_vpn_status` | int64 | `unmapped.ssl_vpn_status` | `traffic_allow`, `traffic_deny` |
| `starttime` | 2 | `starttime` | string | `start_time` | `detection`, `tmdetect` |
| `subcategory` | 2 | `subcategory` | string | `unmapped.subcategory` | `Aips_System_Event`, `Aips_System_Resource` |
| `system_ip` | 2 | `system_ip` | ip | `unmapped.system_ip` | `Aips_System_Event`, `Aips_System_Resource` |
| `target` | 2 | `target` | string | `unmapped.target` | `response`, `1001` |
| `tcp_rx_bps` | 2 | `tcp_rx_bps` | int64 | `unmapped.tcp_rx_bps` | `stat_monitor`, `stat_interface` |
| `tcp_rx_pps` | 2 | `tcp_rx_pps` | int64 | `unmapped.tcp_rx_pps` | `stat_monitor`, `stat_interface` |
| `tcp_tx_bps` | 2 | `tcp_tx_bps` | int64 | `unmapped.tcp_tx_bps` | `stat_monitor`, `stat_interface` |
| `tcp_tx_pps` | 2 | `tcp_tx_pps` | int64 | `unmapped.tcp_tx_pps` | `stat_monitor`, `stat_interface` |
| `thread_count` | 2 | `thread_count` | int64 | `unmapped.thread_count` | `Aips_System_Event`, `Aips_System_Resource` |
| `tx_bps` | 2 | `tx_bps` | int64 | `unmapped.tx_bps` | `Aips_Interface`, `stat_ipsec_traffic` |
| `tx_bytes` | 2 | `tx_bytes` | int64 | `unmapped.tx_bytes` | `ssl_vpn_connection`, `stat_policy_traffic` |
| `tx_iface` | 2 | `tx_interface` | string | `unmapped.tx_interface` | `security_ips`, `security_ddos` |
| `tx_pps` | 2 | `tx_pps` | int64 | `unmapped.tx_pps` | `Aips_Interface`, `stat_ipsec_traffic` |
| `udp_rx_bps` | 2 | `udp_rx_bps` | int64 | `unmapped.udp_rx_bps` | `stat_monitor`, `stat_interface` |
| `udp_rx_pps` | 2 | `udp_rx_pps` | int64 | `unmapped.udp_rx_pps` | `stat_monitor`, `stat_interface` |
| `udp_tx_bps` | 2 | `udp_tx_bps` | int64 | `unmapped.udp_tx_bps` | `stat_monitor`, `stat_interface` |
| `udp_tx_pps` | 2 | `udp_tx_pps` | int64 | `unmapped.udp_tx_pps` | `stat_monitor`, `stat_interface` |
| `user_obj_id` | 2 | `user_obj_id` | int64 | `unmapped.user_obj_id` | `traffic_allow`, `traffic_deny` |
| `v_data` | 2 | `v_data` | string | `unmapped.v_data` | `Aips_Event`, `Aips_Signature_Load` |
| `virtual_id` | 2 | `virtual_id` | string | `unmapped.virtual_id` | `Aips_Blacklist`, `Aips_Event` |
| `zone_type` | 2 | `zone_type` | string | `unmapped.zone_type` | `dpxEvent`, `dpxIps` |
| `ztna_obj` | 2 | `ztna_obj` | string | `unmapped.ztna_obj` | `traffic_allow`, `traffic_ztna` |
| `ztna_server_name` | 2 | `ztna_server_name` | string | `unmapped.ztna_server_name` | `traffic_allow`, `traffic_ztna` |

## 5. 타입이 어긋나는 후보

칸 타입이 대상 필드 타입으로 바뀌지 않을 것 같은 승격 후보. 확신도를 한 단계 낮춰 두었다. 원천 타입 표기가 틀렸으면 `type-overrides.json`, 뜻이 다르면 다른 대상이나 장비 칸으로 둔다.

| 모듈 | 칸 | 대상 | 어긋남 | 확신도 |
|---|---|---|---|---|
| (없음) | | | | |

### 원천 타입 표기와 대상 타입이 다르지만 example 모양으로 맞다고 본 후보

원천 표기가 string(또는 표준화하지 못한 표기)인데 대상이 숫자·IP·국가인 승격 후보. example이 대상 모양이라 수신 시 copy가 바꿀 것으로 보았다. 실제 로그가 늘 그 모양인지, `type-overrides.json`으로 칸 타입을 바로잡을지 본다.

- `Aips_Awareness_Asset`: `src_port` → src_port(int32)
- `Aips_Blacklist`: `sid` → signature_id(int64), `src_port` → src_port(int32), `dst_port` → dst_port(int32)
- `Aips_Event`: `sid` → signature_id(int64), `src_port` → src_port(int32), `dst_port` → dst_port(int32)
- `Aips_Signature_Load`: `sid` → signature_id(int64), `src_port` → src_port(int32), `dst_port` → dst_port(int32), `proto` → proto(int32)
- `Aips_System_Event`: `admin_ip` → src_ip(ip)
- `Aips_System_Resource`: `admin_ip` → src_ip(ip)
- `dpxEvent`: `proto` → proto(int32), `sport` → src_port(int32), `dport` → dst_port(int32)
- `dpxIps`: `proto` → proto(int32), `sport` → src_port(int32), `dport` → dst_port(int32)
- `Untrusted_Traffic_Block`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `Network_Protection_Block`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `Anti-Spoofing_Protection_TCP_Block`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `Anti-Spoofing_Protection_TCP_Auth`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `HTTP_Access_Authentication_Block`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `HTTP_Access_Authentication_Auth`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `Stateful_Packet_Inspection_Block`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `System_Quarantine_Block`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `Rate_Limit_by_QoS_Block`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `Unauthorized_IP_Block`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `Threshold-based_Protection_DDOS_Block`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `Attack_Start`: `duration` → attack_duration_ms(int64)
- `Attack_End`: `duration` → attack_duration_ms(int64)
- `Filtering_Exceptions_Accept`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `Global_Untrusted_Traffic_Block`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `Global_Filtering_Exceptions_Accept`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `Anti-Spoofing_Protection_DNS_Block`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `Anti-Spoofing_Protection_DNS_Auth`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `Global System Quarantine_Block`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `Global_GeoIP_Filter_Block`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `Global_Protocol_Anomaly_Block`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `GeoIP_Filter_Block`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `Stateful_Packet_Inspection`: `duration` → attack_duration_ms(int64)
- `TCP_Session_Limit`: `duration` → attack_duration_ms(int64)
- `Anti-Spoofing_Protection_DNS_NXDomain_Block`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `Anti-Spoofing_Protection_DNS_NXDomain_Accept`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `Anti-Spoofing_Protection_UDP_Block`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `Anti-Spoofing_Protection_UDP_Accept`: `duration` → attack_duration_ms(int64), `protocol` → proto(int32), `dport` → dst_port(int32), `sport` → src_port(int32)
- `security_ips`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `security_app_ctl`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `security_proxy_filter`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `security_dns`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `security_virus`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `security_spam`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `security_webfilter`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `security_siteguard`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `security_cnc`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `security_df_sl`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `security_dlp`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `security_ddos`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `security_inspect`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `security_yara`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `traffic_allow`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `traffic_deny`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `traffic_blacklist`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `traffic_geoip`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `traffic_proto_anomaly`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `traffic_ztna`: `source_ip_country_code` → src_country(country), `destination_ip_country_code` → dst_country(country)
- `vmCallback`: `service_port` → dst_port(int32), `sid` → signature_id(int64)
- `agentResult`: `client_ip` → src_ip(ip)
- `redirect`: `client_ip` → src_ip(ip)
- `response`: `admin_ip` → src_ip(ip)
- `1001`: `service_port` → dst_port(int32)
- `856097488`: `DetectCount` → detect_pkts(int64)
- `eppV3Malware`: `file_size` → target_file_size(int64)

## 6. unmapped 목록

모듈별 `unmapped` 칸. 뜻을 원천 문서로 확인해 승격·경로만 매핑으로 옮기거나 그대로 둔다. (헤더)는 파서가 모듈 선택·장비 식별에 쓰는 칸이라 대개 그대로 둔다.

- `9010` (8개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `product_type`, `event_log_type`
- `Aips_Awareness_Asset` (11개): `leefversion` (헤더), `vendor`, `product`, `version` (헤더), `eventid`, `delimiter`, `device_id` (헤더), `host_alias`, `data.module`, `type`, `custom-data.module` (헤더)
- `Aips_Blacklist` (30개): `leefversion` (헤더), `vendor`, `product`, `version` (헤더), `eventid`, `delimiter`, `device_id` (헤더), `scateid`, `module`, `ether_type`, `src_service`, `dst_service`, `block_action`, `block_time`, `reaction`, `szone_group`, `szone_id`, `interface`, `segment`, `pktid`, `detour`, `ssl_decrypt`, `session_dir`, `logcompress`, `host_alias`, `icmp_type`, `icmp_code`, `virtual_id`, `localstime`, `localetime`
- `Aips_Event` (58개): `leefversion` (헤더), `vendor`, `product`, `version` (헤더), `eventid`, `delimiter`, `device_id` (헤더), `user_sid`, `scateid`, `module`, `ether_type`, `src_service`, `dst_service`, `block_action`, `block_time`, `reaction`, `szone_group`, `szone_id`, `interface`, `segment`, `pktid`, `detour`, `ssl_decrypt`, `session_dir`, `logcompress`, `payload`, `v_data`, `max_latency`, `avg_latency`, `oversig_hits`, `oversig_detects`, `oversig_rate`, `offset`, `patternsize`, `host_alias`, `file_name`, `file_size`, `file_content`, `icmp_type`, `icmp_code`, `origin_filename`, `file_reference`, `src_tep`, `dst_tep`, `http_code`, `virtual_id`, `localstime`, `localetime`, `http_ver`, `inner_sport`, `inner_dport`, `inner_proto`, `reassembled`, `reassembled_offset`, `reassembled_patternsize`, `cwe`, `capec`, `mitre_attack`
- `Aips_Framesize` (26개): `leefversion` (헤더), `vendor`, `product`, `version` (헤더), `eventid`, `delimiter`, `device_id` (헤더), `pktsize`, `frametype`, `rx_pkts`, `detect_pkts`, `block_pkts`, `allow_pkts`, `rx_pps`, `detect_pps`, `block_pps`, `allow_pps`, `rx_bytes`, `detect_bytes`, `block_bytes`, `allow_bytes`, `rx_bps`, `detect_bps`, `block_bps`, `allow_bps`, `host_alias`
- `Aips_Interface` (30개): `leefversion` (헤더), `vendor`, `product`, `version` (헤더), `eventid`, `delimiter`, `device_id` (헤더), `interface`, `detect_pkts`, `block_pkts`, `allow_pkts`, `rx_pps`, `detect_pps`, `block_pps`, `allow_pps`, `tx_pps`, `detect_bytes`, `block_bytes`, `allow_bytes`, `rx_bps`, `detect_bps`, `block_bps`, `allow_bps`, `tx_bps`, `host_alias`, `rx_drop_pkts`, `oversub_pkts`, `oversub_bytes`, `wq_drop_pkts`, `wq_drop_bytes`
- `Aips_Qos` (19개): `leefversion` (헤더), `vendor`, `product`, `version` (헤더), `eventid`, `delimiter`, `device_id` (헤더), `qosid`, `block_pkts`, `allow_pkts`, `rx_pps`, `block_pps`, `allow_pps`, `block_bytes`, `allow_bytes`, `rx_bps`, `block_bps`, `allow_bps`, `host_alias`
- `rt_interface` (96개): `leefversion` (헤더), `vendor`, `product`, `version` (헤더), `eventid`, `delimiter`, `device_id` (헤더), `if_id`, `rx_t_bp`, `rx_t_by`, `tx_t_bp`, `tx_t_by`, `detect_t_bp`, `detect_t_by`, `block_t_bp`, `block_t_by`, `tcp_rx_bp`, `tcp_rx_by`, `tcp_tx_bp`, `tcp_tx_by`, `tcp_detect_bp`, `tcp_detect_by`, `tcp_block_bp`, `tcp_block_by`, `udp_rx_bp`, `udp_rx_by`, `udp_tx_bp`, `udp_tx_by`, `udp_detect_bp`, `udp_detect_by`, `udp_block_bp`, `udp_block_by`, `icmp_rx_bp`, `icmp_rx_by`, `icmp_tx_bp`, `icmp_tx_by`, `icmp_detect_bp`, `icmp_detect_by`, `icmp_block_bp`, `icmp_block_by`, `etc_rx_bp`, `etc_rx_by`, `etc_tx_bp`, `etc_tx_by`, `etc_detect_bp`, `etc_detect_by`, `etc_block_bp`, `etc_block_by`, `rx_t_pp`, `rx_t_pk`, `tx_t_pp`, `tx_t_pk`, `detect_t_pp`, `detect_t_pk`, `block_t_pp`, `block_t_pk`, `tcp_rx_pp`, `tcp_rx_pk`, `tcp_tx_pp`, `tcp_tx_pk`, `tcp_detect_pp`, `tcp_detect_pk`, `tcp_block_pp`, `tcp_block_pk`, `udp_rx_pp`, `udp_rx_pk`, `udp_tx_pp`, `udp_tx_pk`, `udp_detect_pp`, `udp_detect_pk`, `udp_block_pp`, `udp_block_pk`, `icmp_rx_pp`, `icmp_rx_pk`, `icmp_tx_pp`, `icmp_tx_pk`, `icmp_detect_pp`, `icmp_detect_pk`, `icmp_block_pp`, `icmp_block_pk`, `etc_rx_pp`, `etc_rx_pk`, `etc_tx_pp`, `etc_tx_pk`, `etc_detect_pp`, `etc_detect_pk`, `etc_block_pp`, `etc_block_pk`, `max_bps`, `max_pps`, `attack_byte`, `byte_rate`, `attack_pkt`, `pkt_rate`, `if_error`, `if_drop`
- `Aips_Securityzone` (25개): `leefversion` (헤더), `vendor`, `product`, `version` (헤더), `eventid`, `delimiter`, `device_id` (헤더), `szone_group`, `rx_pkts`, `detect_pkts`, `block_pkts`, `allow_pkts`, `rx_pps`, `detect_pps`, `block_pps`, `allow_pps`, `rx_bytes`, `detect_bytes`, `block_bytes`, `allow_bytes`, `rx_bps`, `detect_bps`, `block_bps`, `allow_bps`, `host_alias`
- `Aips_Service` (26개): `leefversion` (헤더), `vendor`, `product`, `version` (헤더), `eventid`, `delimiter`, `device_id` (헤더), `session_dir`, `service`, `rx_pkts`, `detect_pkts`, `block_pkts`, `allow_pkts`, `rx_pps`, `detect_pps`, `block_pps`, `allow_pps`, `rx_bytes`, `detect_bytes`, `block_bytes`, `allow_bytes`, `rx_bps`, `detect_bps`, `block_bps`, `allow_bps`, `host_alias`
- `Aips_Signature_Load` (36개): `leefversion` (헤더), `vendor`, `product`, `version` (헤더), `eventid`, `delimiter`, `device_id` (헤더), `scateid`, `module`, `ether_type`, `dst_service`, `src_service`, `block_action`, `block_time`, `reaction`, `szone_id`, `szone_group`, `interface`, `segment`, `pktid`, `detour`, `ssl_decrypt`, `session_dir`, `logcompress`, `payload`, `v_data`, `max_latency`, `avg_latency`, `oversig_hits`, `oversig_detects`, `oversig_rate`, `offset`, `patternsize`, `host_alias`, `localstime`, `localetime`
- `Aips_System_Event` (25개): `leefversion` (헤더), `vendor`, `product`, `version` (헤더), `eventid`, `delimiter`, `device_id` (헤더), `admin_level`, `system_ip`, `category`, `subcategory`, `event_subject`, `event_detail`, `pname`, `pid`, `cpu_usage`, `dp_usage`, `mem_byte_resource`, `mem_usage`, `mem_byte_used`, `disk_resource`, `disk_usage`, `thread_count`, `alert_id`, `host_alias`
- `Aips_System_Monitor` (29개): `leefversion` (헤더), `vendor`, `product`, `header.version` (헤더), `eventid`, `delimiter`, `data.version`, `device_ip`, `total_rx_bps`, `total_rx_pps`, `total_tx_bps`, `total_tx_pps`, `device_model`, `cpu_type`, `mem_size`, `cf_size`, `hdd_size`, `power_status`, `nif_status`, `ha_status`, `ha_nif_status`, `heartbeat_status`, `cpu_status`, `mem_status`, `disk_status`, `inst_code`, `subnethost_cnt`, `serial_number`, `host_alias`
- `Aips_System_Resource` (70개): `leefversion` (헤더), `vendor`, `product`, `version` (헤더), `eventid`, `delimiter`, `device_id` (헤더), `admin_level`, `system_ip`, `category`, `subcategory`, `event_subject`, `event_detail`, `pname`, `pid`, `dp_usage`, `mem_byte_resource`, `mem_byte_used`, `disk_resource`, `thread_count`, `cpu0`, `cpu1`, `cpu2`, `cpu3`, `cpu4`, `cpu5`, `cpu6`, `cpu7`, `cpu8`, `cpu9`, `cpu10`, `cpu11`, `cpu12`, `cpu13`, `cpu14`, `cpu15`, `cpu16`, `cpu17`, `cpu18`, `cpu19`, `cpu20`, `cpu21`, `cpu22`, `cpu23`, `cpu24`, `cpu25`, `cpu26`, `cpu27`, `cpu28`, `cpu29`, `cpu30`, `cpu31`, `cpu32`, `cpu33`, `cpu34`, `cpu35`, `cpu36`, `cpu37`, `cpu38`, `cpu39`, `cpu40`, `cpu41`, `cpu42`, `cpu43`, `cpu44`, `cpu45`, `cpu46`, `cpu47`, `dp_count`, `host_alias`
- `dpxEvent` (13개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `module_name`, `user_type`, `alert_id`, `zone_name`, `zone_type`, `summary_type`, `user_addr`
- `dpxStatus` (29개): `header.version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `module_name`, `in_data`, `out_data`, `in_pkt`, `out_pkt`, `sync_mode`, `data.version`, `device_model`, `dpx_mode`, `power_status`, `dp0_core`, `dp1_core`, `cp_core`, `cpu_temperature`, `psu_upper`, `psu_lower`, `fan_left`, `fan_center`, `fan_right`, `fan_etc_0`, `fan_count`, `proxy0_core`, `proxy1_core`
- `physicalPort` (20개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `nif_total`, `nif_status`, `rx_total_bytes`, `rx_total_pkts`, `rx_drop_pkts`, `rx_error_pkts`, `rx_jumbo_pkts`, `tx_total_bytes`, `tx_total_pkts`, `tx_drop_pkts`, `tx_error_pkts`, `tx_jumbo_pkts`, `use`, `bypass`
- `bridgePort` (79개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `nif_total`, `in_rx_tcp_bytes`, `in_rx_udp_bytes`, `in_rx_icmp_bytes`, `in_rx_icmpv6_bytes`, `in_rx_etc_bytes`, `in_rx_total_bytes`, `in_rx_tcp_pkts`, `in_rx_udp_pkts`, `in_rx_icmp_pkts`, `in_rx_icmpv6_pkts`, `in_rx_etc_pkts`, `in_rx_total_pkts`, `in_tx_tcp_bytes`, `in_tx_udp_bytes`, `in_tx_icmp_bytes`, `in_tx_icmpv6_bytes`, `in_tx_etc_bytes`, `in_tx_total_bytes`, `in_tx_tcp_pkts`, `in_tx_udp_pkts`, `in_tx_icmp_pkts`, `in_tx_icmpv6_pkts`, `in_tx_etc_pkts`, `in_tx_total_pkts`, `in_drop_tcp_bytes`, `in_drop_udp_bytes`, `in_drop_icmp_bytes`, `in_drop_icmpv6_bytes`, `in_drop_etc_bytes`, `in_drop_total_bytes`, `in_drop_tcp_pkts`, `in_drop_udp_pkts`, `in_drop_icmp_pkts`, `in_drop_icmpv6_pkts`, `in_drop_etc_pkts`, `in_drop_total_pkts`, `out_rx_tcp_bytes`, `out_rx_udp_bytes`, `out_rx_icmp_bytes`, `out_rx_icmpv6_bytes`, `out_rx_etc_bytes`, `out_rx_total_bytes`, `out_rx_tcp_pkts`, `out_rx_udp_pkts`, `out_rx_icmp_pkts`, `out_rx_icmpv6_pkts`, `out_rx_etc_pkts`, `out_rx_total_pkts`, `out_tx_tcp_bytes`, `out_tx_udp_bytes`, `out_tx_icmp_bytes`, `out_tx_icmpv6_bytes`, `out_tx_etc_bytes`, `out_tx_total_bytes`, `out_tx_tcp_pkts`, `out_tx_udp_pkts`, `out_tx_icmp_pkts`, `out_tx_icmpv6_pkts`, `out_tx_etc_pkts`, `out_tx_total_pkts`, `out_drop_tcp_bytes`, `out_drop_udp_bytes`, `out_drop_icmp_bytes`, `out_drop_icmpv6_bytes`, `out_drop_etc_bytes`, `out_drop_total_bytes`, `out_drop_tcp_pkts`, `out_drop_udp_pkts`, `out_drop_icmp_pkts`, `out_drop_icmp6_pkts`, `out_drop_etc_pkts`, `out_drop_total_pkts`
- `dpxIps` (30개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `pkt_len`, `module_name`, `nif`, `eth_proto`, `vlanid`, `status`, `slice_seconds`, `threshold_packets`, `threshold_bytes`, `zone_type`, `summary_type`, `real_sip`, `threshold_requests`, `rx_traffic_info`, `parent_ruleid`, `offset`, `pattern_size`, `payload`, `method`, `host`, `user_agent`, `referer`, `log_seq`, `filter_type`
- `Untrusted_Traffic_Block` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_packets`, `drop_bytes`, `summary_type`, `direction`
- `Network_Protection_Block` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_packets`, `drop_bytes`, `summary_type`, `direction`
- `Anti-Spoofing_Protection_TCP_Block` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_packets`, `drop_bytes`, `summary_type`, `direction`
- `Anti-Spoofing_Protection_TCP_Auth` (11개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `connection_count`, `data.expire_time`, `data.expire_time@15`, `summary_type`, `direction`
- `HTTP_Access_Authentication_Block` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_packets`, `drop_bytes`, `summary_type`, `direction`
- `HTTP_Access_Authentication_Auth` (11개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `connection_count`, `data.expire_time`, `data.expire_time@15`, `summary_type`, `direction`
- `Stateful_Packet_Inspection_Block` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_packets`, `drop_bytes`, `summary_type`, `direction`
- `System_Quarantine_Block` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_packets`, `drop_bytes`, `summary_type`, `direction`
- `Rate_Limit_by_QoS_Block` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_packets`, `drop_bytes`, `summary_type`, `direction`
- `Unauthorized_IP_Block` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_packets`, `drop_bytes`, `summary_type`, `direction`
- `Threshold-based_Protection_DDOS_Block` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_packets`, `drop_bytes`, `summary_type`, `direction`
- `Segment_Protection_Status` (9개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `ip`, `mask`, `rate_limit`
- `Attack_Start` (7개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `summary_type`
- `Attack_End` (7개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `summary_type`
- `Filtering_Exceptions_Accept` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `allow_packets`, `allow_bytes`, `summary_type`, `direction`
- `Global_Untrusted_Traffic_Block` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_packets`, `drop_bytes`, `summary_type`, `direction`
- `Global_Filtering_Exceptions_Accept` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `allow_packets`, `allow_bytes`, `summary_type`, `direction`
- `Anti-Spoofing_Protection_DNS_Block` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_packets`, `drop_bytes`, `summary_type`, `direction`
- `Anti-Spoofing_Protection_DNS_Auth` (11개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `connection_count`, `data.expire_time`, `data.expire_time@15`, `summary_type`, `direction`
- `Global System Quarantine_Block` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_packets`, `drop_bytes`, `summary_type`, `direction`
- `Global_GeoIP_Filter_Block` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_packets`, `drop_bytes`, `summary_type`, `direction`
- `Global_Protocol_Anomaly_Block` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_packets`, `drop_bytes`, `summary_type`, `direction`
- `GeoIP_Filter_Block` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_packets`, `drop_bytes`, `summary_type`, `direction`
- `GeoIP_Filter_Status` (31개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_tcp_pkts`, `drop_tcp_bytes`, `drop_udp_pkts`, `drop_udp_bytes`, `drop_icmp_pkts`, `drop_icmp_bytes`, `drop_icmpv6_pkts`, `drop_icmpv6_bytes`, `drop_etc_pkts`, `drop_etc_bytes`, `drop_total_pkts`, `drop_total_bytes`, `attack_id`, `allow_tcp_pkts`, `allow_tcp_bytes`, `allow_udp_pkts`, `allow_udp_bytes`, `allow_icmp_pkts`, `allow_icmp_bytes`, `allow_icmpv6_pkts`, `allow_icmpv6_bytes`, `allow_etc_pkts`, `allow_etc_bytes`, `allow_total_pkts`, `allow_total_bytes`
- `Untrusted_Traffic_Status` (19개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_tcp_pkts`, `drop_tcp_bytes`, `drop_udp_pkts`, `drop_udp_bytes`, `drop_icmp_pkts`, `drop_icmp_bytes`, `drop_icmpv6_pkts`, `drop_icmpv6_bytes`, `drop_etc_pkts`, `drop_etc_bytes`, `drop_total_pkts`, `drop_total_bytes`, `attack_id`
- `System_Quarantine_Status` (19개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_tcp_pkts`, `drop_tcp_bytes`, `drop_udp_pkts`, `drop_udp_bytes`, `drop_icmp_pkts`, `drop_icmp_bytes`, `drop_icmpv6_pkts`, `drop_icmpv6_bytes`, `drop_etc_pkts`, `drop_etc_bytes`, `drop_total_pkts`, `drop_total_bytes`, `attack_id`
- `Global_Protocol_Anomaly_Status` (31개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_tcp_pkts`, `drop_tcp_bytes`, `drop_udp_pkts`, `drop_udp_bytes`, `drop_icmp_pkts`, `drop_icmp_bytes`, `drop_icmpv6_pkts`, `drop_icmpv6_bytes`, `drop_etc_pkts`, `drop_etc_bytes`, `drop_total_pkts`, `drop_total_bytes`, `attack_id`, `allow_tcp_pkts`, `allow_tcp_bytes`, `allow_udp_pkts`, `allow_udp_bytes`, `allow_icmp_pkts`, `allow_icmp_bytes`, `allow_icmpv6_pkts`, `allow_icmpv6_bytes`, `allow_etc_pkts`, `allow_etc_bytes`, `allow_total_pkts`, `allow_total_bytes`
- `Anti-Spoofing_Protection_TCP_Status` (9개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `block_session`, `allow_session`, `attack_id`
- `Anti-Spoofing_Protection_DNS_Status` (13개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_tcp_pkts`, `allow_tcp_pkts`, `drop_udp_pkts`, `allow_udp_pkts`, `drop_total_pkts`, `allow_total_pkts`, `attack_id`
- `HTTP_Access_Authentication_Status` (9개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `block_session`, `allow_session`, `attack_id`
- `Network_Protection_Status` (31개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_tcp_pkts`, `drop_tcp_bytes`, `drop_udp_pkts`, `drop_udp_bytes`, `drop_icmp_pkts`, `drop_icmp_bytes`, `drop_icmpv6_pkts`, `drop_icmpv6_bytes`, `drop_etc_pkts`, `drop_etc_bytes`, `drop_total_pkts`, `drop_total_bytes`, `allow_tcp_pkts`, `allow_tcp_bytes`, `allow_udp_pkts`, `allow_udp_bytes`, `allow_icmp_pkts`, `allow_icmp_bytes`, `allow_icmpv6_pkts`, `allow_icmpv6_bytes`, `allow_etc_pkts`, `allow_etc_bytes`, `allow_total_pkts`, `allow_total_bytes`, `attack_id`
- `Unauthorized_IP_Status` (31개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_tcp_pkts`, `drop_tcp_bytes`, `drop_udp_pkts`, `drop_udp_bytes`, `drop_icmp_pkts`, `drop_icmp_bytes`, `drop_icmpv6_pkts`, `drop_icmpv6_bytes`, `drop_etc_pkts`, `drop_etc_bytes`, `drop_total_pkts`, `drop_total_bytes`, `allow_tcp_pkts`, `allow_tcp_bytes`, `allow_udp_pkts`, `allow_udp_bytes`, `allow_icmp_pkts`, `allow_icmp_bytes`, `allow_icmpv6_pkts`, `allow_icmpv6_bytes`, `allow_etc_pkts`, `allow_etc_bytes`, `allow_total_pkts`, `allow_total_bytes`, `attack_id`
- `Stateful_Packet_Inspection_Status` (9개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_tcp_pkts`, `allow_tcp_pkts`, `attack_id`
- `Stateful_Packet_Inspection` (12개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_tcp_pkts`, `drop_tcp_bytes`, `allow_tcp_pkts`, `allow_tcp_bytes`, `filter_status`, `summary_type`
- `TCP_Session_Limit` (12개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_tcp_pkts`, `drop_tcp_bytes`, `allow_tcp_pkts`, `allow_tcp_bytes`, `filter_status`, `summary_type`
- `Threshold-based_Protection_DDoS_Status` (19개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_tcp_pkts`, `drop_tcp_bytes`, `drop_udp_pkts`, `drop_udp_bytes`, `drop_icmp_pkts`, `drop_icmp_bytes`, `drop_icmpv6_pkts`, `drop_icmpv6_bytes`, `drop_etc_pkts`, `drop_etc_bytes`, `drop_total_pkts`, `drop_total_bytes`, `attack_id`
- `Threshold-based_Protection_DoS_Status` (31개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_tcp_pkts`, `drop_tcp_bytes`, `drop_udp_pkts`, `drop_udp_bytes`, `drop_icmp_pkts`, `drop_icmp_bytes`, `drop_icmpv6_pkts`, `drop_icmpv6_bytes`, `drop_etc_pkts`, `drop_etc_bytes`, `drop_total_pkts`, `drop_total_bytes`, `allow_tcp_pkts`, `allow_tcp_bytes`, `allow_udp_pkts`, `allow_udp_bytes`, `allow_icmp_pkts`, `allow_icmp_bytes`, `allow_icmpv6_pkts`, `allow_icmpv6_bytes`, `allow_etc_pkts`, `allow_etc_bytes`, `allow_total_pkts`, `allow_total_bytes`, `attack_id`
- `Threshold-based_Protection_Anomaly_Status` (31개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_tcp_pkts`, `drop_tcp_bytes`, `drop_udp_pkts`, `drop_udp_bytes`, `drop_icmp_pkts`, `drop_icmp_bytes`, `drop_icmpv6_pkts`, `drop_icmpv6_bytes`, `drop_etc_pkts`, `drop_etc_bytes`, `drop_total_pkts`, `drop_total_bytes`, `allow_tcp_pkts`, `allow_tcp_bytes`, `allow_udp_pkts`, `allow_udp_bytes`, `allow_icmp_pkts`, `allow_icmp_bytes`, `allow_icmpv6_pkts`, `allow_icmpv6_bytes`, `allow_etc_pkts`, `allow_etc_bytes`, `allow_total_pkts`, `allow_total_bytes`, `attack_id`
- `Threshold-based_Protection_Scan_Status` (31개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_tcp_pkts`, `drop_tcp_bytes`, `drop_udp_pkts`, `drop_udp_bytes`, `drop_icmp_pkts`, `drop_icmp_bytes`, `drop_icmpv6_pkts`, `drop_icmpv6_bytes`, `drop_etc_pkts`, `drop_etc_bytes`, `drop_total_pkts`, `drop_total_bytes`, `allow_tcp_pkts`, `allow_tcp_bytes`, `allow_udp_pkts`, `allow_udp_bytes`, `allow_icmp_pkts`, `allow_icmp_bytes`, `allow_icmpv6_pkts`, `allow_icmpv6_bytes`, `allow_etc_pkts`, `allow_etc_bytes`, `allow_total_pkts`, `allow_total_bytes`, `attack_id`
- `Signature-based_Protection_Status` (19개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_tcp_pkts`, `drop_tcp_bytes`, `drop_udp_pkts`, `drop_udp_bytes`, `drop_icmp_pkts`, `drop_icmp_bytes`, `drop_icmpv6_pkts`, `drop_icmpv6_bytes`, `drop_etc_pkts`, `drop_etc_bytes`, `drop_total_pkts`, `drop_total_bytes`, `attack_id`
- `Rate_Limit_by_QoS_Status` (31개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_tcp_pkts`, `drop_tcp_bytes`, `drop_udp_pkts`, `drop_udp_bytes`, `drop_icmp_pkts`, `drop_icmp_bytes`, `drop_icmpv6_pkts`, `drop_icmpv6_bytes`, `drop_etc_pkts`, `drop_etc_bytes`, `drop_total_pkts`, `drop_total_bytes`, `allow_tcp_pkts`, `allow_tcp_bytes`, `allow_udp_pkts`, `allow_udp_bytes`, `allow_icmp_pkts`, `allow_icmp_bytes`, `allow_icmpv6_pkts`, `allow_icmpv6_bytes`, `allow_etc_pkts`, `allow_etc_bytes`, `allow_total_pkts`, `allow_total_bytes`, `attack_id`
- `Anti-Spoofing_Protection_DNS_NXDomain_Status` (13개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_tcp_pkts`, `allow_tcp_pkts`, `drop_udp_pkts`, `allow_udp_pkts`, `drop_total_pkts`, `allow_total_pkts`, `attack_id`
- `Anti-Spoofing_Protection_DNS_NXDomain_Block` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_packets`, `drop_bytes`, `summary_type`, `direction`
- `Anti-Spoofing_Protection_DNS_NXDomain_Accept` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `allow_packets`, `allow_bytes`, `summary_type`, `direction`
- `Anti-Spoofing_Protection_UDP_Status` (9개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_udp_pkts`, `allow_udp_pkts`, `attack_id`
- `Anti-Spoofing_Protection_UDP_Block` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_packets`, `drop_bytes`, `summary_type`, `direction`
- `Anti-Spoofing_Protection_UDP_Accept` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `allow_packets`, `allow_bytes`, `summary_type`, `direction`
- `Threshold-based_Protection_DrDoS_Status` (31개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `drop_tcp_pkts`, `drop_tcp_bytes`, `drop_udp_pkts`, `drop_udp_bytes`, `drop_icmp_pkts`, `drop_icmp_bytes`, `drop_icmpv6_pkts`, `drop_icmpv6_bytes`, `drop_etc_pkts`, `drop_etc_bytes`, `drop_total_pkts`, `drop_total_bytes`, `allow_tcp_pkts`, `allow_tcp_bytes`, `allow_udp_pkts`, `allow_udp_bytes`, `allow_icmp_pkts`, `allow_icmp_bytes`, `allow_icmpv6_pkts`, `allow_icmpv6_bytes`, `allow_etc_pkts`, `allow_etc_bytes`, `allow_total_pkts`, `allow_total_bytes`, `attack_id`
- `NMS_Alarm` (10개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `device_code`, `device_sequence`, `omc_id`, `device_location`
- `NMS_Performance_Data` (9개): `version` (헤더), `encrypt` (헤더), `type` (헤더), `count` (헤더), `id` (헤더), `module_id` (헤더), `device_code`, `device_sequence`, `omc_id`
- `system_admin` (10개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `alert_id`, `db_id`, `db_name`, `interface`, `csc_institution_code`, `institution_code`
- `system_info` (10개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `alert_id`, `db_id`, `db_name`, `interface`, `csc_institution_code`, `institution_code`
- `ipsec_vpn_state` (7개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `type`, `result`, `remote_id`
- `ssl_vpn_authentication` (18개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `account_locked`, `login_state`, `last_login_logout_time`, `static_enable`, `allow_login_schedule_object`, `auth_profile`, `user_profile`, `user_edit_enable`, `device_information_collect_enable`, `device_profile_name`, `auto_logout_enable`, `tunnel_type_enable`, `allow_concurrent_login_enable`, `location_profile`
- `ssl_vpn_connection` (9개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `rx_bytes`, `tx_bytes`, `tunnel_ip_address`, `login_state`, `last_login_logout_time`
- `lw_vpn_state` (8개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `type`, `result`, `initiator_id`, `responder_id`
- `ssl_vpn_event` (6개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `type`, `client_address`
- `security_ips` (24개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `service`, `vlan_id`, `tx_interface`, `rx_interface`, `ethernet_protocol`, `packet_ownership`, `offset`, `pattern_size`, `payload`, `packet_frame_size`, `header_size`, `profile_id`, `category_id`, `csc_institution_code`, `log_id`, `ips_threat_id`, `institution_code`, `csc_institution_name`, `csc_equipment_code`, `csc_equipment_ip`
- `security_app_ctl` (20개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `service`, `packet ownership`, `offset`, `pattern size`, `payload`, `packet_frame_size`, `profile_id`, `application_id`, `application_name`, `application_tag`, `application_technology`, `application_country_code`, `application_category`, `csc_institution_code`, `log_id`, `institution_code`
- `security_proxy_filter` (9개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `ip_address_version`, `association_session_id`, `service`, `protocol_type`, `csc_institution_code`
- `security_dns` (10개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `ip_address_version`, `association_session_id`, `service`, `detect_type`, `proxy`, `csc_institution_code`
- `security_virus` (17개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `ip_address_version`, `association_session_id`, `service`, `detect_type`, `direction`, `profile_name`, `email_subject`, `email_from_address`, `email_to_address`, `protocol_type`, `url`, `mds_severity`, `csc_institution_code`
- `security_spam` (15개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `ip_address_version`, `association_session_id`, `service`, `detect_type`, `email_subject`, `email_from_address`, `email_to_address`, `email_size`, `send_spamlog`, `protocol_type`, `csc_institution_code`
- `security_webfilter` (11개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `ip_address_version`, `association_session_id`, `service`, `hcip`, `detect_type`, `protocol_type`, `csc_institution_code`
- `security_siteguard` (10개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `ip_address_version`, `association_session_id`, `service`, `detect_type`, `protocol_type`, `csc_institution_code`
- `security_cnc` (21개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `ip_address_version`, `association_session_id`, `service`, `profile_id`, `risk_score_db`, `risk_score_user`, `risk_action_user`, `diffusion_score_db`, `diffusion_score_user`, `diffusion_action_user`, `accuracy_score_db`, `accuracy_score_user`, `accuracy_action_user`, `risk`, `diffusion`, `accuracy`, `csc_institution_code`
- `security_df_sl` (11개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `ip_address_version`, `association_session_id`, `service`, `protocol_type`, `mds_server_ip_address`, `send_result`, `csc_institution_code`
- `security_dlp` (19개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `ip_address_version`, `association_session_id`, `service`, `detect_string`, `detect_type`, `file_name`, `file_type`, `email_subject`, `email_from_address`, `email_to_address`, `protocol_type`, `content`, `ftp_user`, `csc_institution_code`, `file_uid`
- `security_ddos` (18개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `service`, `vlan_id`, `rx_interface`, `tx_interface`, `packet ownership`, `payload`, `packet_frame_size`, `profile_id`, `category_id`, `ddos_policy_id`, `ddos_policy_name`, `csc_institution_code`, `log_id`, `institution_code`
- `security_inspect` (18개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `ip_address_version`, `association_session_id`, `service`, `file_name`, `file_type`, `protocol_type`, `inspect_severity`, `inspect_address`, `inspect_send_type`, `inspect_submission_id`, `sha256_hash`, `inspect_api_result`, `inspect_api_reason`, `csc_institution_code`
- `security_yara` (18개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `service`, `profile_id`, `category_id`, `file_name`, `file_type`, `file_size`, `email_subject`, `email_from_address`, `email_to_address`, `email_size`, `protocol_type`, `md5`, `csc_institution_code`, `institution_code`
- `stat_monitor` (56개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `version`, `device_ip`, `total_rx_bps`, `total_rx_pps`, `total_tx_bps`, `total_tx_pps`, `vpn_rx_bps`, `vpn_rx_pps`, `vpn_tx_bps`, `vpn_tx_pps`, `vpn_tunnel`, `fw_allow_bytes`, `fw_allow_pkts`, `fw_deny_bytes`, `fw_deny_pkts`, `device_model`, `cpu_type`, `mem_size`, `cf_size`, `hdd_size`, `power_status`, `nif_status`, `ha_status`, `ha_nif_status`, `line_status`, `vpn_status`, `heartbeat_status`, `cpu_status`, `mem_status`, `disk_status`, `session_status`, `csc_institution_code`, `dr_name`, `dr_ip`, `vpn_total_tunnel`, `serial_number`, `tcp_rx_bps`, `tcp_rx_pps`, `tcp_tx_bps`, `tcp_tx_pps`, `udp_rx_bps`, `udp_rx_pps`, `udp_tx_bps`, `udp_tx_pps`, `icmp_rx_bps`, `icmp_rx_pps`, `icmp_tx_bps`, `icmp_tx_pps`, `other_rx_bps`, `other_rx_pps`, `other_tx_bps`, `other_tx_pps`
- `stat_system` (9개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `cpu_count`, `cpu_temperature_per`, `cpu_usage_per`, `fan_count`, `fan_rpm_per`
- `stat_process` (6개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `process_id`, `process_name`
- `stat_interface` (51개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `type`, `vlan_id`, `rx_errors`, `rx_dropped`, `tx_errors`, `tx_dropped`, `collisions`, `tcp_rx_bytes`, `tcp_rx_pkts`, `tcp_tx_bytes`, `tcp_tx_pkts`, `tcp_rx_bps`, `tcp_rx_pps`, `tcp_tx_bps`, `tcp_tx_pps`, `udp_rx_bytes`, `udp_rx_pkts`, `udp_tx_bytes`, `udp_tx_pkts`, `udp_rx_bps`, `udp_rx_pps`, `udp_tx_bps`, `udp_tx_pps`, `icmp_rx_bytes`, `icmp_rx_pkts`, `icmp_tx_bytes`, `icmp_tx_pkts`, `icmp_rx_bps`, `icmp_rx_pps`, `icmp_tx_bps`, `icmp_tx_pps`, `other_rx_bytes`, `other_rx_pkts`, `other_tx_bytes`, `other_tx_pkts`, `other_rx_bps`, `other_rx_pps`, `other_tx_bps`, `other_tx_pps`, `total_rx_bytes`, `total_rx_pkts`, `total_tx_bytes`, `total_tx_pkts`, `total_rx_bps`, `total_rx_pps`, `total_tx_bps`, `total_tx_pps`
- `stat_policy_traffic` (9개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `policy_type`, `rx_bytes`, `rx_pkts`, `tx_bytes`, `tx_pkts`
- `stat_ha_traffic` (22개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `ctsp_interface`, `divert_interface`, `ctsp_rx_bytes`, `ctsp_rx_pkts`, `ctsp_tx_bytes`, `ctsp_tx_pkts`, `divert_rx_bytes`, `divert_rx_pkts`, `divert_tx_bytes`, `divert_tx_pkts`, `ctsp_rx_bps`, `ctsp_rx_pps`, `ctsp_tx_bps`, `ctsp_tx_pps`, `divert_rx_bps`, `divert_rx_pps`, `divert_tx_bps`, `divert_tx_pps`
- `stat_allow_deny_traffic` (8개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `allow_bytes`, `allow_pkts`, `deny_bytes`, `deny_pkts`
- `stat_vlan_id_traffic` (9개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `vlan_id`, `allow_bytes`, `allow_pkts`, `deny_bytes`, `deny_pkts`
- `stat_ipsec_traffic` (18개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `tunnel_id`, `tunnel_name`, `inbound_spi`, `outbound_spi`, `local_gateway`, `remote_gateway`, `inc_rx_bytes`, `inc_rx_pkts`, `inc_tx_bytes`, `inc_tx_pkts`, `rx_bps`, `rx_pps`, `tx_bps`, `tx_pps`
- `stat_ipsec_tunnel` (6개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `active_tunnel_count`, `inactive_tunnel_count`
- `stat_ssl_tunnel` (6개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `tun_interface`, `active_tunnel_count`
- `stat_sdwan_traffic` (9개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `sdwan_profile_name`, `sdwan_member_interface`, `latency`, `jitter`, `packet_loss`
- `stat_hitcount` (9개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `reverse`, `hitcount`, `create_time`, `last_update_time`, `last_use_time`
- `stat_lw_traffic` (7개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `remote_lwvpn_device_id`, `remote_gateway_public_key`, `remote_gateway_ip`
- `stat_lw_tunnel` (6개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `active_initiator_count`, `active_responder_count`
- `traffic_allow` (71개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `session_action`, `ip_address_version`, `association_session_id`, `nat_id`, `source_cloud_name`, `source_nat_country_code`, `destination_cloud_name`, `destination_nat_country_code`, `peer_tx_pkts`, `peer_rx_pkts`, `peer_tx_bytes`, `peer_rx_bytes`, `total_tx_pkts`, `total_rx_pkts`, `total_tx_bytes`, `total_rx_bytes`, `application_pkts`, `application_bytes`, `application_tx_pkts`, `application_rx_pkts`, `application_tx_bytes`, `application_rx_bytes`, `direction`, `tcp_flag_id`, `state_id`, `state`, `inbound_spi`, `outbound_spi`, `proxy_session_type`, `ssl_vpn_status`, `csc_institution_code`, `sdwan_policy_id`, `sdwan_policy_interface`, `ztna_device_name`, `ztna_device_serial_number`, `ztna_manager_name`, `ztna_server_name`, `ztna_obj`, `ztna_os_type`, `detect_information`, `ddos_policy_id`, `ddos_policy_name`, `ddos_filter_name`, `profile_name`, `signature_id`, `profile_id`, `application_id`, `user_obj_id`, `source_domain_id`, `destination_domain_id`, `source_geo_ip_id`, `destination_geo_ip_id`, `ztna_obj_id`, `ztna_server_id`, `ddos_filter_id`, `source_cloud_id`, `destination_cloud_id`, `pol_reverse`, `applog_id`, `ssl_pol_id`, `institution_code`, `source_country_type`, `destination_country_type`, `source_external_feed`, `destination_external_feed`, `source_external_feed_id`, `destination_external_feed_id`
- `traffic_deny` (62개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `ip_address_version`, `association_session_id`, `nat_id`, `source_cloud_name`, `source_nat_country_code`, `destination_cloud_name`, `destination_nat_country_code`, `peer_tx_pkts`, `peer_rx_pkts`, `peer_tx_bytes`, `peer_rx_bytes`, `total_tx_pkts`, `total_rx_pkts`, `total_tx_bytes`, `total_rx_bytes`, `application_pkts`, `application_bytes`, `application_tx_pkts`, `application_rx_pkts`, `application_tx_bytes`, `application_rx_bytes`, `direction`, `tcp_flag_id`, `state_id`, `state`, `inbound_spi`, `outbound_spi`, `ssl_vpn_status`, `csc_institution_code`, `sdwan_policy_id`, `sdwan_policy_interface`, `detect_information`, `ddos_policy_id`, `ddos_policy_name`, `ddos_filter_name`, `profile_name`, `signature_id`, `block_reason`, `profile_id`, `application_id`, `user_obj_id`, `source_domain_id`, `destination_domain_id`, `source_geo_ip_id`, `destination_geo_ip_id`, `ddos_filter_id`, `source_cloud_id`, `destination_cloud_id`, `pol_reverse`, `applog_id`, `ssl_pol_id`, `institution_code`, `source_country_type`, `destination_country_type`, `source_external_feed`, `destination_external_feed`, `source_external_feed_id`, `destination_external_feed_id`
- `traffic_blacklist` (37개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `ip_address_version`, `association_session_id`, `source_cloud_name`, `destination_cloud_name`, `peer_tx_pkts`, `peer_rx_pkts`, `peer_tx_bytes`, `peer_rx_bytes`, `total_tx_pkts`, `total_rx_pkts`, `total_tx_bytes`, `total_rx_bytes`, `direction`, `tcp_flag_id`, `state_id`, `state`, `blacklist_block_function`, `blacklist_block_type`, `blacklist_id`, `blacklist_action`, `profile_name`, `signature_id`, `block_reason`, `profile_id`, `nat_id`, `source_nat_country_code`, `destination_nat_country_code`, `source_country_type`, `destination_country_type`, `source_external_feed`, `destination_external_feed`, `source_external_feed_id`, `destination_external_feed_id`
- `traffic_geoip` (24개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `ip_address_version`, `association_session_id`, `nat_id`, `source_cloud_name`, `source_nat_country_code`, `destination_cloud_name`, `destination_nat_country_code`, `peer_tx_pkts`, `peer_rx_pkts`, `peer_tx_bytes`, `peer_rx_bytes`, `total_tx_pkts`, `total_rx_pkts`, `total_tx_bytes`, `total_rx_bytes`, `geo_ip_direction`, `source_geo_ip_id`, `destination_geo_ip_id`, `source_country_type`, `destination_country_type`
- `traffic_ipmac` (12개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `peer_tx_pkts`, `peer_rx_pkts`, `peer_tx_bytes`, `peer_rx_bytes`, `total_tx_pkts`, `total_rx_pkts`, `total_tx_bytes`, `total_rx_bytes`
- `traffic_proto_anomaly` (16개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `ip_address_version`, `association_session_id`, `peer_tx_pkts`, `peer_rx_pkts`, `peer_tx_bytes`, `peer_rx_bytes`, `total_tx_pkts`, `total_rx_pkts`, `total_tx_bytes`, `total_rx_bytes`, `source_country_type`, `destination_country_type`
- `traffic_ztna` (14개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `protocol_type`, `ztna_server_host_name`, `ztna_server_url`, `ztna_server_port`, `ztna_device_name`, `ztna_device_serial_number`, `ztna_server_ip_address`, `ztna_server_name`, `ztna_obj`, `csc_institution_code`
- `traffic_ztna_event` (10개): `host_id` (헤더), `vs_uid`, `vs_name`, `module_flag` (헤더), `type`, `ztna_gateway_id`, `ztna_manager_id`, `ztna_device_serial_number`, `ztna_profile`, `ztna_device_name`
- `mdsEvent` (8개): `leefversion` (헤더), `vendor` (헤더), `product` (헤더), `version` (헤더), `eventid`, `delimiter` (헤더), `device_id`, `account_id`
- `sys_status` (18개): `leefversion` (헤더), `vendor` (헤더), `product` (헤더), `version` (헤더), `eventid`, `delimiter` (헤더), `device_id`, `db`, `traffic`, `quarantine`, `static_engine_version`, `static_engine_date`, `dyn_engine_version`, `dyn_engine_date`, `vm_ready`, `vm_running`, `vm_error`, `vm_queue`
- `vmCallback` (15개): `leefversion` (헤더), `vendor` (헤더), `product` (헤더), `version` (헤더), `eventid`, `delimiter` (헤더), `device_id`, `sensor_event_id`, `obj_id`, `attacker`, `attacker_domain`, `vm_detect_type`, `analysis_type`, `cnc_type`, `info_path`
- `agentQuarantine` (14개): `leefversion` (헤더), `vendor` (헤더), `product` (헤더), `version` (헤더), `eventid`, `delimiter` (헤더), `device_id`, `job_id`, `client_id`, `cmd_type`, `file_path`, `result`, `file_hash`, `result_code`
- `agentStatus` (11개): `leefversion` (헤더), `vendor` (헤더), `product` (헤더), `version` (헤더), `eventid`, `delimiter` (헤더), `device_id`, `client_id`, `agent_ip`, `agent_hostname`, `hd_ip`
- `agentResult` (12개): `leefversion` (헤더), `vendor` (헤더), `product` (헤더), `version` (헤더), `eventid`, `delimiter` (헤더), `device_id`, `job_id`, `client_id`, `cmd_type`, `result`, `result_code`
- `redirect` (9개): `leefversion` (헤더), `vendor` (헤더), `product` (헤더), `version` (헤더), `eventid`, `delimiter` (헤더), `device_id`, `orig_url`, `redirect_url`
- `response` (20개): `leefversion` (헤더), `vendor` (헤더), `product` (헤더), `version` (헤더), `eventid`, `delimiter` (헤더), `device_id`, `sensor_event_id`, `my_id`, `target`, `agent_ip`, `act_time`, `fin_time`, `job_id`, `manual`, `status`, `type`, `admin_name`, `object`, `notice`
- `1001` (53개): `version`, `encrypt` (헤더), `type`, `id` (헤더), `module_id` (헤더), `device_id`, `event_id`, `sensor_event_id`, `obj_type`, `my_id`, `parent_id`, `detect_time`, `event_time`, `unknown`, `obj_name`, `md5`, `file_type`, `phase`, `vm_cnc_type`, `vt`, `target`, `collect_method`, `attacker`, `analysis_type`, `file_category`, `total_anal_time`, `session`, `proxy_ip`, `source_ip`, `file_size`, `pe_sign`, `crc64`, `attacker_domain`, `info_path`, `snort_id`, `cnc_type`, `auto_action`, `vm_used`, `ql_score`, `anal_from`, `anal_hostname`, `flow_type`, `max_severity`, `malsite_type`, `related_event_id`, `related_obj_id`, `mail_msg_id`, `mail_hdr_from`, `mail_hdr_to`, `api_type`, `client_id`, `vm_detect_name`, `vm_detect_user`
- `856097482` (5개): `eps`, `mpecqueue`, `nifcount`, `nifstatus`, `errornif`
- `856097488` (10개): `recvBackLogDateTime`, `Sender IP`, `Version`, `Id`, `startDetectDateTime`, `endDetectDateTime`, `Name`, `TotalDetectCount`, `Threshold`, `BackLog.Message`
- `detection` (6개): `deviceTime`, `type` (헤더), `finishtime`, `severity`, `distinctfield`, `ttl`
- `tmdetect` (10개): `device`, `type`, `module` (헤더), `finishtime`, `name`, `condition`, `detectcolumn`, `detectduration`, `detectcondition`, `detectvalue`
- `eppAgentStatus` (17개): `processname`, `syslog_type` (헤더), `syslog_data`, `node_id`, `ip`, `platform_type`, `group_id`, `group_name`, `agent_version`, `agent_install_time`, `product_id`, `product_version` (헤더), `engine_version`, `engine_update_time`, `last_scan_time`, `v3_install_time`, `send_time`
- `eppStatisticsInfo` (9개): `processname`, `syslog_type` (헤더), `syslog_data`, `server_engine_version`, `agent_engine_version`, `agent_cnt`, `update_agent_cnt`, `update_rate`, `send_time`
- `eppServerInfo` (8개): `processname`, `syslog_type` (헤더), `syslog_data`, `patch_version`, `engine_type`, `engine_version`, `engine_date`, `send_time`
- `eppV3Malware` (24개): `processname`, `syslog_type` (헤더), `syslog_data`, `client_time`, `node_id`, `data_uuid`, `ip`, `computer_name`, `user_name`, `department`, `name`, `path`, `status`, `scan_type`, `owner`, `access`, `infector`, `file_hash`, `sha256_hash`, `engine_version`, `ctnr_id`, `ctnr_name`, `ctnr_img_name`, `server_time`
