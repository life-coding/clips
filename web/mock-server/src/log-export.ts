/**
 * 원본 내보내기 작업 목(data-query.yaml `createLogExport`·`downloadLogExport`, jobs.yaml `getJob`·`cancelJob`).
 *
 * 실제 server와 같은 모양으로 흐른다: 만들기(202, 작업) → 상태 조회(대기 → 도는 중 → 끝) → 파일 받기. 목은 시각으로 상태를 정한다
 * (만든 뒤 0.3초까지 대기, 1.5초까지 도는 중, 그 뒤 끝). 크기 상한·멱등 키·만든 사람만 보기를 server 규칙대로 지킨다 —
 * 화면의 내보내기 흐름(진행·취소·받기·만료)을 목으로 점검할 수 있게.
 */
import type { Job } from '@web/api-client';
import { estimateExport } from './search-convenience.ts';
import { parseMockDsl } from './dsl.ts';
import { evaluateFilter } from './ir-filter.ts';
import type { MockEvent } from './log-store.ts';
import { HttpProblem, badRequest, notFound } from './problems.ts';

const PENDING_MS = 300;
const RUNNING_MS = 1_500;
const KEEP_MS = 7 * 24 * 3_600_000;
/** 멱등 키 상한(data-query.yaml `Idempotency-Key` maxLength). */
const KEY_MAX = 64;
/** 목이 기억하는 작업 수 상한. 오래 켜 둔 목이 자라지 않게 가장 오래된 것부터 버린다. */
const MAX_JOBS = 200;

interface ExportJob {
  readonly id: string;
  readonly owner: string;
  readonly createdMs: number;
  readonly range: { readonly from: number; readonly to: number };
  readonly dsl: string | null;
  readonly format: 'raw' | 'raw_ndjson';
  readonly bytes: number;
  readonly rows: number;
  cancelledMs: number | null;
}

function asObject(body: unknown): Record<string, unknown> {
  if (typeof body !== 'object' || body === null || Array.isArray(body)) throw badRequest('본문이 객체가 아니다.');
  return body as Record<string, unknown>;
}

function readRange(value: unknown): { from: number; to: number } {
  const record = asObject(value);
  const from = Date.parse(String(record['from']));
  const to = Date.parse(String(record['to']));
  if (!Number.isFinite(from) || !Number.isFinite(to) || from >= to) throw badRequest('time_range.from < time_range.to인 RFC 3339 시각이어야 한다.');
  return { from, to };
}

export class LogExportStore {
  private readonly jobs = new Map<string, ExportJob>();
  /** `<만든 사람>|<멱등 키>` → 작업 id. 같은 키로 다시 만들면 앞 작업을 돌려준다(ADR-0007 §결정 4). */
  private readonly byKey = new Map<string, string>();
  private next = 1;

  constructor(private readonly events: () => readonly MockEvent[]) {}

  /** `POST /api/v1/logs/export`. 권한은 부르는 쪽이 본다. */
  create(body: unknown, idempotencyKey: string | null, owner: string, nowMs: number): Job {
    if (idempotencyKey !== null && (idempotencyKey.length === 0 || idempotencyKey.length > KEY_MAX)) throw badRequest(`Idempotency-Key는 1~${KEY_MAX}자다.`);
    const keyed = idempotencyKey === null ? null : `${owner}|${idempotencyKey}`;
    const known = keyed === null ? undefined : this.byKey.get(keyed);
    const existing = known === undefined ? undefined : this.jobs.get(known);
    if (existing !== undefined) return this.view(existing, nowMs);

    const record = asObject(body);
    const target = record['target'] ?? 'search';
    if (target !== 'search') {
      throw new HttpProblem(422, 'urn:problem:logs.export.unsupported-target', '내보낼 수 없다', '목은 검색 결과(target=search)만 내보낸다.');
    }
    const format = record['format'] ?? 'raw';
    if (format !== 'raw' && format !== 'raw_ndjson') throw badRequest('format은 raw 또는 raw_ndjson이다.');
    const estimate = estimateExport(body, this.events()) as { estimated_bytes: number; limit_bytes: number; exceeds_limit: boolean };
    if (estimate.exceeds_limit) {
      throw new HttpProblem(
        422,
        'urn:problem:logs.export.too-large',
        '내보낼 수 없다',
        `추정 크기 ${estimate.estimated_bytes}바이트가 상한 ${estimate.limit_bytes}바이트를 넘는다. 기간·조건을 좁힌다.`,
      );
    }
    const dsl = typeof record['dsl'] === 'string' && record['dsl'].trim().length > 0 ? record['dsl'] : null;
    const range = readRange(record['time_range']);
    const job: ExportJob = {
      id: `job-logexport-${this.next++}`,
      owner,
      createdMs: nowMs,
      range,
      dsl,
      format,
      bytes: estimate.estimated_bytes,
      rows: this.lines({ range, dsl, format }).length,
      cancelledMs: null,
    };
    this.jobs.set(job.id, job);
    if (keyed !== null) this.byKey.set(keyed, job.id);
    while (this.jobs.size > MAX_JOBS) {
      const oldest = this.jobs.keys().next().value;
      if (oldest === undefined) break;
      this.jobs.delete(oldest);
    }
    return this.view(job, nowMs);
  }

  /** 이 목의 작업 id인가(jobs 경로를 다른 작업과 나눈다). */
  static owns(jobId: string): boolean {
    return /^job-logexport-[0-9]{1,9}$/.test(jobId);
  }

  /** `GET /api/v1/jobs/{id}`. 만든 사람만 본다 — 남의 작업은 없는 것과 같다(404, jobs.yaml "권한"). 만료되면 404. */
  job(jobId: string, owner: string, nowMs: number): Job {
    return this.view(this.find(jobId, owner, nowMs), nowMs);
  }

  /** `DELETE /api/v1/jobs/{id}`. 끝난 작업은 그대로 돌려준다. */
  cancel(jobId: string, owner: string, nowMs: number): Job {
    const job = this.find(jobId, owner, nowMs);
    if (this.state(job, nowMs) === 'pending' || this.state(job, nowMs) === 'running') job.cancelledMs = nowMs;
    return this.view(job, nowMs);
  }

  /** `GET /api/v1/logs/export/{id}/download` 본문. 끝나지 않았으면 409. */
  download(jobId: string, owner: string, nowMs: number): { readonly text: string; readonly format: ExportJob['format'] } {
    const job = this.find(jobId, owner, nowMs);
    if (this.state(job, nowMs) !== 'succeeded') throw new HttpProblem(409, 'urn:problem:common.conflict', '아직 받을 수 없다', '작업이 끝나지 않았거나 취소됐다.');
    const lines = this.lines(job);
    return { text: lines.length === 0 ? '' : `${lines.join('\n')}\n`, format: job.format };
  }

  private find(jobId: string, owner: string, nowMs: number): ExportJob {
    const job = this.jobs.get(jobId);
    if (job === undefined || job.owner !== owner || nowMs - job.createdMs > KEEP_MS) throw notFound('작업이 없다(만료됐거나 다른 사람이 만든 작업).');
    return job;
  }

  private lines(job: Pick<ExportJob, 'range' | 'dsl' | 'format'>): string[] {
    const filter = job.dsl === null ? null : parseMockDsl(job.dsl);
    const out: string[] = [];
    for (const event of this.events()) {
      const at = Date.parse(String(event['event_time']));
      if (at < job.range.from || at >= job.range.to) continue;
      if (filter !== null && !evaluateFilter(filter as never, event)) continue;
      const raw = typeof event['raw'] === 'string' ? event['raw'] : JSON.stringify(event);
      out.push(job.format === 'raw' ? raw : JSON.stringify({ raw, event_time: event['event_time'] }));
    }
    return out;
  }

  private state(job: ExportJob, nowMs: number): Job['state'] {
    if (job.cancelledMs !== null) return 'cancelled';
    const age = nowMs - job.createdMs;
    if (age < PENDING_MS) return 'pending';
    if (age < RUNNING_MS) return 'running';
    return 'succeeded';
  }

  private view(job: ExportJob, nowMs: number): Job {
    const state = this.state(job, nowMs);
    const age = nowMs - job.createdMs;
    const done = state === 'running' ? Math.round((job.bytes * (age - PENDING_MS)) / (RUNNING_MS - PENDING_MS)) : state === 'succeeded' ? job.bytes : 0;
    const iso = (ms: number): string => new Date(ms).toISOString();
    return {
      id: job.id,
      kind: 'logs.export',
      state,
      created_at: iso(job.createdMs),
      created_by: job.owner,
      started_at: state === 'pending' ? null : iso(job.createdMs + PENDING_MS),
      finished_at: state === 'succeeded' ? iso(job.createdMs + RUNNING_MS) : state === 'cancelled' && job.cancelledMs !== null ? iso(job.cancelledMs) : null,
      progress: { done, total: job.bytes, unit: 'bytes' },
      attempt: 1,
      error: null,
      result:
        state === 'succeeded'
          ? { bytes: job.bytes, rows: job.rows, truncated: false, resume_from: null, download_expires_at: iso(job.createdMs + KEEP_MS), range_clamped: false, effective_range: null }
          : null,
    } as Job;
  }
}
