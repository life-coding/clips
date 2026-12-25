/**
 * System › Forwarding 화면 규칙(J34, access-forwarding.md ⑥⑦, forwarding.md §4.14). 순수 함수만 둔다 — 테스트 `j34-forwarding.test.tsx`.
 *
 * - 템플릿 4칸(FW-D13 3개 + 빈 규칙). 패널을 열면 **syslog TCP 514가 이미 골라져** 있다(AF-D3).
 * - 화면의 고르기(전체·장비 유형·장비)는 범위 IR(`device_type in […]`·`device_id in […]`)로 바꾼다(forwarding.md §4.6).
 * - 저장 단추 옆에 지금 왜 못 누르는지 한 줄, 아니면 "테스트 없이도 저장할 수 있다"(AF-D5).
 * - 상태는 점 + 라벨로 그린다 — 색만으로 뜻을 전하지 않는다(FW-R11).
 */
import type { ForwardRule, ForwardRuleMetrics, ForwardRuleSpec, ForwardRuleState, ForwardTestResult } from '@web/api-client';
import type { StatusTone } from '@web/design-system';

export type Protocol = 'udp' | 'tcp' | 'tls';
export type FormatKind = 'raw' | 'syslog' | 'json';
export type ScopeKind = 'all' | 'device_type' | 'device';
export type TemplateId = 'tcp' | 'tls' | 'json' | 'blank';

export interface Template {
  readonly id: TemplateId;
  readonly label: string;
  readonly detail: string;
  readonly protocol: Protocol;
  readonly port: string;
  readonly format: FormatKind;
  readonly note?: string;
}

/** 대상 템플릿(FW-D13). API가 없다 — 화면이 `ForwardRuleSpec`을 미리 채우는 값이다. */
export const TEMPLATES: readonly Template[] = [
  { id: 'tcp', label: 'syslog TCP 514', detail: 'tcp · 514 · 원본 그대로', protocol: 'tcp', port: '514', format: 'raw' },
  { id: 'tls', label: 'syslog TLS 6514', detail: 'tls · 6514 · 원본 그대로', protocol: 'tls', port: '6514', format: 'raw' },
  // AF-D4: 포트는 명세가 정하지 않았다 — 514를 두고 카드에 한 줄.
  { id: 'json', label: 'JSON over TCP', detail: 'tcp · 514 · 정규화 JSON', protocol: 'tcp', port: '514', format: 'json', note: '포트는 SIEM 설정에 맞춘다' },
  { id: 'blank', label: '빈 규칙', detail: '직접 고른다', protocol: 'tcp', port: '', format: 'raw' },
];

export const DEFAULT_TEMPLATE: TemplateId = 'tcp';

export interface Draft {
  readonly template: TemplateId;
  readonly host: string;
  readonly port: string;
  readonly protocol: Protocol;
  readonly caPem: string | null;
  readonly serverName: string;
  readonly scopeKind: ScopeKind;
  readonly typeCodes: readonly number[];
  readonly deviceIds: readonly number[];
  readonly format: FormatKind;
  readonly syslogRfc: '5424' | '3164';
  readonly facility: number;
  readonly includeRaw: boolean;
  /** 비우면 server가 "<대상 호스트> 전송"으로 정한다. */
  readonly name: string;
  readonly framing: 'lf' | 'octet' | 'auto';
  readonly maxBytes: string;
  readonly enabled: boolean;
}

export function emptyDraft(template: TemplateId = DEFAULT_TEMPLATE): Draft {
  return applyTemplate(
    {
      template,
      host: '',
      port: '514',
      protocol: 'tcp',
      caPem: null,
      serverName: '',
      scopeKind: 'all',
      typeCodes: [],
      deviceIds: [],
      format: 'raw',
      syslogRfc: '5424',
      facility: 16,
      includeRaw: false,
      name: '',
      framing: 'auto',
      maxBytes: '',
      enabled: true,
    },
    template,
  );
}

/** 템플릿을 고르면 대상(프로토콜·포트)·형식이 채워진다. 주소·범위는 그대로 둔다. */
export function applyTemplate(draft: Draft, template: TemplateId): Draft {
  const found = TEMPLATES.find((candidate) => candidate.id === template) ?? TEMPLATES[0];
  if (found === undefined) return draft;
  return { ...draft, template: found.id, protocol: found.protocol, port: found.port, format: found.format };
}

// ---------------------------------------------------------------- 검사 (안내 — 막는 것은 server)

export interface HostCheck {
  readonly ok: boolean;
  /** 칸 아래 한 줄. 비면 그리지 않는다. */
  readonly message: string;
}

/** 주소·포트 모양 검사(⑦ ① — IP 자리 0~255, 포트 1~65535, 공백·/ 금지). 비었으면 오류 문구 없이 `ok: false`. */
export function checkHost(hostRaw: string, portRaw: string): HostCheck {
  const host = hostRaw.trim();
  const port = portRaw.trim();
  if (host.length === 0) return { ok: false, message: '' };
  if (/[\s/\\]/.test(host) || host.length > 253) return { ok: false, message: '주소에 공백·/ 를 넣을 수 없다' };
  if (!/^[A-Za-z0-9.:_-]+$/.test(host)) return { ok: false, message: '주소는 IP 또는 이름(영문·숫자·. - _ :)' };
  const ipLike = /^[0-9.]+$/.test(host);
  if (ipLike && !/^(\d{1,3}\.){3}\d{1,3}$/.test(host)) return { ok: false, message: 'IP 모양이 아니다 (예: 10.0.5.20)' };
  if (ipLike && host.split('.').some((octet) => Number(octet) > 255)) return { ok: false, message: 'IP의 각 자리는 0~255' };
  if (!/^\d{1,5}$/.test(port) || Number(port) < 1 || Number(port) > 65_535) return { ok: false, message: '포트는 1~65535' };
  return { ok: true, message: ipLike || host.includes(':') ? '' : '이름은 보낼 때마다 다시 풀이한다' };
}

const MAX_BYTES_RANGE = { min: 480, max: 1_048_576 } as const;

/** 저장을 못 하는 이유 한 줄. 없으면 `null`. */
export function blockReason(draft: Draft): string | null {
  const host = checkHost(draft.host, draft.port);
  if (draft.host.trim().length === 0) return '주소를 넣으면 저장할 수 있다';
  if (!host.ok) return host.message;
  if (draft.scopeKind === 'device_type' && draft.typeCodes.length === 0) return '장비 유형을 하나 이상 고른다';
  if (draft.scopeKind === 'device' && draft.deviceIds.length === 0) return '장비를 하나 이상 고른다';
  if (draft.maxBytes.trim() !== '') {
    const value = Number(draft.maxBytes);
    if (!Number.isInteger(value) || value < MAX_BYTES_RANGE.min || value > MAX_BYTES_RANGE.max) return `메시지 크기 상한은 ${MAX_BYTES_RANGE.min}~${MAX_BYTES_RANGE.max.toLocaleString('ko-KR')} B`;
  }
  if (draft.caPem !== null && draft.caPem.length > 65_536) return 'CA 인증서는 64 KiB까지';
  return null;
}

/** 미리 보기를 부를 수 있나(주소 모양이 맞고 범위를 골랐다). */
export function previewable(draft: Draft): boolean {
  return blockReason(draft) === null;
}

// ---------------------------------------------------------------- 초안 ↔ 규칙

function intIn(field: string, type: 'int32' | 'int64', values: readonly number[]): Record<string, unknown> {
  return { op: 'in', field, values: values.map((value) => ({ type, value })) };
}

/** 범위 IR. 전체면 `null`(미등록 장비·해석 실패 포함 — FW-D10). */
export function scopeOf(draft: Draft): Record<string, unknown> | null {
  if (draft.scopeKind === 'device_type' && draft.typeCodes.length > 0) return intIn('device_type', 'int32', draft.typeCodes);
  if (draft.scopeKind === 'device' && draft.deviceIds.length > 0) return intIn('device_id', 'int64', draft.deviceIds);
  return null;
}

/** 초안 → 만들기·고치기 본문. 기본값과 같은 고급 칸은 보내지 않는다(server가 채운다). */
export function specOf(draft: Draft): ForwardRuleSpec {
  const tls =
    draft.protocol === 'tls'
      ? {
          tls: {
            ...(draft.caPem === null ? {} : { ca_pem: draft.caPem }),
            ...(draft.serverName.trim() === '' ? {} : { server_name: draft.serverName.trim() }),
          },
        }
      : {};
  const format =
    draft.format === 'syslog'
      ? { kind: 'syslog' as const, syslog: { rfc: draft.syslogRfc, facility: draft.facility } }
      : draft.format === 'json'
        ? { kind: 'json' as const, json: { include_raw: draft.includeRaw } }
        : { kind: 'raw' as const };
  const advanced = {
    ...(draft.protocol === 'udp' || draft.framing === 'auto' ? {} : { framing: draft.framing }),
    ...(draft.maxBytes.trim() === '' ? {} : { max_message_bytes: Number(draft.maxBytes) }),
  };
  return {
    ...(draft.name.trim() === '' ? {} : { name: draft.name.trim() }),
    enabled: draft.enabled,
    dest: { host: draft.host.trim(), port: Number(draft.port), protocol: draft.protocol, ...tls },
    scope: scopeOf(draft),
    format,
    ...(Object.keys(advanced).length === 0 ? {} : { advanced }),
  };
}

/** 저장된 규칙 → 고치기 초안. 범위가 화면이 만드는 모양이 아니면 `null` — 그 규칙은 화면에서 고치지 못한다(조용히 바꾸지 않는다). */
export function draftOf(rule: ForwardRule): Draft | null {
  const scope = rule.scope ?? null;
  let scopeKind: ScopeKind = 'all';
  let typeCodes: number[] = [];
  let deviceIds: number[] = [];
  if (scope !== null) {
    const values = Array.isArray(scope['values']) ? (scope['values'] as { value?: unknown }[]).map((item) => item.value) : [];
    const numbers = values.filter((value): value is number => typeof value === 'number');
    if (scope['op'] !== 'in' || numbers.length !== values.length) return null;
    if (scope['field'] === 'device_type') {
      scopeKind = 'device_type';
      typeCodes = numbers;
    } else if (scope['field'] === 'device_id') {
      scopeKind = 'device';
      deviceIds = numbers;
    } else {
      return null;
    }
  }
  const protocol = rule.dest.protocol ?? 'tcp';
  const kind = rule.format?.kind ?? 'raw';
  return {
    template: 'blank',
    host: rule.dest.host,
    port: String(rule.dest.port ?? (protocol === 'tls' ? 6514 : 514)),
    protocol,
    caPem: rule.dest.tls?.ca_pem ?? null,
    serverName: rule.dest.tls?.server_name ?? '',
    scopeKind,
    typeCodes,
    deviceIds,
    format: kind,
    syslogRfc: rule.format?.syslog?.rfc ?? '5424',
    facility: rule.format?.syslog?.facility ?? 16,
    includeRaw: rule.format?.json?.include_raw ?? false,
    name: rule.name ?? '',
    framing: rule.advanced?.framing ?? 'auto',
    maxBytes: rule.advanced?.max_message_bytes === undefined ? '' : String(rule.advanced.max_message_bytes),
    enabled: rule.enabled ?? true,
  };
}

// ---------------------------------------------------------------- 보이기

export const STATE_LABELS: Readonly<Record<ForwardRuleState, string>> = {
  sending: '전송 중',
  catching_up: '따라잡는 중',
  reconnecting: '다시 연결 중',
  paused: '꺼 둠',
  error: '설정 오류',
};

export const STATE_TONES: Readonly<Record<ForwardRuleState, StatusTone>> = {
  sending: 'good',
  catching_up: 'warning',
  reconnecting: 'critical',
  paused: 'neutral',
  error: 'serious',
};

/** 나쁜 순(가장 나쁜 상태 타일). */
const STATE_RANK: Readonly<Record<ForwardRuleState, number>> = { reconnecting: 4, error: 3, catching_up: 2, paused: 1, sending: 0 };

export function worstState(states: readonly ForwardRuleState[]): ForwardRuleState | null {
  return states.reduce<ForwardRuleState | null>((worst, state) => (worst === null || STATE_RANK[state] > STATE_RANK[worst] ? state : worst), null);
}

export const FORMAT_LABELS: Readonly<Record<FormatKind, string>> = { raw: '원본 그대로', syslog: 'syslog 감싸기', json: '정규화 JSON' };

/** 미리 보기 `notices`(열린 값) → 한 줄. 모르는 값은 그대로 보인다. */
export const NOTICE_TEXT: Readonly<Record<string, string>> = {
  source_is_appliance: '대상에는 출발지가 이 어플라이언스로 보인다 — 장비 구분이 필요하면 syslog 감싸기(장비 이름이 HOSTNAME)',
  udp_best_effort: 'UDP는 도착을 확인할 수 없다 — 끊긴 동안의 로그는 이어 보내지 않는다',
  lf_sanitizes: '줄바꿈 구분: 원본 안 줄바꿈은 공백으로 바꾼다 — 원문 그대로가 필요하면 고급에서 길이 접두',
};

/** 테스트 전송 실패 분류(FW §2.3) → 다음 행동. */
export function testText(result: ForwardTestResult, ruleName: string): string {
  if (result.result === 'ok') {
    const head = `✓ 연결 성공, ${result.messages_sent}건 보냄 (${result.latency_ms} ms).`;
    return result.message != null ? `${head} ${result.message}` : `${head} SIEM에서 "forward test rule=${ruleName}" 줄을 찾아본다.`;
  }
  const hint: Readonly<Record<string, string>> = {
    dns: '이름을 풀 수 없다 — 주소 철자와 어플라이언스의 DNS 설정을 본다',
    connect_refused: '대상이 연결을 거부했다 — SIEM이 그 포트·프로토콜로 듣고 있나 본다',
    timeout: '시간 안에 연결하지 못했다 — 사이 방화벽·경로를 본다',
    tls: '인증서를 믿을 수 없다 — 자체 서명이면 CA를 올린다(검증을 끄는 선택은 없다)',
    write_failed: '보내는 중에 끊겼다 — 대상의 수신 한도·연결 수를 본다',
  };
  const category = result.category ?? '';
  return `✕ ${hint[category] ?? '테스트 전송이 실패했다'}${result.message == null ? '' : ` · ${result.message}`}`;
}

export function destText(rule: Pick<ForwardRule, 'dest'>): string {
  const protocol = rule.dest.protocol ?? 'tcp';
  return `${rule.dest.host}:${rule.dest.port ?? (protocol === 'tls' ? 6514 : 514)}(${protocol.toUpperCase()})`;
}

/** 범위 한 줄. 이름표가 없으면 번호로. */
export function scopeText(scope: Record<string, unknown> | null | undefined, typeNames: ReadonlyMap<number, string>, deviceNames: ReadonlyMap<number, string>): string {
  if (scope === null || scope === undefined) return '전체';
  const values = Array.isArray(scope['values']) ? (scope['values'] as { value?: unknown }[]).map((item) => item.value) : [];
  if (scope['op'] === 'in' && scope['field'] === 'device_type') return `장비 유형: ${values.map((value) => typeNames.get(Number(value)) ?? String(value)).join(', ')}`;
  if (scope['op'] === 'in' && scope['field'] === 'device_id') return `장비: ${values.map((value) => deviceNames.get(Number(value)) ?? `#${String(value)}`).join(', ')}`;
  return '조건식';
}

export function bytesRate(value: number | null | undefined): string | null {
  if (value === null || value === undefined) return null;
  if (value >= 1e6) return `${(value / 1e6).toFixed(1)} MB/s`;
  if (value >= 1e3) return `${Math.round(value / 1e3)} KB/s`;
  return `${Math.round(value)} B/s`;
}

export function durationText(seconds: number | null | undefined): string | null {
  if (seconds === null || seconds === undefined) return null;
  if (seconds < 60) return `${Math.round(seconds)}초`;
  if (seconds < 3_600) return `${Math.round(seconds / 60)}분`;
  const hours = Math.floor(seconds / 3_600);
  const minutes = Math.round((seconds % 3_600) / 60);
  return minutes === 0 ? `${hours}시간` : `${hours}시간 ${minutes}분`;
}

export function countText(value: number | null | undefined): string | null {
  if (value === null || value === undefined) return null;
  if (value >= 10_000) return `${Math.round(value / 10_000).toLocaleString('ko-KR')}만 건`;
  return `${value.toLocaleString('ko-KR')}건`;
}

/** 옆 패널 첫 상자: 무슨 일 → 할 일(⑥ §1.4). */
export function situation(metrics: ForwardRuleMetrics | null, rule: Pick<ForwardRule, 'dest'>, nowMs: number): { readonly tone: 'good' | 'warn' | 'bad' | 'info'; readonly title: string; readonly todo: string | null } {
  if (metrics === null) return { tone: 'info', title: '지표를 받지 못했다 — forwarder가 답하지 않는다', todo: 'Monitor › System에서 forwarder 상태를 본다' };
  const hold = metrics.hold_ratio ?? 0;
  if (metrics.state === 'reconnecting') {
    const since = metrics.disconnected_since == null ? null : Math.max(0, Math.round((nowMs - Date.parse(metrics.disconnected_since)) / 1000));
    return {
      tone: 'bad',
      title: `${destText(rule)}에 연결할 수 없다${since === null ? '' : ` — ${durationText(since)}째`}. 수신·저장은 그대로이고 못 보낸 로그는 보류 한도 안에서 지킨다 → 돌아오면 끊긴 곳부터 보낸다.`,
      todo: `할 일: SIEM이 켜져 있나, ${rule.dest.port ?? ''}/${(rule.dest.protocol ?? 'tcp').toUpperCase()}로 듣나, 사이 방화벽. 보류 한도의 ${Math.round(hold * 100)}%를 썼다.`,
    };
  }
  if (metrics.state === 'catching_up') {
    const left = metrics.lag_records != null && metrics.eps != null && metrics.eps > 0 ? metrics.lag_records / metrics.eps : null;
    return { tone: 'warn', title: `돌아왔다 — 끊긴 곳부터 이어 보내는 중${left === null ? '' : ` · 약 ${durationText(left)} 남음`}. TCP는 최소 1회라 몇 건 겹칠 수 있다(빠짐 없음).`, todo: null };
  }
  if (metrics.state === 'paused') return { tone: 'info', title: `꺼 둔 규칙이다 — 꺼 둔 동안에도 위치를 지키고 보류한다(보류 ${Math.round(hold * 100)}%). 켜면 꺼 둔 곳부터 보낸다.`, todo: null };
  if (metrics.state === 'error') return { tone: 'bad', title: `설정 오류 — ${metrics.last_error ?? '이 규칙을 적용하지 못했다'}`, todo: '고치기로 설정을 바로잡는다' };
  return { tone: 'good', title: '전송 중 — 이상 없음', todo: null };
}

/** 저장 띠의 걸린 시간(m:ss). */
export function clockText(ms: number): string {
  const seconds = Math.max(0, Math.round(ms / 1000));
  return `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`;
}
