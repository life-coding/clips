/**
 * 목의 로그 유형 등록 상태: 미등록 후보(카운터), 로그 유형, 매핑 버전(초안 샘플 포함), 적용 이력.
 *
 * 카운터는 시각으로 계산하고, 실시간 원본은 스트림 구독자에게 `nextBatch`로 그때그때 만들어 보낸 뒤 버린다.
 * S5부터 처음 보는 로그 종류의 원본은 ingest가 7일 격리 보관한다(IC-D1) — 목은 그 격리분도 쌓지 않고 시드로 다시 만든다
 * (`quarantine`). 재처리(`reprocess`)는 후보당 한 번, `REPROCESS_MS` 뒤에 끝난 것으로 본다. 남는 원본은 초안의 `samples`뿐이다.
 *
 * 상태 흐름은 docs/ui/log-onboarding.md §4다. 적용은 비동기라 `APPLY_DELAY_MS`가 지나면 `applied`가 된다 —
 * 화면이 `pending` → `applied`를 실제처럼 보게 한다. 프로세스 메모리에만 있다(재시작하면 처음으로).
 */
import type {
  QuarantineEntry,
  QuarantinePage,
  QuarantineSummary,
  ReprocessState,
  Activation,
  Candidate,
  CandidateListResponse,
  CandidateStatus,
  DraftSave,
  LogType,
  LogTypeCreate,
  LogTypeDetail,
  LogTypeListResponse,
  LogSample,
  MappingDocument,
  MappingSuggestion,
  MappingVersion,
  PastedSuggestion,
  PreviewRequest,
  PreviewResponse,
  UnmatchedBatch,
  VersionListResponse,
} from '@web/api-client';
import { MODULES, dictionary } from '../catalog.ts';
import { HttpProblem, badRequest, notFound } from '../problems.ts';
import { listenerKey, runPreview, validateMapping } from './apply.ts';
import { OCSF_VERSION, ocsfClass } from './ocsf-catalog.ts';
import { detectFormat, parseByFormat } from './parse.ts';
import { CANDIDATE_SEEDS, makeEvent, seededRandom, type CandidateSeed } from './samples.ts';
import { suggest } from './suggest.ts';
import { splitPasted, type HeaderMode } from './paste.ts';

/** 적용 요청이 `applied`가 되기까지(목). 실제 값은 엔진 결정(D1) 뒤에 정해진다. */
export const APPLY_DELAY_MS = 1_500;
/** 명세 상한(log-onboarding.yaml info §상한). */
const CANDIDATE_LIMIT = 1000;
const STREAM_EVENTS_PER_SECOND = 200;
const DRAFT_SAMPLE_LIMIT = 20;
const DRAFT_SAMPLE_BYTES = 64 * 1024;
const SUGGESTION_SAMPLE_LIMIT = 50;
const PREVIEW_SAMPLE_LIMIT = 200;
/** 명세 상한: 붙여넣은 글(PastedSampleRequest.text) 262144자, UTF-8 256 KiB. */
const PASTE_TEXT_CHARS = 262_144;
const PASTE_TEXT_BYTES = 256 * 1024;
/** 사용자 로그 유형의 module_id 시작값(목). ADR-0011 §9-5 기본안(10억 이상), 경계는 미결정 7. */
const CUSTOM_MODULE_ID_BASE = 1_000_000_000;
const DEFAULT_LIST_LIMIT = 100;

const ACTOR = 'admin.test';

interface CandidateState {
  readonly seed: CandidateSeed;
  status: CandidateStatus;
  logTypeId: string | null;
  /** 재처리(IC-R18). 시작 시각이 있으면 `REPROCESS_MS` 뒤에 끝난 것으로 본다. */
  reprocessStartedAt: number | null;
}

/** 격리 보관 기간(ingest-config.md §4.10, 7일). */
const QUARANTINE_RETENTION_SECONDS = 7 * 86_400;
/** 격리 원본 한 쪽 상한(log-onboarding.yaml `getCandidateQuarantine` limit). */
const QUARANTINE_PAGE_MAX = 200;
const QUARANTINE_PAGE_DEFAULT = 50;
/** 재처리가 끝나기까지(목). */
export const REPROCESS_MS = 3_000;

interface LogTypeState {
  logType: LogType;
  versions: MappingVersion[];
  activations: Activation[];
  candidateId: string | null;
}

const iso = (ms: number): string => new Date(ms).toISOString();

/** 기본 콘텐츠의 카테고리 → OCSF class(목의 대응). 실제 대응은 ADR-0011이 정한다. */
function classForCategory(category: string | null): number {
  if (category === 'traffic') return 4001;
  if (category === 'threat') return 2004;
  return 0;
}

const LOG_TYPE_ID = /^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$/;

export class OnboardingStore {
  private readonly candidates = new Map<string, CandidateState>();
  private readonly logTypes = new Map<string, LogTypeState>();
  private nextActivation = 1;
  private nextModuleId = CUSTOM_MODULE_ID_BASE;
  /** 카운터 시작 시각(목 기동). */
  private readonly startedAt: number;
  private readonly clock: () => number;
  private readonly onConfigChange: () => void;

  /** `clock`은 테스트가 시각을 고정하려고 주입한다. */
  /**
   * @param clock 테스트가 시각을 고정하려고 주입한다.
   * @param onConfigChange 로그 유형을 적용하면 부른다 — 장비·리스너와 같은 전역 리비전을 올린다(IC-D11).
   */
  constructor(clock: () => number = Date.now, onConfigChange: () => void = () => undefined) {
    this.clock = clock;
    this.onConfigChange = onConfigChange;
    const now = clock();
    this.startedAt = now;
    CANDIDATE_SEEDS.forEach((seed) => {
      this.candidates.set(seed.id, { seed, status: 'new', logTypeId: null, reprocessStartedAt: null });
    });
    this.loadBuiltins(now);
  }

  /** 기본 콘텐츠(module_id 사전)를 "등록됨"으로 싣는다. 목은 필드 매핑까지는 싣지 않는다(남은 문제). */
  private loadBuiltins(now: number): void {
    const deviceTypes = new Map((dictionary('device_type')?.entries ?? []).map((entry) => [Number(entry.code), entry]));
    for (const module of MODULES) {
      const id = LOG_TYPE_ID.test(module.label) ? module.label : `module-${module.code}`;
      if (this.logTypes.has(id)) continue;
      const device = deviceTypes.get(module.deviceTypes[0] ?? -1);
      const classUid = classForCategory(module.category);
      const mapping: MappingDocument = {
        ocsf_version: OCSF_VERSION,
        format: 'csv',
        identification: { conditions: [{ kind: 'field_equals', field: 'module_id', value: String(module.code) }], priority: 500 },
        source: {
          vendor_name: '기본 콘텐츠',
          product_name: device?.label ?? '알 수 없음',
          log_name: module.label,
          event_code_from: null,
        },
        event_class: { class_uid: classUid, activity: { mode: 'const', activity_id: classUid === 4001 ? 6 : classUid === 2004 ? 1 : 0, from: null, values: null } },
        fields: [],
        unlisted_fields: 'unmapped',
      };
      const version: MappingVersion = {
        log_type_id: id,
        version: 1,
        state: 'active',
        revision: 1,
        based_on_version: null,
        mapping,
        samples: [],
        issues: [],
        created_at: iso(now - 30 * 86_400_000),
        created_by: 'schema',
        comment: '기본 콘텐츠',
      };
      this.logTypes.set(id, {
        logType: {
          id,
          display_name: module.label,
          origin: 'builtin',
          module_id: module.code,
          source: mapping.source,
          class_uid: classUid,
          class_name: ocsfClass(classUid)?.name ?? 'Base Event',
          format: 'csv',
          active_version: 1,
          draft_version: null,
          updated_at: version.created_at,
        },
        versions: [version],
        activations: [],
        candidateId: null,
      });
    }
  }

  // ---------- 후보 ----------

  private settle(now: number): void {
    for (const state of this.logTypes.values()) {
      for (const activation of state.activations) {
        if (activation.status !== 'pending') continue;
        if (now - Date.parse(activation.requested_at) < APPLY_DELAY_MS) continue;
        this.complete(state, activation, now);
      }
    }
  }

  private complete(state: LogTypeState, activation: Activation, now: number): void {
    for (const version of state.versions) {
      if (version.version === activation.version) version.state = 'active';
      else if (version.state === 'active') version.state = 'inactive';
    }
    activation.status = 'applied';
    activation.applied_at = iso(now);
    const active = state.versions.find((version) => version.version === activation.version);
    state.logType.active_version = activation.version;
    if (state.logType.draft_version === activation.version) state.logType.draft_version = null;
    if (active !== undefined) this.syncSummary(state, active.mapping);
    state.logType.updated_at = iso(now);
    if (state.logType.module_id === null) state.logType.module_id = this.nextModuleId++;
    if (state.candidateId !== null) {
      const candidate = this.candidates.get(state.candidateId);
      if (candidate !== undefined) candidate.status = 'registered';
    }
    this.onConfigChange();
  }

  private syncSummary(state: LogTypeState, mapping: MappingDocument): void {
    state.logType.source = mapping.source;
    state.logType.class_uid = mapping.event_class.class_uid;
    state.logType.class_name = ocsfClass(mapping.event_class.class_uid)?.name ?? String(mapping.event_class.class_uid);
    state.logType.format = mapping.format;
  }

  private candidateView(state: CandidateState): Candidate {
    // 원본이 없으므로 형식·헤더 패턴은 후보를 묶을 때 본 첫 원본으로 정한다(실제는 묶음 키 계산 때, 결정 필요 D2).
    const now = this.clock();
    const first = makeEvent(state.seed, 0, seededRandom(1), now).raw;
    const detection = detectFormat(first);
    // 등록되면 더는 미등록으로 들어오지 않는다 — 카운터가 멈춘다.
    const running = state.status !== 'registered';
    const elapsedSec = Math.max(0, (now - this.startedAt) / 1000);
    const counted = running ? Math.floor(elapsedSec * state.seed.ratePerSec) : 0;
    const lastSeenAgo = running && counted > 0 ? Math.min(state.seed.lastSeenAgoMs, 1000 / state.seed.ratePerSec) : state.seed.lastSeenAgoMs;
    return {
      id: state.seed.id,
      status: state.status,
      listener: { ...state.seed.listener },
      format: detection.format,
      format_confidence: detection.confidence,
      signature: signatureOf(first, detection.format),
      senders: [...state.seed.senders],
      sender_count: state.seed.senders.length,
      event_count: state.seed.eventCount + counted,
      first_seen: iso(now - state.seed.firstSeenAgoMs),
      last_seen: iso(now - lastSeenAgo),
      suggested_name: state.seed.suggestedName,
      log_type_id: state.logTypeId,
      device_id: state.seed.deviceId,
      rejected_by_log_type_id: state.seed.rejectedBy,
      module_value: state.seed.moduleValue,
      quarantine: this.quarantineSummary(state, now),
      reprocess: this.reprocessState(state, now),
    };
  }

  /** 사용자 로그 유형이 있는가(장비 등록의 `log_type_id` 검사). */
  hasLogType(id: string): boolean {
    return this.logTypes.has(id);
  }

  // --- 격리 보관(S5, IC-R9·R18) ---

  /** 남은 격리 줄 수. 재처리가 끝나면 파일을 지운다(§4.10) — 0이다. 줄은 7일에 고르게 퍼져 있다고 본다. */
  private quarantineLines(state: CandidateState, now: number): number {
    return this.reprocessState(state, now).state === 'done' ? 0 : state.seed.quarantinedLines;
  }

  private quarantineSummary(state: CandidateState, now: number): QuarantineSummary {
    const lines = this.quarantineLines(state, now);
    const spacing = this.quarantineSpacingMs();
    return {
      lines,
      bytes: lines * 240,
      oldest_received_at: lines === 0 ? null : iso(now - state.seed.lastSeenAgoMs - (lines - 1) * spacing),
      newest_received_at: lines === 0 ? null : iso(now - state.seed.lastSeenAgoMs),
      retention_seconds: QUARANTINE_RETENTION_SECONDS,
    };
  }

  private quarantineSpacingMs(): number {
    // 가장 많은 후보(1,240줄)도 7일 안에 들어가게 — 오래된 줄은 지워졌다는 규칙을 어기지 않는다.
    return Math.floor((QUARANTINE_RETENTION_SECONDS * 1000) / 1500);
  }

  private reprocessState(state: CandidateState, now: number): ReprocessState {
    const started = state.reprocessStartedAt;
    if (started === null) return { state: 'none' };
    const total = state.seed.quarantinedLines;
    const done = now - started >= REPROCESS_MS;
    return {
      state: done ? 'done' : 'running',
      revision: null,
      lines_total: total,
      lines_done: done ? total : Math.floor((total * (now - started)) / REPROCESS_MS),
      lines_unmatched: 0,
      started_at: iso(started),
      finished_at: done ? iso(started + REPROCESS_MS) : null,
      error: null,
    };
  }

  /**
   * 후보의 격리 원본 한 쪽(수신 시각 내림차순). 원본은 시드로 그때그때 만든다 — 목도 원본을 쌓지 않는다.
   *
   * @throws HttpProblem 없는 후보면 `404`, `limit`이 1~200이 아니거나 커서가 틀리면 `400`.
   */
  quarantine(candidateId: string, params: URLSearchParams): QuarantinePage {
    const state = this.candidate(candidateId);
    const now = this.clock();
    const limitText = params.get('limit');
    const limit = limitText === null ? QUARANTINE_PAGE_DEFAULT : Number(limitText);
    if (!Number.isInteger(limit) || limit < 1 || limit > QUARANTINE_PAGE_MAX) throw badRequest(`limit은 1~${QUARANTINE_PAGE_MAX}이다.`);
    const cursor = params.get('cursor');
    const offset = cursor === null ? 0 : Number.parseInt(cursor.replace(/^q/, ''), 10);
    if (!Number.isInteger(offset) || offset < 0) throw new HttpProblem(400, 'urn:problem:data.query.invalid-cursor', '커서가 유효하지 않다');
    const lines = this.quarantineLines(state, now);
    const spacing = this.quarantineSpacingMs();
    const rand = seededRandom(offset + 7);
    const entries: QuarantineEntry[] = [];
    for (let at = offset; at < Math.min(lines, offset + limit); at += 1) {
      const receivedAt = now - state.seed.lastSeenAgoMs - at * spacing;
      const event = makeEvent(state.seed, at, rand, receivedAt);
      entries.push({
        received_at: event.received_at,
        device_id: state.seed.deviceId,
        listener_id: `${state.seed.listener.protocol}-${state.seed.listener.port}`,
        source_ip: event.sender_ip,
        raw: event.raw,
        raw_truncated: event.raw_truncated,
        size_bytes: event.size_bytes,
        process: 'ingest',
      });
    }
    const more = offset + limit < lines;
    return {
      candidate_id: state.seed.id,
      entries,
      page: { next_cursor: more ? `q${offset + limit}` : null, has_more: more },
      summary: this.quarantineSummary(state, now),
      reprocess: this.reprocessState(state, now),
      partial: false,
    };
  }

  /**
   * 격리분 재처리를 시작한다(후보당 한 번).
   *
   * @throws HttpProblem 로그 유형을 아직 적용하지 않았으면 `409 reprocess-not-ready`, 도는 중이면 `reprocess-busy`, 끝났으면 `reprocess-done`.
   */
  reprocess(candidateId: string): ReprocessState {
    const state = this.candidate(candidateId);
    const now = this.clock();
    this.settle(now);
    if (state.status !== 'registered') {
      throw new HttpProblem(409, 'urn:problem:data.ingest.reprocess-not-ready', '아직 재처리할 수 없다', '이 후보로 만든 로그 유형을 먼저 적용한다.');
    }
    const current = this.reprocessState(state, now);
    if (current.state === 'running') throw new HttpProblem(409, 'urn:problem:data.ingest.reprocess-busy', '재처리가 도는 중이다', '끝난 뒤 결과를 본다.');
    if (current.state === 'done') throw new HttpProblem(409, 'urn:problem:data.ingest.reprocess-done', '이미 재처리했다', '후보당 한 번만 재처리한다.');
    state.reprocessStartedAt = now;
    return this.reprocessState(state, now);
  }

  private candidate(candidateId: string): CandidateState {
    const found = this.candidates.get(candidateId);
    if (found === undefined) throw notFound(`미등록 후보 "${candidateId}"가 없다.`);
    return found;
  }

  listCandidates(params: URLSearchParams): CandidateListResponse {
    this.settle(this.clock());
    const status = params.get('status');
    const format = params.get('format');
    if (status !== null && !['new', 'ignored', 'drafting', 'registered'].includes(status)) {
      throw badRequest('status는 new·ignored·drafting·registered 중 하나다.');
    }
    const limit = readLimit(params);
    const all = [...this.candidates.values()]
      .map((state) => this.candidateView(state))
      .filter((candidate) => (status === null ? candidate.status !== 'ignored' : candidate.status === status))
      .filter((candidate) => format === null || candidate.format === format)
      .sort((a, b) => b.last_seen.localeCompare(a.last_seen));
    return {
      candidates: all.slice(0, limit),
      page: { next_cursor: null, has_more: all.length > limit },
      counters: { since: iso(this.startedAt), candidate_limit: CANDIDATE_LIMIT, candidates_evicted: 0 },
    };
  }

  getCandidate(candidateId: string): Candidate {
    this.settle(this.clock());
    return this.candidateView(this.candidate(candidateId));
  }

  setCandidateStatus(candidateId: string, body: unknown): Candidate {
    const state = this.candidate(candidateId);
    const status = isRecord(body) ? body['status'] : undefined;
    if (status !== 'new' && status !== 'ignored') throw badRequest('status는 new 또는 ignored만 바꿀 수 있다.');
    if (state.status === 'drafting' || state.status === 'registered') {
      throw new HttpProblem(409, 'urn:problem:common.conflict', '현재 상태와 충돌한다', '로그 유형이 연결된 후보는 무시할 수 없다.');
    }
    state.status = status;
    return this.candidateView(state);
  }

  /**
   * 스트림 한 묶음(지난 `elapsedMs` 동안 들어온 원본). 구독마다 따로 만들고 **어디에도 남기지 않는다.**
   * 등록·무시한 후보는 보내지 않는다. 초당 상한을 넘는 몫은 `suppressed`로 센다.
   */
  nextBatch(stream: UnmatchedStreamCursor, elapsedMs: number): UnmatchedBatch | null {
    const now = this.clock();
    const events: LogSample[] = [];
    let wanted = 0;
    for (const state of this.candidates.values()) {
      if (state.status === 'ignored' || state.status === 'registered') continue;
      if (stream.candidateId !== undefined && state.seed.id !== stream.candidateId) continue;
      const carried = (stream.carry.get(state.seed.id) ?? 0) + (state.seed.ratePerSec * elapsedMs) / 1000;
      const count = Math.floor(carried);
      stream.carry.set(state.seed.id, carried - count);
      wanted += count;
      for (let n = 0; n < count && events.length < STREAM_EVENTS_PER_SECOND; n += 1) {
        stream.sequence += 1;
        events.push(makeEvent(state.seed, stream.sequence, stream.rand, now - Math.floor(stream.rand() * elapsedMs)));
      }
    }
    if (wanted === 0) return null;
    events.sort((a, b) => a.received_at.localeCompare(b.received_at));
    return { sent_at: iso(now), events, suppressed: Math.max(0, wanted - events.length) };
  }

  openStream(candidateId: string | undefined, seed: number): UnmatchedStreamCursor {
    if (candidateId !== undefined) this.candidate(candidateId);
    return { candidateId, carry: new Map(), sequence: 0, rand: seededRandom(seed) };
  }

  suggest(body: unknown): MappingSuggestion {
    if (!isRecord(body)) throw badRequest('본문은 객체다.');
    const samples = readSamples(body['samples'], 1, SUGGESTION_SAMPLE_LIMIT, '제안');
    const candidateId = typeof body['candidate_id'] === 'string' ? body['candidate_id'] : null;
    const state = candidateId === null ? undefined : this.candidate(candidateId);
    const classUid = body['class_uid'];
    if (classUid !== undefined && (typeof classUid !== 'number' || ocsfClass(classUid) === undefined)) {
      throw badRequest('class_uid가 카탈로그에 없다.');
    }
    const first = samples[0] as LogSample;
    const detection = detectFormat(first.raw);
    const parsed = samples
      .map((sample) => parseByFormat(sample.raw, detection.format))
      .filter((fields): fields is NonNullable<typeof fields> => fields !== null);
    return suggest({
      candidateId,
      format: detection.format,
      formatConfidence: detection.confidence,
      parsed,
      sampleIds: samples.map((sample) => sample.id),
      listener: listenerKey(first),
      signature: signatureOf(first.raw, detection.format),
      suggestedName: state?.seed.suggestedName ?? null,
      classUid: typeof classUid === 'number' ? classUid : undefined,
    });
  }

  /** 붙여넣은 샘플(J44). server와 같은 상한: 글 256 KiB(413), 샘플 200줄, 제안 50줄. */
  suggestPasted(body: unknown): PastedSuggestion {
    if (!isRecord(body)) throw badRequest('본문은 객체다.');
    const text = body['text'];
    if (typeof text !== 'string' || text.length === 0 || text.length > PASTE_TEXT_CHARS) {
      throw badRequest(`text는 1~${PASTE_TEXT_CHARS}자 문자열이다.`, [{ pointer: '/text', reason: '1자 이상 문자열' }]);
    }
    if (new TextEncoder().encode(text).length > PASTE_TEXT_BYTES) {
      throw new HttpProblem(413, 'urn:problem:common.payload-too-large', '요청 본문이 크기 상한을 넘었다', `붙여넣은 글 상한은 UTF-8 ${PASTE_TEXT_BYTES}바이트다`);
    }
    const listener = body['listener'];
    if (!isRecord(listener) || !['udp', 'tcp', 'tls', 'http'].includes(String(listener['protocol'])) || typeof listener['port'] !== 'number' || !Number.isInteger(listener['port']) || listener['port'] < 1 || listener['port'] > 65_535) {
      throw badRequest('listener는 {protocol: udp|tcp|tls|http, port: 1~65535}다.', [{ pointer: '/listener', reason: '리스너' }]);
    }
    const format = body['format'];
    if (format != null && !['cef', 'leef', 'json', 'csv', 'kv', 'unknown'].includes(String(format))) throw badRequest('format이 LogFormat이 아니다.');
    const header = body['csv_header'] ?? 'auto';
    if (header !== 'auto' && header !== 'first_line' && header !== 'none') throw badRequest('csv_header는 auto|first_line|none이다.');
    const logName = typeof body['log_name'] === 'string' && body['log_name'].trim() !== '' ? body['log_name'].slice(0, 128) : null;
    const classUid = body['class_uid'];
    if (classUid !== undefined && (typeof classUid !== 'number' || ocsfClass(classUid) === undefined)) {
      throw badRequest('class_uid가 카탈로그에 없다.');
    }
    const result = splitPasted(text, { protocol: listener['protocol'] as LogSample['listener']['protocol'], port: listener['port'] }, iso(this.clock()), (format ?? null) as PastedSuggestion['suggestion']['detected_format'] | null, header as HeaderMode);
    if (result.samples.length === 0) throw badRequest('샘플로 쓸 줄이 없다(빈 줄과 칸 이름 줄만 있다).', [{ pointer: '/text', reason: '샘플 없음' }]);
    const head = result.samples.slice(0, SUGGESTION_SAMPLE_LIMIT);
    const options = { csvDelimiter: result.csvDelimiter ?? undefined };
    const parsed = head
      .map((sample) => parseByFormat(sample.raw, result.format, options))
      .filter((fields): fields is NonNullable<typeof fields> => fields !== null);
    const labels = new Map(result.split.column_names.map((name, index) => [`col_${index + 1}`, name] as const));
    const first = head[0] as LogSample;
    const suggestion = suggest({
      candidateId: null,
      format: result.format,
      formatConfidence: result.formatConfidence,
      parsed,
      sampleIds: head.map((sample) => sample.id),
      listener: listenerKey(first),
      signature: signatureOf(first.raw, result.format),
      suggestedName: logName,
      classUid: typeof classUid === 'number' ? classUid : undefined,
      labels,
      csvDelimiter: result.csvDelimiter ?? undefined,
      logName,
    });
    return { split: result.split, samples: result.samples, suggestion };
  }

  // ---------- 로그 유형 ----------

  private logType(logTypeId: string): LogTypeState {
    const found = this.logTypes.get(logTypeId);
    if (found === undefined) throw notFound(`로그 유형 "${logTypeId}"가 없다.`);
    return found;
  }

  listLogTypes(params: URLSearchParams): LogTypeListResponse {
    this.settle(this.clock());
    const origin = params.get('origin');
    if (origin !== null && origin !== 'builtin' && origin !== 'custom') throw badRequest('origin은 builtin·custom 중 하나다.');
    const q = (params.get('q') ?? '').toLowerCase();
    if (q.length > 128) throw badRequest('q는 128자 이하다.');
    const limit = readLimit(params);
    const all = [...this.logTypes.values()]
      .map((state) => state.logType)
      .filter((logType) => origin === null || logType.origin === origin)
      .filter(
        (logType) =>
          q.length === 0 ||
          [logType.display_name, logType.source.product_name, logType.source.log_name ?? ''].some((text) => text.toLowerCase().includes(q)),
      )
      // 사용자 유형(대개 지금 작업 중인 것)이 먼저 보이게 한다.
      .sort((a, b) => (a.origin === b.origin ? a.display_name.localeCompare(b.display_name) : a.origin === 'custom' ? -1 : 1));
    return { log_types: all.slice(0, limit), page: { next_cursor: null, has_more: all.length > limit } };
  }

  getLogType(logTypeId: string): LogTypeDetail {
    this.settle(this.clock());
    return this.detail(this.logType(logTypeId));
  }

  private detail(state: LogTypeState): LogTypeDetail {
    return {
      log_type: state.logType,
      active: state.versions.find((version) => version.state === 'active') ?? null,
      draft: state.versions.find((version) => version.state === 'draft') ?? null,
    };
  }

  createLogType(body: unknown): LogTypeDetail {
    if (!isRecord(body)) throw badRequest('본문은 객체다.');
    const create = body as Partial<LogTypeCreate>;
    const name = typeof create.display_name === 'string' ? create.display_name.trim() : '';
    if (name.length === 0 || name.length > 128) throw badRequest('display_name은 1~128자다.');
    const mapping = readMapping(create.mapping);
    const samples = readDraftSamples(create.samples);
    const candidateId = create.candidate_id ?? null;
    if (candidateId !== null) {
      const candidate = this.candidate(candidateId);
      if (candidate.logTypeId !== null) {
        throw new HttpProblem(409, 'urn:problem:common.conflict', '현재 상태와 충돌한다', `후보에 이미 로그 유형 ${candidate.logTypeId}가 있다.`);
      }
    }
    const id = this.newLogTypeId(name);
    const now = this.clock();
    const version: MappingVersion = {
      log_type_id: id,
      version: 1,
      state: 'draft',
      revision: 1,
      based_on_version: null,
      mapping,
      samples,
      issues: validateMapping(mapping),
      created_at: iso(now),
      created_by: ACTOR,
      comment: typeof create.comment === 'string' ? create.comment.slice(0, 512) : null,
    };
    const state: LogTypeState = {
      logType: {
        id,
        display_name: name,
        origin: 'custom',
        module_id: null,
        source: mapping.source,
        class_uid: mapping.event_class.class_uid,
        class_name: ocsfClass(mapping.event_class.class_uid)?.name ?? String(mapping.event_class.class_uid),
        format: mapping.format,
        active_version: null,
        draft_version: 1,
        updated_at: iso(now),
      },
      versions: [version],
      activations: [],
      candidateId,
    };
    this.logTypes.set(id, state);
    if (candidateId !== null) {
      const candidate = this.candidate(candidateId);
      candidate.status = 'drafting';
      candidate.logTypeId = id;
    }
    return this.detail(state);
  }

  private newLogTypeId(name: string): string {
    const base = name.toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '').slice(0, 48) || 'log-type';
    let id = `custom-${base}`;
    for (let n = 2; this.logTypes.has(id); n += 1) id = `custom-${base}-${n}`;
    return id;
  }

  saveDraft(logTypeId: string, body: unknown): MappingVersion {
    const state = this.logType(logTypeId);
    if (!isRecord(body)) throw badRequest('본문은 객체다.');
    const save = body as Partial<DraftSave>;
    if (save.base_revision === undefined) throw badRequest('base_revision이 필요하다(초안이 없으면 null).');
    const mapping = readMapping(save.mapping);
    const samples = readDraftSamples(save.samples);
    const now = this.clock();
    const draft = state.versions.find((version) => version.state === 'draft');
    if (draft !== undefined) {
      if (save.base_revision !== draft.revision) {
        throw new HttpProblem(
          409,
          'urn:problem:common.conflict',
          '현재 상태와 충돌한다',
          `초안이 revision ${draft.revision}으로 바뀌었다(보낸 값 ${String(save.base_revision)}). 다시 불러온 뒤 고친다.`,
        );
      }
      draft.revision += 1;
      draft.mapping = mapping;
      draft.samples = samples;
      draft.issues = validateMapping(mapping);
      draft.created_at = iso(now);
      draft.comment = typeof save.comment === 'string' ? save.comment.slice(0, 512) : draft.comment;
      state.logType.updated_at = iso(now);
      return draft;
    }
    if (save.base_revision !== null) throw new HttpProblem(409, 'urn:problem:common.conflict', '현재 상태와 충돌한다', '초안이 없다. base_revision은 null이다.');
    const next = Math.max(0, ...state.versions.map((version) => version.version)) + 1;
    const created: MappingVersion = {
      log_type_id: logTypeId,
      version: next,
      state: 'draft',
      revision: 1,
      based_on_version: save.based_on_version ?? state.logType.active_version,
      mapping,
      samples,
      issues: validateMapping(mapping),
      created_at: iso(now),
      created_by: ACTOR,
      comment: typeof save.comment === 'string' ? save.comment.slice(0, 512) : null,
    };
    state.versions.push(created);
    state.logType.draft_version = next;
    state.logType.updated_at = iso(now);
    return created;
  }

  discardDraft(logTypeId: string): void {
    const state = this.logType(logTypeId);
    if (state.activations.some((activation) => activation.status === 'pending' && activation.version === state.logType.draft_version)) {
      throw new HttpProblem(409, 'urn:problem:common.conflict', '현재 상태와 충돌한다', '적용 중인 초안은 버릴 수 없다.');
    }
    state.versions = state.versions.filter((version) => version.state !== 'draft');
    state.logType.draft_version = null;
  }

  listVersions(logTypeId: string): VersionListResponse {
    this.settle(this.clock());
    const state = this.logType(logTypeId);
    return {
      log_type_id: logTypeId,
      versions: [...state.versions]
        .sort((a, b) => b.version - a.version)
        .map((version) => ({
          version: version.version,
          state: version.state,
          created_at: version.created_at,
          created_by: version.created_by,
          comment: version.comment,
          issue_count: version.issues.filter((issue) => issue.severity === 'error').length,
        })),
    };
  }

  getVersion(logTypeId: string, versionText: string): MappingVersion {
    this.settle(this.clock());
    const version = Number(versionText);
    if (!Number.isInteger(version) || version < 1) throw badRequest('version은 1 이상의 정수다.');
    const found = this.logType(logTypeId).versions.find((candidate) => candidate.version === version);
    if (found === undefined) throw notFound(`로그 유형 ${logTypeId}에 버전 ${version}이 없다.`);
    return found;
  }

  preview(body: unknown): PreviewResponse {
    if (!isRecord(body)) throw badRequest('본문은 객체다.');
    const request = body as Partial<PreviewRequest>;
    const mapping = readMapping(request.mapping);
    const samples = readSamples(request.samples, 1, PREVIEW_SAMPLE_LIMIT, '미리보기');
    return runPreview(mapping, samples, this.clock());
  }

  // ---------- 적용 ----------

  listActivations(logTypeId: string): { log_type_id: string; activations: Activation[] } {
    this.settle(this.clock());
    const state = this.logType(logTypeId);
    return { log_type_id: logTypeId, activations: [...state.activations].reverse() };
  }

  activate(logTypeId: string, body: unknown): Activation {
    this.settle(this.clock());
    const state = this.logType(logTypeId);
    if (!isRecord(body) || typeof body['version'] !== 'number' || !Number.isInteger(body['version'])) {
      throw badRequest('version(정수)이 필요하다.');
    }
    const versionNumber = body['version'];
    const version = state.versions.find((candidate) => candidate.version === versionNumber);
    if (version === undefined) throw notFound(`버전 ${versionNumber}이 없다.`);
    if (state.activations.some((activation) => activation.status === 'pending')) {
      throw new HttpProblem(409, 'urn:problem:common.conflict', '현재 상태와 충돌한다', '이 로그 유형에 진행 중인 적용이 있다.');
    }
    if (version.state === 'active') {
      throw new HttpProblem(409, 'urn:problem:common.conflict', '현재 상태와 충돌한다', `버전 ${versionNumber}은 이미 활성이다.`);
    }
    const errors = version.issues.filter((issue) => issue.severity === 'error');
    if (errors.length > 0) {
      throw new HttpProblem(
        422,
        'urn:problem:data.ingest.mapping-invalid',
        '매핑에 오류가 있어 적용할 수 없다',
        `오류 ${errors.length}건`,
        errors.slice(0, 100).map((issue) => ({ reason: issue.message, pointer: issue.pointer })),
      );
    }
    const now = this.clock();
    const comment = body['comment'];
    const activation: Activation = {
      id: `act-${String(this.nextActivation++).padStart(5, '0')}`,
      log_type_id: logTypeId,
      version: versionNumber,
      previous_version: state.logType.active_version,
      kind: version.state === 'draft' ? 'activate' : 'rollback',
      status: 'pending',
      requested_at: iso(now),
      applied_at: null,
      requested_by: ACTOR,
      comment: typeof comment === 'string' ? comment.slice(0, 512) : null,
      detail: null,
    };
    state.activations.push(activation);
    return activation;
  }
}

/** 스트림 구독 하나의 상태(목). 원본은 담지 않는다 — 다음 원본을 만들 난수와 소수 건수만. */
export interface UnmatchedStreamCursor {
  readonly candidateId: string | undefined;
  readonly carry: Map<string, number>;
  sequence: number;
  readonly rand: () => number;
}

function readSamples(value: unknown, min: number, max: number, what: string): LogSample[] {
  if (!Array.isArray(value) || value.length < min || value.length > max) {
    throw badRequest(`${what} samples는 ${min}~${max}건의 배열이다.`);
  }
  value.forEach((sample, index) => {
    if (
      !isRecord(sample) ||
      typeof sample['raw'] !== 'string' ||
      typeof sample['id'] !== 'string' ||
      typeof sample['sender_ip'] !== 'string' ||
      !isRecord(sample['listener'])
    ) {
      throw badRequest(`samples[${index}]의 id·raw·sender_ip·listener가 필요하다.`);
    }
    if (sample['raw'].length > 8192) throw badRequest(`samples[${index}].raw가 8192자를 넘는다.`);
  });
  return value as LogSample[];
}

/** 초안 샘플은 미등록 로그에서 남는 유일한 원본이라 상한을 엄격히 본다(20건·64 KiB). */
function readDraftSamples(value: unknown): LogSample[] {
  const samples = value === undefined ? [] : readSamples(value, 0, DRAFT_SAMPLE_LIMIT, '초안');
  const bytes = samples.reduce((sum, sample) => sum + Buffer.byteLength(sample.raw), 0);
  if (bytes > DRAFT_SAMPLE_BYTES) {
    throw new HttpProblem(
      413,
      'urn:problem:common.payload-too-large',
      '요청 본문이 상한을 넘었다',
      `초안 샘플 원본 합계 ${bytes}바이트가 상한 ${DRAFT_SAMPLE_BYTES}바이트를 넘는다.`,
    );
  }
  return samples;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function readLimit(params: URLSearchParams): number {
  const raw = params.get('limit');
  const limit = raw === null ? DEFAULT_LIST_LIMIT : Number(raw);
  if (!Number.isInteger(limit) || limit < 1 || limit > 1000) throw badRequest('limit은 1~1000의 정수다 (common.yaml parameters.Limit).');
  return limit;
}

/**
 * 매핑 문서의 **모양**만 가볍게 본다(필수 칸·배열 상한). 뜻의 검증은 `validateMapping`이 `issues`로 돌려준다 —
 * 모양이 틀리면 400, 뜻이 틀리면 저장은 되고 문제로 보인다(명세 saveDraft 설명).
 */
function readMapping(value: unknown): MappingDocument {
  if (!isRecord(value)) throw badRequest('mapping이 없다.');
  const fields = value['fields'];
  const identification = value['identification'];
  const source = value['source'];
  const eventClass = value['event_class'];
  if (!Array.isArray(fields) || fields.length > 512) throw badRequest('mapping.fields는 512개 이하의 배열이다.');
  if (!isRecord(identification) || !Array.isArray(identification['conditions'])) throw badRequest('mapping.identification.conditions가 없다.');
  const conditions = identification['conditions'] as unknown[];
  if (conditions.length < 1 || conditions.length > 16) throw badRequest('식별 조건은 1~16개다.');
  if (!isRecord(source) || typeof source['vendor_name'] !== 'string' || typeof source['product_name'] !== 'string') {
    throw badRequest('mapping.source의 vendor_name·product_name이 필요하다.');
  }
  if (!isRecord(eventClass) || typeof eventClass['class_uid'] !== 'number' || !isRecord(eventClass['activity'])) {
    throw badRequest('mapping.event_class가 없다.');
  }
  for (const [index, field] of fields.entries()) {
    if (!isRecord(field) || !Array.isArray(field['from']) || typeof field['transform'] !== 'string' || typeof field['disposition'] !== 'string') {
      throw badRequest(`mapping.fields[${index}]의 from·disposition·transform이 필요하다.`);
    }
  }
  if (typeof value['format'] !== 'string') throw badRequest('mapping.format이 없다.');
  return value as unknown as MappingDocument;
}

function signatureOf(raw: string, format: string): string {
  const body = raw.slice(raw.search(/CEF:|LEEF:/) >= 0 ? raw.search(/CEF:|LEEF:/) : 0);
  if (format === 'cef' || format === 'leef') return body.split('|').slice(0, 4).join('|').slice(0, 256);
  if (format === 'json') {
    try {
      const parsed: unknown = JSON.parse(raw);
      if (isRecord(parsed)) return `json{${Object.keys(parsed).slice(0, 6).join(',')}}`.slice(0, 256);
    } catch {
      // 감지가 json이라고 했지만 이 건은 깨졌다. 아래 일반 표기로 넘어간다.
    }
  }
  if (format === 'csv') return `csv:${raw.split(',').length} cols`;
  if (format === 'kv') {
    const keys = [...raw.matchAll(/(?:^|\s)([A-Za-z_][A-Za-z0-9_]*)=/g)].map((match) => match[1]).slice(0, 6);
    return `kv{${keys.join(',')}}`.slice(0, 256);
  }
  return raw.slice(0, 32);
}
