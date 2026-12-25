/**
 * 장비 행 한 줄 진단(J45, MG IN-K3) — "로그가 안 들어오면 이유가 보인다".
 *
 * 리스너 오류·설정 반영·미등록 출발지·처음 보는 로그 종류·파싱 실패는 지금까지 화면마다 따로 있었다(Listeners·Ingestion Status·
 * 미등록 표·Log types). 여기서는 **이미 계약에 있는 값만** 장비 하나에 모아 가장 먼저 볼 이유 하나와 할 일 하나를 고른다:
 *
 * | 값 | 계약 |
 * |---|---|
 * | 수신 상태·EPS | device-registry.yaml `GET /api/v1/devices/status` |
 * | 리스너 상태·오류 | ops-metrics.yaml `GET /api/v1/ops/listeners` |
 * | 미등록 출발지 | device-registry.yaml `GET /api/v1/devices/unregistered` |
 * | 처음 보는 로그 종류(형식 불일치) | log-onboarding.yaml `GET /api/v1/ingest/candidates` (`Candidate.device_id`) |
 * | 파싱 실패·설정 적용 리비전 | ops-metrics.yaml `GET /api/v1/ops/pipeline` (`ingest.by_module[]`, `config`) |
 *
 * **장비별 파싱 실패 계수는 계약에 없다**(`DeviceCounter`에 없다). 그래서 파싱 실패는 장비가 쓰는 **로그 유형 전체**의 수(ingest 기동 뒤
 * 누적)로 보이고 글에도 그렇게 적는다 — 같은 유형을 쓰는 다른 장비의 실패가 섞일 수 있다.
 * 미등록 출발지 중 "이 장비일 것 같은 곳"은 짐작이다(호스트 이름·장비 이름이 같거나, 짐작한 유형이 같다). 짐작이라고 적는다.
 *
 * 순수 함수다 — 화면 상태·요청을 모른다. 들어오는 호스트 이름·리스너 오류 글은 장비·ingest에서 온 값이라 글자로만 그린다(React).
 */
import type {
  Candidate,
  ConfigRevisionSummary,
  Device,
  DeviceReceiveStatus,
  Listener,
  ModuleCounter,
  UnregisteredSource,
} from '@web/api-client';
import { formatNumber } from '@web/api-client';
import { PATHS } from '@web/shell';

export type DiagnosisTone = 'good' | 'warning' | 'critical' | 'neutral';

/** 진단이 권하는 할 일. `edit`·`connect`는 이 화면의 옆 패널을 연다(화면을 떠나지 않는다). */
export type DiagnosisAction =
  | { readonly kind: 'href'; readonly label: string; readonly href: string }
  | { readonly kind: 'edit'; readonly label: string }
  | { readonly kind: 'connect'; readonly label: string };

export interface Diagnosis {
  readonly tone: DiagnosisTone;
  /** 표 칸에 들어가는 한 줄. */
  readonly text: string;
  /** 마우스를 올리면 보이는 설명(왜 그렇게 봤나). */
  readonly detail?: string;
  readonly action?: DiagnosisAction;
}

export interface DiagnosisInputs {
  /** `null`이면 아직 못 읽었다(리스너 판단을 건너뛴다 — 모르는 것을 "없다"로 보지 않는다). */
  readonly listeners: readonly Listener[] | null;
  readonly sources: readonly UnregisteredSource[];
  readonly candidates: readonly Candidate[];
  /** 파이프라인 스냅샷의 `ingest.by_module`. 못 읽었으면 `null`. */
  readonly modules: readonly ModuleCounter[] | null;
  /** 파이프라인 스냅샷의 `config`. 못 읽었으면 `null`. */
  readonly config: ConfigRevisionSummary | null;
}

/** 파싱 실패가 이 비율 이상이면 "확인"으로 올린다. 그 아래는 정상 줄 뒤에 수만 붙인다(누적 값이라 0이 되지 않는다). */
export const PARSE_FAILED_WARN_RATIO = 0.01;

/** 장비가 바꾼 리비전을 ingest가 모두 적용했나. ingest 정보가 없으면 `unknown`. */
export function applyState(device: Device, config: ConfigRevisionSummary | null): 'applied' | 'applying' | 'failed' | 'unknown' {
  if (config === null || config.ingests.length === 0) return 'unknown';
  let applying = false;
  for (const ingest of config.ingests) {
    const applied = ingest.applied?.applied_revision;
    if (applied === undefined) return 'unknown';
    if (applied >= device.revision) continue;
    if (ingest.state === 'failed') return 'failed';
    applying = true;
  }
  return applying ? 'applying' : 'applied';
}

/** 열린(받고 있는) 리스너. 장비가 보낼 곳으로 안내한다. */
export function openListeners(listeners: readonly Listener[]): readonly Listener[] {
  return listeners.filter((listener) => listener.enabled !== false && listener.status === 'listening');
}

/**
 * 이 장비가 보낸 것 같은 미등록 출발지(짐작). 호스트 이름이 장비의 호스트 이름 키·장비 이름과 같거나(대소문자 무시),
 * 짐작한 장비 유형이 같은 곳. 장비의 출발지 IP와 같은 곳은 뺀다(그 IP면 미등록이 아니다). 마지막 수신이 늦은 순.
 */
export function likelySources(device: Device, sources: readonly UnregisteredSource[]): readonly UnregisteredSource[] {
  const names = new Set([device.name, ...(device.match.hostnames ?? [])].map((name) => name.toLowerCase()));
  const own = new Set(device.match.source_ips ?? []);
  return sources
    .filter((source) => !own.has(source.source_ip))
    .filter((source) => (source.hostname != null && names.has(source.hostname.toLowerCase())) || source.guessed_device_type_code === device.device_type_code)
    .slice()
    .sort((a, b) => b.last_seen.localeCompare(a.last_seen));
}

/** 이 장비가 보낸 처음 보는 로그 종류(무시한 것·이미 등록된 것은 뺀다). */
export function deviceCandidates(device: Device, candidates: readonly Candidate[]): readonly Candidate[] {
  return candidates.filter((candidate) => candidate.device_id === device.id && (candidate.status === 'new' || candidate.status === 'drafting'));
}

/** 장비가 쓰는 로그 유형 전체의 파싱 실패·받은 줄(ingest 기동 뒤 누적). 유형이 없거나 모듈 값이 없으면 `null`. */
export function logTypeParse(device: Device, modules: readonly ModuleCounter[] | null): { readonly failed: number; readonly events: number } | null {
  if (modules === null || device.effective_log_type_id === null) return null;
  const mine = modules.filter((module) => module.log_type_id === device.effective_log_type_id);
  if (mine.length === 0) return null;
  let failed = 0;
  let events = 0;
  for (const module of mine) {
    failed += module.parse_failed_total ?? 0;
    events += module.events_total ?? 0;
  }
  return { failed, events };
}

const LISTENERS_HREF = `#${PATHS.listeners}`;
const STATUS_HREF = `#${PATHS.ingestionStatus}`;
const LOG_TYPES_HREF = `#${PATHS.logTypes}`;

/**
 * 장비 하나의 한 줄 진단. 삭제한 장비는 `null`(상태 칸이 "삭제됨"을 말한다).
 *
 * 고르는 차례: 설정 반영 실패 → (안 들어올 때) 리스너 → 형식 불일치 → 미등록 출발지 → 반영 중 → 모름·끊김·없음,
 * (들어올 때) 형식 불일치 → 파싱 실패 → 정상. 앞의 이유가 뒤의 이유를 만들 수 있는 차례다(리스너가 닫히면 아무것도 안 온다).
 */
export function diagnoseDevice(device: Device, receive: DeviceReceiveStatus | undefined, inputs: DiagnosisInputs): Diagnosis | null {
  if (device.deleted_at !== null) return null;
  const apply = applyState(device, inputs.config);
  if (apply === 'failed') {
    return {
      tone: 'critical',
      text: `설정 반영 실패 — 리비전 ${device.revision}`,
      detail: 'ingest가 이 장비를 바꾼 설정을 적용하지 못해 앞 리비전으로 돌고 있다. 이유는 수신 상태의 "설정 리비전"에 있다.',
      action: { kind: 'href', label: '수신 상태', href: STATUS_HREF },
    };
  }
  const candidates = deviceCandidates(device, inputs.candidates);
  const unmatched = candidates.reduce((sum, candidate) => sum + candidate.event_count, 0);
  const formatMismatch: Diagnosis | null =
    candidates.length === 0
      ? null
      : {
          tone: 'warning',
          text: `형식 불일치 — 처음 보는 로그 ${formatNumber(unmatched)}건`,
          detail: `이 장비가 보낸 줄 중 로그 유형 ${device.effective_log_type_id ?? '(없음)'}에 맞는 종류가 없는 것이 ${candidates.length}종이다. 원본은 격리해 두었고, 로그 유형을 등록하면 다시 처리할 수 있다.`,
          action: { kind: 'href', label: '로그 유형 등록', href: LOG_TYPES_HREF },
        };
  const state = receive?.state ?? 'unknown';

  if (state === 'receiving') {
    if (formatMismatch !== null) return formatMismatch;
    const eps = receive?.eps == null ? '' : ` · ${formatNumber(receive.eps)} EPS`;
    const parse = logTypeParse(device, inputs.modules);
    if (parse !== null && parse.failed > 0) {
      const ratio = parse.events === 0 ? 1 : parse.failed / parse.events;
      const detail = `로그 유형 ${device.effective_log_type_id ?? ''} 전체의 파싱 실패(ingest 기동 뒤 누적, 받은 ${formatNumber(parse.events)}건 중). 장비별 수는 아직 없다 — 같은 유형을 쓰는 다른 장비의 것이 섞일 수 있다.`;
      if (ratio >= PARSE_FAILED_WARN_RATIO) {
        return { tone: 'warning', text: `파싱 실패 ${formatNumber(parse.failed)}건${eps}`, detail, action: { kind: 'href', label: '수신 상태', href: STATUS_HREF } };
      }
      return { tone: 'good', text: `정상${eps} · 파싱 실패 ${formatNumber(parse.failed)}건`, detail };
    }
    return { tone: 'good', text: `정상${eps}` };
  }

  if (inputs.listeners !== null) {
    const broken = inputs.listeners.filter((listener) => listener.status === 'error');
    if (openListeners(inputs.listeners).length === 0) {
      const head = broken[0];
      return {
        tone: 'critical',
        text: head === undefined ? '열린 리스너 없음' : `리스너 오류 — ${head.name ?? head.id} ${head.protocol}/${head.port}`,
        detail: head?.error ?? '받고 있는 리스너가 하나도 없다. 장비가 보내도 ingest가 받지 않는다.',
        action: { kind: 'href', label: '리스너', href: LISTENERS_HREF },
      };
    }
    const first = broken[0];
    if (first !== undefined) {
      // 다른 리스너는 열려 있다 — 장비가 고장 난 쪽 포트로 보내고 있을 수 있다.
      return {
        tone: 'warning',
        text: `리스너 오류 — ${first.name ?? first.id} ${first.protocol}/${first.port}`,
        detail: `${first.error ?? '열지 못했다.'} 장비가 이 포트로 보내면 받지 못한다. 열린 리스너로 보내거나 리스너를 고친다.`,
        action: { kind: 'href', label: '리스너', href: LISTENERS_HREF },
      };
    }
  }
  if (formatMismatch !== null) return formatMismatch;

  const near = likelySources(device, inputs.sources);
  const guess = near[0];
  if (guess !== undefined) {
    const why = guess.hostname != null && [device.name, ...(device.match.hostnames ?? [])].some((name) => name.toLowerCase() === guess.hostname?.toLowerCase()) ? '호스트 이름이 같다' : '짐작한 장비 유형이 같다';
    return {
      tone: 'warning',
      text: `미등록 출발지 ${guess.source_ip}로 들어옴 — IP 불일치?`,
      detail: `짐작(${why}): 이 장비가 등록한 것과 다른 출발지(${guess.source_ip}, ${formatNumber(guess.event_count)}건)에서 로그가 온다. 맞으면 출발지 IP를 고친다${near.length > 1 ? ` — 비슷한 곳이 ${near.length}곳 더 있다` : ''}.`,
      action: { kind: 'edit', label: '출발지 IP 고치기' },
    };
  }
  if (apply === 'applying') {
    return { tone: 'neutral', text: '설정 반영 중', detail: `ingest가 리비전 ${device.revision}을 적용하는 중이다(목표 5초).` };
  }
  if (state === 'unknown') {
    return {
      tone: 'neutral',
      text: '모름 — ingest 지표를 못 받는다',
      detail: '끊김이 아니다. server가 ingest 지표를 읽지 못하고 있다.',
      action: { kind: 'href', label: '수신 상태', href: STATUS_HREF },
    };
  }
  if (state === 'stale') {
    return {
      tone: 'warning',
      text: '끊김 — 장비 쪽 전송·네트워크 확인',
      detail: '받은 적이 있는데 기준 시간 동안 들어오지 않았다. 리스너는 열려 있고, 이 장비로 보이는 미등록 출발지도 없다.',
      action: { kind: 'connect', label: '보낼 곳' },
    };
  }
  return {
    tone: 'neutral',
    text: '아직 로그 없음 — 장비에서 보낼 곳을 맞춘다',
    detail: '리스너는 열려 있고, 이 장비로 보이는 미등록 출발지도 없다. 장비의 syslog 전송 대상을 이 제품의 주소·포트로 맞춘다.',
    action: { kind: 'connect', label: '보낼 곳' },
  };
}
