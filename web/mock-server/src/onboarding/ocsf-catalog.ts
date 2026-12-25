/**
 * 목의 OCSF 카탈로그 (`GET /api/v1/ingest/ocsf/classes`).
 *
 * 실제 카탈로그는 **기존 공통·카테고리 필드 중 `ocsf_path`가 있는 것**이다(ADR-0011 §9-4). 목은 그 모양을 흉내 낸
 * 작은 목록이다. 버전은 플랫폼 고정값 1.10.0(§2). `flat_name`은 §4 규칙(분류 필드는 OCSF 이름 그대로, 그 밖은
 * 객체 약어 + 잎 이름: `src_endpoint` → `src`, `connection_info`·`traffic` → 생략, 기존 이름 유지)을 따른다.
 * 약어 표에 아직 없는 객체(`finding_info`, `api`, `actor`, `cloud`, `metadata`)의 이름은 목의 임시값이다(A6이 정한다).
 * 확인하지 못한 OCSF 이름은 설명에 "OCSF 이름 확인 필요"를 붙인다.
 */
import type { OcsfAttribute, OcsfCatalog, OcsfClass } from '@web/api-client';

export const OCSF_VERSION = '1.10.0';

const UNVERIFIED = 'OCSF 이름 확인 필요';

type Req = OcsfAttribute['requirement'];

function attr(path: string, flatName: string, type: string, requirement: Req, description?: string): OcsfAttribute {
  return description === undefined
    ? { path, flat_name: flatName, type, requirement }
    : { path, flat_name: flatName, type, requirement, description };
}

/** 모든 class에 들어가는 base_event 속성(확인). */
const BASE: readonly OcsfAttribute[] = [
  attr('time', 'event_time', 'timestamp', 'required', '이벤트 발생 시각'),
  attr('severity_id', 'severity_id', 'int32', 'required', '0 Unknown · 1 Informational · 2 Low · 3 Medium · 4 High · 5 Critical · 6 Fatal · 99 Other'),
  attr('status_id', 'status_id', 'int32', 'recommended', '0 Unknown · 1 Success · 2 Failure · 99 Other'),
  attr('message', 'message', 'string', 'recommended'),
  attr('metadata.uid', 'event_uid', 'string', 'optional', '원천이 붙인 이벤트 ID'),
  attr('metadata.original_time', 'original_time', 'string', 'optional', '원본 시각 문자열'),
  attr('count', 'count', 'int32', 'optional'),
  attr('start_time', 'start_time', 'timestamp', 'optional'),
  attr('end_time', 'end_time', 'timestamp', 'optional'),
];

const SRC_DST: readonly OcsfAttribute[] = [
  attr('src_endpoint.ip', 'src_ip', 'ip', 'recommended'),
  attr('src_endpoint.port', 'src_port', 'int32', 'recommended'),
  attr('src_endpoint.hostname', 'src_hostname', 'string', 'optional'),
  attr('src_endpoint.mac', 'src_mac', 'string', 'optional'),
  attr('dst_endpoint.ip', 'dst_ip', 'ip', 'recommended'),
  attr('dst_endpoint.port', 'dst_port', 'int32', 'recommended'),
  attr('dst_endpoint.hostname', 'dst_hostname', 'string', 'optional'),
];

const CLASSES: readonly OcsfClass[] = [
  {
    class_uid: 0,
    name: 'Base Event',
    category_uid: 0,
    category_name: 'Uncategorized',
    activities: [
      { id: 0, name: 'Unknown' },
      { id: 99, name: 'Other' },
    ],
    attributes: [...BASE],
  },
  {
    class_uid: 4001,
    name: 'Network Activity',
    category_uid: 4,
    category_name: 'Network Activity',
    activities: [
      { id: 0, name: 'Unknown' },
      { id: 1, name: 'Open' },
      { id: 2, name: 'Close' },
      { id: 3, name: 'Reset' },
      { id: 4, name: 'Fail' },
      { id: 5, name: 'Refuse' },
      { id: 6, name: 'Traffic' },
      { id: 7, name: 'Listen' },
      { id: 99, name: 'Other' },
    ],
    attributes: [
      ...BASE,
      ...SRC_DST,
      attr('connection_info.protocol_name', 'protocol_name', 'string', 'recommended', '예: tcp'),
      attr('connection_info.direction_id', 'direction_id', 'int32', 'recommended', '0 Unknown · 1 Inbound · 2 Outbound · 3 Lateral · 99 Other'),
      attr('traffic.bytes_in', 'bytes_in', 'int64', 'recommended'),
      attr('traffic.bytes_out', 'bytes_out', 'int64', 'recommended'),
      attr('traffic.packets_in', 'packets_in', 'int64', 'optional'),
      attr('traffic.packets_out', 'packets_out', 'int64', 'optional'),
      attr('action_id', 'action_id', 'int32', 'required', '0 Unknown · 1 Allowed · 2 Denied · 3 Observed · 4 Modified · 99 Other'),
      attr('disposition_id', 'disposition_id', 'int32', 'recommended', '1 Allowed · 2 Blocked · …'),
    ],
  },
  {
    class_uid: 2004,
    name: 'Detection Finding',
    category_uid: 2,
    category_name: 'Findings',
    activities: [
      { id: 0, name: 'Unknown' },
      { id: 1, name: 'Create' },
      { id: 2, name: 'Update' },
      { id: 3, name: 'Close' },
      { id: 99, name: 'Other' },
    ],
    attributes: [
      ...BASE,
      ...SRC_DST,
      attr('finding_info.title', 'finding_title', 'string', 'required'),
      attr('finding_info.uid', 'finding_uid', 'string', 'required'),
      attr('finding_info.desc', 'finding_desc', 'string', 'optional'),
    ],
  },
  {
    class_uid: 3002,
    name: 'Authentication',
    category_uid: 3,
    category_name: 'Identity & Access Management',
    activities: [
      { id: 0, name: 'Unknown' },
      { id: 1, name: 'Logon' },
      { id: 2, name: 'Logoff' },
      { id: 3, name: 'Authentication Ticket' },
      { id: 4, name: 'Service Ticket Request' },
      { id: 5, name: 'Service Ticket Renew' },
      { id: 6, name: 'Preauth' },
      { id: 99, name: 'Other' },
    ],
    attributes: [
      ...BASE,
      ...SRC_DST,
      attr('user.name', 'user_name', 'string', 'required', UNVERIFIED),
    ],
  },
  {
    // 자체 확장 class(장비 지표, 내부 class_uid 5999, ADR-0011 §6). 등록 카탈로그에도 담는다(J44, lead 결정 2026-12-25).
    class_uid: 5999,
    name: 'Device Metrics (provisional)',
    category_uid: 5,
    category_name: 'Discovery',
    activities: [{ id: 1, name: 'Report' }],
    attributes: [
      ...BASE,
      attr('cpu_usage', 'cpu_usage', 'double', 'optional'),
      attr('memory_usage', 'memory_usage', 'double', 'optional'),
      attr('disk_usage', 'disk_usage', 'double', 'optional'),
      attr('session_count', 'session_count', 'int64', 'optional'),
      attr('interface_name', 'interface_name', 'string', 'optional'),
    ],
  },
  {
    class_uid: 6003,
    name: 'API Activity',
    category_uid: 6,
    category_name: 'Application Activity',
    activities: [
      { id: 0, name: 'Unknown' },
      { id: 1, name: 'Create' },
      { id: 2, name: 'Read' },
      { id: 3, name: 'Update' },
      { id: 4, name: 'Delete' },
      { id: 99, name: 'Other' },
    ],
    attributes: [
      ...BASE,
      attr('src_endpoint.ip', 'src_ip', 'ip', 'required'),
      attr('api.operation', 'api_operation', 'string', 'required'),
      attr('actor.user.name', 'actor_user_name', 'string', 'required', UNVERIFIED),
      attr('cloud.region', 'cloud_region', 'string', 'recommended', UNVERIFIED),
    ],
  },
];

export const OCSF_CATALOG: OcsfCatalog = { ocsf_version: OCSF_VERSION, classes: [...CLASSES] };

export function ocsfClass(classUid: number): OcsfClass | undefined {
  return CLASSES.find((candidate) => candidate.class_uid === classUid);
}

export function ocsfAttribute(classUid: number, path: string): OcsfAttribute | undefined {
  return ocsfClass(classUid)?.attributes.find((candidate) => candidate.path === path);
}
