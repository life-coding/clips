/**
 * 목의 OCSF 카탈로그 (`GET /api/v1/ingest/ocsf/classes`).
 *
 * 이름은 schema.ocsf.io 1.3.0에서 확인한 것만 "확인"으로 둔다(docs/ui/log-onboarding.md §2). 확인하지 못한
 * 이름은 설명에 "OCSF 이름 확인 필요"를 붙인다. `flat_name`(저장 컬럼 이름)은 **임시 규칙**이다 — 기존 공통
 * 필드 이름이 있으면 그것(`src_ip`, `event_time`), 없으면 경로의 점을 밑줄로. 규칙은 ADR-0011이 정한다(D5).
 */
import type { OcsfAttribute, OcsfCatalog, OcsfClass } from '@web/api-client';

export const OCSF_VERSION = '1.3.0';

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
  attr('src_endpoint.hostname', 'src_host', 'string', 'optional'),
  attr('src_endpoint.mac', 'src_mac', 'string', 'optional'),
  attr('dst_endpoint.ip', 'dst_ip', 'ip', 'recommended'),
  attr('dst_endpoint.port', 'dst_port', 'int32', 'recommended'),
  attr('dst_endpoint.hostname', 'dst_host', 'string', 'optional'),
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
      attr('connection_info.protocol_name', 'proto_name', 'string', 'recommended', '예: tcp'),
      attr('connection_info.direction_id', 'direction_id', 'int32', 'recommended', '0 Unknown · 1 Inbound · 2 Outbound · 3 Lateral · 99 Other'),
      attr('traffic.bytes_in', 'bytes_in', 'int64', 'recommended'),
      attr('traffic.bytes_out', 'bytes_out', 'int64', 'recommended'),
      attr('traffic.packets_in', 'packets_in', 'int64', 'optional'),
      attr('traffic.packets_out', 'packets_out', 'int64', 'optional'),
      attr('action_id', 'action_id', 'int32', 'required', '0 Unknown · 1 Allowed · 2 Denied · 99 Other'),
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
