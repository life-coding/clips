/**
 * 후보 상세의 격리 보관 원본·재처리(J11, S5 IC-R9·R18). fetch를 바꿔 끼운다 — 네트워크에 붙지 않는다(AGENTS.md §6).
 */
import { act, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { Candidate, QuarantinePage } from '@web/api-client';
import { QuarantinePanel, reprocessBlocked, sampleFromQuarantine } from '../onboarding/QuarantinePanel.tsx';

const CANDIDATE: Candidate = {
  id: '591faf20b2c338b8b1be897b952ed0f9',
  status: 'new',
  listener: { protocol: 'udp', port: 15514 },
  format: 'unknown',
  format_confidence: 0,
  signature: '7777',
  senders: [],
  sender_count: 0,
  event_count: 40,
  first_seen: '2026-12-06T19:42:05Z',
  last_seen: '2026-12-06T19:42:06Z',
  suggested_name: null,
  log_type_id: null,
  device_id: 1,
  rejected_by_log_type_id: 'xtg-syslog-csv-v1',
  module_value: '7777',
};

const PAGE: QuarantinePage = {
  candidate_id: CANDIDATE.id,
  entries: [
    {
      received_at: '2026-12-06T19:42:06Z',
      device_id: 1,
      source_ip: '127.0.0.1',
      raw: '<134>1 x <script>alert(1)</script>',
      raw_truncated: false,
      size_bytes: 33,
    },
  ],
  page: { next_cursor: null, has_more: false },
  summary: { lines: 40, bytes: 9600, oldest_received_at: '2026-12-06T19:42:05Z', newest_received_at: '2026-12-06T19:42:06Z', retention_seconds: 604_800 },
  reprocess: { state: 'none' },
};

afterEach(() => {
  vi.unstubAllGlobals();
});

function stubFetch(calls: string[]): void {
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string, init?: RequestInit) => {
      calls.push(`${init?.method ?? 'GET'} ${input}`);
      const body = init?.method === 'POST' ? { state: 'running', lines_total: 40, lines_done: 0 } : PAGE;
      return new Response(JSON.stringify(body), { status: init?.method === 'POST' ? 202 : 200, headers: { 'Content-Type': 'application/json' } });
    }),
  );
}

describe('격리 보관 원본 (QuarantinePanel)', () => {
  it('재처리: 로그 유형 적용 전·도는 중·끝남·격리분 없음이면 막고, 요약을 모르면 막지 않는다', () => {
    expect(reprocessBlocked(CANDIDATE)).toMatch(/먼저 적용/);
    const registered = { ...CANDIDATE, status: 'registered' as const };
    expect(reprocessBlocked(registered)).toBeNull();
    expect(reprocessBlocked({ ...registered, quarantine: { ...PAGE.summary, lines: 0 } })).toMatch(/격리분이 없다/);
    expect(reprocessBlocked({ ...registered, reprocess: { state: 'running' } })).toMatch(/도는 중/);
    expect(reprocessBlocked({ ...registered, reprocess: { state: 'done' } })).toMatch(/한 번/);
    expect(reprocessBlocked({ ...registered, reprocess: { state: 'failed', error: 'x' } })).toBeNull();
  });

  it('격리 원본을 샘플 모양으로 바꾼다(id 글자 규칙, 송신지를 모르면 0.0.0.0)', () => {
    const sample = sampleFromQuarantine({ ...PAGE.entries[0]!, source_ip: null }, 3, CANDIDATE);
    expect(sample.id).toMatch(/^[A-Za-z0-9_-]{1,64}$/);
    expect(sample).toMatchObject({ candidate_id: CANDIDATE.id, sender_ip: '0.0.0.0', listener: { protocol: 'udp', port: 15514 } });
  });

  it('후보 응답에 요약이 없어도(실제 server) "모름"으로 두고 불러올 수 있으며, 누를 때만 읽는다(감사)', async () => {
    const calls: string[] = [];
    stubFetch(calls);
    render(
      <QuarantinePanel
        candidate={CANDIDATE}
        onReload={() => undefined}
        renderSamples={(samples) => (
          <ul>
            {samples.map((sample) => (
              <li key={sample.id}>{sample.raw}</li>
            ))}
          </ul>
        )}
      />,
    );
    expect(screen.getAllByText('모름').length).toBeGreaterThan(0);
    expect(screen.queryByText('격리분이 없다')).toBeNull();
    expect(calls).toEqual([]);
    const load = screen.getByRole('button', { name: '격리분 불러오기' }) as HTMLButtonElement;
    expect(load.disabled).toBe(false);
    await act(async () => {
      load.click();
    });
    await waitFor(() => expect(screen.getByText('<134>1 x <script>alert(1)</script>')).toBeTruthy());
    expect(document.querySelector('script')).toBeNull();
    expect(calls).toEqual([`GET /api/v1/ingest/candidates/${CANDIDATE.id}/quarantine?limit=50`]);
    // 불러온 쪽의 요약으로 메운다.
    expect(screen.getByText('40')).toBeTruthy();
    // 로그 유형을 적용하지 않았으니 재처리는 꺼져 있다.
    expect((screen.getByRole('button', { name: '격리분 재처리' }) as HTMLButtonElement).disabled).toBe(true);
  });

  it('읽기 관리자(canChange=false)에게는 재처리 단추를 끄고 이유를 단다 — 격리분 보기는 그대로', () => {
    stubFetch([]);
    render(
      <QuarantinePanel
        candidate={{ ...CANDIDATE, status: 'registered', quarantine: PAGE.summary, reprocess: { state: 'none' } }}
        canChange={false}
        onReload={() => undefined}
        renderSamples={() => null}
      />,
    );
    const reprocess = screen.getByRole('button', { name: '격리분 재처리' }) as HTMLButtonElement;
    expect(reprocess.disabled).toBe(true);
    expect(reprocess.title).toMatch(/읽기 관리자/);
    expect((screen.getByRole('button', { name: '격리분 불러오기' }) as HTMLButtonElement).disabled).toBe(false);
  });

  it('적용된 후보는 재처리를 보내고 후보를 다시 읽는다', async () => {
    const calls: string[] = [];
    stubFetch(calls);
    const reload = vi.fn();
    render(
      <QuarantinePanel
        candidate={{ ...CANDIDATE, status: 'registered', quarantine: PAGE.summary, reprocess: { state: 'none' } }}
        onReload={reload}
        renderSamples={() => null}
      />,
    );
    await act(async () => {
      screen.getByRole('button', { name: '격리분 재처리' }).click();
    });
    await waitFor(() => expect(reload).toHaveBeenCalled());
    expect(calls).toEqual([`POST /api/v1/ingest/candidates/${CANDIDATE.id}/reprocess`]);
  });
});
