/**
 * OP2 System › Backup·Monitor › System 운영 정보(spec/openapi/system.yaml). 네트워크에 붙지 않는다(AGENTS.md §6).
 *
 * 고정하는 것:
 * - 백업 암호 두 칸 검사(12자 이상·같음) — 보낸 뒤 화면에 남기지 않는다.
 * - 목록 → 행 → 옆 패널(받기 링크·범위 건수) → 복원: 미리 보기(백업 건수 ↔ 지금 건수, 판 호환) → 확인 칸 → 실행 → "다시 로그인".
 * - 틀린 암호는 "틀렸거나 깨졌다" 한 문장(가르지 않는다).
 * - 운영 정보: 시스템 시간대가 브라우저와 다르면 둘 다 적고 알린다(J40 요청), 백업 없음·되돌림은 경고.
 *
 * 테스트 값에 비밀번호 모양의 상수를 두지 않는다(gitleaks). 입력 칸에는 그때그때 만든 값을 넣는다.
 */
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { Backup, RestoreReport, SystemInfo } from '@web/api-client';
import { BackupPage, backupRow, passwordErrors, restoreSectionText } from '../system/BackupPage.tsx';
import { systemInfoItems, timeZoneText } from '../monitor/SystemInfoCard.tsx';

interface Reply {
  readonly status: number;
  readonly body?: unknown;
}

function mockFetch(handler: (method: string, path: string, init: RequestInit | undefined) => Reply | undefined): ReturnType<typeof vi.fn> {
  const fn = vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
    const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
    const reply = handler(init?.method ?? 'GET', url.pathname, init);
    if (reply === undefined) throw new Error(`테스트가 모르는 요청이다: ${init?.method ?? 'GET'} ${url.pathname}`);
    if (reply.status === 204) return new Response(null, { status: 204 });
    return new Response(JSON.stringify(reply.body ?? {}), {
      status: reply.status,
      headers: { 'Content-Type': reply.status >= 400 ? 'application/problem+json' : 'application/json', 'X-Request-Id': 'test-1' },
    });
  });
  vi.stubGlobal('fetch', fn);
  return fn;
}

const fresh = (): string => `t${globalThis.crypto.randomUUID()}`;

const BACKUP: Backup = {
  id: 'bk-20261225T031500Z-1a2b3c4d',
  origin: 'uploaded',
  created_at: '2026-12-25T03:15:00Z',
  stored_at: '2026-12-25T04:00:00Z',
  created_by: 'u-superadmin',
  product_version: '0.1.0-1',
  format_version: 1,
  device_name: 'appliance-a',
  size_bytes: 20480,
  verified: false,
  sections: [],
};

const REPORT = (mode: 'preview' | 'apply'): RestoreReport => ({
  mode,
  backup_id: BACKUP.id,
  product_version: '0.1.0-1',
  created_at: '2026-12-25T03:15:00Z',
  device_name: 'appliance-a',
  compatible: true,
  problems: [],
  sections: [
    {
      name: 'device',
      backup_schema_version: 1,
      current_schema_version: 1,
      tables: [
        { table: 'device.device', backup_rows: 12, current_rows: 3 },
        { table: 'device.device_match_key', backup_rows: 12, current_rows: 3 },
      ],
    },
  ],
  reference_files: ['server.properties'],
  secrets_reencrypted: mode === 'apply' ? 2 : 0,
  secrets_missing: 0,
  applied: mode === 'apply',
});

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('백업 암호·목록 칸', () => {
  it('암호는 12자 이상이고 두 칸이 같아야 한다', () => {
    const value = fresh();
    expect(passwordErrors(value, value)).toEqual([]);
    expect(passwordErrors('short', 'short')).toHaveLength(1);
    expect(passwordErrors(value, `${value}x`)).toContain('두 칸의 암호가 다르다.');
  });

  it('목록 줄: 올린 파일은 확인 안 됨, 건수는 열기 전에 모른다', () => {
    const row = backupRow(BACKUP);
    expect(row.values.origin).toBe('올린 파일');
    expect(row.values.verified).toBe('확인 안 됨');
    expect(row.values.rows).toBe('—');
    expect(restoreSectionText(REPORT('preview').sections[0]!)).toEqual({ backup: 24, current: 6 });
  });
});

describe('System › Backup 화면', () => {
  it('미리 보기 → 확인 → 실행 → 다시 로그인', async () => {
    const calls: string[] = [];
    mockFetch((method, path, init) => {
      calls.push(`${method} ${path}`);
      if (method === 'GET' && path === '/api/v1/system/backups') return { status: 200, body: { items: [BACKUP], keep: 10 } };
      if (method === 'POST' && path === '/api/v1/system/restore') {
        const body = JSON.parse(String(init?.body)) as { mode: 'preview' | 'apply'; password: string; backup_id: string };
        expect(body.backup_id).toBe(BACKUP.id);
        return { status: 200, body: REPORT(body.mode) };
      }
      return undefined;
    });
    render(<BackupPage />);
    fireEvent.click(await screen.findByText('appliance-a'));
    const download = await screen.findByRole('link', { name: '받기' });
    expect(download.getAttribute('href')).toContain(`/api/v1/system/backups/${BACKUP.id}/file`);
    fireEvent.click(screen.getByRole('button', { name: '복원…' }));
    const input = screen.getByLabelText('백업 암호');
    fireEvent.change(input, { target: { value: fresh() } });
    fireEvent.click(screen.getByRole('button', { name: '미리 보기' }));
    await screen.findByText(/이 장비에서 복원할 수 있다/);
    expect(screen.getByText('24')).toBeTruthy();
    const apply = screen.getByRole('button', { name: '덮어쓰고 복원' });
    expect((apply as HTMLButtonElement).disabled).toBe(true);
    fireEvent.click(screen.getByRole('checkbox'));
    fireEvent.click(apply);
    await screen.findByRole('heading', { name: '설정을 복원했다' });
    expect(screen.getByRole('button', { name: '다시 로그인' })).toBeTruthy();
    expect(calls.filter((call) => call === 'POST /api/v1/system/restore')).toHaveLength(2);
  });

  it('틀린 암호와 깨진 파일은 한 문장이다', async () => {
    mockFetch((method, path) => {
      if (method === 'GET' && path === '/api/v1/system/backups') return { status: 200, body: { items: [BACKUP], keep: 10 } };
      if (method === 'POST' && path === '/api/v1/system/restore') {
        return { status: 422, body: { type: 'urn:problem:platform.backup.wrong-password-or-corrupt', title: '백업 암호가 틀렸거나 파일이 깨졌다', status: 422 } };
      }
      return undefined;
    });
    render(<BackupPage />);
    fireEvent.click(await screen.findByText('appliance-a'));
    fireEvent.click(screen.getByRole('button', { name: '복원…' }));
    fireEvent.change(screen.getByLabelText('백업 암호'), { target: { value: fresh() } });
    fireEvent.click(screen.getByRole('button', { name: '미리 보기' }));
    expect((await screen.findByRole('alert')).textContent).toContain('백업 암호가 틀렸거나 파일이 깨졌다');
    expect(screen.queryByRole('button', { name: '덮어쓰고 복원' })).toBeNull();
  });

  it('만들기: 암호 두 칸이 같아야 보내고, 보낸 암호는 화면에 남기지 않는다', async () => {
    let created: Backup | null = null;
    mockFetch((method, path, init) => {
      if (method === 'GET' && path === '/api/v1/system/backups') return { status: 200, body: { items: created === null ? [] : [created], keep: 10 } };
      if (method === 'POST' && path === '/api/v1/system/backups') {
        const body = JSON.parse(String(init?.body)) as { password: string };
        expect(body.password.length).toBeGreaterThanOrEqual(12);
        created = { ...BACKUP, origin: 'created', verified: true, sections: [{ name: 'device', schema_version: 1, tables: [{ table: 'device.device', rows: 5 }] }] };
        return { status: 201, body: created };
      }
      return undefined;
    });
    render(<BackupPage />);
    await screen.findByText('아직 백업이 없다');
    fireEvent.click(screen.getByRole('button', { name: '백업 만들기' }));
    const first = screen.getByLabelText(/^백업 암호/) as HTMLInputElement;
    const second = screen.getByLabelText('한 번 더') as HTMLInputElement;
    const value = fresh();
    fireEvent.change(first, { target: { value } });
    fireEvent.change(second, { target: { value: `${value}x` } });
    fireEvent.click(screen.getByRole('button', { name: '만들기' }));
    expect(await screen.findByText('두 칸의 암호가 다르다.')).toBeTruthy();
    fireEvent.change(second, { target: { value } });
    fireEvent.click(screen.getByRole('button', { name: '만들기' }));
    await waitFor(() => expect(screen.getAllByText('이 장비에서 만듦').length).toBeGreaterThan(0));
    expect(screen.queryByDisplayValue(value)).toBeNull();
  });
});

describe('운영 정보(시스템 정보)', () => {
  const INFO: SystemInfo = {
    version: '0.2.0-1',
    profile: 'S',
    journal_mode: 'performance',
    time_zone: { id: 'Asia/Seoul', utc_offset: '+09:00' },
    server_time: '2026-12-25T03:00:00Z',
    last_backup: null,
    last_upgrade: { from_version: '0.1.0-1', to_version: '0.2.0-1', outcome: 'rolled_back', reason: '건강 확인 실패', finished_at: '2026-12-25T02:00:00Z' },
  };

  it('시스템 시간대가 브라우저와 다르면 둘 다 적고 알린다', () => {
    expect(timeZoneText(INFO, '+09:00')).toBe('Asia/Seoul (UTC+09:00)');
    expect(timeZoneText(INFO, '+00:00')).toBe('Asia/Seoul (UTC+09:00) — 이 브라우저는 UTC+00:00');
    const items = systemInfoItems(INFO, Date.parse('2026-12-25T03:00:10Z'), '+00:00');
    const zone = items.find((item) => item.label === '시스템 시간대');
    expect(zone?.tone).toBe('warning');
    expect(items.find((item) => item.label === '서버 시각')?.tone).toBeUndefined();
  });

  it('백업 없음·되돌림·시계 어긋남은 경고다', () => {
    const items = systemInfoItems(INFO, Date.parse('2026-12-25T03:05:00Z'), '+09:00');
    expect(items.find((item) => item.label === '최근 설정 백업')?.toneLabel).toBe('백업 없음');
    const upgrade = items.find((item) => item.label === '마지막 업그레이드');
    expect(upgrade?.value).toContain('0.1.0-1 → 0.2.0-1');
    expect(upgrade?.toneLabel).toBe('되돌림');
    expect(items.find((item) => item.label === '서버 시각')?.toneLabel).toBe('300초 어긋남');
    expect(items.find((item) => item.label === '판')?.value).toBe('0.2.0-1');
  });
});
