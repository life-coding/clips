/**
 * 명세 기반 목 서버 (`spec/openapi/data-query.yaml`, `ops-metrics.yaml`, `log-onboarding.yaml`, S5의 `device-registry.yaml`·`ingest-config.yaml`).
 *
 * 왜 Prism 같은 범용 목 도구를 쓰지 않았는지는 web/README.md에 적었다. 요약하면
 * 이 콘솔이 필요한 것은 **상태를 가진 목**이다: SSE 1초 주기, 커서 페이징의 연속성,
 * 리스너·부하 생성의 상태 전이. 정적 예제 응답으로는 화면 4개가 돌지 않는다.
 *
 * `/internal/metrics`는 **구현하지 않는다.** web이 부르지 않는 경로다 (ADR-0008).
 */
import { createServer, type IncomingMessage, type Server, type ServerResponse } from 'node:http';
import { AccessStore } from './access.ts';
import { routeJ34, type J34Stores } from './access-routes.ts';
import { AuditStore } from './audit.ts';
import { ForwardingStore } from './forwarding.ts';
import { ReportStore } from './reports.ts';
import { routeReports } from './reports-routes.ts';
import { randomUUID } from 'node:crypto';
import type { DataQueryComponents } from '@web/api-client';
import {
  CATALOG_FIELDS,
  DICTIONARIES,
  SCHEMA_VERSION,
  dictionary,
  fieldsInScope,
  readScope,
  selectPreset,
} from './catalog.ts';
import { HttpProblem, badRequest, notFound } from './problems.ts';
import { parseMockDslDetailed } from './dsl.ts';
import { SavedSearchStore, estimateExport, suggestValues, type MockActor } from './search-convenience.ts';
import {
  DEFAULT_ENGINE,
  REGISTERED_ENGINES,
  compareFingerprints,
  runSearch,
  runStats,
  type RegisteredEngine,
} from './query.ts';
import { MockState, type MockScenario } from './state.ts';
import { SNAPSHOT_WINDOW_SECONDS } from './pipeline.ts';
import { OnboardingStore } from './onboarding/store.ts';
import { deviceTypePresence } from './device-types.ts';
import { deviceOutages, storageDaily } from './storage-outages.ts';
import { routeOnboarding } from './onboarding/routes.ts';
import { LogExportStore } from './log-export.ts';
import { AlertStore } from './alerts.ts';
import { AlertSettingsStore } from './alert-settings.ts';
import { routeAlertSettings } from './alert-settings-routes.ts';
import { RetentionStore } from './retention.ts';

type FieldListResponse = DataQueryComponents['schemas']['FieldListResponse'];
type DictionaryListResponse = DataQueryComponents['schemas']['DictionaryListResponse'];
type CompareResponse = DataQueryComponents['schemas']['CompareResponse'];
type CompareEngineResult = DataQueryComponents['schemas']['CompareEngineResult'];

/** 요청 본문 상한. 역직렬화 폭탄을 막는다 (docs/coding-rules.md §3.1). */
const MAX_BODY_BYTES = 2 * 1024 * 1024;

/** SSE keep-alive 주기(ms). ops-metrics.yaml이 15초로 정했다. */
const KEEP_ALIVE_MS = 15_000;

/** 필드 목록의 기본 페이지 크기. common.yaml `Limit.default`와 같다. */
const DEFAULT_FIELD_LIMIT = 100;

export interface MockServerOptions {
  readonly port: number;
  readonly host: string;
  readonly scenario?: MockScenario;
  /**
   * 개발 편의를 위한 CORS 허용. **목 서버 전용**이다.
   * 콘솔을 개발 서버 프록시로 붙이면 필요 없지만, `VITE_API_BASE_URL`로 목을 직접
   * 가리키는 경우를 위해 켜 둔다. 실제 서버에는 이런 설정이 없다.
   */
  readonly allowCors?: boolean;
}

export interface RunningMockServer {
  readonly server: Server;
  readonly port: number;
  readonly close: () => Promise<void>;
}

function readBody(request: IncomingMessage): Promise<unknown> {
  return new Promise((resolve, reject) => {
    const chunks: Buffer[] = [];
    let size = 0;
    request.on('data', (chunk: Buffer) => {
      size += chunk.length;
      if (size > MAX_BODY_BYTES) {
        reject(badRequest(`본문이 상한(${MAX_BODY_BYTES} 바이트)을 넘었다.`));
        request.destroy();
        return;
      }
      chunks.push(chunk);
    });
    request.on('end', () => {
      const text = Buffer.concat(chunks).toString('utf8');
      if (text.trim().length === 0) {
        resolve(undefined);
        return;
      }
      try {
        resolve(JSON.parse(text));
      } catch (cause) {
        reject(badRequest(`본문이 JSON이 아니다: ${(cause as Error).message}`));
      }
    });
    request.on('error', reject);
  });
}

function sendJson(
  response: ServerResponse,
  status: number,
  body: unknown,
  requestId: string,
): void {
  const payload = JSON.stringify(body);
  response.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(payload),
    'X-Request-Id': requestId,
  });
  response.end(payload);
}

function sendProblem(response: ServerResponse, problem: HttpProblem, requestId: string): void {
  const payload = JSON.stringify(problem.toBody(requestId));
  response.writeHead(problem.status, {
    'Content-Type': 'application/problem+json; charset=utf-8',
    'Content-Length': Buffer.byteLength(payload),
    'X-Request-Id': requestId,
  });
  response.end(payload);
}

/**
 * `GET /api/v1/logs/fields`. 범위(`category`·`device_type`·`module_id`)는 서버와 같은 규칙으로 좁힌다(H2):
 * 사전에 없는 값은 400, 사전에 있지만 필드 매핑이 없는 모듈·장비 유형은 422.
 */
function listFields(url: URL): FieldListResponse {
  const tier = url.searchParams.get('tier');
  const q = url.searchParams.get('q');
  if (tier !== null && tier !== 'common' && tier !== 'category' && tier !== 'device') {
    throw badRequest('tier는 common·category·device 중 하나다.');
  }
  if (q !== null && q.length > 128) throw badRequest('q는 128자 이하다.');
  const limitRaw = url.searchParams.get('limit');
  const limit = limitRaw === null ? DEFAULT_FIELD_LIMIT : Number(limitRaw);
  if (!Number.isInteger(limit) || limit < 1 || limit > 1000) {
    throw badRequest('limit은 1~1000의 정수다 (common.yaml parameters.Limit).');
  }
  const cursorRaw = url.searchParams.get('cursor');
  const offset = cursorRaw === null ? 0 : readFieldCursor(cursorRaw);
  const inScope = fieldsInScope(readScope(url.searchParams));

  const filtered = CATALOG_FIELDS.map((field) => field.descriptor).filter((descriptor) => {
    if (inScope !== null && !inScope.has(descriptor.name)) return false;
    if (tier !== null && descriptor.tier !== tier) return false;
    // q는 이름·별칭 접두어다 (data-query.yaml listLogFields).
    if (q !== null && !descriptor.name.startsWith(q) && !(descriptor.aliases ?? []).some((a) => a.startsWith(q))) {
      return false;
    }
    return true;
  });

  const page = filtered.slice(offset, offset + limit);
  const hasMore = offset + page.length < filtered.length;
  return {
    schema_version: SCHEMA_VERSION,
    fields: page,
    page: {
      has_more: hasMore,
      next_cursor: hasMore
        ? Buffer.from(String(offset + page.length), 'utf8').toString('base64url')
        : null,
    },
  };
}

/** 사전 목록. 페이징하지 않는다 (data-query.yaml listDictionaries). */
function listDictionaryResponse(): DictionaryListResponse {
  return {
    dictionaries: DICTIONARIES.map((entry) => ({
      name: entry.name,
      version: entry.version,
      key_type: entry.key_type,
      entry_count: entry.entries.length,
      description: entry.description ?? null,
    })),
  };
}

/**
 * 조건부 요청. `If-None-Match`가 `ETag`와 같으면 본문 없이 304다(RFC 9110 §13.1.2).
 * 목의 ETag는 버전에서 만든다 — 클라이언트는 해석하지 않는다.
 */
function sendCached(
  request: IncomingMessage,
  response: ServerResponse,
  etag: string,
  body: unknown,
  requestId: string,
): void {
  const ifNoneMatch = request.headers['if-none-match'];
  if (typeof ifNoneMatch === 'string' && ifNoneMatch.split(',').some((tag) => tag.trim() === etag || tag.trim() === '*')) {
    response.writeHead(304, { ETag: etag, 'X-Request-Id': requestId });
    response.end();
    return;
  }
  response.setHeader('ETag', etag);
  sendJson(response, 200, body, requestId);
}

/** 사전 이름 규칙 (data-query.yaml `DictionaryName`). */
const DICTIONARY_NAME = /^[a-z][a-z0-9_]{0,63}$/;

function readFieldCursor(raw: string): number {
  const text = Buffer.from(raw, 'base64url').toString('utf8');
  const offset = Number(text);
  if (!Number.isInteger(offset) || offset < 0) {
    throw badRequest('필드 목록 커서가 손상되었다.');
  }
  return offset;
}

function runCompare(body: unknown, state: MockState, requestId: string): CompareResponse {
  if (typeof body !== 'object' || body === null) throw badRequest('본문이 객체가 아니다.');
  const record = body as Record<string, unknown>;
  const kind = record['kind'];
  if (kind !== 'search' && kind !== 'stats') throw badRequest('kind는 search 또는 stats다.');

  const engines = record['engines'];
  if (!Array.isArray(engines) || engines.length === 0 || engines.length > 4) {
    throw badRequest('engines는 1~4개여야 한다.');
  }
  const unique = new Set(engines.map(String));
  if (unique.size !== engines.length) throw badRequest('engines에 중복이 있다.');

  const request = record['request'];
  if (typeof request !== 'object' || request === null) {
    throw badRequest('request가 객체가 아니다.');
  }
  const rawMode = record['compare_mode'] ?? 'rows';
  if (rawMode !== 'rows' && rawMode !== 'row_count' && rawMode !== 'none') {
    throw badRequest('compare_mode는 rows·row_count·none 중 하나다.');
  }
  const mode = rawMode;

  const results: CompareEngineResult[] = [];
  const fingerprintsByEngine = new Map<string, readonly string[]>();

  for (const raw of engines) {
    const name = String(raw);
    const registered = REGISTERED_ENGINES.find((candidate) => candidate === name);
    if (registered === undefined) {
      // 한쪽 엔진이 없어도 200이다. 비교 자체가 실패한 것이 아니다 (data-query.yaml).
      results.push({
        engine: name,
        status: 'unavailable',
        took_ms: null,
        scanned_rows: null,
        returned_rows: null,
        truncated: null,
        from_rollup: null,
        problem: {
          type: 'urn:problem:data.query.engine-unavailable',
          title: '요청한 엔진을 쓸 수 없다',
          status: 503,
          detail: `엔진 "${name}"이 등록되지 않았다.`,
          request_id: requestId,
        },
      });
      continue;
    }
    results.push(runOneEngine(kind, request, registered, state, requestId, fingerprintsByEngine));
  }

  const succeeded = [...fingerprintsByEngine.keys()];
  // 실행된 엔진이 2개 미만이거나 compare_mode가 none이면 results_match는 null이다.
  if (succeeded.length < 2 || mode === 'none') {
    return {
      results_match: null,
      mismatch_reason: null,
      compare_mode: mode,
      engines: results,
      request_id: requestId,
    };
  }

  const [firstName, ...restNames] = succeeded;
  const first = fingerprintsByEngine.get(firstName as string) ?? [];
  let match = true;
  let reason: string | null = null;
  for (const name of restNames) {
    const other = fingerprintsByEngine.get(name) ?? [];
    const verdict = compareFingerprints(mode, first, other);
    if (!verdict.match) {
      match = false;
      reason = `${firstName} vs ${name}: ${verdict.reason ?? '다르다'}`;
      break;
    }
  }

  return {
    results_match: match,
    mismatch_reason: reason,
    compare_mode: mode,
    engines: results,
    request_id: requestId,
  };
}

function runOneEngine(
  kind: 'search' | 'stats',
  request: object,
  engine: RegisteredEngine,
  state: MockState,
  requestId: string,
  fingerprints: Map<string, readonly string[]>,
): CompareEngineResult {
  try {
    if (kind === 'search') {
      const outcome = runSearch(request, state.events, requestId, engine);
      fingerprints.set(engine, outcome.rowFingerprints);
      const meta = outcome.response.meta;
      return {
        engine,
        status: 'ok',
        took_ms: meta.took_ms,
        scanned_rows: meta.scanned_rows ?? null,
        returned_rows: meta.returned_rows,
        truncated: meta.truncated,
        from_rollup: null,
        problem: null,
      };
    }
    const outcome = runStats(request, state.events, requestId, engine);
    fingerprints.set(engine, outcome.rowFingerprints);
    const meta = outcome.response.meta;
    return {
      engine,
      status: 'ok',
      took_ms: meta.took_ms,
      scanned_rows: meta.scanned_rows ?? null,
      returned_rows: meta.returned_rows,
      truncated: meta.truncated,
      from_rollup: meta.from_rollup ?? null,
      problem: null,
    };
  } catch (cause) {
    // 한쪽 엔진이 실패해도 200을 돌려준다. 오류를 삼키지 않고 problem에 담는다.
    if (cause instanceof HttpProblem) {
      return {
        engine,
        status: 'error',
        took_ms: null,
        scanned_rows: null,
        returned_rows: null,
        truncated: null,
        from_rollup: null,
        problem: cause.toBody(requestId),
      };
    }
    throw cause;
  }
}

function startSse(
  response: ServerResponse,
  state: MockState,
  requestId: string,
): void {
  response.writeHead(200, {
    'Content-Type': 'text/event-stream; charset=utf-8',
    'Cache-Control': 'no-store',
    Connection: 'keep-alive',
    'X-Accel-Buffering': 'no',
    'X-Request-Id': requestId,
  });

  const sendSnapshot = (): void => {
    const nowMs = Date.now();
    const snapshot = state.tickAndSnapshot(nowMs);
    // id는 collected_at의 epoch 밀리초다. 재연결 시 Last-Event-ID로 쓴다.
    response.write(`event: snapshot\nid: ${Date.parse(snapshot.collected_at)}\n`);
    response.write(`data: ${JSON.stringify(snapshot)}\n\n`);
  };

  sendSnapshot();
  const snapshotTimer = setInterval(sendSnapshot, SNAPSHOT_WINDOW_SECONDS * 1000);
  const keepAliveTimer = setInterval(() => response.write(': keep-alive\n\n'), KEEP_ALIVE_MS);

  // 연결이 끊기면 타이머를 반드시 정리한다. 안 하면 핸들이 쌓여 프로세스가 안 죽는다.
  const stop = (): void => {
    clearInterval(snapshotTimer);
    clearInterval(keepAliveTimer);
  };
  response.on('close', stop);
  response.on('error', stop);
}

/**
 * 미등록 원본 SSE (log-onboarding.yaml `streamUnmatched`). 1초마다 그 사이 "들어온" 원본을 만들어 보내고 버린다 —
 * 목도 원본을 쌓지 않는다. 원본이 없는 초에는 보내지 않고, keep-alive는 파이프라인 스트림과 같다.
 */
function startUnmatchedSse(response: ServerResponse, store: OnboardingStore, url: URL, requestId: string): void {
  const candidateId = url.searchParams.get('candidate_id') ?? undefined;
  // 모르는 후보면 여기서 404 problem이 던져진다(헤더를 쓰기 전이라 problem 응답이 된다).
  const cursor = store.openStream(candidateId, Date.now() & 0xffff);
  response.writeHead(200, {
    'Content-Type': 'text/event-stream; charset=utf-8',
    'Cache-Control': 'no-store',
    Connection: 'keep-alive',
    'X-Accel-Buffering': 'no',
    'X-Request-Id': requestId,
  });
  // 첫 묶음을 바로 보낸다. 화면을 열자마자 빈 표만 보이지 않게(목의 편의 — 실제는 들어올 때까지 기다린다).
  let last = Date.now() - 3_000;
  const send = (): void => {
    const now = Date.now();
    const batch = store.nextBatch(cursor, now - last);
    last = now;
    if (batch === null) return;
    response.write(`event: unmatched\nid: ${Date.parse(batch.sent_at)}\n`);
    response.write(`data: ${JSON.stringify(batch)}\n\n`);
  };
  send();
  const batchTimer = setInterval(send, 1000);
  const keepAliveTimer = setInterval(() => response.write(': keep-alive\n\n'), KEEP_ALIVE_MS);
  const stop = (): void => {
    clearInterval(batchTimer);
    clearInterval(keepAliveTimer);
  };
  response.on('close', stop);
  response.on('error', stop);
}

export function createMockServer(options: MockServerOptions): Server {
  // 로그 유형 적용도 장비·리스너와 같은 전역 리비전을 올린다(IC-D11). 두 상태가 서로를 알아야 해서 늦게 묶는다.
  let state: MockState | null = null;
  const onboarding = new OnboardingStore(Date.now, () => state?.revision.bump(Date.now()));
  state = new MockState(options.scenario, Date.now(), (id) => onboarding.hasLogType(id));
  const ready = state;
  // J34: 계정·세션·보안 정책, 감사, 전송 규칙. 계정 목의 바꾸는 요청은 감사 목에 남는다.
  const startMs = Date.now();
  const audit = new AuditStore(Date.now, startMs, options.scenario?.auditBroken === true);
  const access = new AccessStore(startMs, options.scenario?.session ?? 'superadmin', (entry) => audit.record(entry));
  const forwarding = new ForwardingStore(startMs, options.scenario?.forwarding ?? 'normal', () => ready.events);
  const j34: J34Stores = { access, audit, forwarding };
  // J31: 알람 목록·처리. 처리한 사람은 계정 목의 지금 세션이다. 진행 중 사건 알람의 건수는 지금 목 로그에서 센다.
  // J41: 알람 룰·채널·유지보수 창. 알람 목이 룰 하나를 볼 때도 이 저장소를 본다(덮어쓰기가 적용된 값).
  const settings = new AlertSettingsStore(startMs, {
    currentUser: () => access.currentUser(),
    require: (permission, what) => access.require(permission, what),
    audit: (entry) => audit.record(entry),
    events: () => ready.events,
  });
  const alerts = new AlertStore(startMs, () => ready.events, 'admin', () => access.currentUser(), (id) => settings.findRule(id));
  // J40: 보고서 만들기·이력·예약. 예약 쓰기·다시 보내기는 감사 목에 남는다(RP-D8). 메일 서버는 J41 채널 목의 메일 채널이다(RP-D11).
  // J42: 저장된 검색(프로세스 메모리).
  const saved = new SavedSearchStore();
  const logExports = new LogExportStore(() => ready.events);
  const reports = new ReportStore(startMs, { currentUser: () => access.currentUser(), audit: (entry) => audit.record(entry), channels: () => settings.listChannels().channels });
  // FX11: 원본 보관 기간(프로세스 메모리).
  const retention = new RetentionStore();

  return createServer((request, response) => {
    const requestId = request.headers['x-request-id'];
    const id = typeof requestId === 'string' && requestId.length > 0 ? requestId : randomUUID();

    if (options.allowCors !== false) {
      const origin = request.headers.origin;
      response.setHeader('Access-Control-Allow-Origin', origin ?? '*');
      response.setHeader('Access-Control-Allow-Credentials', 'true');
      response.setHeader('Access-Control-Allow-Headers', 'Content-Type, X-Request-Id, If-None-Match, X-Background');
      response.setHeader('Access-Control-Allow-Methods', 'GET, POST, PUT, PATCH, DELETE, OPTIONS');
      response.setHeader('Access-Control-Expose-Headers', 'X-Request-Id, ETag');
    }
    if (request.method === 'OPTIONS') {
      response.writeHead(204);
      response.end();
      return;
    }

    void handle(request, response, ready, onboarding, alerts, settings, j34, reports, id, saved, logExports, retention).catch((cause: unknown) => {
      if (cause instanceof HttpProblem) {
        sendProblem(response, cause, id);
        return;
      }
      // 예상 못한 오류도 삼키지 않는다. 목이니 그대로 찍고 500을 돌려준다.
      console.error('[mock] 처리 중 오류:', cause);
      sendProblem(
        response,
        new HttpProblem(500, 'urn:problem:common.internal-error', '서버 오류', '목 서버 내부 오류'),
        id,
      );
    });
  });
}

async function handle(
  request: IncomingMessage,
  response: ServerResponse,
  state: MockState,
  onboarding: OnboardingStore,
  alerts: AlertStore,
  settings: AlertSettingsStore,
  j34: J34Stores,
  reports: ReportStore,
  requestId: string,
  saved: SavedSearchStore,
  logExports: LogExportStore,
  retention: RetentionStore,
): Promise<void> {
  const url = new URL(request.url ?? '/', 'http://localhost');
  const path = url.pathname;
  const method = request.method ?? 'GET';
  const nowMs = Date.now();

  // --- 세션·계정·보안 정책 (access.yaml) · 감사 (audit.yaml) · 전송 (forwarding.yaml) — J34 ---
  const j34Result = await routeJ34(j34, method, url, () => readBody(request), nowMs);
  if (j34Result !== null) {
    for (const [name, value] of Object.entries(j34Result.headers ?? {})) response.setHeader(name, value);
    if (j34Result.text !== undefined) {
      response.writeHead(j34Result.status, {
        'Content-Type': j34Result.text.contentType,
        'Content-Length': Buffer.byteLength(j34Result.text.value),
        'X-Request-Id': requestId,
        ...(j34Result.text.filename === undefined ? {} : { 'Content-Disposition': `attachment; filename="${j34Result.text.filename}"` }),
      });
      response.end(j34Result.text.value);
    } else if (j34Result.body === undefined) {
      sendEmpty(response, requestId);
    } else {
      sendJson(response, j34Result.status, j34Result.body, requestId);
    }
    return;
  }

  // 바꾸는 요청은 change 권한이 있어야 한다(실제 server의 x-permission `*:write`와 같게) — 목을 읽기 관리자로 띄워도
  // 화면의 권한 처리를 점검할 수 있게. 로그 유형 등록(제안·미리보기 포함)·수신기·장비 대장.
  const changeWhat = changeTarget(path, method);
  if (changeWhat !== null) j34.access.require('change', changeWhat);

  // --- 보고서 (reports.yaml, H38) · 보고서 작업 상태 · 통지 채널 목록 — J40 ---
  const reportResult = await routeReports(reports, j34.access, method, url, () => readBody(request), nowMs);
  if (reportResult !== null) {
    if (reportResult.file !== undefined) {
      const file = reportResult.file;
      response.writeHead(200, {
        'Content-Type': file.contentType,
        'Content-Length': file.value.byteLength,
        'X-Request-Id': requestId,
        // RP-N5: 보일 이름은 filename*(UTF-8)로 따로. 저장 이름은 ID뿐이다.
        'Content-Disposition': `attachment; filename="${file.filename}"; filename*=UTF-8''${encodeURIComponent(file.utf8Name)}`,
      });
      response.end(Buffer.from(file.value));
    } else if (reportResult.body === undefined) {
      sendEmpty(response, requestId);
    } else {
      sendJson(response, reportResult.status, reportResult.body, requestId);
    }
    return;
  }

  // --- 시스템 정보·설정 백업 (system.yaml, OP2) — 개발 콘솔이 Monitor › System 운영 정보·System › Backup 목록을 그릴 만큼만.
  // 만들기·올리기·복원은 목이 하지 않는다(파일 암호화는 server 몫) — 503으로 알린다.
  if (path === '/api/v1/system/info' && method === 'GET') {
    sendJson(
      response,
      200,
      {
        version: 'mock',
        profile: 'S',
        journal_mode: 'performance',
        time_zone: { id: 'Asia/Seoul', utc_offset: '+09:00' },
        server_time: new Date(nowMs).toISOString(),
        last_backup: null,
        last_upgrade: null,
      },
      requestId,
    );
    return;
  }
  if (path === '/api/v1/system/backups' && method === 'GET') {
    sendJson(response, 200, { items: [], keep: 10 }, requestId);
    return;
  }
  // 원본 보관 기간(system.yaml §7, FX11): 보기는 view, 미리 보기·바꾸기는 account. 바꾸기는 감사 목에 남는다.
  if (path === '/api/v1/system/retention' && method === 'GET') {
    j34.access.require('view', '원본 보관 기간');
    sendJson(response, 200, retention.settings(nowMs), requestId);
    return;
  }
  if (path === '/api/v1/system/retention/preview' && method === 'POST') {
    j34.access.require('account', '원본 보관 기간 미리 보기');
    sendJson(response, 200, retention.preview(await readBody(request), nowMs), requestId);
    return;
  }
  if (path === '/api/v1/system/retention' && method === 'PUT') {
    const me = j34.access.require('account', '원본 보관 기간 바꾸기');
    const before = retention.settings(nowMs);
    const after = retention.update(await readBody(request), nowMs);
    const days = (s: typeof before): Record<string, number | null> => Object.fromEntries(s.logs.map((g) => [g.group, g.retention_days]));
    j34.audit.record({ action: 'data:retention:write', actorId: me.id, target: { resource_type: 'log_retention', resource_id: 'logs', name: '원본 보관 기간' }, before: { logs: days(before) }, after: { logs: days(after) } });
    sendJson(response, 200, after, requestId);
    return;
  }
  if (path.startsWith('/api/v1/system/')) {
    sendProblem(
      response,
      new HttpProblem(503, 'urn:problem:common.service-unavailable', '하위 구성요소를 쓸 수 없다', '목 서버는 설정 백업·복원을 하지 않는다 — 실제 server에서 쓴다'),
      requestId,
    );
    return;
  }

  // --- 알람 (alerting.yaml, S24) — J31 ---
  if (path === '/api/v1/alerts' && method === 'GET') {
    sendJson(response, 200, alerts.list(url.searchParams, nowMs), requestId);
    return;
  }
  // FX12: 기간 알람 요약 — 알람 ID(22자 무작위)와 겹치지 않는다. 상세보다 먼저 본다.
  if (path === '/api/v1/alerts/summary' && method === 'GET') {
    sendJson(response, 200, alerts.summary(url.searchParams, nowMs), requestId);
    return;
  }
  const alertMatch = /^\/api\/v1\/alerts\/([^/]+)(?:\/(ack|assign|resolve|reopen|memos))?$/.exec(path);
  if (alertMatch !== null) {
    const alertId = decodeURIComponent(alertMatch[1] ?? '');
    const action = alertMatch[2];
    if (action === undefined && method === 'GET') {
      sendJson(response, 200, alerts.detail(alertId, nowMs), requestId);
      return;
    }
    if (action !== undefined && method === 'POST') {
      const outcome = alerts.transition(alertId, action, await readBody(request), nowMs);
      sendJson(response, outcome.status, outcome.body, requestId);
      return;
    }
  }
  // --- 알람 룰·미리보기 작업·통지 채널·유지보수 창 (alerting.yaml) — J41 ---
  const settingsResult = await routeAlertSettings(settings, method, url, () => readBody(request), nowMs);
  if (settingsResult !== null) {
    if (settingsResult.body === undefined) sendEmpty(response, requestId);
    else sendJson(response, settingsResult.status, settingsResult.body, requestId);
    return;
  }

  // --- 검색·통계 (data-query.yaml) ---
  if (path === '/api/v1/logs/search' && method === 'POST') {
    const body = await readBody(request);
    const outcome = runSearch(body, state.eventsFor(body), requestId);
    sendJson(response, 200, outcome.response, requestId);
    return;
  }
  if (path === '/api/v1/stats/query' && method === 'POST') {
    const body = await readBody(request);
    const outcome = runStats(body, state.eventsFor(body), requestId);
    sendJson(response, 200, outcome.response, requestId);
    return;
  }
  // --- J42: 값 자동완성·저장된 검색·내보내기 크기 어림 ---
  if (path === '/api/v1/logs/suggest' && method === 'POST') {
    sendJson(response, 200, suggestValues(await readBody(request), state.events), requestId);
    return;
  }
  // 원본 내보내기 작업(data-query.yaml createLogExport·downloadLogExport, jobs.yaml getJob·cancelJob). 권한은 export, 작업은 만든 사람만.
  if (path === '/api/v1/logs/export' && method === 'POST') {
    const me = j34.access.require('export', '원본 내보내기');
    const key = request.headers['idempotency-key'];
    sendJson(response, 202, logExports.create(await readBody(request), typeof key === 'string' ? key : null, me.id, nowMs), requestId);
    return;
  }
  const exportDownload = /^\/api\/v1\/logs\/export\/([^/]+)\/download$/.exec(path);
  if (exportDownload !== null && method === 'GET') {
    const me = j34.access.require('export', '내보낸 파일 받기');
    const jobId = decodeURIComponent(exportDownload[1] ?? '');
    const file = logExports.download(jobId, me.id, nowMs);
    response.writeHead(200, {
      'Content-Type': file.format === 'raw' ? 'text/plain; charset=utf-8' : 'application/x-ndjson',
      'Content-Length': Buffer.byteLength(file.text),
      'Content-Disposition': `attachment; filename="${jobId}.${file.format === 'raw' ? 'log' : 'ndjson'}"`,
      'X-Request-Id': requestId,
    });
    response.end(file.text);
    return;
  }
  const exportJob = /^\/api\/v1\/jobs\/([^/]+)$/.exec(path);
  if (exportJob !== null && LogExportStore.owns(decodeURIComponent(exportJob[1] ?? ''))) {
    const me = j34.access.require('view', '작업 상태');
    const jobId = decodeURIComponent(exportJob[1] ?? '');
    if (method === 'GET') {
      sendJson(response, 200, logExports.job(jobId, me.id, nowMs), requestId);
      return;
    }
    if (method === 'DELETE') {
      sendJson(response, 200, logExports.cancel(jobId, me.id, nowMs), requestId);
      return;
    }
  }
  if (path === '/api/v1/logs/export/estimate' && method === 'POST') {
    j34.access.require('export', '내보내기 크기 어림');
    sendJson(response, 200, estimateExport(await readBody(request), state.events), requestId);
    return;
  }
  if (path === '/api/v1/logs/saved-searches' || path.startsWith('/api/v1/logs/saved-searches/')) {
    const me = j34.access.require('view', '저장된 검색');
    const actor: MockActor = { id: me.id, displayName: me.display_name, canShare: me.kind !== 'readonly' };
    const id = path.slice('/api/v1/logs/saved-searches/'.length);
    if (path === '/api/v1/logs/saved-searches' && method === 'GET') {
      sendJson(response, 200, saved.list(actor), requestId);
      return;
    }
    if (path === '/api/v1/logs/saved-searches' && method === 'POST') {
      sendJson(response, 201, saved.create(await readBody(request), actor, Date.now()), requestId);
      return;
    }
    if (id !== '' && method === 'PUT') {
      sendJson(response, 200, saved.update(id, await readBody(request), actor, Date.now()), requestId);
      return;
    }
    if (id !== '' && method === 'DELETE') {
      saved.remove(id, actor);
      sendEmpty(response, requestId);
      return;
    }
  }
  // FC1: DSL → IR 필터 노드(실행 안 함). 검색과 같은 목 파서다(server는 data-query DslParser).
  if (path === '/api/v1/query/parse' && method === 'POST') {
    const body = await readBody(request);
    const record = typeof body === 'object' && body !== null && !Array.isArray(body) ? (body as Record<string, unknown>) : null;
    if (record === null || typeof record['dsl'] !== 'string' || Object.keys(record).some((key) => key !== 'dsl')) {
      throw badRequest('본문은 {"dsl": 문자열}이다.', [{ pointer: '/dsl', reason: '문자열이 와야 한다' }]);
    }
    const parsed = parseMockDslDetailed(record['dsl']);
    sendJson(response, 200, { filter: parsed.filter, bare_values: parsed.bareValues }, requestId);
    return;
  }
  if (path === '/api/v1/query/compare' && method === 'POST') {
    sendJson(response, 200, runCompare(await readBody(request), state, requestId), requestId);
    return;
  }
  if (path === '/api/v1/logs/fields' && method === 'GET') {
    sendJson(response, 200, listFields(url), requestId);
    return;
  }
  // A8·H8: 기간 안에 로그가 있는 장비 유형. 요약은 수집에 따라 바뀌므로 ETag를 주지 않는다(data-query.yaml).
  if (path === '/api/v1/logs/device-types' && method === 'GET') {
    sendJson(response, 200, deviceTypePresence(state.events, url.searchParams), requestId);
    return;
  }
  if (path === '/api/v1/logs/presets' && method === 'GET') {
    const preset = selectPreset(readScope(url.searchParams));
    const scope = preset.scope;
    const etag = `"p;s=${SCHEMA_VERSION ?? 0};c=${scope.category ?? ''};d=${scope.device_type ?? ''};m=${scope.module_id ?? ''}"`;
    sendCached(request, response, etag, preset, requestId);
    return;
  }
  if (path === '/api/v1/dictionaries' && method === 'GET') {
    const etag = `"dl;${DICTIONARIES.map((entry) => `${entry.name}=${entry.version}`).join(',')}"`;
    sendCached(request, response, etag, listDictionaryResponse(), requestId);
    return;
  }
  const dictionaryMatch = /^\/api\/v1\/dictionaries\/([^/]+)$/.exec(path);
  if (dictionaryMatch && method === 'GET') {
    const name = decodeURIComponent(dictionaryMatch[1] ?? '');
    if (!DICTIONARY_NAME.test(name)) throw badRequest('사전 이름은 ^[a-z][a-z0-9_]*$ 규칙을 따른다.');
    const found = dictionary(name);
    if (found === undefined) throw notFound(`사전 "${name}"이 없다.`);
    sendCached(request, response, `"d=${found.name};v=${found.version}"`, found, requestId);
    return;
  }

  // --- 운영 지표·제어 (ops-metrics.yaml) ---
  if (path === '/api/v1/ops/pipeline' && method === 'GET') {
    sendJson(response, 200, state.snapshot(nowMs), requestId);
    return;
  }
  if (path === '/api/v1/ops/pipeline/stream' && method === 'GET') {
    startSse(response, state, requestId);
    return;
  }
  if (path === '/api/v1/ops/listeners' && method === 'GET') {
    sendJson(
      response,
      200,
      {
        collected_at: new Date(nowMs).toISOString(),
        status: 'ok',
        listeners: state.listListeners(nowMs),
      },
      requestId,
    );
    return;
  }
  if (path === '/api/v1/ops/listeners' && method === 'POST') {
    const created = state.createListener(await readBody(request), nowMs);
    response.setHeader('Location', `/api/v1/ops/listeners/${created.id}`);
    sendJson(response, 201, created, requestId);
    return;
  }
  // S5(IC-R16): 리스너 하나로 테스트 로그를 보낸다. 보낼 곳은 저장된 리스너에서 정한다.
  const testLogsMatch = /^\/api\/v1\/ops\/listeners\/([^/]+)\/test-logs$/.exec(path);
  if (testLogsMatch && method === 'POST') {
    const listenerId = decodeURIComponent(testLogsMatch[1] ?? '');
    sendJson(response, 202, state.sendTestLogs(listenerId, await readBody(request), nowMs), requestId);
    return;
  }
  const listenerMatch = /^\/api\/v1\/ops\/listeners\/([^/]+)$/.exec(path);
  if (listenerMatch) {
    const listenerId = decodeURIComponent(listenerMatch[1] ?? '');
    if (method === 'GET') {
      sendJson(response, 200, state.getListener(listenerId, nowMs), requestId);
      return;
    }
    if (method === 'PUT') {
      sendJson(response, 200, state.updateListener(listenerId, await readBody(request), nowMs), requestId);
      return;
    }
    if (method === 'DELETE') {
      state.deleteListener(listenerId, nowMs);
      sendEmpty(response, requestId);
      return;
    }
  }

  // --- 장비 대장 (device-registry.yaml, S5) ---
  if (path === '/api/v1/devices' && method === 'GET') {
    sendJson(response, 200, state.registry.list(url.searchParams), requestId);
    return;
  }
  if (path === '/api/v1/devices' && method === 'POST') {
    const created = state.registry.create(await readBody(request), nowMs);
    response.setHeader('Location', `/api/v1/devices/${created.id}`);
    sendJson(response, 201, created, requestId);
    return;
  }
  if (path === '/api/v1/devices/unregistered' && method === 'GET') {
    sendJson(response, 200, state.registry.unregistered(url.searchParams, nowMs), requestId);
    return;
  }
  if (path === '/api/v1/devices/status' && method === 'GET') {
    sendJson(response, 200, state.registry.status(url.searchParams, nowMs), requestId);
    return;
  }
  if (path === '/api/v1/devices/outages' && method === 'GET') {
    const all = state.registry.status(new URLSearchParams({ limit: '1000' }), nowMs).devices;
    const body = deviceOutages(url.searchParams, all, nowMs);
    if (body === null) sendProblem(response, badRequest('from·to는 RFC 3339 시각이고 from ≤ to다.'), requestId);
    else sendJson(response, 200, body, requestId);
    return;
  }
  if (path === '/api/v1/ops/storage/daily' && method === 'GET') {
    const body = storageDaily(url.searchParams, nowMs);
    if (body === null) sendProblem(response, badRequest('days는 1~400이다.'), requestId);
    else sendJson(response, 200, body, requestId);
    return;
  }
  // --- 보안 콘텐츠 (content.yaml, S6) ---
  if (method === 'GET' && path === '/api/v1/content/entities') {
    // 개체 사전(S11-IA). 팩과 함께만 바뀐다 — ETag는 화면 목록과 같은 값을 쓴다(팩 버전이 들어 있다).
    const etag = state.content.etag(state.contentContext());
    if (request.headers['if-none-match'] === etag) {
      response.writeHead(304, { ETag: etag, 'X-Request-Id': requestId });
      response.end();
      return;
    }
    response.setHeader('ETag', etag);
    sendJson(response, 200, state.content.entities(), requestId);
    return;
  }
  if (method === 'GET' && (path === '/api/v1/content/boards' || path.startsWith('/api/v1/content/boards/'))) {
    const context = state.contentContext();
    const etag = state.content.etag(context);
    if (request.headers['if-none-match'] === etag) {
      response.writeHead(304, { ETag: etag, 'X-Request-Id': requestId });
      response.end();
      return;
    }
    const id = path === '/api/v1/content/boards' ? null : decodeURIComponent(path.slice('/api/v1/content/boards/'.length));
    const body = id === null ? state.content.list(url.searchParams.get('menu'), context) : state.content.get(id, context);
    response.setHeader('ETag', etag);
    sendJson(response, 200, body, requestId);
    return;
  }
  if (path === '/api/v1/device-types' && method === 'GET') {
    sendJson(response, 200, state.registry.deviceTypes(url.searchParams), requestId);
    return;
  }
  const tokenMatch = /^\/api\/v1\/devices\/([^/]+)\/tokens(?:\/([^/]+))?$/.exec(path);
  if (tokenMatch) {
    const deviceId = readDeviceId(tokenMatch[1]);
    if (tokenMatch[2] === undefined && method === 'POST') {
      const issued = state.registry.issueToken(deviceId, await readBody(request), nowMs);
      // 원문이 든 응답은 어디에도 남기지 않는다(IC-N6).
      response.setHeader('Cache-Control', 'no-store');
      sendJson(response, 201, issued, requestId);
      return;
    }
    if (tokenMatch[2] !== undefined && method === 'DELETE') {
      const tokenId = decodeURIComponent(tokenMatch[2]);
      if (!/^[A-Za-z0-9_-]{1,64}$/.test(tokenId)) throw badRequest('토큰 id 모양이 아니다.');
      state.registry.revokeToken(deviceId, tokenId, nowMs);
      sendEmpty(response, requestId);
      return;
    }
  }
  const deviceMatch = /^\/api\/v1\/devices\/([^/]+)$/.exec(path);
  if (deviceMatch) {
    const deviceId = readDeviceId(deviceMatch[1]);
    if (method === 'GET') {
      sendJson(response, 200, state.registry.get(deviceId), requestId);
      return;
    }
    if (method === 'PUT') {
      sendJson(response, 200, state.registry.update(deviceId, await readBody(request), nowMs), requestId);
      return;
    }
    if (method === 'DELETE') {
      state.registry.remove(deviceId, nowMs);
      sendEmpty(response, requestId);
      return;
    }
  }
  // 수신 설정 리비전 (ingest-config.yaml getConfigRevision, S5). `/internal/...`은 web이 부르지 않아 열지 않는다.
  if (path === '/api/v1/ingest/config/revision' && method === 'GET') {
    sendJson(response, 200, state.configRevision(nowMs), requestId);
    return;
  }
  if (path === '/api/v1/ops/loadgen' && method === 'GET') {
    sendJson(response, 200, state.loadgenState(nowMs), requestId);
    return;
  }
  if (path === '/api/v1/ops/loadgen' && method === 'PUT') {
    const next = state.applyLoadgenCommand(await readBody(request), nowMs);
    sendJson(response, 200, next, requestId);
    return;
  }

  // --- 로그 유형 등록 (log-onboarding.yaml, 초안) ---
  if (path === '/api/v1/ingest/unmatched/stream' && method === 'GET') {
    startUnmatchedSse(response, onboarding, url, requestId);
    return;
  }
  const onboardingResult = await routeOnboarding(onboarding, method, url, () => readBody(request));
  if (onboardingResult !== null) {
    if (onboardingResult.location !== undefined) response.setHeader('Location', onboardingResult.location);
    if (onboardingResult.body === undefined) {
      response.writeHead(onboardingResult.status, { 'X-Request-Id': requestId });
      response.end();
    } else {
      sendJson(response, onboardingResult.status, onboardingResult.body, requestId);
    }
    return;
  }

  // 목이 아는 것만 응답한다. 모르는 경로를 200으로 덮지 않는다.
  throw notFound(
    `목 서버에 ${method} ${path}는 없다. 구현한 경로는 spec/openapi의 data-query.yaml·ops-metrics.yaml·log-onboarding.yaml·device-registry.yaml·ingest-config.yaml 중 콘솔이 쓰는 것뿐이다.`,
  );
}

export function startMockServer(options: MockServerOptions): Promise<RunningMockServer> {
  const server = createMockServer(options);
  return new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(options.port, options.host, () => {
      const address = server.address();
      const port = typeof address === 'object' && address !== null ? address.port : options.port;
      resolve({
        server,
        port,
        close: () =>
          new Promise<void>((done, fail) => {
            server.close((error) => (error ? fail(error) : done()));
          }),
      });
    });
  });
}

export { DEFAULT_ENGINE, REGISTERED_ENGINES };

/** 경로의 장비 번호(device-registry.yaml `DeviceId`: 1 이상, 2^53 − 1 이하 정수). */
function readDeviceId(segment: string | undefined): number {
  const text = decodeURIComponent(segment ?? '');
  const id = /^[1-9][0-9]{0,15}$/.test(text) ? Number(text) : Number.NaN;
  if (!Number.isSafeInteger(id)) throw badRequest('deviceId는 1 이상 정수다.', [{ pointer: '/deviceId', reason: '1 이상 정수' }]);
  return id;
}

/** 이 요청이 change 권한을 요구하면 무엇을 바꾸는지(오류 문장에 쓴다), 아니면 `null`. */
export function changeTarget(path: string, method: string): string | null {
  if (method === 'GET' || method === 'HEAD' || method === 'OPTIONS') return null;
  if (path.startsWith('/api/v1/ingest/')) return '로그 유형 등록 변경';
  if (path === '/api/v1/ops/listeners' || path.startsWith('/api/v1/ops/listeners/')) return '수신기 변경';
  if (path === '/api/v1/devices' || path.startsWith('/api/v1/devices/')) return '장비 대장 변경';
  return null;
}

function sendEmpty(response: ServerResponse, requestId: string): void {
  response.writeHead(204, { 'X-Request-Id': requestId });
  response.end();
}
