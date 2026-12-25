/**
 * 로그 유형 등록 목(log-onboarding.yaml 초안): 명세 준수, 비저장 규칙, 상태 흐름, 제안 규칙.
 * 네트워크에 의존하지 않는다(SSE 한 건만 같은 프로세스 안 서버로 본다, AGENTS.md §6).
 */
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import type { LogSample, MappingDocument } from '@web/api-client';
import { buildSpecValidators } from '../spec-schemas.ts';
import { OnboardingStore, APPLY_DELAY_MS, REPROCESS_MS } from '../onboarding/store.ts';
import { OCSF_CATALOG } from '../onboarding/ocsf-catalog.ts';
import { seedId } from '../onboarding/samples.ts';
import { HttpProblem } from '../problems.ts';
import { startMockServer, type RunningMockServer } from '../server.ts';

const spec = buildSpecValidators();
const NOW = Date.parse('2026-12-03T10:00:00Z');

function check(schema: string, value: unknown): void {
  const validate = spec.validator('log-onboarding.yaml', schema);
  expect(validate(value), `${schema}: ${spec.explain(validate)}`).toBe(true);
}

function setup(): { store: OnboardingStore; clock: { now: number } } {
  const clock = { now: NOW };
  return { store: new OnboardingStore(() => clock.now), clock };
}

function samplesOf(store: OnboardingStore, candidateId: string, seconds = 30): LogSample[] {
  const batch = store.nextBatch(store.openStream(candidateId, 7), seconds * 1000);
  if (batch === null) throw new Error('원본이 없다');
  return batch.events;
}

function problemOf(action: () => unknown): HttpProblem {
  try {
    action();
  } catch (cause) {
    if (cause instanceof HttpProblem) return cause;
    throw cause;
  }
  throw new Error('거절되지 않았다');
}

describe('미등록 후보와 스트림 (원본 비저장)', () => {
  it('후보 목록은 카운터만 담고 명세를 지킨다', () => {
    const { store } = setup();
    const list = store.listCandidates(new URLSearchParams());
    check('CandidateListResponse', list);
    expect(list.candidates.map((candidate) => candidate.format).sort()).toEqual(['cef', 'csv', 'json', 'kv']);
    expect(list.counters.since).toBe('2026-12-03T10:00:00.000Z');
    expect(JSON.stringify(list)).not.toContain('raw');
  });

  it('카운터는 시간이 가면 늘어난다', () => {
    const { store, clock } = setup();
    const before = store.getCandidate(seedId('cand-cef-edgewall')).event_count;
    clock.now += 10_000;
    expect(store.getCandidate(seedId('cand-cef-edgewall')).event_count).toBe(before + 50);
  });

  it('스트림 묶음은 명세를 지키고, 무시한 후보의 원본은 보내지 않는다', () => {
    const { store } = setup();
    const cursor = store.openStream(undefined, 1);
    const batch = store.nextBatch(cursor, 10_000);
    check('UnmatchedBatch', batch);
    expect(new Set(batch?.events.map((event) => event.candidate_id))).toContain(seedId('cand-kv-vpn'));
    store.setCandidateStatus(seedId('cand-kv-vpn'), { status: 'ignored' });
    const after = store.nextBatch(cursor, 10_000);
    expect(after?.events.some((event) => event.candidate_id === seedId('cand-kv-vpn'))).toBe(false);
  });

  it('초당 상한을 넘는 몫은 suppressed로 센다', () => {
    const { store } = setup();
    const batch = store.nextBatch(store.openStream(seedId('cand-cef-edgewall'), 1), 60_000);
    expect(batch?.events).toHaveLength(200);
    expect(batch?.suppressed).toBe(100);
  });

  it('가짜 데이터는 문서용 주소와 지어낸 이름만 쓴다', () => {
    const { store } = setup();
    const raws = [seedId('cand-cef-edgewall'), seedId('cand-json-cloudaudit'), seedId('cand-kv-vpn'), seedId('cand-csv-unknown')]
      .flatMap((id) => samplesOf(store, id, 60).map((sample) => sample.raw));
    for (const raw of raws) {
      for (const ip of raw.match(/\b\d{1,3}(?:\.\d{1,3}){3}\b/g) ?? []) {
        expect(ip, raw).toMatch(/^(10\.|192\.0\.2\.|198\.51\.100\.|203\.0\.113\.)/);
      }
    }
  });
});

describe('제안 (규칙 기반)', () => {
  it.each([
    [seedId('cand-cef-edgewall'), 4001, 'cef'],
    [seedId('cand-json-cloudaudit'), 6003, 'json'],
    [seedId('cand-kv-vpn'), 3002, 'kv'],
  ])('%s → class %i', (candidateId, classUid, format) => {
    const { store } = setup();
    const suggestion = store.suggest({ candidate_id: candidateId, samples: samplesOf(store, candidateId).slice(0, 50) });
    check('MappingSuggestion', suggestion);
    expect(suggestion.detected_format).toBe(format);
    expect(suggestion.class_candidates[0]?.class_uid).toBe(classUid);
    expect(suggestion.class_candidates[0]?.level).toBe('high');
    expect(suggestion.mapping.event_class.class_uid).toBe(classUid);
  });

  it('CEF: 이름 별칭과 값 모양을 근거로 들고, 매핑하지 못한 필드는 낮은 확신도로 unmapped', () => {
    const { store } = setup();
    const suggestion = store.suggest({ candidate_id: seedId('cand-cef-edgewall'), samples: samplesOf(store, seedId('cand-cef-edgewall')).slice(0, 50) });
    const src = suggestion.field_suggestions.find((field) => field.source === 'src');
    expect(src?.target_path).toBe('src_endpoint.ip');
    expect(src?.flat_name).toBe('src_ip');
    expect(src?.reasons.map((reason) => reason.kind)).toEqual(['name_alias', 'value_shape']);
    const act = suggestion.mapping.fields.find((field) => field.from[0] === 'act');
    expect(act?.transform).toBe('dict');
    expect(act?.dict_values).toMatchObject({ allow: 1 });
    const cs1 = suggestion.field_suggestions.find((field) => field.source === 'cs1');
    expect(cs1?.level).toBe('low');
    expect(suggestion.mapping.source.vendor_name).toBe('Examplenet');
    expect(suggestion.mapping.source.event_code_from).toBe('cef.signature_id');
  });

  it('알 수 없는 CSV는 시각만 중간 확신도이고 나머지는 낮다', () => {
    const { store } = setup();
    const suggestion = store.suggest({ samples: samplesOf(store, seedId('cand-csv-unknown'), 60) });
    expect(suggestion.candidate_id).toBeNull();
    expect(suggestion.field_suggestions[0]).toMatchObject({ source: 'col_1', target_path: 'time', level: 'medium' });
    expect(suggestion.field_suggestions.slice(1).every((field) => field.level === 'low')).toBe(true);
  });

  it('샘플 없이 제안을 요청하면 400', () => {
    const { store } = setup();
    expect(problemOf(() => store.suggest({ samples: [] })).status).toBe(400);
  });
});

function fixedMapping(store: OnboardingStore, samples: LogSample[]): MappingDocument {
  const mapping = store.suggest({ candidate_id: seedId('cand-kv-vpn'), samples }).mapping;
  mapping.source.vendor_name = 'Sample VPN Co';
  mapping.source.product_name = 'Gateway';
  return mapping;
}

describe('미리보기', () => {
  it('보낸 샘플에만 적용하고 요약·변환 전후를 돌려준다', () => {
    const { store } = setup();
    const samples = samplesOf(store, seedId('cand-kv-vpn'), 60);
    const preview = store.preview({ mapping: fixedMapping(store, samples), samples });
    check('PreviewResponse', preview);
    expect(preview.summary.total).toBe(samples.length);
    expect(preview.summary.ok).toBe(samples.length);
    const row = preview.rows[0];
    expect(row?.input['srcip']).toBeDefined();
    expect(row?.output['type_uid']).toBe(300200 + Number(row?.output['activity_id']));
  });

  it('형식에 맞지 않으면 failed, 식별 규칙에 안 맞으면 not_identified', () => {
    const { store } = setup();
    const samples = samplesOf(store, seedId('cand-kv-vpn'), 20);
    const mapping = fixedMapping(store, samples);
    const csv = samplesOf(store, seedId('cand-csv-unknown'), 20);
    const preview = store.preview({ mapping: { ...mapping, format: 'cef' }, samples: samples.slice(0, 2) });
    expect(preview.summary.failed).toBe(2);
    const other = store.preview({ mapping, samples: csv.slice(0, 1).map((sample) => ({ ...sample, raw: 'a=1 b=2 c=3' })) });
    expect(other.summary.not_identified).toBe(1);
  });

  it('변환 실패는 partial로 세고 원래 값을 raw.*로 보존한다', () => {
    const { store } = setup();
    const samples = samplesOf(store, seedId('cand-kv-vpn'), 20).slice(0, 1).map((sample) => ({ ...sample, raw: sample.raw.replace(/srcip=\S+/, 'srcip=not-an-ip') }));
    const preview = store.preview({ mapping: fixedMapping(store, samples), samples });
    expect(preview.summary.partial).toBe(1);
    expect(preview.rows[0]?.output['raw.srcip']).toBe('not-an-ip');
  });
});

describe('로그 유형·초안·적용', () => {
  it('후보에서 만들면 초안 1과 샘플을 저장하고 후보는 drafting이 된다', () => {
    const { store } = setup();
    const samples = samplesOf(store, seedId('cand-kv-vpn'), 10).slice(0, 3);
    const detail = store.createLogType({ display_name: 'Sample VPN', candidate_id: seedId('cand-kv-vpn'), mapping: fixedMapping(store, samples), samples });
    check('LogTypeDetail', detail);
    expect(detail.draft?.samples).toHaveLength(3);
    expect(detail.log_type.origin).toBe('custom');
    expect(store.getCandidate(seedId('cand-kv-vpn')).status).toBe('drafting');
  });

  it('초안 샘플 상한(64 KiB)을 넘으면 413', () => {
    const { store } = setup();
    const samples = samplesOf(store, seedId('cand-kv-vpn'), 60).slice(0, 10).map((sample) => ({ ...sample, raw: 'x'.repeat(8000) }));
    expect(samples).toHaveLength(10);
    const problem = problemOf(() => store.createLogType({ display_name: 'big', candidate_id: null, mapping: fixedMapping(store, samples.slice(0, 1)), samples }));
    expect(problem.status).toBe(413);
  });

  it('revision이 다르면 409, 같으면 저장하고 revision을 올린다', () => {
    const { store } = setup();
    const samples = samplesOf(store, seedId('cand-kv-vpn'), 10).slice(0, 2);
    const created = store.createLogType({ display_name: 'VPN', candidate_id: null, mapping: fixedMapping(store, samples), samples });
    const id = created.log_type.id;
    const saved = store.saveDraft(id, { base_revision: 1, mapping: created.draft?.mapping, samples });
    check('MappingVersion', saved);
    expect(saved.revision).toBe(2);
    expect(problemOf(() => store.saveDraft(id, { base_revision: 1, mapping: created.draft?.mapping, samples })).status).toBe(409);
  });

  it('오류가 있는 초안은 저장되지만 적용은 422', () => {
    const { store } = setup();
    const samples = samplesOf(store, seedId('cand-kv-vpn'), 10).slice(0, 2);
    const mapping = store.suggest({ candidate_id: seedId('cand-kv-vpn'), samples }).mapping; // 벤더 이름 '확인 필요' → 오류
    const created = store.createLogType({ display_name: 'VPN', candidate_id: null, mapping, samples });
    expect(created.draft?.issues.some((issue) => issue.severity === 'error')).toBe(true);
    const problem = problemOf(() => store.activate(created.log_type.id, { version: 1 }));
    expect(problem.status).toBe(422);
    expect(problem.type).toBe('urn:problem:data.ingest.mapping-invalid');
  });

  it('적용은 pending → applied, 앞 활성은 inactive, 되돌리기는 rollback', () => {
    const { store, clock } = setup();
    const samples = samplesOf(store, seedId('cand-kv-vpn'), 10).slice(0, 2);
    const mapping = fixedMapping(store, samples);
    const id = store.createLogType({ display_name: 'VPN', candidate_id: seedId('cand-kv-vpn'), mapping, samples }).log_type.id;
    const first = store.activate(id, { version: 1, comment: '첫 적용' });
    check('Activation', first);
    expect(first.status).toBe('pending');
    expect(problemOf(() => store.activate(id, { version: 1 })).status).toBe(409);
    clock.now += APPLY_DELAY_MS;
    expect(store.getLogType(id).log_type.active_version).toBe(1);
    expect(store.getCandidate(seedId('cand-kv-vpn')).status).toBe('registered');
    expect(store.getLogType(id).log_type.module_id).not.toBeNull();

    store.saveDraft(id, { base_revision: null, mapping, samples });
    store.activate(id, { version: 2 });
    clock.now += APPLY_DELAY_MS;
    const back = store.activate(id, { version: 1 });
    expect(back.kind).toBe('rollback');
    clock.now += APPLY_DELAY_MS;
    const versions = store.listVersions(id);
    check('VersionListResponse', versions);
    expect(versions.versions.map((version) => [version.version, version.state])).toEqual([[2, 'inactive'], [1, 'active']]);
    const history = store.listActivations(id);
    check('ActivationListResponse', history);
    expect(history.activations.map((activation) => activation.status)).toEqual(['applied', 'applied', 'applied']);
  });

  it('등록됨 목록에 기본 콘텐츠(module_id 사전)가 들어 있다', () => {
    const { store } = setup();
    const list = store.listLogTypes(new URLSearchParams('origin=builtin&limit=1000'));
    check('LogTypeListResponse', list);
    expect(list.log_types.length).toBeGreaterThan(100);
    expect(list.log_types.every((logType) => logType.module_id !== null)).toBe(true);
  });

  it('OCSF 카탈로그가 명세를 지킨다', () => {
    check('OcsfCatalog', OCSF_CATALOG);
    // 5999: 자체 확장 class(장비 지표) — 등록 카탈로그에도 담는다(J44).
    expect(OCSF_CATALOG.classes.map((entry) => entry.class_uid)).toEqual([0, 4001, 2004, 3002, 5999, 6003]);
  });
});

describe('격리 보관·재처리 (S5, IC-R9·R18)', () => {
  it('후보 상세에 장비·거절한 로그 유형·격리 요약이 있고, 격리 원본은 수신 시각 내림차순으로 쪽을 나눈다', () => {
    const { store } = setup();
    const candidate = store.getCandidate(seedId('cand-cef-edgewall'));
    check('Candidate', candidate);
    expect(candidate.device_id).toBe(1);
    expect(candidate.rejected_by_log_type_id).toBe('xtg-syslog-csv-v1');
    expect(candidate.quarantine?.lines).toBe(1240);
    expect(candidate.reprocess?.state).toBe('none');

    const first = store.quarantine(seedId('cand-cef-edgewall'), new URLSearchParams({ limit: '20' }));
    expect(validQuarantine(first)).toBe(true);
    expect(first.entries).toHaveLength(20);
    const times = first.entries.map((entry) => Date.parse(entry.received_at));
    expect([...times].sort((a, b) => b - a)).toEqual(times);
    // 7일 보관 — 가장 오래된 줄도 그 안이다.
    expect(Date.parse(first.summary.oldest_received_at ?? '')).toBeGreaterThan(NOW - 7 * 86_400_000);
    const second = store.quarantine(seedId('cand-cef-edgewall'), new URLSearchParams({ limit: '20', cursor: first.page.next_cursor ?? '' }));
    expect(Date.parse(second.entries[0]?.received_at ?? '')).toBeLessThan(times[times.length - 1] ?? 0);
    expect(problemOf(() => store.quarantine(seedId('cand-cef-edgewall'), new URLSearchParams({ limit: '201' }))).status).toBe(400);
    expect(problemOf(() => store.quarantine('nope', new URLSearchParams())).status).toBe(404);
    // 격리분이 없는 후보는 빈 목록이다(오류가 아니다).
    expect(store.quarantine(seedId('cand-csv-unknown'), new URLSearchParams()).entries).toEqual([]);
  });

  it('재처리: 적용 전 409 not-ready → 적용 뒤 202 running → done이면 격리분이 지워지고 다시 시키면 409 done', () => {
    const { store, clock } = setup();
    const id = seedId('cand-kv-vpn');
    expect(problemOf(() => store.reprocess(id)).type).toBe('urn:problem:data.ingest.reprocess-not-ready');
    const samples = samplesOf(store, id, 10).slice(0, 2);
    const logTypeId = store.createLogType({ display_name: 'VPN', candidate_id: id, mapping: fixedMapping(store, samples), samples }).log_type.id;
    store.activate(logTypeId, { version: 1 });
    clock.now += APPLY_DELAY_MS;
    const started = store.reprocess(id);
    expect(started.state).toBe('running');
    expect(problemOf(() => store.reprocess(id)).type).toBe('urn:problem:data.ingest.reprocess-busy');
    clock.now += REPROCESS_MS;
    const page = store.quarantine(id, new URLSearchParams());
    expect(validQuarantine(page)).toBe(true);
    expect(page.reprocess.state).toBe('done');
    expect(page.reprocess.lines_done).toBe(86);
    expect(page.summary.lines).toBe(0);
    expect(problemOf(() => store.reprocess(id)).type).toBe('urn:problem:data.ingest.reprocess-done');
  });

  it('로그 유형을 적용하면 설정 리비전을 올리라고 알린다(IC-D11)', () => {
    const clock = { now: NOW };
    let bumps = 0;
    const store = new OnboardingStore(() => clock.now, () => (bumps += 1));
    const samples = samplesOf(store, seedId('cand-kv-vpn'), 10).slice(0, 2);
    const logTypeId = store.createLogType({ display_name: 'VPN', candidate_id: null, mapping: fixedMapping(store, samples), samples }).log_type.id;
    store.activate(logTypeId, { version: 1 });
    clock.now += APPLY_DELAY_MS;
    store.listLogTypes(new URLSearchParams());
    expect(bumps).toBe(1);
  });
});

function validQuarantine(page: unknown): boolean {
  const validate = spec.validator('ingest-config.yaml', 'QuarantinePage');
  const ok = validate(page);
  if (!ok) throw new Error(spec.explain(validate));
  return ok;
}

describe('HTTP', () => {
  let server: RunningMockServer;
  let base: string;
  beforeAll(async () => {
    server = await startMockServer({ port: 0, host: '127.0.0.1' });
    base = `http://127.0.0.1:${server.port}`;
  });
  afterAll(async () => {
    await server.close();
  });

  it('미등록 스트림은 event: unmatched 프레임을 보낸다', async () => {
    const controller = new AbortController();
    const response = await fetch(`${base}/api/v1/ingest/unmatched/stream?candidate_id=${seedId('cand-cef-edgewall')}`, { signal: controller.signal });
    expect(response.headers.get('Content-Type')).toContain('text/event-stream');
    const reader = response.body?.getReader();
    const first = await reader?.read();
    controller.abort();
    const text = new TextDecoder().decode(first?.value);
    expect(text).toContain('event: unmatched');
  });

  it('모르는 후보의 스트림은 404 problem', async () => {
    const response = await fetch(`${base}/api/v1/ingest/unmatched/stream?candidate_id=nope`);
    expect(response.status).toBe(404);
  });

  it('후보 목록 → 제안 → 생성 → 201 Location', async () => {
    const list = (await (await fetch(`${base}/api/v1/ingest/candidates`)).json()) as { candidates: unknown[] };
    expect(list.candidates).toHaveLength(4);
    const store = new OnboardingStore();
    const samples = samplesOf(store, seedId('cand-kv-vpn'), 10).slice(0, 2);
    const suggestion = (await (
      await fetch(`${base}/api/v1/ingest/suggestion`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ candidate_id: seedId('cand-kv-vpn'), samples }) })
    ).json()) as { mapping: MappingDocument };
    const created = await fetch(`${base}/api/v1/ingest/log-types`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ display_name: 'VPN', candidate_id: seedId('cand-kv-vpn'), mapping: suggestion.mapping, samples }),
    });
    expect(created.status).toBe(201);
    expect(created.headers.get('Location')).toMatch(/^\/api\/v1\/ingest\/log-types\/custom-vpn$/);
  });
});

describe('붙여넣은 샘플 (J44)', () => {
  it('CSV 칸 이름 줄을 근거로 제안하고 명세를 지킨다', () => {
    const { store } = setup();
    const result = store.suggestPasted({
      text: 'src,dst,dpt,act\n10.20.0.5,10.30.0.9,443,allow\n10.20.0.6,10.30.0.8,80,deny\n',
      listener: { protocol: 'udp', port: 514 },
      log_name: '방화벽',
    });
    check('PastedSuggestion', result);
    expect(result.split.column_names).toEqual(['src', 'dst', 'dpt', 'act']);
    expect(result.samples.map((entry) => entry.id)).toEqual(['paste-1', 'paste-2']);
    const src = result.suggestion.field_suggestions.find((field) => field.source === 'col_1');
    expect(src?.target_path).toBe('src_endpoint.ip');
    expect(src?.source_label).toBe('src');
    expect(result.suggestion.mapping.fields[0]?.from).toEqual(['col_1']);
    // 미리보기에 그대로 보낸다. 미식별 줄은 이유가 있다.
    const preview = store.preview({ mapping: result.suggestion.mapping, samples: result.samples });
    check('PreviewResponse', preview);
    const other = { ...result.samples[0]!, id: 'other', listener: { protocol: 'tcp' as const, port: 601 } };
    const missed = store.preview({ mapping: result.suggestion.mapping, samples: [other] });
    expect(missed.rows[0]?.status).toBe('not_identified');
    expect(missed.rows[0]?.errors[0]?.reason).toContain('식별 조건 1(listener = udp:514)');
  });

  it('상한: 빈 줄·200줄·8192자를 세고, 256 KiB를 넘으면 413', () => {
    const { store } = setup();
    const lines = Array.from({ length: 230 }, (_, index) => `a=${index} b=2 c=3`).join('\n');
    const result = store.suggestPasted({ text: `\n${lines}\n${'x'.repeat(9000)} b=1 c=2`, listener: { protocol: 'udp', port: 514 } });
    expect(result.samples).toHaveLength(200);
    expect(result.split.lines_empty).toBe(1);
    expect(result.split.lines_dropped).toBe(31);
    expect(problemOf(() => store.suggestPasted({ text: 'é'.repeat(140_000), listener: { protocol: 'udp', port: 514 } })).status).toBe(413);
    expect(problemOf(() => store.suggestPasted({ text: 'a=1', listener: { protocol: 'udp', port: 0 } })).status).toBe(400);
    expect(problemOf(() => store.suggestPasted({ text: '\n\n', listener: { protocol: 'udp', port: 514 } })).status).toBe(400);
  });
});
